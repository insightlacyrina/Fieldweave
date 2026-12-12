package com.fieldweave.android.playback;

import android.Manifest;
import android.annotation.SuppressLint;
import android.annotation.TargetApi;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.projection.MediaProjection;
import android.os.Build;
import android.os.Process;
import android.os.SystemClock;

import com.fieldweave.android.dsp.SpatialDsp;

import java.io.IOException;

/** One consented playback stream. The audio worker exclusively owns the recorder and track. */
@TargetApi(29)
public final class PlaybackMonitor {
    public static final int RATE = 48_000;
    private static final int SAMPLES = 256 * 2;
    public static final int DEFAULT_ROUTE = 0;
    public static final class RouteLost extends IOException {}

    public final int deviceId;
    public final PlayerLink link;
    public volatile boolean attenuated;
    public volatile boolean bypassed;
    public volatile SpatialDsp.Kernel kernel;
    public volatile boolean pending = true;
    public volatile AudioDeviceInfo routedDevice;
    public volatile float peakLeft, peakRight;
    private volatile long lastInput;
    private volatile boolean stopped;

    public PlaybackMonitor(int deviceId, PlayerLink link) {
        this.link = link;
        this.deviceId = deviceId;
    }

    public boolean hasSignal() {
        long seen = lastInput;
        return seen != 0 && SystemClock.elapsedRealtime() - seen < 1500;
    }

    public void stop() {
        stopped = true;
    }

    @SuppressLint("SwitchIntDef") // Only list outputs suitable for a separate media route.
    public static boolean isExternal(AudioDeviceInfo device) {
        return device.isSink() && switch (device.getType()) {
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET,
                    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET,
                    AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_USB_HEADSET,
                    AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_ACCESSORY,
                    AudioDeviceInfo.TYPE_LINE_ANALOG, AudioDeviceInfo.TYPE_LINE_DIGITAL,
                    AudioDeviceInfo.TYPE_HDMI -> true;
            default -> false;
        };
    }

    private AudioDeviceInfo requestedOutput(Context context) throws RouteLost {
        if (deviceId == DEFAULT_ROUTE) return null;
        for (AudioDeviceInfo device : context.getSystemService(AudioManager.class)
                .getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            if (device.getId() == deviceId && isExternal(device)) return device;
        }
        throw new RouteLost();
    }

    public void run(Context context, MediaProjection projection) throws IOException {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            throw new SecurityException("Playback capture permission revoked");
        }
        AudioDeviceInfo target = requestedOutput(context);
        AudioPlaybackCaptureConfiguration.Builder capture = new AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN);
        if (link == null) capture.excludeUid(Process.myUid());
        else capture.addMatchingUid(link.uid());
        int minimum = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_STEREO,
                AudioFormat.ENCODING_PCM_16BIT);
        if (minimum <= 0) throw new IOException("Stereo playback capture is unavailable");
        AudioRecord recorder = new AudioRecord.Builder()
                .setAudioPlaybackCaptureConfig(capture.build())
                .setAudioFormat(new AudioFormat.Builder().setSampleRate(RATE)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build())
                .setBufferSizeInBytes(Math.max(minimum, SAMPLES * 2 * 4))
                .build();
        try {
            AudioTrack track = createTrack();
            try {
                if (target != null && !track.setPreferredDevice(target)) throw new RouteLost();
                if (stopped) return;
                recorder.startRecording();
                if (recorder.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                    throw new IOException("Playback capture could not start");
                }
                // Do not take audio focus from the very player we are monitoring.
                track.play();
                try (SessionGain original = link == null ? null : new SessionGain(link.sessionId())) {
                    stream(recorder, track, original);
                }
            } finally {
                track.release();
            }
        } finally {
            recorder.release();
        }
    }

    private static AudioTrack createTrack() throws IOException {
        AudioAttributes.Builder attributes = new AudioAttributes.Builder()
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE);
        if (Build.VERSION.SDK_INT >= 32) {
            attributes.setSpatializationBehavior(AudioAttributes.SPATIALIZATION_BEHAVIOR_NEVER);
        }
        int minimum = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_FLOAT);
        if (minimum <= 0) throw new IOException("Stereo output is unavailable");
        return new AudioTrack.Builder().setAudioAttributes(attributes.build())
                .setAudioFormat(new AudioFormat.Builder().setSampleRate(RATE)
                        .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
                .setBufferSizeInBytes(Math.max(minimum, SAMPLES * 4 * 3))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build();
    }

    private void stream(AudioRecord recorder, AudioTrack track, SessionGain original) throws IOException {
        short[] pcm = new short[SAMPLES];
        float[] input = new float[SAMPLES];
        float[] output = new float[SAMPLES];
        float[] silence = new float[SAMPLES];
        SpatialDsp.Kernel applied = kernel;
        // On a shared route, A/B must not add a second copy of the original.
        boolean separate = deviceId != DEFAULT_ROUTE;
        SpatialOutput processor = new SpatialOutput(applied, separate && bypassed);
        long started = SystemClock.elapsedRealtime();
        long nextRouteCheck = 0;
        long lastProgress = started;
        long checkSession = 0;
        long engagedAt = 0;
        while (!stopped) {
            int count = recorder.read(pcm, 0, pcm.length, AudioRecord.READ_NON_BLOCKING);
            long now = SystemClock.elapsedRealtime();
            if (count < 0 || count % 2 != 0) throw new IOException("AudioRecord.read: " + count);
            if (count == 0) {
                if (now - lastProgress > 3000) throw new IOException("AudioRecord stalled");
                SystemClock.sleep(2);
                continue;
            }
            if (now >= nextRouteCheck) {
                AudioDeviceInfo actual = track.getRoutedDevice();
                if (deviceId != DEFAULT_ROUTE && (actual == null || actual.getId() != deviceId)) {
                    // A preferred route is only a request. Prime with silence until confirmed.
                    if (routedDevice != null || now - started > 1500) throw new RouteLost();
                } else {
                    routedDevice = actual;
                }
                nextRouteCheck = now + (deviceId == DEFAULT_ROUTE ? 500 : 35);
            }
            SpatialDsp.Kernel next = kernel;
            if (applied != next) {
                processor.setKernel(next);
                applied = next;
            }
            processor.setBypassed(separate && bypassed);
            int max = 0;
            for (int i = 0; i < count; i++) {
                max = Math.max(max, Math.abs((int) pcm[i]));
                input[i] = pcm[i] / 32768f;
            }
            if (max > 1) lastInput = now;
            processor.process(input, 0, output, count / 2);
            boolean ready = routedDevice != null || (!separate && original == null);
            if (original != null && now >= checkSession) {
                checkSession = now + 80;
                if (bypassed || !ready || lastInput == 0 || now - lastInput > 600) {
                    original.close();
                    if (attenuated && !bypassed && now - engagedAt < 1200) {
                        // Some devices tap after the insert. Avoid repeated mute/restore cycles.
                        throw new IOException("Playback capture lost after session attenuation");
                    }
                    attenuated = false;
                } else {
                    original.attenuate();
                    if (!attenuated) engagedAt = now;
                    attenuated = true;
                }
            }
            boolean enabled = original != null ? attenuated : separate || !bypassed;
            float[] audible = ready && enabled ? output : silence;
            int offset = 0;
            while (offset < count && !stopped) {
                int n = track.write(audible, offset, count - offset, AudioTrack.WRITE_NON_BLOCKING);
                if (n < 0) throw new IOException("AudioTrack.write: " + n);
                if (n == 0) {
                    if (SystemClock.elapsedRealtime() - lastProgress > 3000) throw new IOException("AudioTrack stalled");
                    SystemClock.sleep(2);
                } else {
                    offset += n;
                    lastProgress = SystemClock.elapsedRealtime();
                }
            }
            float left = 0, right = 0;
            for (int i = 0; i < count; i += 2) {
                left = Math.max(left, Math.abs(audible[i]));
                right = Math.max(right, Math.abs(audible[i + 1]));
            }
            peakLeft = Math.max(left, peakLeft > .00001f ? peakLeft * .94f : 0);
            peakRight = Math.max(right, peakRight > .00001f ? peakRight * .94f : 0);
        }
    }
}
