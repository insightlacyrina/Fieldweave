package com.fieldweave.android;

import android.app.Activity;
import android.app.Dialog;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
import static com.fieldweave.android.StudioStyle.*;

final class StudioDialog {
    record Action(int label, boolean primary, Runnable run) {}

    static Dialog show(Activity activity, int title, View contents, boolean bottomSheet,
                       boolean cancelable, Action... actions) {
        StudioStyle ui = new StudioStyle(activity);
        Dialog dialog = new Dialog(activity, R.style.Theme_FieldWeave_Dialog);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        FrameLayout outer = new FrameLayout(activity);
        outer.setPadding(ui.dp(bottomSheet ? 0 : 16), ui.dp(8), ui.dp(bottomSheet ? 0 : 16), 0);
        LinearLayout panel = ui.column();
        panel.setBackground(ui.surface(SURFACE, 10, LINE));
        outer.addView(panel, new FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        TextView heading = ui.section(activity.getString(title));
        heading.setPadding(ui.dp(16), ui.dp(16), ui.dp(16), ui.dp(14));
        if (android.os.Build.VERSION.SDK_INT >= 28) heading.setAccessibilityHeading(true);
        panel.addView(heading, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        panel.addView(ui.separator(), new LinearLayout.LayoutParams(MATCH_PARENT, 1));

        Configuration config = activity.getResources().getConfiguration();
        int maxHeight = ui.dp(Math.max(116, Math.min(610, config.screenHeightDp - 118)));
        ScrollView scroll = new ScrollView(activity) {
            @Override
            protected void onMeasure(int widthSpec, int heightSpec) {
                int windowLimit = MeasureSpec.getMode(heightSpec) == MeasureSpec.UNSPECIFIED
                        ? maxHeight : Math.min(maxHeight, MeasureSpec.getSize(heightSpec));
                super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(windowLimit, MeasureSpec.AT_MOST));
            }
        };
        scroll.addView(contents, new ScrollView.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        panel.addView(scroll, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        if (actions.length > 0) {
            panel.addView(ui.separator(), new LinearLayout.LayoutParams(MATCH_PARENT, 1));
            LinearLayout buttons = ui.row();
            buttons.setGravity(Gravity.END);
            buttons.setPadding(ui.dp(10), ui.dp(6), ui.dp(10), ui.dp(6));
            for (Action action : actions) {
                Button button = ui.button(activity.getString(action.label), action.primary ? HIGH : SECTION,
                        action.primary ? SURFACE_RAISED : Color.TRANSPARENT, action.primary ? LINE : Color.TRANSPARENT);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(WRAP_CONTENT, ui.dp(40));
                lp.setMarginStart(ui.dp(4));
                buttons.addView(button, lp);
                button.setOnClickListener(view -> {
                    dialog.dismiss();
                    if (action.run != null) action.run.run();
                });
            }
            panel.addView(buttons, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        }
        dialog.setContentView(outer);
        dialog.setCancelable(cancelable);
        dialog.setCanceledOnTouchOutside(cancelable);
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.setGravity(bottomSheet ? Gravity.BOTTOM : Gravity.CENTER);
            window.setDimAmount(.58f);
        }
        dialog.show();
        if (window != null) {
            int width = bottomSheet ? MATCH_PARENT : ui.dp(Math.min(520, config.screenWidthDp - 32));
            window.setLayout(width, WRAP_CONTENT);
        }
        return dialog;
    }

    private StudioDialog() {}
}
