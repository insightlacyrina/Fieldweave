package com.fieldweave.android.test;

import android.app.Activity;
import android.content.Intent;
import android.media.audiofx.AudioEffect;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.os.Build;
import android.os.Bundle;
import android.widget.TextView;

/** Independent 90-second left-only 1 kHz tone for end-to-end playback capture checks. */
public final class ToneActivity extends Activity {
    private AudioTrack track;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        if (Build.VERSION.SDK_INT < 29) {
            finish();
            return;
        }
        boolean block = getIntent().getBooleanExtra("block", false);
        TextView text = new TextView(this);
        text.setText(block ? "1 kHz L • Capture blocked" : "1 kHz L • Capture allowed");
        setContentView(text);
        int rate = 48_000;
        short[] samples = new short[rate * 2];
        for (int i = 0; i < rate; i++) {
            samples[2 * i] = (short) Math.round(1024 * Math.sin(i * Math.PI / 24));
        }
        track = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .setAllowedCapturePolicy(block ? AudioAttributes.ALLOW_CAPTURE_BY_NONE
                                : AudioAttributes.ALLOW_CAPTURE_BY_ALL).build())
                .setAudioFormat(new AudioFormat.Builder().setSampleRate(rate)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
                .setBufferSizeInBytes(samples.length * 2)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build();
        track.write(samples, 0, samples.length);
        track.setLoopPoints(0, rate, 89);
        track.play();
        if (getIntent().getBooleanExtra("panel", false)) {
            startActivityForResult(new Intent(AudioEffect.ACTION_DISPLAY_AUDIO_EFFECT_CONTROL_PANEL)
                    .setPackage("com.fieldweave.android")
                    .putExtra(AudioEffect.EXTRA_AUDIO_SESSION, track.getAudioSessionId())
                    .putExtra(AudioEffect.EXTRA_PACKAGE_NAME, getPackageName()), 1);
        }
    }

    @Override protected void onDestroy() {
        if (track != null) track.release();
        super.onDestroy();
    }
}
