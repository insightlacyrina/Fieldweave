package com.fieldweave.android;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.text.TextPaint;
import android.text.TextUtils;

import java.util.function.DoubleFunction;

@android.annotation.SuppressLint("ViewConstructor")
final class FieldSliderView extends FieldRangeView {
    private final TextPaint captionPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final RectF shape = new RectF();
    private boolean progressMode;
    private boolean progressTrackAtTop;
    private boolean sliding;
    private float touchX;
    private float touchY;

    FieldSliderView(Context context, String label, double minimum, double maximum, double neutral,
                    int color, DoubleFunction<String> formatter) {
        super(context, label, minimum, maximum, neutral, color, formatter);
    }

    public void setProgressMode(boolean progressMode) {
        this.progressMode = progressMode;
        requestLayout();
        invalidate();
    }

    public void setProgressTrackAtTop(boolean atTop) {
        progressTrackAtTop = atTop;
        invalidate();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int desiredHeight = Math.round(progressMode ? dp(40) : dp(40) + sp(11) + dp(3));
        setMeasuredDimension(resolveSize(Math.round(dp(132)), widthMeasureSpec),
                resolveSize(desiredHeight, heightMeasureSpec));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (!progressMode) drawCaption(canvas);

        float start = railStart();
        float end = railEnd();
        float y = railHeight();
        float thumbX = start + (end - start) * fraction();
        float thickness = dp(progressMode && isTracking() ? 3 : 2);
        int accent = semanticColor();

        paint.setStyle(Paint.Style.FILL);
        paint.setColor(withAlpha(0xffffffff, isEnabled() ? 26 : 16));
        if (progressTrackAtTop && progressMode) {
            canvas.drawRect(start, y - thickness / 2, end, y + thickness / 2, paint);
            paint.setColor(accent);
            canvas.drawRect(start, y - thickness / 2, thumbX, y + thickness / 2, paint);
        } else {
            roundRail(canvas, start, end, y, thickness);
            paint.setColor(accent);
            if (thumbX > start) roundRail(canvas, start, thumbX, y, thickness);
        }

        if (!progressMode || isTracking()) {
            if (isTracking() || showFocus()) {
                paint.setColor(withAlpha(color, 44));
                canvas.drawCircle(thumbX, y, dp(9), paint);
            }
            paint.setColor(accent);
            canvas.drawCircle(thumbX, y, dp(5), paint);
        }
        if (progressMode && isTracking()) drawTimestamp(canvas, thumbX, y);
    }

    private void roundRail(Canvas canvas, float start, float end, float y, float thickness) {
        float half = thickness / 2;
        shape.set(start, y - half, end, y + half);
        canvas.drawRoundRect(shape, half, half, paint);
    }

    private void drawCaption(Canvas canvas) {
        float availableWidth = getWidth() - getPaddingLeft() - getPaddingRight();
        if (availableWidth <= dp(12)) return;
        float baseline = getPaddingTop() + sp(11) + dp(1);
        float left = getPaddingLeft() + dp(1);
        float right = getWidth() - getPaddingRight() - dp(1);

        paint.setStyle(Paint.Style.FILL);
        paint.setTypeface(MONO);
        paint.setFontFeatureSettings("tnum");
        paint.setTextAlign(Paint.Align.RIGHT);
        paint.setTextSize(sp(11));
        paint.setColor(semanticColor());
        float valueWidth = paint.measureText(readout());
        canvas.drawText(readout(), right, baseline, paint);

        captionPaint.setTypeface(Typeface.DEFAULT);
        captionPaint.setTextSize(sp(11));
        captionPaint.setColor(isEnabled() ? CAPTION : 0x54ffffff);
        CharSequence clipped = TextUtils.ellipsize(label, captionPaint,
                Math.max(0, right - left - valueWidth - dp(6)), TextUtils.TruncateAt.END);
        canvas.drawText(clipped, 0, clipped.length(), left, baseline, captionPaint);
    }

    private void drawTimestamp(Canvas canvas, float thumbX, float railY) {
        paint.setTypeface(MONO);
        paint.setFontFeatureSettings("tnum");
        paint.setTextSize(sp(10));
        paint.setTextAlign(Paint.Align.CENTER);

        float halfWidth = (paint.measureText(readout()) + dp(12)) / 2;
        float leftLimit = dp(3) + halfWidth;
        float rightLimit = getWidth() - dp(3) - halfWidth;
        float centerX = leftLimit <= rightLimit
                ? Math.max(leftLimit, Math.min(rightLimit, thumbX)) : getWidth() / 2f;
        float height = Math.min(getHeight() - dp(2), sp(10) + dp(7));
        if (height < sp(10)) return;
        float top = progressTrackAtTop ? railY + dp(5) : railY - height - dp(5);
        top = Math.max(dp(1), Math.min(top, getHeight() - height - dp(1)));
        paint.setColor(0xf2121a22);
        shape.set(centerX - halfWidth, top, centerX + halfWidth, top + height);
        canvas.drawRoundRect(shape, dp(6), dp(6), paint);
        paint.setColor(semanticColor());
        Paint.FontMetrics metrics = paint.getFontMetrics();
        canvas.drawText(readout(), centerX, shape.centerY() - (metrics.ascent + metrics.descent) / 2,
                paint);
    }

    private float railStart() {
        return getPaddingLeft() + (progressMode ? 0 : dp(5));
    }

    private float railEnd() {
        return Math.max(railStart(), getWidth() - getPaddingRight() - (progressMode ? 0 : dp(5)));
    }

    private float railHeight() {
        if (progressMode) return progressTrackAtTop ? dp(isTracking() ? 1.5f : 1) : getHeight() * .64f;
        return Math.max(getHeight() * .62f, getHeight() - getPaddingBottom() - dp(20));
    }

    private void adjustFromPosition(float x) {
        float start = railStart();
        float length = railEnd() - start;
        if (length > 0) setUserValue(minimum() + (x - start) * range() / length);
    }

    @Override
    void onTouchBegin(float x, float y, long eventTime) {
        touchX = x;
        touchY = y;
        sliding = progressMode;
        if (sliding) {
            requestGestureCapture();
            adjustFromPosition(x);
        }
    }

    @Override
    void onTouchMove(float x, float y, long eventTime) {
        float travel = Math.abs(x - touchX);
        if (!sliding && travel > touchSlop() && travel >= Math.abs(y - touchY)) {
            sliding = true;
            requestGestureCapture();
        }
        if (sliding) adjustFromPosition(x);
    }

    @Override
    void onTouchFinish(float x, float y, long eventTime) {
        float horizontal = Math.abs(x - touchX);
        float vertical = Math.abs(y - touchY);
        if (sliding || horizontal >= vertical || Math.hypot(horizontal, vertical) <= touchSlop()) {
            adjustFromPosition(x);
            if (!sliding) performClick();
        }
    }
}
