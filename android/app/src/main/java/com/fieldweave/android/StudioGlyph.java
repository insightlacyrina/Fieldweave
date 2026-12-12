package com.fieldweave.android;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;

import static com.fieldweave.android.StudioStyle.HIGH;
import static com.fieldweave.android.StudioStyle.MID;
import static com.fieldweave.android.StudioStyle.MUTED;

@SuppressLint("ViewConstructor")
final class StudioGlyph extends View {
    static final int SETTINGS = 1;
    static final int FOLDER = 2;
    static final int RADIO = 3;
    static final int PLAY = 4;
    static final int PAUSE = 5;
    static final int MONITOR = 6;
    static final int STOP = 7;
    private final Paint pen = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private int shape;
    private final int color;

    StudioGlyph(Context context, int shape, int color) {
        super(context);
        this.shape = shape;
        this.color = color;
    }

    void setShape(int shape) {
        if (this.shape == shape) return;
        this.shape = shape;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        canvas.save();
        canvas.translate(getWidth() / 2f, getHeight() / 2f);
        float scale = getResources().getDisplayMetrics().density;
        canvas.scale(scale, scale);
        pen.setColor(isEnabled() ? color : MUTED);
        pen.setStrokeWidth(1.4f);
        pen.setStrokeCap(Paint.Cap.ROUND);
        pen.setStrokeJoin(Paint.Join.ROUND);
        pen.setStyle(Paint.Style.STROKE);
        path.rewind();
        switch (shape) {
            case SETTINGS -> {
                for (int index = 0; index < 3; index++) {
                    float y = (index - 1) * 6;
                    float x = index == 1 ? 4 : -3;
                    canvas.drawLine(-9, y, x - 2, y, pen);
                    canvas.drawLine(x + 2, y, 9, y, pen);
                    canvas.drawCircle(x, y, 2, pen);
                }
            }
            case FOLDER -> {
                path.moveTo(-9, 6);
                path.lineTo(-9, -6);
                path.lineTo(-2, -6);
                path.lineTo(0, -3);
                path.lineTo(9, -3);
                path.lineTo(9, 6);
                path.close();
                canvas.drawPath(path, pen);
            }
            case RADIO -> {
                pen.setColor(isSelected() ? HIGH : MUTED);
                canvas.drawCircle(0, 0, 4.2f, pen);
                if (isSelected()) {
                    pen.setStyle(Paint.Style.FILL);
                    canvas.drawCircle(0, 0, 2, pen);
                }
            }
            case MONITOR -> {
                pen.setColor(isSelected() ? MID : HIGH);
                pen.setStrokeWidth(1.8f);
                canvas.drawLine(-8, -1.5f, -8, 1.5f, pen);
                canvas.drawLine(-4, -5, -4, 5, pen);
                canvas.drawLine(0, -8, 0, 8, pen);
                canvas.drawLine(4, -4, 4, 4, pen);
                canvas.drawLine(8, -1.5f, 8, 1.5f, pen);
            }
            case STOP -> {
                pen.setStyle(Paint.Style.FILL);
                canvas.drawRoundRect(-5, -5, 5, 5, 1, 1, pen);
            }
            case PLAY -> {
                path.moveTo(-4, -6.3f);
                path.lineTo(6, 0);
                path.lineTo(-4, 6.3f);
                path.close();
                pen.setStyle(Paint.Style.FILL);
                canvas.drawPath(path, pen);
            }
            case PAUSE -> {
                pen.setStrokeWidth(2.8f);
                canvas.drawLine(-2.8f, -5.7f, -2.8f, 5.7f, pen);
                canvas.drawLine(2.8f, -5.7f, 2.8f, 5.7f, pen);
            }
            default -> throw new IllegalStateException("Unknown glyph");
        }
        canvas.restore();
    }

    @Override
    public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
        super.onInitializeAccessibilityNodeInfo(info);
        if (isClickable()) info.setClassName("android.widget.Button");
    }
}
