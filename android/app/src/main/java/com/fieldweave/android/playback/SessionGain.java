package com.fieldweave.android.playback;

import android.annotation.TargetApi;
import android.media.audiofx.AudioEffect;
import android.media.audiofx.DynamicsProcessing;

import java.io.IOException;

/** Temporary attenuation on an opted-in player's session only. Never touch the output mix. */
@TargetApi(29)
final class SessionGain implements AutoCloseable {
    private final int id;
    private DynamicsProcessing effect;

    SessionGain(int sessionId) {
        if (sessionId <= 0) throw new IllegalArgumentException("Missing player session");
        id = sessionId;
    }

    void attenuate() throws IOException {
        if (effect != null) {
            if (!effect.hasControl() || !effect.getEnabled()) throw new IOException("Lost session effect");
            return;
        }
        DynamicsProcessing candidate = new DynamicsProcessing(-1, id, null);
        if (!candidate.hasControl() || candidate.getEnabled()) {
            candidate.release();
            throw new IOException("Session effect already in use");
        }
        effect = candidate;
        effect.setInputGainAllChannelsTo(-96f);
        if (effect.setEnabled(true) != AudioEffect.SUCCESS || !effect.getEnabled()
                || effect.getInputGainByChannelIndex(0) > -90f) {
            throw new IOException("Session attenuation unavailable");
        }
    }

    @Override public void close() {
        if (effect == null) return;
        try {
            if (effect.hasControl()) {
                effect.setEnabled(false);
                effect.setInputGainAllChannelsTo(0);
            }
        } catch (RuntimeException ignored) {
            // The source may already have destroyed its session.
        } finally {
            effect.release();
            effect = null;
        }
    }
}
