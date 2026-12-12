package com.fieldweave.android.playback;

import android.content.BroadcastReceiver;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.Cursor;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.provider.OpenableColumns;
import android.util.Log;

import com.fieldweave.android.dsp.SpatialDsp;

import java.io.Closeable;
import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/** Foreground local media player. Playback and filter compilation never run on the UI thread. */
public final class AudioPlayer implements Closeable {
    public enum PlaybackStatus {
        EMPTY, LOADING, READY, PLAYING, PAUSED, ENDED, ERROR
    }

    @FunctionalInterface
    public interface Listener {
        void onStateChanged(PlaybackState state);
    }

    public static final class PlaybackState {
        private final PlaybackStatus status;
        private final String title;
        private final long durationMs;
        private final long positionMs;
        private final int sampleRateHz;
        private final float peakLeft;
        private final float peakRight;
        private final SpatialDsp.Kernel kernel;
        private final boolean kernelPending;
        private final String error;

        private PlaybackState(PlaybackStatus status, String title, long durationMs, long positionMs,
                              int sampleRateHz, float peakLeft, float peakRight, SpatialDsp.Kernel kernel,
                              boolean kernelPending, String error) {
            this.status = status;
            this.title = title;
            this.durationMs = durationMs;
            this.positionMs = positionMs;
            this.sampleRateHz = sampleRateHz;
            this.peakLeft = peakLeft;
            this.peakRight = peakRight;
            this.kernel = kernel;
            this.kernelPending = kernelPending;
            this.error = error;
        }

        public PlaybackStatus getStatus() { return status; }
        public String getTitle() { return title; }
        public long getDurationMs() { return durationMs; }
        public long getPositionMs() { return positionMs; }
        public int getSampleRateHz() { return sampleRateHz; }
        public float getPeakLeft() { return peakLeft; }
        public float getPeakRight() { return peakRight; }
        public SpatialDsp.Kernel getKernel() { return kernel; }
        public boolean isKernelPending() { return kernelPending; }
        public int getKernelTaps() { return kernel == null ? 0 : kernel.taps; }
        public double getDesignDelayMs() { return kernel == null ? 0 : kernel.designDelayMs; }
        public String getError() { return error; }
    }

    private static final String TAG = "FieldWeavePlayback";
    private static final int CHUNK_FRAMES = 1024;
    private static final int MAX_PUMP_STEPS = 6;
    private static final int UPDATE_INTERVAL_MS = 75;
    private static final int KERNEL_UPDATE_INTERVAL_MS = 65;
    private static final int PUMP_WAIT_MS = 8;
    private static final long NO_DECODE_PROGRESS_MS = 12_000;
    private static final long NO_OUTPUT_PROGRESS_MS = 3_000;

    private final Context context;
    private final Listener listener;
    private final AudioManager audioManager;
    private final AudioAttributes attributes;
    private final AudioFocusRequest focusRequest;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final HandlerThread playbackThread = new HandlerThread("FieldWeave playback",
            Process.THREAD_PRIORITY_AUDIO);
    private final HandlerThread compileThread = new HandlerThread("FieldWeave filters");
    private final Handler worker;
    private final Handler compiler;
    private final Runnable pump = this::pump;
    private final Runnable updateFilters = this::updateFilters;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final BroadcastReceiver noisyReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())) {
                pause();
            }
        }
    };

    // The playback worker owns all mutable playback state and audio resources.
    private volatile PlaybackState state = new PlaybackState(PlaybackStatus.EMPTY, null,
            0, 0, 0, 0f, 0f, null, false, null);
    private PlaybackStatus status = PlaybackStatus.EMPTY;
    private String title;
    private String error;
    private long durationUs;
    private long positionUs;
    private int sourceRate;
    private DecodedAudioSource source;
    private DecodedAudioSource.PcmBlock block;
    private int blockOffsetFrames;
    private long contentEndUs;
    private long decodeProgressMs;
    private long outputProgressMs;

    // The compiler owns its SpatialDsp instance and reports immutable kernels to the worker.
    private SpatialDsp dsp;
    private SpatialDsp.Settings settings;
    private long settingsGeneration;
    private SpatialDsp.Kernel kernel;
    private long kernelGeneration = -1;
    private long requestedGeneration = -1;
    private int requestedRate;
    private long kernelRequestId;
    private long lastKernelRequestMs;
    private boolean compiling;
    private boolean filterUpdateScheduled;
    private boolean bypassed;
    private SpatialOutput output;

    private AudioTrack track;
    private boolean floatTrack;
    private int trackRate;
    private long trackStartUs;
    private int timelineLatencyFrames;
    private long lastHead;
    private long headWraps;
    private long framesWritten;
    private long tailRemaining = -1;
    private boolean retriedOutput;
    private final float[] silence = new float[CHUNK_FRAMES * 2];
    private final float[] rendered = new float[CHUNK_FRAMES * 2];
    private final short[] pcm16 = new short[CHUNK_FRAMES * 2];
    private int pendingSamples;
    private int pendingOffset;
    private boolean hasFocus;
    private boolean resumeAfterFocus;
    private float peakLeft;
    private float peakRight;
    private long lastPublishMs;

    public AudioPlayer(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = Objects.requireNonNull(listener);
        audioManager = this.context.getSystemService(AudioManager.class);
        AudioAttributes.Builder builder = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC);
        if (Build.VERSION.SDK_INT >= 32) {
            builder.setSpatializationBehavior(AudioAttributes.SPATIALIZATION_BEHAVIOR_NEVER);
        }
        attributes = builder.build();
        playbackThread.start();
        compileThread.start();
        worker = new Handler(playbackThread.getLooper());
        compiler = new Handler(compileThread.getLooper());
        focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attributes)
                .setWillPauseWhenDucked(true)
                .setOnAudioFocusChangeListener(this::onFocusChanged, worker)
                .build();

        IntentFilter filter = new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
        if (Build.VERSION.SDK_INT >= 33) {
            this.context.registerReceiver(noisyReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            this.context.registerReceiver(noisyReceiver, filter);
        }
    }

    public PlaybackState getState() {
        return state;
    }

    public void load(Uri uri, String fallbackTitle) {
        Objects.requireNonNull(uri);
        Objects.requireNonNull(fallbackTitle);
        post(() -> {
            releaseMedia();
            title = fallbackTitle;
            durationUs = 0;
            positionUs = 0;
            sourceRate = 0;
            error = null;
            status = PlaybackStatus.LOADING;
            publish();
            try {
                title = displayName(uri, fallbackTitle);
                source = new DecodedAudioSource(context, uri);
                durationUs = source.getDurationUs();
                sourceRate = source.getSampleRate();
                status = PlaybackStatus.READY;
                requestKernel(sourceRate);
                publish();
            } catch (IOException | RuntimeException failure) {
                fail("Unable to open this audio file.", failure);
            }
        });
    }

    private String displayName(Uri uri, String fallback) {
        if (!ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())) {
            return fallback;
        }
        try (Cursor cursor = context.getContentResolver().query(uri,
                new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) {
                return cursor.getString(0);
            }
        } catch (RuntimeException failure) {
            Log.d(TAG, "Cannot read the audio display name", failure);
        }
        return fallback;
    }

    public void setSettings(SpatialDsp.Settings settings) {
        Objects.requireNonNull(settings);
        post(() -> {
            if (sameSettings(this.settings, settings)) {
                return;
            }
            this.settings = settings;
            settingsGeneration++;
            scheduleFilterUpdate();
            if (source != null && !state.isKernelPending()) publish();
        });
    }

    private static boolean sameSettings(SpatialDsp.Settings first, SpatialDsp.Settings second) {
        return first != null && Objects.equals(first.presetId, second.presetId)
                && first.mode == second.mode && first.widthCurve.equals(second.widthCurve)
                && first.pan == second.pan && first.centerGainDb == second.centerGainDb
                && first.elevationDegrees == second.elevationDegrees
                && first.crossfeedAmount == second.crossfeedAmount
                && first.crossfeedDelayMs == second.crossfeedDelayMs
                && first.preampDb == second.preampDb && first.autoHeadroom == second.autoHeadroom;
    }

    public void setBypassed(boolean bypassed) {
        post(() -> {
            this.bypassed = bypassed;
            if (output != null) {
                output.setBypassed(bypassed);
            }
        });
    }

    public void play() {
        post(this::startPlayback);
    }

    public void pause() {
        post(() -> pausePlayback(false));
    }

    public void toggle() {
        post(() -> {
            if (status == PlaybackStatus.PLAYING) {
                pausePlayback(false);
            } else {
                startPlayback();
            }
        });
    }

    public void seekTo(long positionMs) {
        post(() -> {
            if (source == null || durationUs == 0) {
                return;
            }
            long boundedMs = Math.max(0, Math.min(positionMs, durationUs / 1_000));
            seek(boundedMs * 1_000);
        });
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        context.unregisterReceiver(noisyReceiver);
        main.removeCallbacksAndMessages(null);
        compiler.removeCallbacksAndMessages(null);
        compileThread.quitSafely();
        worker.removeCallbacksAndMessages(null);
        worker.post(() -> {
            releaseMedia();
            playbackThread.quitSafely();
        });
    }

    private void post(Runnable action) {
        if (!closed.get()) {
            worker.post(() -> {
                if (!closed.get()) {
                    action.run();
                }
            });
        }
    }

    private void startPlayback() {
        if (source == null || status == PlaybackStatus.PLAYING) {
            return;
        }
        if (status == PlaybackStatus.ENDED && !seek(0)) {
            return;
        }
        if (!hasFocus) {
            int result = audioManager.requestAudioFocus(focusRequest);
            if (result != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                error = "Android could not give FieldWeave audio focus. Try playing again.";
                publish();
                return;
            }
            hasFocus = true;
        }
        resumeAfterFocus = false;
        error = null;
        try {
            if (track != null) {
                track.play();
            }
            decodeProgressMs = SystemClock.elapsedRealtime();
            outputProgressMs = decodeProgressMs;
            retriedOutput = false;
            status = PlaybackStatus.PLAYING;
            publish();
            schedulePump(0);
        } catch (RuntimeException failure) {
            fail("Unable to start audio output.", failure);
        }
    }

    private void pausePlayback(boolean temporary) {
        worker.removeCallbacks(pump);
        if (status == PlaybackStatus.PLAYING) {
            try {
                if (track != null) {
                    track.pause();
                    updatePosition();
                }
                status = PlaybackStatus.PAUSED;
            } catch (RuntimeException failure) {
                fail("Unable to pause audio output.", failure);
                return;
            }
            peakLeft = 0f;
            peakRight = 0f;
            publish();
        }
        if (!temporary) {
            abandonFocus();
        }
    }

    private void onFocusChanged(int change) {
        if (closed.get()) {
            return;
        }
        switch (change) {
            case AudioManager.AUDIOFOCUS_GAIN:
                if (resumeAfterFocus && status == PlaybackStatus.PAUSED) {
                    startPlayback();
                }
                break;
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT:
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK:
                if (status == PlaybackStatus.PLAYING) {
                    resumeAfterFocus = true;
                    pausePlayback(true);
                }
                break;
            case AudioManager.AUDIOFOCUS_LOSS:
                pausePlayback(false);
                break;
            default:
                break;
        }
    }

    private void abandonFocus() {
        resumeAfterFocus = false;
        if (hasFocus) {
            audioManager.abandonAudioFocusRequest(focusRequest);
            hasFocus = false;
        }
    }

    private boolean seek(long timeUs) {
        worker.removeCallbacks(pump);
        try {
            releaseOutput();
            source.seekTo(timeUs);
            sourceRate = source.getSampleRate();
            requestKernel(sourceRate);
            positionUs = timeUs;
            contentEndUs = timeUs;
            decodeProgressMs = SystemClock.elapsedRealtime();
            peakLeft = 0f;
            peakRight = 0f;
            if (status == PlaybackStatus.READY || status == PlaybackStatus.ENDED) {
                status = PlaybackStatus.PAUSED;
            }
            publish();
            if (status == PlaybackStatus.PLAYING) {
                schedulePump(0);
            }
            return true;
        } catch (IOException | RuntimeException failure) {
            fail("Unable to seek in this audio file.", failure);
            return false;
        }
    }

    private void scheduleFilterUpdate() {
        if (source == null || filterUpdateScheduled || (compiling && requestedRate == sourceRate)) {
            return;
        }
        long elapsed = SystemClock.elapsedRealtime() - lastKernelRequestMs;
        filterUpdateScheduled = true;
        worker.postDelayed(updateFilters, Math.max(0, KERNEL_UPDATE_INTERVAL_MS - elapsed));
    }

    private void updateFilters() {
        filterUpdateScheduled = false;
        if (source != null && !closed.get()) {
            requestKernel(sourceRate);
        }
    }

    private void requestKernel(int rate) {
        if ((kernel != null && kernel.sampleRate == rate && kernelGeneration == settingsGeneration)
                || (compiling && requestedRate == rate)
                || (requestedRate == rate && requestedGeneration == settingsGeneration)) {
            return;
        }
        SpatialDsp.Settings requestedSettings = settings;
        long generation = settingsGeneration;
        long requestId = ++kernelRequestId;
        requestedRate = rate;
        requestedGeneration = generation;
        lastKernelRequestMs = SystemClock.elapsedRealtime();
        compiling = true;
        compiler.removeCallbacksAndMessages(null);
        compiler.post(() -> {
            if (closed.get()) {
                return;
            }
            try {
                if (dsp == null) {
                    dsp = new SpatialDsp(context.getAssets());
                }
                SpatialDsp.Settings effective = requestedSettings == null
                        ? SpatialDsp.Settings.defaults(dsp.getDefaultPresetId()) : requestedSettings;
                SpatialDsp.Kernel built = dsp.compile(effective, rate);
                post(() -> receiveKernel(requestId, generation, rate, built, null));
            } catch (IOException | RuntimeException failure) {
                post(() -> receiveKernel(requestId, generation, rate, null, failure));
            }
        });
    }

    private void receiveKernel(long requestId, long generation, int rate,
                               SpatialDsp.Kernel built, Exception failure) {
        if (requestId != kernelRequestId) {
            return;
        }
        compiling = false;
        if (source == null) {
            return;
        }
        if (rate != sourceRate) {
            scheduleFilterUpdate();
            return;
        }
        if (built != null) {
            kernel = built;
            kernelGeneration = generation;
            error = null;
            if (output != null && trackRate == built.sampleRate && tailRemaining < 0) {
                output.setKernel(built);
            }
            if (status == PlaybackStatus.PLAYING) {
                updatePosition();
                publish();
                peakLeft = 0f;
                peakRight = 0f;
                schedulePump(0);
            } else {
                publish();
            }
        } else if (generation == settingsGeneration) {
            if (kernel != null && kernel.sampleRate == rate) {
                Log.w(TAG, "Unable to update the HRTF filters", failure);
                error = "Unable to update the HRTF filters.";
                publish();
            } else {
                fail("Unable to prepare the HRTF filters.", failure);
            }
        }
        if (generation != settingsGeneration) {
            scheduleFilterUpdate();
        }
    }

    private void schedulePump(long waitMs) {
        worker.removeCallbacks(pump);
        if (status == PlaybackStatus.PLAYING && !closed.get()) {
            worker.postDelayed(pump, waitMs);
        }
    }

    private void pump() {
        if (closed.get() || status != PlaybackStatus.PLAYING || source == null) {
            return;
        }
        try {
            for (int step = 0; step < MAX_PUMP_STEPS; step++) {
                if (pendingSamples != 0) {
                    if (!writePending()) {
                        waitForOutput();
                        return;
                    }
                    continue;
                }
                if (block != null) {
                    if (!prepareOutput(block)) {
                        waitForOutput();
                        return;
                    }
                    renderBlock();
                    continue;
                }
                if (source.isEnded()) {
                    drain();
                    return;
                }

                block = source.read();
                blockOffsetFrames = 0;
                if (block == null && !source.isEnded()) {
                    if (SystemClock.elapsedRealtime() - decodeProgressMs > NO_DECODE_PROGRESS_MS) {
                        throw new IOException("The decoder stopped returning audio.");
                    }
                    waitForOutput();
                    return;
                }
                decodeProgressMs = SystemClock.elapsedRealtime();
            }
            publishProgress();
            schedulePump(0);
        } catch (IOException | RuntimeException failure) {
            fail("Unable to play this audio file.", failure);
        }
    }

    private boolean prepareOutput(DecodedAudioSource.PcmBlock next) throws IOException {
        if (next.sampleRate == trackRate && track != null) {
            return true;
        }
        if (track != null) {
            if (!trackDrained()) {
                return false;
            }
            // Retain the decoded block because it starts the new format segment.
            clearTrack();
        }
        sourceRate = next.sampleRate;
        if (kernel == null || kernel.sampleRate != next.sampleRate) {
            requestKernel(sourceRate);
            return false;
        }
        startOutput(next.sampleRate, next.timeUs);
        return true;
    }

    private void startOutput(int rate, long anchorUs) throws IOException {
        AudioTrack created;
        boolean isFloat;
        try {
            created = createTrack(rate, AudioFormat.ENCODING_PCM_FLOAT);
            isFloat = true;
        } catch (IOException | IllegalArgumentException | UnsupportedOperationException floatFailure) {
            created = createTrack(rate, AudioFormat.ENCODING_PCM_16BIT);
            isFloat = false;
        }
        track = created;
        output = new SpatialOutput(kernel, bypassed);
        floatTrack = isFloat;
        trackRate = rate;
        trackStartUs = anchorUs;
        timelineLatencyFrames = output.latencyFrames();
        outputProgressMs = SystemClock.elapsedRealtime();
        track.play();
        publish();
    }

    private AudioTrack createTrack(int rate, int encoding) throws IOException {
        int minimum = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_STEREO, encoding);
        if (minimum <= 0) {
            throw new IOException("Audio output does not support this sample rate.");
        }
        int bytesPerFrame = (encoding == AudioFormat.ENCODING_PCM_FLOAT ? Float.BYTES : Short.BYTES) * 2;
        AudioTrack created = new AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(new AudioFormat.Builder()
                        .setEncoding(encoding)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .setSampleRate(rate)
                        .build())
                .setBufferSizeInBytes(Math.max(minimum, rate * bytesPerFrame / 12))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build();
        if (created.getState() != AudioTrack.STATE_INITIALIZED) {
            created.release();
            throw new IOException("Android could not initialize audio output.");
        }
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                int threshold = Math.max(1, Math.min(rate / 50, created.getBufferSizeInFrames()));
                created.setStartThresholdInFrames(threshold);
            }
        } catch (RuntimeException failure) {
            created.release();
            throw failure;
        }
        return created;
    }

    private void renderBlock() {
        int frames = Math.min(CHUNK_FRAMES, block.frames - blockOffsetFrames);
        render(block.samples, blockOffsetFrames, frames);
        blockOffsetFrames += frames;
        contentEndUs = Math.max(contentEndUs, block.timeUs + blockOffsetFrames * 1_000_000L / block.sampleRate);
        if (blockOffsetFrames == block.frames) {
            block = null;
        }
    }

    private void render(float[] input, int offsetFrames, int frames) {
        output.process(input, offsetFrames, rendered, frames);
        pendingOffset = 0;
        pendingSamples = frames * 2;
        for (int i = 0; i < pendingSamples; i += 2) {
            peakLeft = Math.max(peakLeft, Math.abs(rendered[i]));
            peakRight = Math.max(peakRight, Math.abs(rendered[i + 1]));
        }
        if (!floatTrack) {
            for (int i = 0; i < pendingSamples; i++) {
                pcm16[i] = (short) Math.round(rendered[i] * Short.MAX_VALUE);
            }
        }
    }

    private boolean writePending() throws IOException {
        int written = floatTrack
                ? track.write(rendered, pendingOffset, pendingSamples, AudioTrack.WRITE_NON_BLOCKING)
                : track.write(pcm16, pendingOffset, pendingSamples, AudioTrack.WRITE_NON_BLOCKING);
        if (written == AudioTrack.ERROR_DEAD_OBJECT && !retriedOutput) {
            retriedOutput = true;
            seek(positionUs);
            return false;
        }
        if (written < 0 || written % 2 != 0) {
            throw new IOException("Android audio output returned " + written + ".");
        }
        if (written > 0) {
            pendingOffset += written;
            pendingSamples -= written;
            framesWritten += written / 2;
            outputProgressMs = SystemClock.elapsedRealtime();
        } else if (SystemClock.elapsedRealtime() - outputProgressMs > NO_OUTPUT_PROGRESS_MS) {
            throw new IOException("Android audio output stopped accepting samples.");
        }
        return pendingSamples == 0;
    }

    private void drain() throws IOException {
        if (track == null) {
            finishPlayback();
            return;
        }
        if (tailRemaining == -1) {
            // Short clips must still reach the platform buffer threshold for playback to start.
            tailRemaining = Math.max(output.tailFrames(), track.getBufferSizeInFrames() - framesWritten);
        }
        if (tailRemaining > 0) {
            int chunk = (int) Math.min(CHUNK_FRAMES, tailRemaining);
            render(silence, 0, chunk);
            tailRemaining -= chunk;
            publishProgress();
            schedulePump(0);
        } else if (trackDrained()) {
            finishPlayback();
        } else {
            waitForOutput();
        }
    }

    private boolean trackDrained() throws IOException {
        if (readHead() >= framesWritten) {
            return true;
        }
        if (SystemClock.elapsedRealtime() - outputProgressMs > NO_OUTPUT_PROGRESS_MS) {
            throw new IOException("Android audio output did not finish playing queued samples.");
        }
        return false;
    }

    private long readHead() {
        long head = Integer.toUnsignedLong(track.getPlaybackHeadPosition());
        if (head < lastHead && lastHead - head > 0x8000_0000L) {
            headWraps++;
        }
        if (head != lastHead) {
            outputProgressMs = SystemClock.elapsedRealtime();
        }
        lastHead = head;
        return (headWraps << 32) + head;
    }

    private void updatePosition() {
        if (track != null) {
            long contentFrames = Math.max(0, readHead() - timelineLatencyFrames);
            long newPosition = trackStartUs + contentFrames * 1_000_000 / trackRate;
            long max = durationUs > 0 ? durationUs : contentEndUs;
            positionUs = Math.max(positionUs, Math.min(max, newPosition));
        }
    }

    private void waitForOutput() {
        publishProgress();
        schedulePump(PUMP_WAIT_MS);
    }

    private void publishProgress() {
        if (SystemClock.elapsedRealtime() - lastPublishMs >= UPDATE_INTERVAL_MS) {
            updatePosition();
            publish();
            peakLeft = 0f;
            peakRight = 0f;
        }
    }

    private void finishPlayback() {
        if (durationUs == 0) {
            durationUs = contentEndUs;
        }
        positionUs = durationUs;
        status = PlaybackStatus.ENDED;
        releaseOutput();
        abandonFocus();
        publish();
    }

    private void releaseOutput() {
        clearTrack();
        block = null;
        blockOffsetFrames = 0;
        peakLeft = 0f;
        peakRight = 0f;
    }

    private void clearTrack() {
        if (track != null) {
            track.release();
            track = null;
        }
        output = null;
        trackRate = 0;
        timelineLatencyFrames = 0;
        framesWritten = 0;
        lastHead = 0;
        headWraps = 0;
        pendingOffset = 0;
        pendingSamples = 0;
        tailRemaining = -1;
    }

    private void releaseMedia() {
        worker.removeCallbacks(pump);
        worker.removeCallbacks(updateFilters);
        filterUpdateScheduled = false;
        abandonFocus();
        releaseOutput();
        if (source != null) {
            DecodedAudioSource media = source;
            source = null;
            try {
                media.close();
            } catch (RuntimeException failure) {
                Log.w(TAG, "Unable to release the audio decoder", failure);
            }
        }
        contentEndUs = 0;
        // Preserve any working kernel for the next file when the sample rate matches.
        kernelRequestId++;
        compiling = false;
        compiler.removeCallbacksAndMessages(null);
        requestedRate = 0;
        requestedGeneration = -1;
    }

    private void fail(String fallback, Exception failure) {
        Log.w(TAG, fallback, failure);
        releaseMedia();
        status = PlaybackStatus.ERROR;
        String detail = failure.getMessage();
        error = failure instanceof IOException && detail != null && detail.endsWith(".") ? detail : fallback;
        publish();
    }

    private void publish() {
        lastPublishMs = SystemClock.elapsedRealtime();
        boolean hasKernel = source != null && kernel != null && kernel.sampleRate == sourceRate;
        // Keep exposing the last working kernel while newer settings are still being compiled.
        boolean kernelPending = source != null && (!hasKernel || kernelGeneration != settingsGeneration)
                && (compiling || requestedRate != sourceRate || requestedGeneration != settingsGeneration);
        PlaybackState next = new PlaybackState(status, title, durationUs / 1_000, positionUs / 1_000,
                sourceRate, peakLeft, peakRight, hasKernel ? kernel : null, kernelPending, error);
        state = next;
        if (!closed.get()) {
            main.post(() -> {
                if (!closed.get()) {
                    listener.onStateChanged(next);
                }
            });
        }
    }
}
