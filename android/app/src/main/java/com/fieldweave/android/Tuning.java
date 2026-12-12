package com.fieldweave.android;

import android.content.SharedPreferences;

import com.fieldweave.android.dsp.SpatialDsp;

import java.util.List;

final class Tuning {
    private static final double DEFAULT_CROSSFEED_AMOUNT = 0.12;
    private static final String ANCHOR_FREQUENCY = "anchor_frequency_";
    private static final String ANCHOR_WIDTH = "anchor_width_";

    String presetId;
    SpatialDsp.Mode mode;
    double low, mid, high, pan, elevation, centerGain, crossfeed, crossfeedDelay, preamp;
    boolean autoHeadroom;
    boolean crossfeedEnabled;
    private SpatialDsp.WidthCurve widthCurve;

    Tuning(SharedPreferences prefs, String defaultId, List<SpatialDsp.Preset> allPresets) {
        String savedId = prefs.getString("preset", defaultId);
        presetId = allPresets.stream().anyMatch(preset -> preset.id.equals(savedId)) ? savedId : defaultId;
        restoreDefaults();
        try {
            mode = SpatialDsp.Mode.valueOf(prefs.getString("mode", mode.name()));
        } catch (IllegalArgumentException ignored) {
            // A prior version may have persisted a mode that is no longer offered.
        }
        low = prefs.getFloat("low", (float) low);
        mid = prefs.getFloat("mid", (float) mid);
        high = prefs.getFloat("high", (float) high);
        restoreWidthAnchors(prefs);
        pan = prefs.getFloat("pan", (float) pan);
        elevation = prefs.getFloat("elevation", (float) elevation);
        centerGain = prefs.getFloat("centerGain", (float) centerGain);
        double storedCrossfeed = Math.min(0.3, prefs.getFloat("crossfeed", 0f));
        boolean hadEnabledCrossfeed = storedCrossfeed > 0;
        crossfeedEnabled = prefs.getBoolean("crossfeed_enabled", hadEnabledCrossfeed);
        crossfeed = prefs.contains("crossfeed_enabled") || hadEnabledCrossfeed
                ? storedCrossfeed : DEFAULT_CROSSFEED_AMOUNT;
        crossfeedDelay = prefs.getFloat("crossfeedDelay", (float) crossfeedDelay);
        preamp = prefs.getFloat("preamp", (float) preamp);
        autoHeadroom = prefs.getBoolean("headroom", autoHeadroom);
    }

    void restoreDefaults() {
        SpatialDsp.Settings defaults = SpatialDsp.Settings.defaults(presetId);
        mode = defaults.mode;
        setWidthCurve(defaults.widthCurve);
        pan = defaults.pan;
        elevation = defaults.elevationDegrees;
        centerGain = defaults.centerGainDb;
        crossfeed = DEFAULT_CROSSFEED_AMOUNT;
        crossfeedEnabled = defaults.crossfeedAmount > 0;
        crossfeedDelay = defaults.crossfeedDelayMs;
        preamp = defaults.preampDb;
        autoHeadroom = defaults.autoHeadroom;
    }

    SpatialDsp.Settings settings() {
        return new SpatialDsp.Settings(presetId, mode, widthCurve, pan, centerGain,
                elevation, crossfeedEnabled ? crossfeed : 0, crossfeedDelay, preamp, autoHeadroom);
    }

    double[] getAnchorFrequencies() { return widthCurve.frequenciesHz(); }

    double[] getAnchorWidths() { return widthCurve.widths(); }

    void setWidthAnchors(double[] frequenciesHz, double[] widths) {
        setWidthCurve(new SpatialDsp.WidthCurve(frequenciesHz, widths));
    }

    void setBandWidth(int band, double width) {
        if (band < 0 || band > 2) throw new IllegalArgumentException("Invalid width band: " + band);
        // Swift's linked band controls rebuild the five canonical anchors from the band readouts.
        setWidthAnchors(SpatialDsp.defaultWidthFrequencies(), new double[]{
                band == 0 ? width : low, band == 0 ? width : low, band == 1 ? width : mid,
                band == 2 ? width : high, band == 2 ? width : high
        });
    }

    private void setWidthCurve(SpatialDsp.WidthCurve curve) {
        widthCurve = curve;
        low = curve.at(80);
        mid = curve.at(1000);
        high = curve.at(10000);
    }

    private void restoreWidthAnchors(SharedPreferences prefs) {
        double[] frequencies = SpatialDsp.defaultWidthFrequencies();
        double[] widths = {low, low, mid, high, high};
        try {
            for (int i = 0; i < frequencies.length; i++) {
                frequencies[i] = Double.longBitsToDouble(
                        prefs.getLong(ANCHOR_FREQUENCY + i, Double.doubleToLongBits(frequencies[i])));
                widths[i] = Double.longBitsToDouble(
                        prefs.getLong(ANCHOR_WIDTH + i, Double.doubleToLongBits(widths[i])));
            }
            setWidthAnchors(frequencies, widths);
        } catch (IllegalArgumentException | ClassCastException ignored) {
            setWidthCurve(SpatialDsp.Settings.defaults(presetId).widthCurve);
        }
    }

    void save(SharedPreferences prefs) {
        SharedPreferences.Editor editor = prefs.edit().putString("preset", presetId).putString("mode", mode.name())
                .putFloat("low", (float) low).putFloat("mid", (float) mid)
                .putFloat("high", (float) high).putFloat("pan", (float) pan)
                .putFloat("elevation", (float) elevation).putFloat("centerGain", (float) centerGain)
                .putFloat("crossfeed", (float) crossfeed)
                .putBoolean("crossfeed_enabled", crossfeedEnabled)
                .putFloat("crossfeedDelay", (float) crossfeedDelay)
                .putFloat("preamp", (float) preamp).putBoolean("headroom", autoHeadroom);
        double[] frequencies = getAnchorFrequencies();
        double[] widths = getAnchorWidths();
        for (int i = 0; i < frequencies.length; i++) {
            editor.putLong(ANCHOR_FREQUENCY + i, Double.doubleToLongBits(frequencies[i]));
            editor.putLong(ANCHOR_WIDTH + i, Double.doubleToLongBits(widths[i]));
        }
        editor.apply();
    }
}
