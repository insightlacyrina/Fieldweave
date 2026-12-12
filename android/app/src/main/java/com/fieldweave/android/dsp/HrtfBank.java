package com.fieldweave.android.dsp;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class HrtfBank {
    static final int MEASUREMENT_RATE = 48000;
    private static final String HRTF_ROOT = "PersonalHRTF/";
    private static final String HEIGHT_ROOT = "CenterElevation/";
    // Matrix order is output ear, input source. File labels are source first.
    private static final String[][] PATH_LABELS = { { "LL", "RL" }, { "LR", "RR" } };
    private static final int RIFF = 0x46464952;
    private static final int WAVE = 0x45564157;
    private static final int FORMAT = 0x20746d66;
    private static final int DATA = 0x61746164;

    @FunctionalInterface
    interface AssetReader {
        InputStream open(String path) throws IOException;
    }

    static final class PresetData {
        final int widthTaps;
        final double ceilingDb;
        final SpatialDsp.Settings defaults;
        final double[][][] matrix;

        PresetData(int widthTaps, double ceilingDb, SpatialDsp.Settings defaults, double[][][] matrix) {
            this.widthTaps = widthTaps;
            this.ceilingDb = ceilingDb;
            this.defaults = defaults;
            this.matrix = matrix;
        }
    }

    private final AssetReader reader;
    private final Map<String, String> configurations = new LinkedHashMap<>();
    private final Map<String, PresetData> measured = new LinkedHashMap<>();
    private final Map<String, double[][][]> heights = new LinkedHashMap<>();
    private JSONArray heightProfiles;
    private final List<SpatialDsp.Preset> presets;
    final String defaultPresetId;

    HrtfBank(AssetReader reader) throws IOException {
        this.reader = reader;
        try {
            JSONObject catalog = json(HRTF_ROOT + "catalog.json");
            defaultPresetId = catalog.getString("default_candidate");
            JSONArray definitions = catalog.getJSONArray("candidates");
            List<SpatialDsp.Preset> items = new ArrayList<>();
            for (int i = 0; i < definitions.length(); i++) {
                JSONObject definition = definitions.getJSONObject(i);
                String id = definition.getString("id");
                if (configurations.put(id, definition.getString("configuration")) != null) {
                    throw new IOException("Duplicate bundled HRTF candidate: " + id);
                }
                items.add(new SpatialDsp.Preset(id, definition.getString("donor"), definition.getString("label")));
            }
            if (items.size() != 7 || !configurations.containsKey(defaultPresetId)) {
                throw new IOException("The bundled HRTF catalog requires seven candidates and a default");
            }
            presets = Collections.unmodifiableList(items);
        } catch (JSONException error) {
            throw new IOException("Invalid HRTF catalog", error);
        }
    }

    List<SpatialDsp.Preset> getPresets() {
        return presets;
    }

    synchronized PresetData getPreset(String id) throws IOException {
        PresetData existing = measured.get(id);
        if (existing != null) {
            return existing;
        }
        String configuration = configurations.get(id);
        if (configuration == null) {
            throw new IOException("Unknown bundled HRTF candidate: " + id);
        }
        try {
            JSONObject config = json(HRTF_ROOT + configuration);
            JSONObject externalization = config.getJSONObject("externalization");
            JSONObject design = config.getJSONObject("design");
            if (config.getInt("sample_rate") != MEASUREMENT_RATE
                    || !externalization.getString("mode").equals("matrix_ir")
                    || !externalization.getString("kind").equals("measured_hrtf")
                    || !externalization.getString("normalization").equals("none")
                    || !config.getJSONObject("headphone").getString("mode").equals("bypass")
                    || config.getJSONObject("crossfeed").getBoolean("enabled")) {
                throw new IOException("Unsupported bundled HRTF configuration: " + id);
            }

            int widthTaps = design.getInt("width_taps");
            if (widthTaps < 3 || widthTaps > 16385 || widthTaps % 2 != 1) {
                throw new IOException("Unsupported bundled width FIR length: " + widthTaps);
            }
            JSONObject center = config.getJSONObject("center_imaging");
            JSONObject safety = config.getJSONObject("safety");
            JSONArray width = config.getJSONObject("width").getJSONArray("points");
            SpatialDsp.Settings defaults = new SpatialDsp.Settings(
                    id, SpatialDsp.Mode.VIRTUAL_SPEAKERS,
                    width.getJSONArray(0).getDouble(1),
                    width.getJSONArray(2).getDouble(1),
                    width.getJSONArray(4).getDouble(1),
                    center.getDouble("pan"), center.getDouble("gain_db"), 0,
                    0, 0.25, safety.getDouble("preamp_db"), safety.getBoolean("auto_headroom"));

            JSONObject paths = externalization.getJSONObject("paths");
            double[][][] matrix = new double[2][2][];
            for (int ear = 0; ear < 2; ear++) {
                for (int source = 0; source < 2; source++) {
                    JSONObject path = paths.getJSONObject(PATH_LABELS[ear][source]);
                    matrix[ear][source] = readWave(HRTF_ROOT + path.getString("path"), path.getInt("channel"));
                }
            }
            PresetData result = new PresetData(widthTaps, safety.getDouble("ceiling_dbfs"), defaults, pad(matrix));
            measured.put(id, result);
            return result;
        } catch (JSONException error) {
            throw new IOException("Invalid bundled HRTF configuration: " + id, error);
        }
    }

    synchronized double[][][] elevation(String id, double degrees, int sampleRate) throws IOException {
        try {
            if (heightProfiles == null) {
                JSONObject manifest = json(HEIGHT_ROOT + "manifest.json");
                if (manifest.getInt("version") != 1 || manifest.getInt("sample_rate") != MEASUREMENT_RATE) {
                    throw new IOException("Unsupported measured height manifest");
                }
                heightProfiles = manifest.getJSONArray("profiles");
            }
            JSONArray candidates = null;
            for (int i = 0; i < heightProfiles.length(); i++) {
                JSONObject profile = heightProfiles.getJSONObject(i);
                if (profile.getString("id").equals(id)) {
                    candidates = profile.getJSONArray("elevations");
                    break;
                }
            }
            if (candidates == null) {
                throw new IOException("Unknown measured height profile: " + id);
            }
            JSONObject lower = null;
            for (int i = 0; i < candidates.length(); i++) {
                JSONObject upper = candidates.getJSONObject(i);
                double upperDegrees = upper.getDouble("degrees");
                if (upperDegrees == degrees) {
                    return resample(loadHeight(id, upper), sampleRate);
                }
                if (upperDegrees > degrees) {
                    if (lower == null) {
                        break;
                    }
                    double lowerDegrees = lower.getDouble("degrees");
                    double fraction = (degrees - lowerDegrees) / (upperDegrees - lowerDegrees);
                    return resample(blend(loadHeight(id, lower), loadHeight(id, upper), fraction), sampleRate);
                }
                lower = upper;
            }
            throw new IOException("Measured heights do not cover " + degrees + "°");
        } catch (JSONException error) {
            throw new IOException("Invalid measured height profile: " + id, error);
        }
    }

    private double[][][] loadHeight(String id, JSONObject height) throws JSONException, IOException {
        String key = id + "/" + height.getDouble("degrees");
        double[][][] existing = heights.get(key);
        if (existing != null) {
            return existing;
        }
        JSONObject paths = height.getJSONObject("paths");
        double[][][] matrix = new double[2][2][];
        for (int ear = 0; ear < 2; ear++) {
            for (int source = 0; source < 2; source++) {
                matrix[ear][source] = readWave(HEIGHT_ROOT + paths.getString(PATH_LABELS[ear][source]), 0);
            }
        }
        double[][][] result = pad(matrix);
        heights.put(key, result);
        return result;
    }

    private static double[][][] blend(double[][][] a, double[][][] b, double fraction) {
        int length = Math.max(a[0][0].length, b[0][0].length);
        double[][][] result = new double[2][2][length];
        for (int ear = 0; ear < 2; ear++) {
            for (int source = 0; source < 2; source++) {
                double[] from = a[ear][source];
                double[] to = b[ear][source];
                for (int i = 0; i < length; i++) {
                    double start = i < from.length ? from[i] : 0;
                    double end = i < to.length ? to[i] : 0;
                    result[ear][source][i] = start + (end - start) * fraction;
                }
            }
        }
        return result;
    }

    static double[][][] resample(double[][][] matrix, int sampleRate) {
        if (sampleRate == MEASUREMENT_RATE) {
            return matrix;
        }
        double[][][] result = new double[2][2][];
        for (int ear = 0; ear < 2; ear++) {
            for (int source = 0; source < 2; source++) {
                result[ear][source] = Fir.resampleMeasurement(matrix[ear][source], MEASUREMENT_RATE, sampleRate);
            }
        }
        return result;
    }

    private static double[][][] pad(double[][][] input) {
        int length = 0;
        for (double[][] row : input) {
            for (double[] path : row) {
                length = Math.max(length, path.length);
            }
        }
        for (double[][] row : input) {
            for (int source = 0; source < row.length; source++) {
                if (row[source].length < length) {
                    row[source] = Arrays.copyOf(row[source], length);
                }
            }
        }
        return input;
    }

    private JSONObject json(String path) throws IOException, JSONException {
        return new JSONObject(new String(readAsset(path), StandardCharsets.UTF_8));
    }

    private byte[] readAsset(String path) throws IOException {
        if (path.startsWith("/") || path.contains("../") || path.contains("\\")) {
            throw new IOException("Invalid asset path: " + path);
        }
        try (InputStream input = reader.open(path); ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (bytes.size() + count > 1024 * 1024) {
                    throw new IOException("Oversized HRTF asset: " + path);
                }
                bytes.write(buffer, 0, count);
            }
            return bytes.toByteArray();
        }
    }

    private double[] readWave(String path, int channel) throws IOException {
        ByteBuffer wave = ByteBuffer.wrap(readAsset(path)).order(ByteOrder.LITTLE_ENDIAN);
        if (wave.remaining() < 12 || wave.getInt() != RIFF) {
            throw new IOException("Invalid HRIR WAV: " + path);
        }
        long end = Integer.toUnsignedLong(wave.getInt()) + 8;
        if (end < 12 || end > wave.capacity() || wave.getInt() != WAVE) {
            throw new IOException("Invalid HRIR WAV: " + path);
        }

        int format = 0;
        int channels = 0;
        int rate = 0;
        int alignment = 0;
        int bits = 0;
        int audioStart = -1;
        int audioBytes = 0;
        while (wave.position() + 8 <= end) {
            int chunk = wave.getInt();
            int length = wave.getInt();
            int start = wave.position();
            long next = (long) start + length + (length & 1);
            if (length < 0 || next > end) {
                throw new IOException("Truncated HRIR WAV: " + path);
            }
            if (chunk == FORMAT && length >= 16) {
                format = Short.toUnsignedInt(wave.getShort());
                channels = Short.toUnsignedInt(wave.getShort());
                rate = wave.getInt();
                wave.getInt(); // Byte rate.
                alignment = Short.toUnsignedInt(wave.getShort());
                bits = Short.toUnsignedInt(wave.getShort());
            } else if (chunk == DATA) {
                audioStart = start;
                audioBytes = length;
            }
            wave.position((int) next);
        }
        if (format != 3 || rate != MEASUREMENT_RATE || bits != 32 || channels < 1
                || channel < 0 || channel >= channels || alignment != channels * 4
                || audioStart < 0 || audioBytes == 0 || audioBytes % alignment != 0) {
            throw new IOException("Expected 48 kHz Float32 HRIR WAV: " + path);
        }
        int frames = audioBytes / alignment;
        double[] data = new double[frames];
        for (int i = 0; i < frames; i++) {
            data[i] = wave.getFloat(audioStart + i * alignment + channel * 4);
            if (!Double.isFinite(data[i])) {
                throw new IOException("Nonfinite HRIR sample: " + path);
            }
        }
        return data;
    }
}
