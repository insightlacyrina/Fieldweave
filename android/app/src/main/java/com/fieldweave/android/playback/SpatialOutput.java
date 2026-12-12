package com.fieldweave.android.playback;

import com.fieldweave.android.dsp.SpatialDsp;
import com.fieldweave.android.dsp.StereoConvolver;

final class SpatialOutput {
    private final int fadeFrames;
    private Filter current;
    private Filter incoming;
    private SpatialDsp.Kernel queued;
    private int warmupRemaining;
    private int fadePosition;
    private float dryMix;
    private boolean bypassed;

    SpatialOutput(SpatialDsp.Kernel kernel, boolean bypassed) {
        current = new Filter(kernel);
        fadeFrames = Math.max(1, kernel.sampleRate / 40);
        this.bypassed = bypassed;
        dryMix = bypassed ? 1f : 0f;
    }

    void setKernel(SpatialDsp.Kernel kernel) {
        if (incoming != null) {
            queued = kernel;
            return;
        }
        incoming = new Filter(kernel);
        // Keep the old response audible until the replacement has enough input history.
        warmupRemaining = incoming.tailFrames();
        fadePosition = 0;
    }

    void setBypassed(boolean bypassed) {
        this.bypassed = bypassed;
    }

    int latencyFrames() {
        return current.delayFrames;
    }

    int tailFrames() {
        int activeTail = current.tailFrames();
        if (incoming != null) {
            activeTail = Math.max(activeTail, incoming.tailFrames());
        }
        return activeTail;
    }

    void process(float[] input, int offsetFrames, float[] output, int frames) {
        current.process(input, offsetFrames, frames);
        Filter transition = incoming;
        if (transition != null) {
            transition.process(input, offsetFrames, frames);
        }
        float step = (bypassed ? 1f : -1f) / fadeFrames;
        float ceiling = (float) current.kernel.ceiling;
        if (transition != null) {
            ceiling = Math.min(ceiling, (float) transition.kernel.ceiling);
        }
        for (int frame = 0; frame < frames; frame++) {
            dryMix = Math.max(0f, Math.min(1f, dryMix + step));
            float mix = 0f;
            if (transition != null) {
                if (warmupRemaining > 0) {
                    warmupRemaining--;
                } else {
                    fadePosition = Math.min(fadeFrames, fadePosition + 1);
                    mix = smooth(fadePosition / (float) fadeFrames);
                }
            }
            for (int sample = frame * 2; sample < frame * 2 + 2; sample++) {
                float value = lerp(current.wet[sample], current.dry[sample], smooth(dryMix));
                if (mix > 0f) {
                    float replacement = lerp(transition.wet[sample], transition.dry[sample], smooth(dryMix));
                    value = lerp(value, replacement, mix);
                }
                output[sample] = Float.isFinite(value)
                        ? Math.max(-ceiling, Math.min(ceiling, value)) : 0f;
            }
        }
        if (transition != null && fadePosition == fadeFrames) {
            current = transition;
            incoming = null;
            if (queued != null) {
                SpatialDsp.Kernel replacement = queued;
                queued = null;
                setKernel(replacement);
            }
        }
    }

    private static float smooth(float amount) {
        return amount * amount * (3f - 2f * amount);
    }

    private static float lerp(float from, float to, float amount) {
        return from * (1f - amount) + to * amount;
    }

    private static final class Filter {
        final SpatialDsp.Kernel kernel;
        final StereoConvolver convolver;
        final int delayFrames;
        final float[] dryHistory;
        float[] wet = new float[0];
        float[] dry = new float[0];
        int delayPosition;

        Filter(SpatialDsp.Kernel kernel) {
            this.kernel = kernel;
            convolver = new StereoConvolver(kernel);
            int designFrames = (int) Math.round(kernel.designDelayMs * kernel.sampleRate / 1_000);
            delayFrames = convolver.getLatencyFrames() + Math.max(0, designFrames);
            dryHistory = new float[delayFrames * 2];
        }

        int tailFrames() {
            return Math.max(delayFrames, convolver.getLatencyFrames() + kernel.taps - 1);
        }

        void process(float[] input, int offsetFrames, int frames) {
            int samples = frames * 2;
            if (wet.length < samples) {
                wet = new float[samples];
                dry = new float[samples];
            }
            convolver.process(input, offsetFrames, wet, 0, frames);
            int offset = offsetFrames * 2;
            if (dryHistory.length == 0) {
                System.arraycopy(input, offset, dry, 0, samples);
                return;
            }
            for (int i = 0; i < samples; i++) {
                dry[i] = dryHistory[delayPosition];
                dryHistory[delayPosition] = input[offset + i];
                delayPosition++;
                if (delayPosition == dryHistory.length) {
                    delayPosition = 0;
                }
            }
        }
    }
}
