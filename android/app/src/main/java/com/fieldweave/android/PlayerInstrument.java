package com.fieldweave.android;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.os.Build;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.fieldweave.android.playback.AudioPlayer;
import com.fieldweave.android.playback.PlaybackMonitor;

import java.util.Arrays;
import java.util.Locale;
import java.util.function.Consumer;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
import static com.fieldweave.android.StudioStyle.*;

final class PlayerInstrument {
    final View view;
    private final Context context;
    private final StudioStyle ui;
    private final FieldSliderView scrub;
    private final TextView title;
    private final TextView rate;
    private final TextView times;
    private final TextView notice;
    private final StudioGlyph live;
    private final StudioGlyph file;
    private final StudioGlyph play;
    private final Button bypass;
    private final Meter meter;
    private long duration;
    private boolean bypassed;
    private boolean initializedBypass;
    private String error;

    PlayerInstrument(Context context, AudioPlayer player, boolean dock, Runnable pickFile,
                     Runnable toggleBypass, Runnable monitor, Runnable transport, Consumer<String> onError) {
        this.context = context;
        ui = new StudioStyle(context);

        LinearLayout playerBody = ui.column();
        playerBody.setBackgroundColor(dock ? SURFACE : Color.TRANSPARENT);
        view = playerBody;

        TextView track = ui.text(context.getString(R.string.no_audio), 12, TEXT);
        ui.ellipsize(track);
        title = track;
        title.setOnClickListener(v -> monitor.run());
        title.setClickable(false);
        rate = ui.data("", 10, MUTED);
        ui.ellipsize(rate);

        notice = ui.text("", 10, ERROR);
        notice.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        notice.setOnClickListener(item -> {
            if (error != null) onError.accept(error);
        });
        notice.setVisibility(View.GONE);
        LinearLayout.LayoutParams noticeParams = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
        if (dock) {
            noticeParams.setMargins(ui.dp(12), ui.dp(2), ui.dp(12), ui.dp(3));
        } else {
            noticeParams.topMargin = ui.dp(4);
        }
        if (dock) playerBody.addView(notice, noticeParams);

        LinearLayout controls = ui.row();
        controls.setGravity(Gravity.CENTER_VERTICAL);
        controls.setPadding(ui.dp(dock ? 11 : 0), 0, ui.dp(dock ? 9 : 0), 0);

        live = new StudioGlyph(context, StudioGlyph.MONITOR, HIGH);
        live.setBackground(ui.touchSurface(Color.TRANSPARENT, 6, Color.TRANSPARENT));
        setDescription(live, context.getString(R.string.live_title));
        live.setFocusable(true);
        live.setOnClickListener(item -> monitor.run());
        if (Build.VERSION.SDK_INT >= 29) {
            controls.addView(live, new LinearLayout.LayoutParams(ui.dp(38), ui.dp(42)));
        }

        file = new StudioGlyph(context, StudioGlyph.FOLDER, SECTION);
        file.setBackground(ui.touchSurface(Color.TRANSPARENT, 6, Color.TRANSPARENT));
        file.setOnClickListener(item -> pickFile.run());
        file.setFocusable(true);
        controls.addView(file, new LinearLayout.LayoutParams(ui.dp(42), ui.dp(42)));

        bypass = ui.button("", HIGH, SURFACE_RAISED, LINE);
        bypass.setTooltipText(context.getString(R.string.compare));
        bypass.setOnClickListener(item -> toggleBypass.run());
        controls.addView(bypass, new LinearLayout.LayoutParams(ui.dp(48), ui.dp(33)));

        play = new StudioGlyph(context, StudioGlyph.PLAY, BACKGROUND);
        play.setBackground(ui.touchSurface(HIGH, 6, Color.TRANSPARENT));
        play.setOnClickListener(item -> transport.run());
        play.setFocusable(true);
        LinearLayout.LayoutParams playPosition = new LinearLayout.LayoutParams(ui.dp(40), ui.dp(34));
        playPosition.setMarginStart(ui.dp(6));
        controls.addView(play, playPosition);

        scrub = new FieldSliderView(context, context.getString(R.string.seek),
                0, 1, 0, HIGH, position -> formatTime((long) position));
        scrub.setProgressMode(true);
        scrub.setProgressTrackAtTop(dock);
        scrub.setOnValueChangeListener((control, value) -> {
            long position = Math.round(value);
            setTimes(position);
            if (!control.isTracking() && duration > 0) player.seekTo(position);
        });
        scrub.setOnInteractionListener((control, touching) -> {
            if (!touching && duration > 0) player.seekTo(Math.round(control.getValue()));
        });

        if (dock) {
            LinearLayout trackInfo = ui.column();
            trackInfo.addView(title, full());
            LinearLayout.LayoutParams rateParams = full();
            rateParams.topMargin = ui.dp(3);
            trackInfo.addView(rate, rateParams);
            controls.addView(trackInfo, 0, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
            controls.setPadding(ui.dp(12), ui.dp(7), ui.dp(10), 0);

            FrameLayout dockRow = new FrameLayout(context);
            dockRow.addView(controls, new FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT));
            // The seek target extends into the dock. Its drawn track stays at the top edge.
            dockRow.addView(scrub, new FrameLayout.LayoutParams(MATCH_PARENT, ui.dp(24), Gravity.TOP));
            playerBody.addView(dockRow, new LinearLayout.LayoutParams(MATCH_PARENT, ui.dp(52)));
            times = null;
            meter = null;
        } else {
            playerBody.addView(title, full());
            LinearLayout.LayoutParams rateParams = full();
            rateParams.topMargin = ui.dp(3);
            playerBody.addView(rate, rateParams);
            playerBody.addView(scrub, new LinearLayout.LayoutParams(MATCH_PARENT, ui.dp(38)));
            times = ui.data("", 10, MUTED);
            playerBody.addView(times, full());
            meter = new Meter(context);
            LinearLayout.LayoutParams meterParams = new LinearLayout.LayoutParams(MATCH_PARENT, ui.dp(44));
            meterParams.topMargin = ui.dp(9);
            playerBody.addView(meter, meterParams);
            playerBody.addView(controls, new LinearLayout.LayoutParams(MATCH_PARENT, ui.dp(44)));
            playerBody.addView(notice, noticeParams);
        }
    }

    void setBypassed(boolean value) {
        if (initializedBypass && bypassed == value) return;
        initializedBypass = true;
        bypassed = value;
        bypass.setText(value ? R.string.dry_short : R.string.dsp_short);
        bypass.setContentDescription(context.getString(value ? R.string.bypassed : R.string.processing));
        bypass.setTextColor(value ? HIGH : BACKGROUND);
        bypass.setSelected(!value);
        bypass.setBackground(ui.touchSurface(value ? Color.TRANSPARENT : HIGH, 6,
                value ? HIGH : Color.TRANSPARENT));
    }

    boolean isMonitoring() {
        return live.isSelected();
    }

    void showMonitor(PlaybackMonitor stream, String output) {
        if (!live.isSelected()) {
            live.setSelected(true);
            live.invalidate();
            title.setClickable(true);
        }
        set(title, context.getString(stream.link == null ? R.string.live_title : R.string.link_title));
        set(rate, output);
        rate.setVisibility(View.VISIBLE);
        scrub.setVisibility(View.GONE);
        notice.setVisibility(View.GONE);
        if (times != null) {
            set(times, context.getString(stream.hasSignal() ? R.string.live_signal : R.string.live_wait));
        }
        setDescription(file, context.getString(R.string.open_audio));
        setDescription(play, context.getString(R.string.live_stop));
        play.setShape(StudioGlyph.STOP);
        play.setEnabled(true);
        play.setAlpha(1);
        bypass.setEnabled(true);
        bypass.setAlpha(1);
        setBypassed(stream.bypassed);
        if (meter != null) meter.sample(true, stream.peakLeft, stream.peakRight);
    }

    void show(AudioPlayer.PlaybackState state) {
        if (live.isSelected()) {
            live.setSelected(false);
            live.invalidate();
            title.setClickable(false);
        }
        scrub.setVisibility(View.VISIBLE);
        AudioPlayer.PlaybackStatus status = state.getStatus();
        boolean playing = status == AudioPlayer.PlaybackStatus.PLAYING;
        boolean loading = status == AudioPlayer.PlaybackStatus.LOADING;
        boolean failed = status == AudioPlayer.PlaybackStatus.ERROR;
        boolean hasFile = state.getTitle() != null;
        set(title, hasFile ? state.getTitle() : context.getString(R.string.no_audio));
        set(rate, loading ? context.getString(R.string.loading_audio)
                : state.getSampleRateHz() > 0 ? formatRate(state.getSampleRateHz()) : "");
        rate.setVisibility(loading || state.getSampleRateHz() > 0 ? View.VISIBLE : View.GONE);
        setDescription(file, context.getString(hasFile ? R.string.replace_audio : R.string.open_audio));
        setDescription(play, context.getString(playing ? R.string.pause : R.string.play));
        play.setShape(playing ? StudioGlyph.PAUSE : StudioGlyph.PLAY);
        boolean canPlay = hasFile && !loading && !failed;
        if (play.isEnabled() != canPlay) {
            play.setEnabled(canPlay);
            play.setAlpha(canPlay ? 1f : .35f);
        }
        bypass.setEnabled(canPlay);
        bypass.setAlpha(canPlay ? 1f : .38f);
        if (duration != state.getDurationMs()) {
            duration = state.getDurationMs();
            scrub.setRange(0, Math.max(duration, 1));
            scrub.setStep(5000);
        }
        scrub.setEnabled(canPlay && duration > 0);
        if (!scrub.isTracking()) {
            scrub.setValue(state.getPositionMs());
            setTimes(state.getPositionMs());
        }
        error = state.getError();
        notice.setVisibility(error != null || failed ? View.VISIBLE : View.GONE);
        set(notice, context.getString(failed ? R.string.audio_error : R.string.audio_notice));
        if (meter != null) meter.sample(playing, state.getPeakLeft(), state.getPeakRight());
    }

    private void setTimes(long position) {
        if (times != null) set(times, formatTime(position) + "  /  " + formatTime(duration));
    }

    static String formatRate(int sampleRate) {
        return String.format(Locale.getDefault(), "%.1f kHz", sampleRate / 1000.0);
    }

    private static String formatTime(long milliseconds) {
        long seconds = Math.max(0, milliseconds / 1000);
        if (seconds >= 3600) return String.format(Locale.getDefault(), "%d:%02d:%02d",
                seconds / 3600, (seconds / 60) % 60, seconds % 60);
        return String.format(Locale.getDefault(), "%d:%02d", seconds / 60, seconds % 60);
    }

    static void set(TextView view, CharSequence value) {
        if (!TextUtils.equals(view.getText(), value)) view.setText(value);
    }

    private static void setDescription(View view, String value) {
        if (!TextUtils.equals(view.getContentDescription(), value)) {
            view.setContentDescription(value);
            view.setTooltipText(value);
        }
    }

    private static LinearLayout.LayoutParams full() {
        return new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
    }

    private static final class Meter extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float[] left = new float[48];
        private final float[] right = new float[48];
        private int tail;
        private boolean wasPlaying;

        Meter(Context context) {
            super(context);
            setContentDescription(context.getString(R.string.meter_levels));
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
        }

        void sample(boolean playing, float leftPeak, float rightPeak) {
            if (playing) {
                left[tail] = leftPeak;
                right[tail] = rightPeak;
                tail = (tail + 1) % left.length;
                invalidate();
            } else if (wasPlaying) {
                Arrays.fill(left, 0);
                Arrays.fill(right, 0);
                invalidate();
            }
            wasPlaying = playing;
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float height = getHeight();
            float center = height * .5f;
            float pitch = getWidth() / (float) left.length;
            paint.setStrokeWidth(1f);
            paint.setColor(LINE);
            canvas.drawLine(0, center, getWidth(), center, paint);
            paint.setStrokeWidth(Math.max(1, pitch * .5f));
            for (int n = 0; n < left.length; n++) {
                int index = (tail + n) % left.length;
                float x = (n + .5f) * pitch;
                float a = Math.min(1, (float) Math.sqrt(left[index])) * center * .88f;
                float b = Math.min(1, (float) Math.sqrt(right[index])) * center * .88f;
                paint.setColor(left[index] > .885f ? ERROR : MID);
                canvas.drawLine(x, center - a, x, center, paint);
                paint.setColor(right[index] > .885f ? ERROR : HIGH);
                canvas.drawLine(x, center, x, center + b, paint);
            }
        }
    }
}
