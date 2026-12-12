package com.fieldweave.android;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.ViewConfiguration;

import java.util.Locale;
import java.util.function.DoubleFunction;

@android.annotation.SuppressLint("ViewConstructor")
final class FieldKnobView extends FieldRangeView {
    private static final float START_ANGLE = 135f;
    private static final float SWEEP = 270f;
    private static final int RAISED = 0xff121a22;
    private static final int DETENT_HOLD_MS = 65;

    private final double neutral;
    private final String caption;
    private final RectF track = new RectF();
    private float centerX;
    private float centerY;
    private float radius;
    private float captionBaseline;
    private float readoutBaseline;
    private Shader diskFinish;
    private Shader dialInset;
    private float startY;
    private double startValue;
    private double previousRaw;
    private boolean moving;
    private boolean detentArmed;
    private boolean detentHeld;
    private long holdUntil;
    private long previousTap;
    private float previousTapX;
    private float previousTapY;

    FieldKnobView(Context context, String label, double minimum, double maximum, double neutral,
                  int color, DoubleFunction<String> formatter) {
        super(context, label, minimum, maximum, neutral, color, formatter);
        this.neutral = neutral;
        caption = label.toUpperCase(Locale.ROOT);
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int desiredHeight = Math.round(dp(72) + sp(9) + sp(13));
        setMeasuredDimension(resolveSize(Math.round(dp(80)), widthMeasureSpec),
                resolveSize(desiredHeight, heightMeasureSpec));
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldWidth, int oldHeight) {
        float labelsHeight = sp(9) + sp(13) + dp(14);
        float diameter = Math.max(0, Math.min(dp(68), Math.min(w - dp(6), h - labelsHeight)));
        radius = diameter / 2;
        centerX = w / 2f;
        centerY = radius + dp(2);
        captionBaseline = diameter + sp(9) + dp(6);
        readoutBaseline = captionBaseline + sp(13) + dp(2);
        float trackRadius = Math.max(0, radius - dp(3));
        track.set(centerX - trackRadius, centerY - trackRadius, centerX + trackRadius, centerY + trackRadius);
        if (radius < 1) return;
        diskFinish = new LinearGradient(centerX - radius, centerY - radius, centerX + radius,
                centerY + radius, new int[]{0xff1c262f, RAISED, 0xff080d13},
                new float[]{0, .53f, 1}, Shader.TileMode.CLAMP);
        dialInset = new RadialGradient(centerX - radius * .24f, centerY - radius * .31f, radius * .85f,
                new int[]{0xff29323b, 0xff161e27, 0xff111820}, new float[]{0, .65f, 1},
                Shader.TileMode.CLAMP);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (radius > dp(4)) drawDial(canvas);
        drawReadout(canvas);
    }

    private void drawDial(Canvas canvas) {
        int accent = semanticColor();
        float fraction = fraction();
        float angle = START_ANGLE + SWEEP * fraction;

        paint.setStyle(Paint.Style.FILL);
        paint.setColor(0x88000000);
        canvas.drawCircle(centerX, centerY + dp(2), radius, paint);
        paint.setColor(0xffffffff);
        paint.setShader(diskFinish);
        canvas.drawCircle(centerX, centerY, radius, paint);
        paint.setShader(dialInset);
        canvas.drawCircle(centerX, centerY, radius * .71f, paint);
        paint.setShader(null);

        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(dp(1));
        paint.setColor(withAlpha(0xffffffff, showFocus() ? 102 : 24));
        canvas.drawCircle(centerX, centerY, radius - dp(1), paint);
        paint.setColor(0x16ffffff);
        canvas.drawCircle(centerX, centerY, radius * .71f, paint);

        paint.setStrokeWidth(dp(2.2f));
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setColor(withAlpha(color, isEnabled() ? 51 : 26));
        canvas.drawArc(track, START_ANGLE, SWEEP, false, paint);
        paint.setColor(accent);
        if (fraction > 0) canvas.drawArc(track, START_ANGLE, SWEEP * fraction, false, paint);

        paint.setStrokeWidth(dp(1.6f));
        mark(canvas, angle, radius * .43f, radius * .77f);
        if (isTracking()) {
            paint.setColor(withAlpha(color, 36));
            paint.setStrokeWidth(dp(4));
            canvas.drawArc(track, START_ANGLE, Math.max(1, SWEEP * fraction), false, paint);
        }
        paint.setStyle(Paint.Style.FILL);
    }

    private void mark(Canvas canvas, float angle, float innerRadius, float outerRadius) {
        double radians = Math.toRadians(angle);
        float x = (float) Math.cos(radians);
        float y = (float) Math.sin(radians);
        canvas.drawLine(centerX + x * innerRadius, centerY + y * innerRadius,
                centerX + x * outerRadius, centerY + y * outerRadius, paint);
    }

    private void drawReadout(Canvas canvas) {
        paint.setTypeface(MONO);
        paint.setFontFeatureSettings("tnum");
        paint.setTextAlign(Paint.Align.LEFT);
        paint.setTextSize(sp(9));
        paint.setColor(isEnabled() ? CAPTION : 0x54ffffff);

        float available = Math.max(1, getWidth() - dp(4));
        float tracking = sp(.78f);
        int codePoints = caption.codePointCount(0, caption.length());
        float naturalWidth = paint.measureText(caption) + Math.max(0, codePoints - 1) * tracking;
        float scaling = Math.min(1, available / Math.max(1, naturalWidth));
        paint.setTextScaleX(scaling);
        float x = centerX - naturalWidth * scaling / 2;
        for (int start = 0; start < caption.length();) {
            int end = caption.offsetByCodePoints(start, 1);
            canvas.drawText(caption, start, end, x, captionBaseline, paint);
            x += paint.measureText(caption, start, end) + tracking * scaling;
            start = end;
        }

        paint.setTextScaleX(1);
        paint.setTextAlign(Paint.Align.CENTER);
        paint.setTextSize(sp(13));
        paint.setColor(semanticColor());
        float valueWidth = paint.measureText(readout());
        paint.setTextScaleX(Math.min(1, available / Math.max(1, valueWidth)));
        canvas.drawText(readout(), centerX, readoutBaseline, paint);
        paint.setTextScaleX(1);
    }

    @Override
    boolean canStartTouch(float x, float y) {
        float hitRadius = Math.max(dp(24), radius + dp(4));
        return Math.hypot(x - centerX, y - centerY) <= hitRadius;
    }

    @Override
    void onTouchBegin(float x, float y, long eventTime) {
        startY = y;
        startValue = getValue();
        previousRaw = startValue;
        moving = false;
        detentArmed = Math.abs(startValue - neutral) > detentRelease();
        detentHeld = false;
        requestGestureCapture();
    }

    @Override
    void onTouchMove(float x, float y, long eventTime) {
        if (!moving && Math.abs(y - startY) <= touchSlop()) return;
        moving = true;
        previousTap = 0;
        double raw = clamp(startValue + (startY - y) * range() / dp(180));
        setUserValue(applyDetent(raw, eventTime));
        previousRaw = raw;
    }

    private double applyDetent(double value, long eventTime) {
        double distance = Math.abs(value - neutral);
        double release = detentRelease();
        if (detentHeld && distance <= release * 2
                && (eventTime < holdUntil || distance <= release)) {
            return neutral;
        }
        detentHeld = false;
        double capture = range() / 150;
        if (neutral > minimum() && neutral < minimum() + range() && detentArmed
                && (distance <= capture || (previousRaw - neutral) * (value - neutral) < 0)) {
            detentArmed = false;
            detentHeld = true;
            holdUntil = eventTime + DETENT_HOLD_MS;
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            return neutral;
        }
        if (distance > release) detentArmed = true;
        return value;
    }

    private double detentRelease() {
        return range() / 50;
    }

    @Override
    void onTouchFinish(float x, float y, long eventTime) {
        onTouchMove(x, y, eventTime);
        if (moving) return;
        if (previousTap > 0 && eventTime - previousTap <= ViewConfiguration.getDoubleTapTimeout()
                && Math.hypot(x - previousTapX, y - previousTapY) <= dp(24)) {
            setUserValue(neutral);
            previousTap = 0;
        } else {
            previousTap = eventTime;
            previousTapX = x;
            previousTapY = y;
        }
        performClick();
    }

    @Override
    void onTouchCancel() {
        previousTap = 0;
    }

    @Override
    int direction(int keyCode) {
        if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) return -1;
        if (keyCode == KeyEvent.KEYCODE_DPAD_UP) return 1;
        return super.direction(keyCode);
    }
}
