package com.fieldweave.android;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewParent;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityNodeProvider;
import android.widget.SeekBar;

import com.fieldweave.android.dsp.SpatialDsp;

import java.util.Locale;

@android.annotation.SuppressLint("ViewConstructor")
final class FrequencyPlotView extends View {
    @FunctionalInterface
    interface Listener {
        void onAnchorsCommitted(double[] frequenciesHz, double[] widths);
    }

    private static final int TARGET_COLOR = 0xff59b2ff;
    private static final int ACTUAL_COLOR = 0xff87dba6;
    private static final int AXIS_COLOR = 0xff9aa7b2;
    private static final int ANCHOR_COUNT = 5;
    private static final int FIRST_NODE = 1;
    private static final int LOWER_FREQUENCY_ACTION = 0x01030001;
    private static final int RAISE_FREQUENCY_ACTION = 0x01030002;
    private static final double MIN_HZ = 20;
    private static final double MAX_HZ = 20000;
    private static final double LOG_RANGE = Math.log(MAX_HZ / MIN_HZ);
    private static final double ANCHOR_GAP = 1.0001;
    private static final int[] FREQUENCY_TICKS = {20, 100, 250, 1000, 6000, 20000};
    private static final String[] FREQUENCY_LABELS = {"20", "100", "250", "1k", "6k", "20k"};
    private static final String[] WIDTH_LABELS = {"0%", "50%", "100%", "150%", "200%"};

    private final Listener listener;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final RectF graph = new RectF();
    private final DashPathEffect dashes;
    private final AccessibilityManager accessibilityManager;
    private final AccessibilityNodeProvider nodeProvider = new AnchorProvider();
    private SpatialDsp.WidthCurve anchors = new SpatialDsp.WidthCurve(
            SpatialDsp.defaultWidthFrequencies(), new double[]{1, 1, 1, 1, 1});
    private final SpatialDsp.WidthCurve neutral = anchors;
    private SpatialDsp.WidthCurve draft;
    private SpatialDsp.WidthResponse response;
    private boolean editingEnabled = true;
    private float bottomOverlayInset;
    private int active = -1;
    private int pointer = -1;
    private int focusedAnchor = 2;
    private int accessibilityFocus = -1;
    private int hoveredAnchor = -1;
    private float initialX;
    private float initialY;

    FrequencyPlotView(Context context, Listener listener) {
        super(context);
        this.listener = listener;
        dashes = new DashPathEffect(new float[]{dp(4), dp(4)}, 0);
        accessibilityManager = context.getSystemService(AccessibilityManager.class);
        paint.setTypeface(StudioStyle.MONO);
        paint.setFontFeatureSettings("tnum");
        setFocusable(true);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
        setContentDescription(context.getString(R.string.response_description));
    }

    void setAnchors(double[] frequenciesHz, double[] widths) {
        SpatialDsp.WidthCurve next = new SpatialDsp.WidthCurve(frequenciesHz, widths);
        if (anchors.equals(next)) return;
        endDrag(false);
        anchors = next;
        invalidate();
        sendAccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED);
    }

    void setResponse(SpatialDsp.WidthResponse response) {
        if (this.response == response) return;
        this.response = response;
        invalidate();
    }

    void setEditingEnabled(boolean enabled) {
        if (editingEnabled == enabled) return;
        editingEnabled = enabled;
        if (!enabled) endDrag(false);
        invalidate();
        sendAccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED);
    }

    void setBottomOverlayInset(float dpInset) {
        float inset = dp(dpInset);
        if (bottomOverlayInset == inset) return;
        bottomOverlayInset = inset;
        updateGraph();
        invalidate();
    }

    @Override
    protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        super.onSizeChanged(width, height, oldWidth, oldHeight);
        updateGraph();
    }

    private void updateGraph() {
        graph.set(getPaddingLeft() + dp(44), getPaddingTop() + dp(36),
                getWidth() - getPaddingRight() - dp(19),
                getHeight() - getPaddingBottom() - bottomOverlayInset - dp(48));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (graph.width() <= 0 || graph.height() <= 0) return;
        drawHeading(canvas);
        drawGrid(canvas);
        SpatialDsp.WidthCurve shown = shownAnchors();
        canvas.save();
        canvas.clipRect(graph.left - dp(1), graph.top - dp(1),
                graph.right + dp(1), graph.bottom + dp(1));
        if (response != null) {
            drawLine(canvas, ACTUAL_COLOR, dp(2), Math.min(MAX_HZ, response.maxFrequencyHz()), false,
                    response::magnitudeAt);
        }
        drawLine(canvas, TARGET_COLOR, dp(1), MAX_HZ, true, shown::at);
        canvas.restore();
        drawAnchors(canvas, shown);
        drawLegend(canvas);
        if (active >= 0) drawValueBubble(canvas, shown, active);
    }

    private void drawHeading(Canvas canvas) {
        String heading = getContext().getString(R.string.frequency_title).toUpperCase(locale());
        float x = getPaddingLeft() + dp(13);
        float baseline = getPaddingTop() + dp(21);
        configureText(10, 0xbfffffff, Paint.Align.LEFT);
        if (heading.chars().allMatch(character -> character < 128)) {
            for (int i = 0; i < heading.length(); i++) {
                String glyph = heading.substring(i, i + 1);
                canvas.drawText(glyph, x, baseline, paint);
                x += paint.measureText(glyph) + dp(1.15f);
            }
        } else {
            canvas.drawText(heading, x, baseline, paint);
        }
    }

    private void drawGrid(Canvas canvas) {
        for (int i = 0; i < FREQUENCY_TICKS.length; i++) {
            float x = xAt(FREQUENCY_TICKS[i]);
            configureStroke(0x12ffffff, 1);
            canvas.drawLine(x, graph.top, x, graph.bottom, paint);
            configureText(9, AXIS_COLOR, i == FREQUENCY_TICKS.length - 1 ? Paint.Align.RIGHT : Paint.Align.CENTER);
            canvas.drawText(FREQUENCY_LABELS[i], x, graph.bottom + dp(15), paint);
        }
        for (int i = 0; i < WIDTH_LABELS.length; i++) {
            float y = yAt(i / 2.0);
            configureStroke(i == 2 ? 0x39ffffff : 0x12ffffff, 1);
            canvas.drawLine(graph.left, y, graph.right, y, paint);
            configureText(9, i == 2 ? 0xddffffff : AXIS_COLOR, Paint.Align.RIGHT);
            canvas.drawText(WIDTH_LABELS[i], graph.left - dp(8), y + dp(3), paint);
        }
    }

    private void drawLine(Canvas canvas, int color, float width, double lastFrequency, boolean dashed,
                          java.util.function.DoubleUnaryOperator responseAtFrequency) {
        path.rewind();
        double range = Math.log(lastFrequency / MIN_HZ);
        for (int i = 0; i < 250; i++) {
            double frequency = MIN_HZ * Math.exp(range * i / 249);
            float x = xAt(frequency);
            float y = yAt(responseAtFrequency.applyAsDouble(frequency));
            if (i == 0) path.moveTo(x, y);
            else path.lineTo(x, y);
        }
        configureStroke(color, width);
        paint.setPathEffect(dashed ? dashes : null);
        canvas.drawPath(path, paint);
        paint.setPathEffect(null);
    }

    private void drawAnchors(Canvas canvas, SpatialDsp.WidthCurve curve) {
        double[] frequencies = curve.frequenciesHz();
        double[] widths = curve.widths();
        for (int i = 0; i < ANCHOR_COUNT; i++) {
            float x = xAt(frequencies[i]);
            float y = yAt(widths[i]);
            boolean focused = active == i || accessibilityFocus == i || isFocused() && focusedAnchor == i;
            configureStroke(focused ? TARGET_COLOR : 0x5659b2ff, dp(1));
            canvas.drawCircle(x, y, dp(focused ? 9 : 8), paint);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(editingEnabled ? TARGET_COLOR : 0x8859b2ff);
            canvas.drawCircle(x, y, dp(4.5f), paint);
        }
    }

    private void drawLegend(Canvas canvas) {
        float y = graph.bottom + dp(34);
        float x = graph.left;
        x = drawKey(canvas, x, y, TARGET_COLOR, R.string.frequency_target, true);
        int actualLabel = response == null ? R.string.frequency_pending : R.string.frequency_actual;
        drawKey(canvas, x + dp(16), y, ACTUAL_COLOR, actualLabel, false);
    }

    private float drawKey(Canvas canvas, float x, float y, int color, int label, boolean dashed) {
        configureStroke(color, dp(dashed ? 1 : 2));
        paint.setPathEffect(dashed ? dashes : null);
        canvas.drawLine(x, y - dp(3), x + dp(16), y - dp(3), paint);
        paint.setPathEffect(null);
        configureText(9, color, Paint.Align.LEFT);
        String text = getContext().getString(label);
        float labelX = x + dp(20);
        canvas.drawText(text, labelX, y, paint);
        return labelX + paint.measureText(text);
    }

    private void drawValueBubble(Canvas canvas, SpatialDsp.WidthCurve curve, int index) {
        String label = anchorText(curve, index);
        configureText(10, TARGET_COLOR, Paint.Align.LEFT);
        float w = paint.measureText(label) + dp(16);
        float x = Math.max(dp(5), Math.min(getWidth() - w - dp(5),
                xAt(curve.frequenciesHz()[index]) - w / 2));
        float bottom = Math.max(dp(26), yAt(curve.widths()[index]) - dp(18));
        float top = bottom - dp(23);
        paint.setColor(0xff121a22);
        canvas.drawRoundRect(x, top, x + w, bottom, dp(6), dp(6), paint);
        configureStroke(0x9959b2ff, 1);
        canvas.drawRoundRect(x, top, x + w, bottom, dp(6), dp(6), paint);
        configureText(10, TARGET_COLOR, Paint.Align.LEFT);
        canvas.drawText(label, x + dp(8), top + dp(15), paint);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (!editingEnabled || graph.isEmpty()) return false;
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN -> {
                float x = event.getX();
                float y = event.getY();
                if (!withinGraph(x, y)) return false;
                active = closestAnchor(x);
                focusedAnchor = active;
                draft = anchors;
                pointer = event.getPointerId(0);
                initialX = x;
                initialY = y;
                ViewParent parent = getParent();
                if (parent != null) parent.requestDisallowInterceptTouchEvent(true);
                invalidate();
                return true;
            }
            case MotionEvent.ACTION_MOVE -> {
                int index = event.findPointerIndex(pointer);
                if (active >= 0 && index >= 0) moveAnchor(event.getX(index), event.getY(index));
            }
            case MotionEvent.ACTION_UP -> {
                int index = event.findPointerIndex(pointer);
                if (active >= 0 && index >= 0) moveAnchor(event.getX(index), event.getY(index));
                endDrag(true);
                performClick();
            }
            case MotionEvent.ACTION_POINTER_UP -> {
                if (active >= 0 && event.getPointerId(event.getActionIndex()) == pointer) endDrag(false);
            }
            case MotionEvent.ACTION_CANCEL -> endDrag(false);
            default -> {}
        }
        return true;
    }

    @Override
    public boolean performClick() {
        super.performClick();
        return true;
    }

    @Override
    protected void onDetachedFromWindow() {
        endDrag(false);
        super.onDetachedFromWindow();
    }

    private void moveAnchor(float x, float y) {
        if (x == initialX && y == initialY) {
            draft = anchors;
        } else {
            double[] frequencies = anchors.frequenciesHz();
            double[] widths = anchors.widths();
            double frequency = frequencies[active] * Math.exp(LOG_RANGE * (x - initialX) / graph.width());
            double width = widths[active] - 2 * (y - initialY) / graph.height();
            draft = revisedAnchor(anchors, active, frequency, width);
        }
        invalidate();
    }

    private void endDrag(boolean commit) {
        if (active < 0) return;
        SpatialDsp.WidthCurve selection = draft;
        active = -1;
        pointer = -1;
        draft = null;
        ViewParent parent = getParent();
        if (parent != null) parent.requestDisallowInterceptTouchEvent(false);
        if (commit) commit(selection);
        invalidate();
    }

    private void commit(SpatialDsp.WidthCurve curve) {
        if (curve == null || anchors.equals(curve)) return;
        anchors = curve;
        listener.onAnchorsCommitted(anchors.frequenciesHz(), anchors.widths());
        invalidate();
        sendAccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED);
    }

    private static SpatialDsp.WidthCurve revisedAnchor(SpatialDsp.WidthCurve source, int index,
                                                        double frequency, double width) {
        double[] frequencies = source.frequenciesHz();
        double[] widths = source.widths();
        if (index > 0 && index < ANCHOR_COUNT - 1 && frequency != frequencies[index]) {
            double lower = frequencies[index - 1] * ANCHOR_GAP;
            double upper = frequencies[index + 1] / ANCHOR_GAP;
            if (lower <= upper) frequencies[index] = Math.min(upper, Math.max(lower, Math.round(frequency)));
        }
        if (width != widths[index]) {
            widths[index] = Math.max(0, Math.min(2, Math.round(width * 100) / 100.0));
        }
        return new SpatialDsp.WidthCurve(frequencies, widths);
    }

    private void adjust(int index, double frequencyMultiplier, double widthChange) {
        if (!editingEnabled) return;
        commit(revisedAnchor(anchors, index, anchors.frequenciesHz()[index] * frequencyMultiplier,
                anchors.widths()[index] + widthChange));
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (!editingEnabled) return super.onKeyDown(keyCode, event);
        switch (keyCode) {
            case KeyEvent.KEYCODE_DPAD_LEFT -> focusedAnchor = Math.max(0, focusedAnchor - 1);
            case KeyEvent.KEYCODE_DPAD_RIGHT -> focusedAnchor = Math.min(ANCHOR_COUNT - 1, focusedAnchor + 1);
            case KeyEvent.KEYCODE_DPAD_DOWN -> adjust(focusedAnchor, 1, -0.01);
            case KeyEvent.KEYCODE_DPAD_UP -> adjust(focusedAnchor, 1, 0.01);
            default -> { return super.onKeyDown(keyCode, event); }
        }
        invalidate();
        return true;
    }

    @Override
    protected boolean dispatchHoverEvent(MotionEvent event) {
        if (accessibilityManager == null || !accessibilityManager.isTouchExplorationEnabled()) {
            return super.dispatchHoverEvent(event);
        }
        int target = event.getActionMasked() != MotionEvent.ACTION_HOVER_EXIT && withinGraph(event.getX(), event.getY())
                ? closestAnchor(event.getX()) : -1;
        if (target != hoveredAnchor) {
            int previous = hoveredAnchor;
            hoveredAnchor = target;
            sendAnchorEvent(target, AccessibilityEvent.TYPE_VIEW_HOVER_ENTER);
            sendAnchorEvent(previous, AccessibilityEvent.TYPE_VIEW_HOVER_EXIT);
        }
        return target >= 0 || event.getActionMasked() == MotionEvent.ACTION_HOVER_EXIT;
    }

    @Override
    public AccessibilityNodeProvider getAccessibilityNodeProvider() {
        return nodeProvider;
    }

    @Override
    public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
        super.onInitializeAccessibilityNodeInfo(info);
        for (int i = 0; i < ANCHOR_COUNT; i++) info.addChild(this, i + FIRST_NODE);
    }

    private final class AnchorProvider extends AccessibilityNodeProvider {
        @Override
        public AccessibilityNodeInfo findFocus(int focus) {
            return focus == AccessibilityNodeInfo.FOCUS_ACCESSIBILITY && accessibilityFocus >= 0
                    ? createAccessibilityNodeInfo(accessibilityFocus + FIRST_NODE) : null;
        }

        @Override
        public AccessibilityNodeInfo createAccessibilityNodeInfo(int virtualViewId) {
            if (virtualViewId == HOST_VIEW_ID) {
                AccessibilityNodeInfo info = AccessibilityNodeInfo.obtain(FrequencyPlotView.this);
                onInitializeAccessibilityNodeInfo(info);
                return info;
            }
            int index = virtualViewId - FIRST_NODE;
            if (index < 0 || index >= ANCHOR_COUNT) return null;
            SpatialDsp.WidthCurve shown = shownAnchors();
            AccessibilityNodeInfo info = AccessibilityNodeInfo.obtain();
            info.setSource(FrequencyPlotView.this, virtualViewId);
            info.setParent(FrequencyPlotView.this);
            info.setPackageName(getContext().getPackageName());
            info.setClassName(SeekBar.class.getName());
            info.setContentDescription(anchorText(shown, index));
            info.setEnabled(editingEnabled);
            info.setFocusable(true);
            info.setAccessibilityFocused(accessibilityFocus == index);
            info.setRangeInfo(AccessibilityNodeInfo.RangeInfo.obtain(
                    AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_FLOAT, 0, 200,
                    (float) (shown.widths()[index] * 100)));
            setAnchorBounds(info, shown, index);
            info.addAction(accessibilityFocus == index
                    ? AccessibilityNodeInfo.AccessibilityAction.ACTION_CLEAR_ACCESSIBILITY_FOCUS
                    : AccessibilityNodeInfo.AccessibilityAction.ACTION_ACCESSIBILITY_FOCUS);
            if (editingEnabled) {
                info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS);
                info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD);
                info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD);
                if (index > 0 && index < ANCHOR_COUNT - 1) {
                    info.addAction(new AccessibilityNodeInfo.AccessibilityAction(
                            LOWER_FREQUENCY_ACTION, getContext().getString(R.string.frequency_lower)));
                    info.addAction(new AccessibilityNodeInfo.AccessibilityAction(
                            RAISE_FREQUENCY_ACTION, getContext().getString(R.string.frequency_raise)));
                }
            }
            return info;
        }

        @Override
        public boolean performAction(int virtualViewId, int action, Bundle arguments) {
            if (virtualViewId == HOST_VIEW_ID) {
                return FrequencyPlotView.this.performAccessibilityAction(action, arguments);
            }
            int index = virtualViewId - FIRST_NODE;
            if (index < 0 || index >= ANCHOR_COUNT) return false;
            if (action == AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS) {
                int previous = accessibilityFocus;
                accessibilityFocus = index;
                invalidate();
                sendAnchorEvent(previous, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED);
                sendAnchorEvent(index, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED);
                return true;
            }
            if (action == AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS) {
                if (accessibilityFocus != index) return false;
                accessibilityFocus = -1;
                invalidate();
                sendAnchorEvent(index, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED);
                return true;
            }
            if (!editingEnabled) return false;
            if (action == AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.getId()) {
                if (arguments == null || !arguments.containsKey(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE)) {
                    return false;
                }
                double width = arguments.getFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE) / 100.0;
                commit(revisedAnchor(anchors, index, anchors.frequenciesHz()[index], width));
                return true;
            }
            switch (action) {
                case AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> adjust(index, 1, -0.01);
                case AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> adjust(index, 1, 0.01);
                case LOWER_FREQUENCY_ACTION -> adjust(index, 1 / 1.02, 0);
                case RAISE_FREQUENCY_ACTION -> adjust(index, 1.02, 0);
                default -> { return false; }
            }
            return true;
        }
    }

    private void setAnchorBounds(AccessibilityNodeInfo info, SpatialDsp.WidthCurve curve, int index) {
        int x = Math.round(xAt(curve.frequenciesHz()[index]));
        int y = Math.round(yAt(curve.widths()[index]));
        int radius = Math.round(dp(17));
        Rect bounds = new Rect(x - radius, y - radius, x + radius, y + radius);
        info.setBoundsInParent(bounds);
        int[] location = new int[2];
        getLocationOnScreen(location);
        Rect visible = new Rect();
        info.setVisibleToUser(isShown() && getLocalVisibleRect(visible) && Rect.intersects(visible, bounds));
        bounds.offset(location[0], location[1]);
        info.setBoundsInScreen(bounds);
    }

    private void sendAnchorEvent(int index, int type) {
        ViewParent parent = getParent();
        if (index < 0 || parent == null || accessibilityManager == null || !accessibilityManager.isEnabled()) return;
        AccessibilityEvent event = AccessibilityEvent.obtain(type);
        event.setPackageName(getContext().getPackageName());
        event.setClassName(SeekBar.class.getName());
        event.setContentDescription(anchorText(shownAnchors(), index));
        event.setEnabled(editingEnabled);
        event.setSource(this, index + FIRST_NODE);
        parent.requestSendAccessibilityEvent(this, event);
    }

    private String anchorText(SpatialDsp.WidthCurve curve, int index) {
        return getContext().getString(R.string.frequency_anchor_value, index + 1,
                String.format(locale(), "%.0f", curve.frequenciesHz()[index]),
                (int) Math.round(curve.widths()[index] * 100));
    }

    private SpatialDsp.WidthCurve shownAnchors() {
        return editingEnabled ? draft == null ? anchors : draft : neutral;
    }

    private boolean withinGraph(float x, float y) {
        return x >= graph.left - dp(17) && x <= graph.right + dp(17)
                && y >= graph.top - dp(14) && y <= graph.bottom + dp(13);
    }

    private int closestAnchor(float x) {
        double[] frequencies = shownAnchors().frequenciesHz();
        int closest = 0;
        for (int i = 1; i < frequencies.length; i++) {
            if (Math.abs(xAt(frequencies[i]) - x) < Math.abs(xAt(frequencies[closest]) - x)) {
                closest = i;
            }
        }
        return closest;
    }

    private float xAt(double frequency) {
        return graph.left + (float) (graph.width() * Math.log(frequency / MIN_HZ) / LOG_RANGE);
    }

    private float yAt(double width) {
        return graph.bottom - (float) (graph.height() * width / 2);
    }

    private void configureText(float sp, int color, Paint.Align alignment) {
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(color);
        paint.setTextAlign(alignment);
        paint.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp,
                getResources().getDisplayMetrics()));
    }

    private void configureStroke(int color, float width) {
        paint.setStyle(Paint.Style.STROKE);
        paint.setColor(color);
        paint.setStrokeWidth(width);
        paint.setStrokeCap(Paint.Cap.BUTT);
    }

    private Locale locale() { return getResources().getConfiguration().getLocales().get(0); }

    private float dp(float value) {
        return value * getResources().getDisplayMetrics().density;
    }
}
