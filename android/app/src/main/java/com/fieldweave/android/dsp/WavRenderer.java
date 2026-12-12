package com.fieldweave.android.dsp;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** Offline FieldWeave rendering for local stereo WAV files. */
public final class WavRenderer {
    private static final int BLOCK_FRAMES = 2048;
    private static final int OUTPUT_BLOCK_ALIGN = 8;
    private static final int MAX_INPUT_BYTES = 256 * 1024 * 1024;
    private static final int MAX_OUTPUT_FRAMES = 50_000_000;
    private static final int PCM = 1;
    private static final int IEEE_FLOAT = 3;
    private static final int EXTENSIBLE = 0xfffe;

    @FunctionalInterface
    public interface Progress {
        /** Return false to cancel rendering. Called on the rendering thread. */
        boolean onProgress(long completedFrames, long totalFrames);
    }

    public static final class Result {
        public final int sampleRate;
        public final long frames;
        public final double peak;
        public final int firTaps;

        private Result(int sampleRate, long frames, double peak, int firTaps) {
            this.sampleRate = sampleRate;
            this.frames = frames;
            this.peak = peak;
            this.firTaps = firTaps;
        }
    }

    private WavRenderer() {}

    /**
     * Writes stereo Float32 WAV, including the FIR tail and design delay. Streams remain open.
     * The caller can render to a temporary stream to publish the file only after success.
     */
    public static Result render(InputStream source, OutputStream destination, SpatialDsp dsp,
                                SpatialDsp.Settings settings, Progress progress) throws IOException {
        report(null, 0, 0);
        Source wave = Source.open(source);
        SpatialDsp.Kernel kernel = dsp.compile(settings, wave.sampleRate);
        StereoConvolver convolver = new StereoConvolver(kernel);
        int buffering = convolver.getLatencyFrames();
        long outputFrames = wave.frames + kernel.taps - 1;
        if (outputFrames > MAX_OUTPUT_FRAMES) {
            throw new IOException("The rendered WAV exceeds the 50 million-frame limit");
        }
        report(progress, 0, outputFrames);
        writeHeader(destination, wave.sampleRate, (int) outputFrames);

        float[] input = new float[BLOCK_FRAMES * 2];
        float[] output = new float[BLOCK_FRAMES * 2];
        ByteBuffer encoded = ByteBuffer.allocate(BLOCK_FRAMES * OUTPUT_BLOCK_ALIGN).order(ByteOrder.LITTLE_ENDIAN);
        long processed = 0;
        long written = 0;
        double peak = 0;
        while (written < outputFrames) {
            int count = (int) Math.min(outputFrames + buffering - processed, BLOCK_FRAMES);
            int sourceCount = (int) Math.min(count, Math.max(0, wave.frames - processed));
            wave.read(input, sourceCount);
            Arrays.fill(input, sourceCount * 2, count * 2, 0);
            convolver.process(input, 0, output, 0, count);
            int first = Math.max(0, (int) Math.min(count, buffering - processed));
            encoded.clear();
            for (int i = first * 2; i < count * 2; i++) {
                float value = output[i];
                double absolute = Math.abs(value);
                if (!Float.isFinite(value) || absolute > 1) {
                    throw new IOException("Rendered audio exceeds full scale. Lower preamp or enable auto headroom.");
                }
                peak = Math.max(peak, absolute);
                encoded.putFloat(value);
            }
            destination.write(encoded.array(), 0, encoded.position());
            processed += count;
            written += count - first;
            report(progress, written, outputFrames);
        }
        destination.flush();
        return new Result(wave.sampleRate, written, peak, kernel.taps);
    }

    private static void report(Progress progress, long completed, long total) throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()
                || (progress != null && !progress.onProgress(completed, total))) {
            throw new InterruptedIOException("WAV rendering canceled");
        }
    }

    private static void writeHeader(OutputStream out, int sampleRate, int frames) throws IOException {
        int dataSize = frames * OUTPUT_BLOCK_ALIGN;
        ByteBuffer header = ByteBuffer.allocate(56).order(ByteOrder.LITTLE_ENDIAN);
        putLabel(header, "RIFF");
        header.putInt(dataSize + 48);
        putLabel(header, "WAVE");
        putLabel(header, "fmt ");
        header.putInt(16);
        header.putShort((short) IEEE_FLOAT);
        header.putShort((short) 2);
        header.putInt(sampleRate);
        header.putInt(sampleRate * OUTPUT_BLOCK_ALIGN);
        header.putShort((short) OUTPUT_BLOCK_ALIGN);
        header.putShort((short) 32);
        putLabel(header, "fact");
        header.putInt(4);
        header.putInt(frames);
        putLabel(header, "data");
        header.putInt(dataSize);
        out.write(header.array());
    }

    private static void putLabel(ByteBuffer buffer, String label) {
        buffer.put(label.getBytes(StandardCharsets.US_ASCII));
    }

    private static final class Source {
        private static final int RIFF = 0x52494646;
        private static final int WAVE = 0x57415645;
        private static final int FORMAT = 0x666d7420;
        private static final int DATA = 0x64617461;
        private static final byte[] SUBTYPE_TAIL = { 0, 0, 0x10, 0, (byte) 0x80, 0, 0, (byte) 0xaa, 0, 0x38, (byte) 0x9b, 0x71 };
        final DataInputStream input;
        final int sampleRate;
        final long frames;
        final Format format;
        final ByteBuffer buffer;

        Source(DataInputStream input, Format format, long frames) {
            this.input = input;
            this.format = format;
            this.frames = frames;
            sampleRate = format.sampleRate;
            buffer = ByteBuffer.allocate(BLOCK_FRAMES * format.alignment).order(ByteOrder.LITTLE_ENDIAN);
        }

        static Source open(InputStream source) throws IOException {
            DataInputStream input = new DataInputStream(new BufferedInputStream(source));
            if (input.readInt() != RIFF) {
                throw new IOException("Expected a RIFF WAV file");
            }
            long remaining = readSize(input);
            if (remaining < 4 || remaining + 8 > MAX_INPUT_BYTES) {
                throw new IOException("Invalid WAV size or file exceeds the 256 MiB limit");
            }
            if (input.readInt() != WAVE) {
                throw new IOException("Expected a WAVE container");
            }
            remaining -= 4;
            Format format = null;
            while (remaining >= 8) {
                int id = input.readInt();
                long size = readSize(input);
                long stored = size + (size & 1);
                if (stored > remaining - 8) {
                    throw new IOException("Truncated WAV chunk");
                }
                if (id == FORMAT) {
                    if (format != null) {
                        throw new IOException("Duplicate WAV format chunk");
                    }
                    format = Format.read(input, size);
                    skip(input, stored - Math.min(size, 40));
                } else if (id == DATA) {
                    if (format == null || size == 0 || size % format.alignment != 0) {
                        throw new IOException("Invalid stereo WAV data or format");
                    }
                    return new Source(input, format, size / format.alignment);
                } else {
                    skip(input, stored);
                }
                remaining -= stored + 8;
            }
            throw new IOException("WAV contains no audio data");
        }

        void read(float[] output, int frames) throws IOException {
            input.readFully(buffer.array(), 0, frames * format.alignment);
            buffer.rewind();
            for (int sample = 0; sample < frames * 2; sample++) {
                double value = format.encoding == IEEE_FLOAT
                        ? format.bits == 32 ? buffer.getFloat() : buffer.getDouble()
                        : pcmSample();
                if (!Double.isFinite(value) || Math.abs(value) > Float.MAX_VALUE) {
                    throw new IOException("WAV contains an invalid audio sample");
                }
                output[sample] = (float) value;
            }
        }

        private double pcmSample() {
            switch (format.bits) {
                case 8: return ((buffer.get() & 0xff) - 128) / 128.0;
                case 16: return buffer.getShort() / 32768.0;
                case 24:
                    int low = buffer.get() & 0xff;
                    int middle = buffer.get() & 0xff;
                    int high = buffer.get();
                    return ((high << 16) | (middle << 8) | low) / 8388608.0;
                default: return buffer.getInt() / 2147483648.0;
            }
        }

        private static long readSize(DataInputStream input) throws IOException {
            return Integer.toUnsignedLong(Integer.reverseBytes(input.readInt()));
        }

        private static void skip(DataInputStream input, long count) throws IOException {
            while (count > 0) {
                long skipped = input.skip(count);
                if (skipped == 0) {
                    input.readByte();
                    skipped = 1;
                }
                count -= skipped;
            }
        }

        private static final class Format {
            final int encoding;
            final int sampleRate;
            final int alignment;
            final int bits;

            Format(int encoding, int sampleRate, int alignment, int bits) {
                this.encoding = encoding;
                this.sampleRate = sampleRate;
                this.alignment = alignment;
                this.bits = bits;
            }

            static Format read(DataInputStream input, long chunkBytes) throws IOException {
                if (chunkBytes < 16) {
                    throw new IOException("Invalid WAV format chunk");
                }
                byte[] bytes = new byte[(int) Math.min(chunkBytes, 40)];
                input.readFully(bytes);
                ByteBuffer format = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
                int encoding = Short.toUnsignedInt(format.getShort());
                int channels = Short.toUnsignedInt(format.getShort());
                int sampleRate = format.getInt();
                int byteRate = format.getInt();
                int align = Short.toUnsignedInt(format.getShort());
                int bits = Short.toUnsignedInt(format.getShort());
                if (encoding == EXTENSIBLE) {
                    if (bytes.length < 40 || Short.toUnsignedInt(format.getShort()) < 22) {
                        throw new IOException("Invalid extensible WAV format");
                    }
                    int validBits = Short.toUnsignedInt(format.getShort());
                    format.getInt(); // Channel mask.
                    encoding = format.getInt();
                    byte[] subtypeTail = new byte[SUBTYPE_TAIL.length];
                    format.get(subtypeTail);
                    if (validBits <= 0 || validBits > bits || !Arrays.equals(subtypeTail, SUBTYPE_TAIL)) {
                        throw new IOException("Unsupported WAV subtype");
                    }
                }
                boolean pcm = encoding == PCM && (bits == 8 || bits == 16 || bits == 24 || bits == 32);
                boolean floating = encoding == IEEE_FLOAT && (bits == 32 || bits == 64);
                if ((!pcm && !floating) || channels != 2 || sampleRate < 8000 || sampleRate > 192000
                        || align != channels * (bits / 8) || byteRate != sampleRate * align) {
                    throw new IOException("Offline rendering requires stereo PCM or float WAV at 8–192 kHz");
                }
                return new Format(encoding, sampleRate, align, bits);
            }
        }
    }
}
