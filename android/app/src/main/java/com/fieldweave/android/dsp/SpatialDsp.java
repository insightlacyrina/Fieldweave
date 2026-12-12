package com.fieldweave.android.dsp;

import android.content.res.AssetManager;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/** Compiles the FieldWeave stereo FIR matrix for a playback sample rate. */
public final class SpatialDsp {
    private static final double[] WIDTH_FREQUENCIES = { 20, 250, 1000, 6000, 20000 };
    private static final double[] CROSSFEED_FREQUENCIES = { 20, 700, 4000, 20000 };
    private static final double SQRT_TWO = Math.sqrt(2);

    public enum Mode {
        STEREO, VIRTUAL_SPEAKERS, BINAURAL
    }

    public static final class Preset {
        public final String id;
        public final String donor;
        public final String label;

        Preset(String id, String donor, String label) {
            this.id = id;
            this.donor = donor;
            this.label = label;
        }
    }

    public static final class Settings {
        public final String presetId;
        public final Mode mode;
        public final double lowWidth;
        public final double midWidth;
        public final double highWidth;
        public final double pan;
        public final double centerGainDb;
        public final double elevationDegrees;
        public final double crossfeedAmount;
        public final double crossfeedDelayMs;
        public final double preampDb;
        public final boolean autoHeadroom;
        public final WidthCurve widthCurve;

        public Settings(String presetId, Mode mode, double lowWidth, double midWidth, double highWidth,
                        double pan, double centerGainDb, double elevationDegrees,
                        double crossfeedAmount, double crossfeedDelayMs, double preampDb, boolean autoHeadroom) {
            this(presetId, mode, new WidthCurve(WIDTH_FREQUENCIES, widthValues(lowWidth, midWidth, highWidth)),
                    pan, centerGainDb, elevationDegrees, crossfeedAmount, crossfeedDelayMs, preampDb, autoHeadroom);
        }

        public Settings(String presetId, Mode mode, WidthCurve widthCurve,
                        double pan, double centerGainDb, double elevationDegrees,
                        double crossfeedAmount, double crossfeedDelayMs, double preampDb, boolean autoHeadroom) {
            this.presetId = presetId;
            this.mode = Objects.requireNonNull(mode);
            this.widthCurve = Objects.requireNonNull(widthCurve);
            this.lowWidth = widthCurve.at(80);
            this.midWidth = widthCurve.at(1000);
            this.highWidth = widthCurve.at(10000);
            this.pan = checked("Center pan", pan, -1, 1);
            this.centerGainDb = checked("Center gain", centerGainDb, -12, 6);
            this.elevationDegrees = checked("Center elevation", elevationDegrees, -45, 45);
            this.crossfeedAmount = checked("Crossfeed amount", crossfeedAmount, 0, 0.3);
            this.crossfeedDelayMs = checked("Crossfeed delay", crossfeedDelayMs, 0, 2);
            this.preampDb = checked("Preamp", preampDb, -60, 0);
            this.autoHeadroom = autoHeadroom;
        }

        public static Settings defaults(String presetId) {
            return new Settings(presetId, Mode.VIRTUAL_SPEAKERS, 1, 1, 1,
                    0, 0, 0, 0, 0.25, -3, true);
        }

        private static double checked(String label, double value, double min, double max) {
            if (!Double.isFinite(value) || value < min || value > max) {
                throw new IllegalArgumentException(label + " must be in " + min + "–" + max);
            }
            return value;
        }
    }

    /** Exactly five ordered anchors and their reusable log-Hz PCHIP interpolator. */
    public static final class WidthCurve {
        private final double[] frequenciesHz;
        private final double[] widths;
        private final Fir.Interpolator interpolator;

        public WidthCurve(double[] frequenciesHz, double[] widths) {
            if (frequenciesHz.length != WIDTH_FREQUENCIES.length || widths.length != WIDTH_FREQUENCIES.length) {
                throw new IllegalArgumentException("Width curve requires five anchors");
            }
            this.frequenciesHz = frequenciesHz.clone();
            this.widths = widths.clone();
            double previous = 0;
            for (int i = 0; i < this.widths.length; i++) {
                double frequency = Settings.checked("Width anchor frequency", this.frequenciesHz[i], 20, 20000);
                Settings.checked("Anchor width", this.widths[i], 0, 2);
                if (frequency <= previous) {
                    throw new IllegalArgumentException("Width anchor frequencies must strictly increase");
                }
                previous = frequency;
            }
            interpolator = new Fir.Interpolator(this.frequenciesHz, this.widths);
        }

        public double[] frequenciesHz() { return frequenciesHz.clone(); }
        public double[] widths() { return widths.clone(); }
        public double at(double frequencyHz) { return interpolator.at(frequencyHz); }

        @Override
        public boolean equals(Object other) {
            return other instanceof WidthCurve curve
                    && Arrays.equals(frequenciesHz, curve.frequenciesHz)
                    && Arrays.equals(widths, curve.widths);
        }

        @Override
        public int hashCode() {
            return 31 * Arrays.hashCode(frequenciesHz) + Arrays.hashCode(widths);
        }
    }

    /** Magnitude of the compiled width FIR before spatial mixing or output gain. */
    public static final class WidthResponse {
        private final double[] magnitudes;
        public final int sampleRate;
        public final double maxMagnitudeError;

        private WidthResponse(int sampleRate, double[] magnitudes, double maxMagnitudeError) {
            this.sampleRate = sampleRate;
            this.magnitudes = magnitudes;
            this.maxMagnitudeError = maxMagnitudeError;
        }

        public double maxFrequencyHz() { return sampleRate / 2.0; }

        public double magnitudeAt(double frequencyHz) {
            if (magnitudes.length == 1) return magnitudes[0];
            int last = magnitudes.length - 1;
            double bin = Math.max(0, Math.min(last, frequencyHz / maxFrequencyHz() * last));
            int lower = Math.min((int) bin, last - 1);
            return magnitudes[lower] + (magnitudes[lower + 1] - magnitudes[lower]) * (bin - lower);
        }

        private static WidthResponse measure(WidthCurve target, Fir.Curve width, int sampleRate, int matrixTaps) {
            if (width.taps.length == 1) {
                return new WidthResponse(sampleRate, new double[]{Math.abs(width.taps[0])}, 0);
            }
            int size = Math.max(16384, Fft.sizeFor(2 * Math.max(width.taps.length, matrixTaps)));
            double[] actual = Fir.magnitude(width.taps, new Fft(size), size);
            double error = 0;
            for (int bin = 0; bin < actual.length; bin++) {
                double frequency = bin * (double) sampleRate / size;
                error = Math.max(error, Math.abs(actual[bin] - target.at(frequency)));
            }
            return new WidthResponse(sampleRate, actual, error);
        }
    }

    public static final class Kernel {
        public final int sampleRate;
        public final int taps;
        public final double designDelayMs;
        public final double headroomGainDb;
        public final double peakBound;
        public final double ceiling;
        public final int widthDesignTaps;
        public final WidthResponse widthResponse;
        /** [output ear][input source][tap], with ear and source ordered left, right. */
        public final double[][][] matrix;

        Kernel(int sampleRate, double designDelayMs, double headroomGainDb,
               double peakBound, double ceiling, double[][][] matrix,
               int widthDesignTaps, WidthResponse widthResponse) {
            this.sampleRate = sampleRate;
            this.taps = matrix[0][0].length;
            this.designDelayMs = designDelayMs;
            this.headroomGainDb = headroomGainDb;
            this.peakBound = peakBound;
            this.ceiling = ceiling;
            this.matrix = matrix;
            this.widthDesignTaps = widthDesignTaps;
            this.widthResponse = widthResponse;
        }
    }

    private final HrtfBank bank;

    public SpatialDsp(AssetManager assets) throws IOException {
        this(assets::open);
    }

    SpatialDsp(HrtfBank.AssetReader reader) throws IOException {
        bank = new HrtfBank(reader);
    }

    public List<Preset> getPresets() {
        return bank.getPresets();
    }

    public String getDefaultPresetId() {
        return bank.defaultPresetId;
    }

    public Settings getPresetDefaults(String id) throws IOException {
        return bank.getPreset(id).defaults;
    }

    public static double widthAt(double frequencyHz, double low, double mid, double high) {
        return new WidthCurve(WIDTH_FREQUENCIES, widthValues(low, mid, high)).at(frequencyHz);
    }

    public static double[] defaultWidthFrequencies() { return WIDTH_FREQUENCIES.clone(); }

    public Kernel compile(Settings settings, int sampleRate) throws IOException {
        if (sampleRate < 8000 || sampleRate > 192000) {
            throw new IOException("Unsupported audio sample rate: " + sampleRate + " Hz");
        }
        if (settings.mode == Mode.VIRTUAL_SPEAKERS && (settings.presetId == null || settings.presetId.isEmpty())) {
            throw new IOException("Virtual speakers require a bundled HRTF candidate");
        }
        String id = settings.mode == Mode.BINAURAL || settings.presetId == null || settings.presetId.isEmpty()
                ? bank.defaultPresetId : settings.presetId;
        HrtfBank.PresetData preset = bank.getPreset(id);
        double ceiling = amplitude(preset.ceilingDb);
        if (settings.mode == Mode.BINAURAL) {
            WidthResponse neutral = new WidthResponse(sampleRate, new double[]{1}, 0);
            return finish(identity(), settings, sampleRate, 0, ceiling, preset.widthTaps, neutral);
        }

        WidthCurve targetWidth = settings.widthCurve;
        Fir.Curve width = Fir.design(targetWidth.frequenciesHz, targetWidth.widths,
                sampleRate, preset.widthTaps);
        double[] diagonal = Fir.scale(width.taps, 0.5);
        double[] offDiagonal = Fir.scale(width.taps, -0.5);
        diagonal[width.delay] += 0.5;
        offDiagonal[width.delay] += 0.5;
        double[][][] matrix = { { diagonal, offDiagonal }, { offDiagonal, diagonal } };

        double centerGain = amplitude(settings.centerGainDb);
        double panAngle = Math.PI * (1 + settings.pan) / 4;
        double left = settings.pan == 0 ? centerGain : settings.pan == 1
                ? 0 : centerGain * SQRT_TWO * Math.cos(panAngle);
        double right = settings.pan == 0 ? centerGain : settings.pan == -1
                ? 0 : centerGain * SQRT_TWO * Math.sin(panAngle);
        boolean virtual = settings.mode == Mode.VIRTUAL_SPEAKERS;
        double[][][] horizontal = virtual ? HrtfBank.resample(preset.matrix, sampleRate) : identity();
        double elevation = settings.elevationDegrees;
        if (Math.abs(elevation) < 1e-9) {
            if (left != 1 || right != 1) {
                double[][][] center = {
                        { { (left + 1) / 2 }, { (left - 1) / 2 } },
                        { { (right - 1) / 2 }, { (right + 1) / 2 } }
                };
                matrix = multiply(center, matrix);
            }
            matrix = multiply(horizontal, matrix);
        } else {
            double[][][] target = bank.elevation(id, elevation, sampleRate);
            double[][][] mid = { { { left / 2 }, { left / 2 } }, { { right / 2 }, { right / 2 } } };
            double[][][] side = { { { 0.5 }, { -0.5 } }, { { -0.5 }, { 0.5 } } };
            double[][][] midPath;
            // The bundled virtual-speaker preset and its height bank share a horizontal measurement.
            if (virtual) {
                midPath = multiply(target, mid);
            } else {
                double[][][] reference = bank.elevation(id, 0, sampleRate);
                double[] leftCue = Fir.minimumPhaseRatio(centerResponse(target[0], left, right),
                        centerResponse(reference[0], left, right));
                double[] rightCue = Fir.minimumPhaseRatio(centerResponse(target[1], left, right),
                        centerResponse(reference[1], left, right));
                double[] zero = new double[leftCue.length];
                double[][][] relative = { { leftCue, zero }, { zero, rightCue } };
                midPath = multiply(relative, mid);
            }
            matrix = multiply(add(midPath, multiply(horizontal, side)), matrix);
        }

        int delay = width.delay;
        // The HRTF already contains both cross-ear paths.
        if (!virtual && settings.crossfeedAmount > 0) {
            double amount = settings.crossfeedAmount;
            double[] values = { amount, amount * 0.75, amount * 0.15, 0 };
            Fir.Curve crossfeed = Fir.design(CROSSFEED_FREQUENCIES, values, sampleRate, preset.widthTaps);
            int offset = (int) Math.rint(settings.crossfeedDelayMs * sampleRate / 1000);
            int length = crossfeed.taps.length + offset;
            double[] direct = new double[length];
            double[] cross = new double[length];
            direct[crossfeed.delay] = 1;
            System.arraycopy(crossfeed.taps, 0, cross, offset, crossfeed.taps.length);
            double[][][] crossfeedMatrix = { { direct, cross }, { cross, direct } };
            matrix = multiply(crossfeedMatrix, matrix);
            delay += crossfeed.delay;
        }
        WidthResponse response = WidthResponse.measure(targetWidth, width, sampleRate, matrix[0][0].length);
        return finish(matrix, settings, sampleRate, delay, ceiling, preset.widthTaps, response);
    }

    private static double[] widthValues(double low, double mid, double high) {
        return new double[] { low, low, mid, high, high };
    }

    private static Kernel finish(double[][][] matrix, Settings settings, int sampleRate,
                                 int delay, double ceiling, int widthDesignTaps,
                                 WidthResponse widthResponse) throws IOException {
        double preamp = amplitude(settings.preampDb);
        double peakBound = 0;
        for (double[][] row : matrix) {
            double rowBound = 0;
            for (double[] path : row) {
                for (double sample : path) {
                    rowBound += Math.abs(sample * preamp);
                }
            }
            peakBound = Math.max(peakBound, rowBound);
        }
        double safetyGain = settings.autoHeadroom ? Math.min(1, ceiling / Math.max(peakBound, 1e-300)) : 1;
        double gain = preamp * safetyGain;
        for (double[][] row : matrix) {
            for (double[] path : row) {
                for (int i = 0; i < path.length; i++) {
                    path[i] *= gain;
                    if (!Double.isFinite(path[i])) {
                        throw new IOException("DSP compilation produced nonfinite samples");
                    }
                }
            }
        }
        return new Kernel(sampleRate, delay * 1000.0 / sampleRate, 20 * Math.log10(safetyGain),
                peakBound * safetyGain, ceiling, matrix, widthDesignTaps, widthResponse);
    }

    private static double amplitude(double db) {
        return Math.pow(10, db / 20);
    }

    private static double[][][] identity() {
        return new double[][][] { { { 1 }, { 0 } }, { { 0 }, { 1 } } };
    }

    private static double[] centerResponse(double[][] row, double left, double right) {
        double[] response = new double[row[0].length];
        for (int i = 0; i < response.length; i++) {
            response[i] = left * row[0][i] + right * row[1][i];
        }
        return response;
    }

    private static double[][][] multiply(double[][][] a, double[][][] b) {
        double[][][] output = new double[2][2][];
        for (int ear = 0; ear < 2; ear++) {
            for (int source = 0; source < 2; source++) {
                double[] result = Fir.convolve(a[ear][0], b[0][source]);
                double[] second = Fir.convolve(a[ear][1], b[1][source]);
                for (int t = 0; t < result.length; t++) {
                    result[t] += second[t];
                }
                output[ear][source] = result;
            }
        }
        return output;
    }

    private static double[][][] add(double[][][] a, double[][][] b) {
        int length = Math.max(a[0][0].length, b[0][0].length);
        double[][][] output = new double[2][2][length];
        for (int ear = 0; ear < 2; ear++) {
            for (int source = 0; source < 2; source++) {
                double[] path = output[ear][source];
                System.arraycopy(a[ear][source], 0, path, 0, a[ear][source].length);
                for (int t = 0; t < b[ear][source].length; t++) {
                    path[t] += b[ear][source][t];
                }
            }
        }
        return output;
    }
}
