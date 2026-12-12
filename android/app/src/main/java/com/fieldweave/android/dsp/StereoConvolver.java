package com.fieldweave.android.dsp;

import java.util.Arrays;

/** A streaming, partitioned two-input, two-output FIR. Use one instance per audio stream. */
public final class StereoConvolver {
    private static final int BLOCK_FRAMES = 256;
    private static final int FFT_SIZE = BLOCK_FRAMES * 2;
    private final int partitions;
    private final Fft fft = new Fft(FFT_SIZE);
    private final double[][][][] filterReal;
    private final double[][][][] filterImaginary;
    private final double[][][] historyReal;
    private final double[][][] historyImaginary;
    private final double[][] previous = new double[2][BLOCK_FRAMES];
    private final double[][] pending = new double[2][BLOCK_FRAMES];
    private final double[][] queued = new double[2][BLOCK_FRAMES];
    private final double[] outputReal = new double[FFT_SIZE];
    private final double[] outputImaginary = new double[FFT_SIZE];
    private int offset;
    private int historyIndex;

    public StereoConvolver(SpatialDsp.Kernel kernel) {
        partitions = (kernel.taps + BLOCK_FRAMES - 1) / BLOCK_FRAMES;
        filterReal = new double[2][2][partitions][FFT_SIZE];
        filterImaginary = new double[2][2][partitions][FFT_SIZE];
        historyReal = new double[2][partitions][FFT_SIZE];
        historyImaginary = new double[2][partitions][FFT_SIZE];
        for (int ear = 0; ear < 2; ear++) {
            for (int source = 0; source < 2; source++) {
                for (int part = 0; part < partitions; part++) {
                    int start = part * BLOCK_FRAMES;
                    int count = Math.min(BLOCK_FRAMES, kernel.taps - start);
                    double[] real = filterReal[ear][source][part];
                    System.arraycopy(kernel.matrix[ear][source], start, real, 0, count);
                    fft.transform(real, filterImaginary[ear][source][part], false);
                }
            }
        }
    }

    /** Streaming latency, in addition to any delay inherent to the FIR itself. */
    public int getLatencyFrames() {
        return BLOCK_FRAMES;
    }

    public void reset() {
        offset = 0;
        historyIndex = 0;
        for (int channel = 0; channel < 2; channel++) {
            Arrays.fill(previous[channel], 0);
            Arrays.fill(pending[channel], 0);
            Arrays.fill(queued[channel], 0);
            for (int part = 0; part < partitions; part++) {
                Arrays.fill(historyReal[channel][part], 0);
                Arrays.fill(historyImaginary[channel][part], 0);
            }
        }
    }

    /**
     * Processes interleaved stereo frames and writes the same number of frames.
     * Exact in-place processing is supported. Prime or drain with silence as required by the caller.
     */
    public void process(float[] input, int inputOffsetFrames, float[] output, int outputOffsetFrames, int frames) {
        if (frames < 0 || inputOffsetFrames < 0 || outputOffsetFrames < 0
                || (long) inputOffsetFrames + frames > input.length / 2
                || (long) outputOffsetFrames + frames > output.length / 2) {
            throw new IndexOutOfBoundsException("Invalid interleaved stereo frame range");
        }
        int in = inputOffsetFrames * 2;
        int out = outputOffsetFrames * 2;
        for (int frame = 0; frame < frames; frame++) {
            float left = input[in++];
            float right = input[in++];
            pending[0][offset] = Float.isFinite(left) ? left : 0;
            pending[1][offset] = Float.isFinite(right) ? right : 0;
            output[out++] = (float) queued[0][offset];
            output[out++] = (float) queued[1][offset];
            offset++;
            if (offset == BLOCK_FRAMES) {
                renderBlock();
                offset = 0;
            }
        }
    }

    private void renderBlock() {
        for (int source = 0; source < 2; source++) {
            double[] real = historyReal[source][historyIndex];
            double[] imaginary = historyImaginary[source][historyIndex];
            System.arraycopy(previous[source], 0, real, 0, BLOCK_FRAMES);
            System.arraycopy(pending[source], 0, real, BLOCK_FRAMES, BLOCK_FRAMES);
            System.arraycopy(pending[source], 0, previous[source], 0, BLOCK_FRAMES);
            Arrays.fill(imaginary, 0);
            fft.transform(real, imaginary, false);
        }

        for (int ear = 0; ear < 2; ear++) {
            Arrays.fill(outputReal, 0);
            Arrays.fill(outputImaginary, 0);
            for (int source = 0; source < 2; source++) {
                int history = historyIndex;
                for (int part = 0; part < partitions; part++) {
                    double[] inReal = historyReal[source][history];
                    double[] inImaginary = historyImaginary[source][history];
                    double[] irReal = filterReal[ear][source][part];
                    double[] irImaginary = filterImaginary[ear][source][part];
                    for (int bin = 0; bin <= BLOCK_FRAMES; bin++) {
                        outputReal[bin] += inReal[bin] * irReal[bin] - inImaginary[bin] * irImaginary[bin];
                        outputImaginary[bin] += inReal[bin] * irImaginary[bin] + inImaginary[bin] * irReal[bin];
                    }
                    history = history == 0 ? partitions - 1 : history - 1;
                }
            }
            for (int bin = 1; bin < BLOCK_FRAMES; bin++) {
                outputReal[FFT_SIZE - bin] = outputReal[bin];
                outputImaginary[FFT_SIZE - bin] = -outputImaginary[bin];
            }
            fft.transform(outputReal, outputImaginary, true);
            // The overlap-save transform discards the first half, where cyclic wrap occurs.
            System.arraycopy(outputReal, BLOCK_FRAMES, queued[ear], 0, BLOCK_FRAMES);
        }
        historyIndex = (historyIndex + 1) % partitions;
    }
}
