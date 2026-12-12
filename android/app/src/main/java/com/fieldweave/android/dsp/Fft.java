package com.fieldweave.android.dsp;

/** Radix-2 FFT with one precomputed plan per transform size. */
final class Fft {
    private final int size;
    private final int[] reversed;
    private final double[] cos;
    private final double[] sin;

    Fft(int size) {
        this.size = size;
        reversed = new int[size];
        cos = new double[size / 2];
        sin = new double[size / 2];
        int shift = Integer.SIZE - Integer.numberOfTrailingZeros(size);
        for (int i = 1; i < size; i++) {
            reversed[i] = Integer.reverse(i) >>> shift;
        }
        for (int i = 0; i < cos.length; i++) {
            double angle = -2 * Math.PI * i / size;
            cos[i] = Math.cos(angle);
            sin[i] = Math.sin(angle);
        }
    }

    static int sizeFor(int length) {
        return length == 1 ? 1 : Integer.highestOneBit(length - 1) << 1;
    }

    void transform(double[] real, double[] imaginary, boolean inverse) {
        for (int i = 1; i < size; i++) {
            int j = reversed[i];
            if (i < j) {
                double r = real[i];
                double x = imaginary[i];
                real[i] = real[j];
                imaginary[i] = imaginary[j];
                real[j] = r;
                imaginary[j] = x;
            }
        }
        for (int length = 2; length <= size; length <<= 1) {
            int half = length / 2;
            int stride = size / length;
            for (int start = 0; start < size; start += length) {
                for (int bin = 0; bin < half; bin++) {
                    int a = start + bin;
                    int b = a + half;
                    double c = cos[bin * stride];
                    double s = inverse ? -sin[bin * stride] : sin[bin * stride];
                    double r = real[b] * c - imaginary[b] * s;
                    double x = real[b] * s + imaginary[b] * c;
                    real[b] = real[a] - r;
                    imaginary[b] = imaginary[a] - x;
                    real[a] += r;
                    imaginary[a] += x;
                }
            }
        }
        if (inverse) {
            double reciprocal = 1.0 / size;
            for (int i = 0; i < size; i++) {
                real[i] *= reciprocal;
                imaginary[i] *= reciprocal;
            }
        }
    }
}
