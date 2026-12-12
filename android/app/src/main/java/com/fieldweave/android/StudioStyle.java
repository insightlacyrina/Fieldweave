package com.fieldweave.android;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.Locale;

final class StudioStyle {
    static final int BACKGROUND = 0xff060a0f;
    static final int PANEL = 0xb30b1015;
    static final int SURFACE = 0xff0b1015;
    static final int SURFACE_RAISED = 0xff121a22;
    static final int LINE = 0x1affffff;
    static final int TEXT = 0xebffffff;
    static final int SECTION = 0xbfffffff;
    static final int MUTED = 0x99ffffff;
    static final int LOW = 0xffff783b;
    static final int MID = 0xff87dba6;
    static final int HIGH = 0xff59b2ff;
    static final int CENTER = 0xffb894fa;
    static final int ERROR = 0xffff9f43;
    static final Typeface MONO = Typeface.create("monospace", Typeface.NORMAL);

    private final Context context;

    StudioStyle(Context context) {
        this.context = context;
    }

    int dp(float value) {
        return Math.round(context.getResources().getDisplayMetrics().density * value);
    }

    LinearLayout column() {
        LinearLayout view = new LinearLayout(context);
        view.setOrientation(LinearLayout.VERTICAL);
        return view;
    }

    LinearLayout row() {
        LinearLayout view = new LinearLayout(context);
        view.setOrientation(LinearLayout.HORIZONTAL);
        view.setBaselineAligned(false);
        return view;
    }

    TextView text(CharSequence value, float size, int color) {
        TextView view = new TextView(context);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setIncludeFontPadding(false);
        return view;
    }

    TextView title(CharSequence value, float size) {
        TextView view = text(value, size, TEXT);
        view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return view;
    }

    TextView data(CharSequence value, float size, int color) {
        TextView view = text(value, size, color);
        view.setTypeface(MONO);
        view.setFontFeatureSettings("tnum");
        return view;
    }

    TextView section(CharSequence value) {
        TextView view = data(value.toString().toUpperCase(Locale.getDefault()), 10, SECTION);
        view.setLetterSpacing(.14f);
        return view;
    }

    Button button(CharSequence title, int color, int background, int stroke) {
        Button view = new Button(context, null, android.R.attr.borderlessButtonStyle);
        view.setText(title);
        view.setAllCaps(false);
        view.setIncludeFontPadding(false);
        view.setTypeface(MONO);
        view.setFontFeatureSettings("tnum");
        view.setTextSize(10);
        view.setTextColor(color);
        view.setGravity(Gravity.CENTER);
        view.setMinWidth(0);
        view.setMinimumWidth(0);
        view.setMinHeight(dp(32));
        view.setMinimumHeight(dp(32));
        view.setPadding(dp(8), dp(3), dp(8), dp(3));
        view.setBackground(touchSurface(background, 6, stroke));
        return view;
    }

    void select(Button view, boolean selected) {
        if (view == null) return;
        int label = selected ? TEXT : MUTED;
        if (view.isSelected() == selected && view.getCurrentTextColor() == label) return;
        view.setSelected(selected);
        view.setTextColor(label);
        view.setBackground(touchSurface(selected ? SURFACE_RAISED : Color.TRANSPARENT, 6,
                selected ? LINE : Color.TRANSPARENT));
    }

    GradientDrawable surface(int fill, float radius, int stroke) {
        return surface(fill, radius, stroke, 1);
    }

    GradientDrawable surface(int fill, float radius, int stroke, int strokeWidthPx) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(fill);
        shape.setCornerRadius(dp(radius));
        if (stroke != Color.TRANSPARENT) shape.setStroke(strokeWidthPx, stroke);
        return shape;
    }

    RippleDrawable touchSurface(int fill, float radius, int stroke) {
        return touchSurface(fill, radius, stroke, 1);
    }

    RippleDrawable touchSurface(int fill, float radius, int stroke, int strokeWidthPx) {
        return new RippleDrawable(ColorStateList.valueOf(0x2359b2ff),
                surface(fill, radius, stroke, strokeWidthPx),
                surface(Color.WHITE, radius, Color.TRANSPARENT));
    }

    View separator() {
        View view = new View(context);
        view.setBackgroundColor(LINE);
        view.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return view;
    }

    void ellipsize(TextView view) {
        view.setMaxLines(1);
        view.setEllipsize(TextUtils.TruncateAt.END);
    }
}
