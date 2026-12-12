package com.fieldweave.android.dsp;

import java.io.IOException;
import java.util.Arrays;

final class Fir {
    static final class Curve {
        final double[] taps;
        final int delay;

        Curve(double[] taps, int delay) {
            this.taps = taps;
            this.delay = delay;
        }
    }

    static final class Interpolator {
        private final double[] logFrequencies;
        private final double[] values;
        private final double[] derivatives;

        Interpolator(double[] frequencies, double[] values) {
            logFrequencies = logFrequencies(frequencies);
            this.values = values.clone();
            derivatives = slopes(logFrequencies, this.values);
        }

        double at(double hz) {
            return interpolate(logFrequencies, values, derivatives, Math.log(Math.max(1, hz)));
        }
    }

    private Fir() {}

    static Curve design(double[] frequencies, double[] values, int sampleRate, int taps) {
        boolean constant = true;
        for (double value : values) {
            constant &= value == values[0];
        }
        if (constant) {
            return new Curve(new double[] { values[0] }, 0);
        }

        Interpolator interpolator = new Interpolator(frequencies, values);
        int dense = Math.max(8193, 4 * taps + 1);
        double[] desired = new double[dense];
        for (int i = 0; i < dense; i++) {
            double hz = i * (sampleRate / 2.0) / (dense - 1);
            desired[i] = interpolator.at(hz);
        }

        int half = Fft.sizeFor(taps);
        int size = 2 * half;
        int delay = (taps - 1) / 2;
        double[] real = new double[size];
        double[] imaginary = new double[size];
        for (int bin = 0; bin <= half; bin++) {
            double index = (double) bin * (dense - 1) / half;
            int lower = Math.min((int) index, dense - 2);
            double response = desired[lower] + (desired[lower + 1] - desired[lower]) * (index - lower);
            double phase = -Math.PI * delay * bin / half;
            real[bin] = response * Math.cos(phase);
            if (bin != 0 && bin != half) {
                imaginary[bin] = response * Math.sin(phase);
                real[size - bin] = real[bin];
                imaginary[size - bin] = -imaginary[bin];
            }
        }
        new Fft(size).transform(real, imaginary, true);
        double[] impulse = new double[taps];
        for (int i = 0; i < taps; i++) {
            impulse[i] = real[i] * (0.5 - 0.5 * Math.cos(2 * Math.PI * i / (taps - 1)));
        }
        return new Curve(impulse, delay);
    }

    private static double[] logFrequencies(double[] frequencies) {
        double[] x = new double[frequencies.length];
        for (int i = 0; i < x.length; i++) {
            x[i] = Math.log(frequencies[i]);
        }
        return x;
    }

    private static double[] slopes(double[] x, double[] values) {
        int endpoints = x.length - 1;
        double[] h = new double[endpoints];
        double[] d = new double[endpoints];
        double[] result = new double[x.length];
        for (int i = 0; i < endpoints; i++) {
            h[i] = x[i + 1] - x[i];
            d[i] = (values[i + 1] - values[i]) / h[i];
        }
        result[0] = edgeSlope(h[0], h[1], d[0], d[1]);
        result[endpoints] = edgeSlope(h[endpoints - 1], h[endpoints - 2],
                d[endpoints - 1], d[endpoints - 2]);
        for (int i = 1; i < endpoints; i++) {
            if (d[i - 1] * d[i] > 0) {
                double w1 = 2 * h[i] + h[i - 1];
                double w2 = h[i] + 2 * h[i - 1];
                result[i] = (w1 + w2) / (w1 / d[i - 1] + w2 / d[i]);
            }
        }
        return result;
    }

    private static double edgeSlope(double h0, double h1, double d0, double d1) {
        double slope = ((2 * h0 + h1) * d0 - h0 * d1) / (h0 + h1);
        if (slope * d0 <= 0) {
            return 0;
        }
        if (d0 * d1 < 0 && Math.abs(slope) > 3 * Math.abs(d0)) {
            return 3 * d0;
        }
        return slope;
    }

    private static double interpolate(double[] x, double[] y, double[] slopes, double value) {
        double position = Math.min(Math.max(value, x[0]), x[x.length - 1]);
        int segment = 0;
        while (segment < x.length - 2 && position > x[segment + 1]) {
            segment++;
        }
        double h = x[segment + 1] - x[segment];
        double t = (position - x[segment]) / h;
        double t2 = t * t;
        double t3 = t2 * t;
        return (2 * t3 - 3 * t2 + 1) * y[segment]
                + (t3 - 2 * t2 + t) * h * slopes[segment]
                + (-2 * t3 + 3 * t2) * y[segment + 1]
                + (t3 - t2) * h * slopes[segment + 1];
    }

    static double[] convolve(double[] a, double[] b) {
        if (a.length == 1) {
            return scale(b, a[0]);
        }
        if (b.length == 1) {
            return scale(a, b[0]);
        }
        int length = a.length + b.length - 1;
        if (!isNonzero(a) || !isNonzero(b)) {
            return new double[length];
        }
        int size = Fft.sizeFor(length);
        Fft fft = new Fft(size);
        double[] ar = Arrays.copyOf(a, size);
        double[] ai = new double[size];
        double[] br = Arrays.copyOf(b, size);
        double[] bi = new double[size];
        fft.transform(ar, ai, false);
        fft.transform(br, bi, false);
        for (int i = 0; i < size; i++) {
            double real = ar[i] * br[i] - ai[i] * bi[i];
            ai[i] = ar[i] * bi[i] + ai[i] * br[i];
            ar[i] = real;
        }
        fft.transform(ar, ai, true);
        return Arrays.copyOf(ar, length);
    }

    static double[] scale(double[] input, double gain) {
        double[] output = input.clone();
        for (int i = 0; i < output.length; i++) {
            output[i] *= gain;
        }
        return output;
    }

    private static boolean isNonzero(double[] input) {
        for (double value : input) {
            if (value != 0) {
                return true;
            }
        }
        return false;
    }

    /** Converts a measurement's sample grid while preserving FIR transfer gain. */
    static double[] resampleMeasurement(double[] input, int fromRate, int toRate) {
        if (fromRate == toRate) {
            return input.clone();
        }
        double ratio = (double) toRate / fromRate;
        double cutoff = Math.min(1, ratio) * 0.94;
        double radius = 32 / cutoff;
        int count = (int) Math.ceil((input.length - 1) * ratio) + 1;
        double[] output = new double[count];
        for (int i = 0; i < count; i++) {
            double time = i / ratio;
            int first = Math.max(0, (int) Math.ceil(time - radius));
            int last = Math.min(input.length - 1, (int) Math.floor(time + radius));
            for (int tap = first; tap <= last; tap++) {
                double distance = time - tap;
                double x = Math.PI * distance * cutoff;
                double sinc = Math.abs(x) < 1e-12 ? 1 : Math.sin(x) / x;
                double window = 0.5 + 0.5 * Math.cos(Math.PI * distance / radius);
                output[i] += input[tap] * cutoff * sinc * window / ratio;
            }
        }
        return output;
    }

    /** Relative measured height for dry stereo, without adding a second full HRTF. */
    static double[] minimumPhaseRatio(double[] target, double[] reference) throws IOException {
        int size = Math.max(16384, Fft.sizeFor(Math.max(target.length, reference.length) * 8));
        Fft fft = new Fft(size);
        double[] a = magnitude(target, fft, size);
        double[] b = magnitude(reference, fft, size);
        double referencePeak = 0;
        for (double magnitude : b) {
            referencePeak = Math.max(referencePeak, magnitude);
        }
        double floor = Math.max(referencePeak * 0.01, 1e-10);
        double regularization = floor * floor;
        double low = Math.pow(10, -18.0 / 20);
        double high = Math.pow(10, 12.0 / 20);
        double[] real = new double[size];
        double[] imaginary = new double[size];
        for (int i = 0; i <= size / 2; i++) {
            double ratio = Math.sqrt((a[i] * a[i] + regularization) / (b[i] * b[i] + regularization));
            real[i] = Math.log(Math.min(high, Math.max(low, ratio)));
            if (i > 0 && i < size / 2) {
                real[size - i] = real[i];
            }
        }
        double wantedDc = Math.exp(real[0]);
        fft.transform(real, imaginary, true);
        for (int i = 1; i < size / 2; i++) {
            real[i] *= 2;
        }
        Arrays.fill(real, size / 2 + 1, size, 0);
        Arrays.fill(imaginary, 0);
        fft.transform(real, imaginary, false);
        for (int i = 0; i < size; i++) {
            double amplitude = Math.exp(real[i]);
            double phase = imaginary[i];
            real[i] = amplitude * Math.cos(phase);
            imaginary[i] = amplitude * Math.sin(phase);
        }
        fft.transform(real, imaginary, true);
        int limit = Math.min(4096, size / 2);
        double energy = 0;
        double tail = 0;
        double dc = 0;
        for (int i = 0; i < size; i++) {
            double square = real[i] * real[i];
            energy += square;
            if (i >= limit) {
                tail += square;
            } else {
                dc += real[i];
            }
        }
        if (tail / Math.max(energy, 1e-300) >= 0.001) {
            throw new IOException("Measured height FIR exceeds its tail-energy tolerance");
        }
        double[] result = Arrays.copyOf(real, limit);
        return Math.abs(dc) > 1e-8 ? scale(result, wantedDc / dc) : result;
    }

    static double[] magnitude(double[] signal, Fft fft, int size) {
        double[] real = Arrays.copyOf(signal, size);
        double[] imaginary = new double[size];
        fft.transform(real, imaginary, false);
        double[] result = new double[size / 2 + 1];
        for (int i = 0; i < result.length; i++) {
            result[i] = Math.hypot(real[i], imaginary[i]);
        }
        return result;
    }
}
