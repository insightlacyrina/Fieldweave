package com.fieldweave.android.playback;

import android.content.Context;
import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.os.Build;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

final class DecodedAudioSource implements AutoCloseable {
    static final class PcmBlock {
        float[] samples = new float[0];
        int frames;
        int sampleRate;
        long timeUs;
    }

    private static final String PCM_MIME = "audio/raw";
    private static final int RAW_BUFFER_BYTES = 256 * 1024;
    private static final int MAX_RAW_BUFFER_BYTES = 4 * 1024 * 1024;

    private final MediaExtractor extractor = new MediaExtractor();
    private final MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();
    private final PcmBlock block = new PcmBlock();
    private MediaFormat inputFormat;
    private int trackIndex;
    private String mime;
    private MediaCodec decoder;
    private ByteBuffer rawBuffer;
    private int rate;
    private int channels;
    private int encoding;
    private boolean inputEos;
    private boolean outputEos;
    private long skipUntilUs;

    DecodedAudioSource(Context context, Uri uri) throws IOException {
        boolean opened = false;
        try {
            extractor.setDataSource(context, uri, null);
            boolean hasAudio = false;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat format = extractor.getTrackFormat(i);
                String candidate = format.getString(MediaFormat.KEY_MIME);
                if (candidate == null || !candidate.startsWith("audio/")) {
                    continue;
                }
                hasAudio = true;
                if (readInteger(format, MediaFormat.KEY_CHANNEL_COUNT, 2) > 2) {
                    continue;
                }
                inputFormat = format;
                trackIndex = i;
                mime = candidate;
                extractor.selectTrack(i);
                break;
            }
            if (inputFormat == null) {
                throw new IOException(hasAudio
                        ? "Choose a mono or stereo audio file."
                        : "The file has no supported audio track.");
            }
            configurePcm(inputFormat);
            if (PCM_MIME.equals(mime)) {
                int size = readInteger(inputFormat, MediaFormat.KEY_MAX_INPUT_SIZE, RAW_BUFFER_BYTES);
                int capacity = Math.max(RAW_BUFFER_BYTES, Math.min(size, MAX_RAW_BUFFER_BYTES));
                rawBuffer = ByteBuffer.allocateDirect(capacity).order(ByteOrder.nativeOrder());
            } else {
                startDecoder();
            }
            opened = true;
        } finally {
            if (!opened) {
                close();
            }
        }
    }

    long getDurationUs() {
        return inputFormat.containsKey(MediaFormat.KEY_DURATION)
                ? Math.max(0, inputFormat.getLong(MediaFormat.KEY_DURATION)) : 0;
    }

    int getSampleRate() {
        return rate;
    }

    boolean isEnded() {
        return outputEos;
    }

    void seekTo(long positionUs) throws IOException {
        extractor.seekTo(positionUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
        if (decoder != null) {
            // Starting a fresh decoder also restores initialization data on an early seek.
            releaseDecoder();
            configurePcm(inputFormat);
            startDecoder();
        }
        inputEos = false;
        outputEos = false;
        skipUntilUs = positionUs;
    }

    PcmBlock read() throws IOException {
        if (outputEos) {
            return null;
        }
        return decoder == null ? readRaw() : readDecoded();
    }

    private void startDecoder() throws IOException {
        // Float output is optional. PCM16 is also accepted from devices that decline it.
        MediaFormat preferred = extractor.getTrackFormat(trackIndex);
        preferred.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_FLOAT);
        try {
            decoder = openDecoder(preferred);
        } catch (IllegalArgumentException | MediaCodec.CodecException unsupportedFloat) {
            decoder = openDecoder(inputFormat);
        }
    }

    private MediaCodec openDecoder(MediaFormat format) throws IOException {
        MediaCodec opened = MediaCodec.createDecoderByType(mime);
        try {
            opened.configure(format, null, null, 0);
            opened.start();
            return opened;
        } catch (RuntimeException failure) {
            try {
                opened.release();
            } catch (RuntimeException cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
    }

    private PcmBlock readRaw() throws IOException {
        long timeUs = extractor.getSampleTime();
        if (timeUs < 0) {
            outputEos = true;
            return null;
        }
        rejectEncryptedSample();
        if (Build.VERSION.SDK_INT >= 28) {
            long bytes = extractor.getSampleSize();
            if (bytes > MAX_RAW_BUFFER_BYTES) {
                throw new IOException("The file contains an oversized PCM block.");
            }
            if (bytes > rawBuffer.capacity()) {
                rawBuffer = ByteBuffer.allocateDirect((int) bytes).order(ByteOrder.nativeOrder());
            }
        }
        rawBuffer.clear();
        int length = extractor.readSampleData(rawBuffer, 0);
        if (length < 0) {
            outputEos = true;
            return null;
        }
        rawBuffer.position(0).limit(length);
        extractor.advance();
        return readPcm(rawBuffer, timeUs);
    }

    private PcmBlock readDecoded() throws IOException {
        feedDecoder();
        int index = decoder.dequeueOutputBuffer(bufferInfo, 2_000);
        if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
            configurePcm(decoder.getOutputFormat());
            return null;
        }
        if (index < 0) {
            return null;
        }
        try {
            outputEos = (bufferInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
            if (bufferInfo.size == 0 || (bufferInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                return null;
            }
            ByteBuffer pcm = decoder.getOutputBuffer(index);
            if (pcm == null) {
                throw new IOException("The audio decoder did not return PCM samples.");
            }
            pcm.order(ByteOrder.nativeOrder());
            pcm.position(bufferInfo.offset).limit(bufferInfo.offset + bufferInfo.size);
            return readPcm(pcm, bufferInfo.presentationTimeUs);
        } finally {
            decoder.releaseOutputBuffer(index, false);
        }
    }

    private void feedDecoder() throws IOException {
        if (inputEos) {
            return;
        }
        int index = decoder.dequeueInputBuffer(0);
        if (index < 0) {
            return;
        }
        ByteBuffer input = decoder.getInputBuffer(index);
        if (input == null) {
            throw new IOException("The audio decoder did not accept another frame.");
        }
        rejectEncryptedSample();
        int size = extractor.readSampleData(input, 0);
        if (size < 0) {
            decoder.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
            inputEos = true;
        } else {
            int flags = (extractor.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME) != 0
                    ? MediaCodec.BUFFER_FLAG_PARTIAL_FRAME : 0;
            decoder.queueInputBuffer(index, 0, size, extractor.getSampleTime(), flags);
            extractor.advance();
        }
    }

    private void rejectEncryptedSample() throws IOException {
        int flags = extractor.getSampleFlags();
        if (flags >= 0 && (flags & MediaExtractor.SAMPLE_FLAG_ENCRYPTED) != 0) {
            throw new IOException("The file contains protected audio.");
        }
    }

    private void configurePcm(MediaFormat format) throws IOException {
        rate = readInteger(format, MediaFormat.KEY_SAMPLE_RATE, 0);
        channels = readInteger(format, MediaFormat.KEY_CHANNEL_COUNT, 0);
        encoding = readInteger(format, MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT);
        if (channels != 1 && channels != 2) {
            throw new IOException("Choose a mono or stereo audio file.");
        }
        if (rate < 8_000 || rate > 192_000) {
            throw new IOException("Choose audio with a sample rate from 8 to 192 kHz.");
        }
    }

    private PcmBlock readPcm(ByteBuffer pcm, long timeUs) throws IOException {
        int bytesPerSample = switch (encoding) {
            case AudioFormat.ENCODING_PCM_8BIT -> 1;
            case AudioFormat.ENCODING_PCM_16BIT -> 2;
            case AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3;
            case AudioFormat.ENCODING_PCM_32BIT, AudioFormat.ENCODING_PCM_FLOAT -> 4;
            default -> throw new IOException("The decoder returned an unsupported PCM format.");
        };
        int stride = bytesPerSample * channels;
        int decodedFrames = pcm.remaining() / stride;
        int skipped = 0;
        if (timeUs < skipUntilUs) {
            skipped = (int) Math.min(decodedFrames,
                    Math.ceil((skipUntilUs - timeUs) * (double) rate / 1_000_000));
            pcm.position(pcm.position() + skipped * stride);
        }
        int frames = decodedFrames - skipped;
        if (frames == 0) {
            return null;
        }
        if (block.samples.length < frames * 2) {
            block.samples = new float[frames * 2];
        }
        for (int i = 0; i < frames * 2; i += 2) {
            float left = readSample(pcm);
            block.samples[i] = left;
            block.samples[i + 1] = channels == 1 ? left : readSample(pcm);
        }
        block.frames = frames;
        block.sampleRate = rate;
        block.timeUs = Math.max(0, timeUs + skipped * 1_000_000L / rate);
        return block;
    }

    private float readSample(ByteBuffer pcm) {
        return switch (encoding) {
            case AudioFormat.ENCODING_PCM_8BIT -> ((pcm.get() & 0xFF) - 128) / 128.0f;
            case AudioFormat.ENCODING_PCM_16BIT -> pcm.getShort() / 32_768.0f;
            case AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
                int sample = (pcm.get() & 0xFF) | ((pcm.get() & 0xFF) << 8) | (pcm.get() << 16);
                yield sample / 8_388_608.0f;
            }
            case AudioFormat.ENCODING_PCM_32BIT -> pcm.getInt() / 2_147_483_648.0f;
            default -> {
                float sample = pcm.getFloat();
                yield Float.isFinite(sample) ? sample : 0f;
            }
        };
    }

    private static int readInteger(MediaFormat format, String key, int fallback) {
        return format.containsKey(key) ? format.getInteger(key) : fallback;
    }

    private void releaseDecoder() {
        MediaCodec current = decoder;
        decoder = null;
        if (current != null) {
            current.release();
        }
    }

    @Override
    public void close() {
        try {
            releaseDecoder();
        } finally {
            extractor.release();
        }
    }
}
