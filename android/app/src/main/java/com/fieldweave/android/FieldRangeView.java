package com.fieldweave.android;

import android.content.Context;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewParent;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.Objects;
import java.util.function.DoubleFunction;

abstract class FieldRangeView extends View {
    @FunctionalInterface
    interface OnValueChangeListener {
        void onValueChanged(FieldRangeView view, double value);
    }

    @FunctionalInterface
    interface OnInteractionListener {
        void onInteractionChanged(FieldRangeView view, boolean tracking);
    }

    static final Typeface MONO = Typeface.create("monospace", Typeface.NORMAL);
    static final int CAPTION = 0xbfffffff;

    final int color;
    final String label;
    final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final DoubleFunction<String> formatter;
    private final float touchSlop;
    private double minimum;
    private double maximum;
    private double value;
    private double step;
    private String readout;
    private OnValueChangeListener valueListener;
    private OnInteractionListener interactionListener;
    private int touchPointer = MotionEvent.INVALID_POINTER_ID;
    private boolean tracking;
    private boolean changed;

    FieldRangeView(Context context, String label, double minimum, double maximum, double initial,
                   int color, DoubleFunction<String> formatter) {
        super(context);
        this.label = Objects.requireNonNull(label);
        this.formatter = Objects.requireNonNull(formatter);
        this.color = color;
        validateRange(minimum, maximum);
        this.minimum = minimum;
        this.maximum = maximum;
        value = clamp(initial);
        readout = formatValue(value);
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        setFocusable(true);
        setClickable(true);
        setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        setContentDescription(label);
    }

    public final void setValue(double value) {
        updateValue(value, false);
    }

    public final double getValue() {
        return value;
    }

    public final void setRange(double minimum, double maximum) {
        validateRange(minimum, maximum);
        this.minimum = minimum;
        this.maximum = maximum;
        setValue(value);
        invalidate();
    }

    public final void setStep(double step) {
        if (!Double.isFinite(step) || step < 0) throw new IllegalArgumentException("Invalid control step");
        this.step = step;
    }

    public final boolean isTracking() {
        return tracking;
    }

    public final void setOnValueChangeListener(OnValueChangeListener listener) {
        valueListener = listener;
    }

    public final void setOnInteractionListener(OnInteractionListener listener) {
        interactionListener = listener;
    }

    final double minimum() {
        return minimum;
    }

    final double range() {
        return maximum - minimum;
    }

    final float fraction() {
        return (float) ((value - minimum) / range());
    }

    final double clamp(double input) {
        return Double.isNaN(input) ? minimum : Math.max(minimum, Math.min(maximum, input));
    }

    final String readout() {
        return readout;
    }

    final String formatValue(double value) {
        return formatter.apply(value);
    }

    final float dp(float dp) {
        return dp * getResources().getDisplayMetrics().density;
    }

    final float sp(float sp) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp,
                getResources().getDisplayMetrics());
    }

    final float touchSlop() {
        return touchSlop;
    }

    final void requestGestureCapture() {
        ViewParent parent = getParent();
        if (parent != null) parent.requestDisallowInterceptTouchEvent(true);
    }

    final void setUserValue(double value) {
        updateValue(value, true);
    }

    private void updateValue(double next, boolean userInput) {
        double bounded = clamp(next);
        if (userInput && step > 0 && bounded > minimum && bounded < maximum) {
            bounded = clamp(minimum + Math.round((bounded - minimum) / step) * step);
        }
        if (value == bounded) return;
        value = bounded;
        readout = formatValue(value);
        invalidate();
        if (userInput) {
            changed = true;
            if (valueListener != null) valueListener.onValueChanged(this, value);
        }
    }

    @Override
    public final boolean onTouchEvent(MotionEvent event) {
        if (!isEnabled()) return false;
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                if (!canStartTouch(event.getX(), event.getY())) return false;
                touchPointer = event.getPointerId(0);
                beginTracking();
                onTouchBegin(event.getX(), event.getY(), event.getEventTime());
                return true;
            case MotionEvent.ACTION_MOVE:
                int index = event.findPointerIndex(touchPointer);
                if (index != -1) onTouchMove(event.getX(index), event.getY(index), event.getEventTime());
                return tracking;
            case MotionEvent.ACTION_UP:
                finishTouch(event, event.getActionIndex());
                return true;
            case MotionEvent.ACTION_POINTER_UP:
                if (event.getPointerId(event.getActionIndex()) == touchPointer) {
                    finishTouch(event, event.getActionIndex());
                }
                return true;
            case MotionEvent.ACTION_CANCEL:
                if (tracking) onTouchCancel();
                endTracking();
                return true;
            default:
                return tracking;
        }
    }

    private void finishTouch(MotionEvent event, int index) {
        if (!tracking) return;
        onTouchFinish(event.getX(index), event.getY(index), event.getEventTime());
        endTracking();
    }

    private void beginTracking() {
        if (tracking) return;
        tracking = true;
        changed = false;
        setPressed(true);
        invalidate();
        if (interactionListener != null) interactionListener.onInteractionChanged(this, true);
    }

    private void endTracking() {
        if (!tracking) return;
        tracking = false;
        touchPointer = MotionEvent.INVALID_POINTER_ID;
        setPressed(false);
        invalidate();
        if (changed) sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
        if (interactionListener != null) interactionListener.onInteractionChanged(this, false);
    }

    @Override
    public final boolean performClick() {
        super.performClick();
        return true;
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (isEnabled() && event.hasNoModifiers()) {
            int direction = direction(keyCode);
            if (direction != 0) {
                if (value == (direction < 0 ? minimum : maximum)) return super.onKeyDown(keyCode, event);
                return adjust(value + direction * accessibilityStep());
            }
        }
        return super.onKeyDown(keyCode, event);
    }

    int direction(int keyCode) {
        if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) return -1;
        if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) return 1;
        return 0;
    }

    @Override
    public final CharSequence getAccessibilityClassName() {
        return "android.widget.SeekBar";
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
        super.onInitializeAccessibilityNodeInfo(info);
        int type = AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_FLOAT;
        if (Build.VERSION.SDK_INT >= 30) {
            info.setRangeInfo(new AccessibilityNodeInfo.RangeInfo(type,
                    (float) minimum, (float) maximum, (float) value));
            info.setStateDescription(readout);
        } else {
            info.setRangeInfo(AccessibilityNodeInfo.RangeInfo.obtain(type,
                    (float) minimum, (float) maximum, (float) value));
            info.setText(readout);
        }
        info.setClickable(false);
        info.removeAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK);
        if (!isEnabled()) return;
        info.setScrollable(true);
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS);
        if (value < maximum) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD);
        if (value > minimum) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD);
    }

    @Override
    public boolean performAccessibilityAction(int action, Bundle arguments) {
        if (isEnabled()) {
            if (action == AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.getId()
                    && arguments != null
                    && arguments.containsKey(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE)) {
                return adjust(arguments.getFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE));
            }
            if (action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD && value < maximum) {
                return adjust(value + accessibilityStep());
            }
            if (action == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD && value > minimum) {
                return adjust(value - accessibilityStep());
            }
        }
        return super.performAccessibilityAction(action, arguments);
    }

    private boolean adjust(double newValue) {
        beginTracking();
        setUserValue(newValue);
        endTracking();
        return true;
    }

    double accessibilityStep() {
        return step > 0 ? step : range() / 100;
    }

    boolean canStartTouch(float x, float y) {
        return true;
    }

    abstract void onTouchBegin(float x, float y, long eventTime);

    abstract void onTouchMove(float x, float y, long eventTime);

    abstract void onTouchFinish(float x, float y, long eventTime);

    void onTouchCancel() {}

    static int withAlpha(int color, int alpha) {
        return (color & 0x00ffffff) | ((alpha & 0xff) << 24);
    }

    final int semanticColor() {
        return isEnabled() ? color : withAlpha(color, 96);
    }

    final boolean showFocus() {
        return isFocused() && !isInTouchMode();
    }

    private static void validateRange(double minimum, double maximum) {
        if (!Double.isFinite(minimum) || !Double.isFinite(maximum) || minimum >= maximum) {
            throw new IllegalArgumentException("Invalid control range");
        }
    }
}
