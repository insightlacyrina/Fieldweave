package com.fieldweave.android;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.Dialog;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.fieldweave.android.playback.PlaybackMonitor;
import com.fieldweave.android.playback.PlayerLink;

import java.util.Locale;
import java.util.function.IntConsumer;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
import static com.fieldweave.android.StudioStyle.*;

final class MonitorPanel {
    private final Activity activity;
    private final StudioStyle ui;
    private TextView output;
    private TextView levels;
    private TextView signal;
    private Dialog details;
    private int selected;

    MonitorPanel(Activity activity) {
        this.activity = activity;
        ui = new StudioStyle(activity);
    }

    Dialog show(boolean phone, PlayerLink link, IntConsumer start, Runnable stop) {
        LinearLayout body = ui.column();
        body.setPadding(ui.dp(16), ui.dp(14), ui.dp(16), ui.dp(14));
        PlaybackMonitor stream = LiveAudioService.current();
        if (stream == null) {
            selected = PlaybackMonitor.DEFAULT_ROUTE;
            if (link != null) {
                body.addView(ui.data(link.packageName(), 12, HIGH), row(12));
                paragraph(body, R.string.link_description, SECTION);
                paragraph(body, R.string.link_warning, ERROR);
            } else {
                paragraph(body, R.string.live_intro, SECTION);
                paragraph(body, R.string.live_warning, ERROR);
                body.addView(ui.section(activity.getString(R.string.live_route_title)), row(6));
                LinearLayout choices = ui.column();
                addOutput(choices, selected, activity.getString(R.string.live_default));
                AudioManager manager = activity.getSystemService(AudioManager.class);
                for (AudioDeviceInfo device : manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                    if (PlaybackMonitor.isExternal(device)) {
                        addOutput(choices, device.getId(), name(device));
                    }
                }
                body.addView(choices, row(9));
                if (choices.getChildCount() > 1) paragraph(body, R.string.live_selected, MUTED);
                if ("samsung".equalsIgnoreCase(Build.MANUFACTURER)) paragraph(body, R.string.live_samsung, HIGH);
                paragraph(body, R.string.link_hint, MID);
            }
            paragraph(body, R.string.live_privacy, MUTED);
            return StudioDialog.show(activity, link == null ? R.string.live_title : R.string.link_title,
                    body, phone, true,
                    new StudioDialog.Action(R.string.cancel, false, null),
                    new StudioDialog.Action(R.string.live_start, true, () -> start.accept(selected)));
        }
        body.addView(ui.section(activity.getString(R.string.live_actual)), row(7));
        output = ui.data("", 12, HIGH);
        signal = ui.data("", 12, MID);
        levels = ui.data("", 11, SECTION);
        body.addView(output, row(14));
        body.addView(signal, row(6));
        body.addView(levels, row(12));
        if (!stream.hasSignal()) paragraph(body, R.string.live_silence_hint, MUTED);
        if (stream.link == null) paragraph(body, R.string.live_warning, ERROR);
        else {
            body.addView(ui.data(stream.link.packageName(), 12, HIGH), row(7));
            paragraph(body, R.string.link_warning, ERROR);
        }
        details = StudioDialog.show(activity, stream.link == null ? R.string.live_title : R.string.link_title,
                body, phone, true,
                new StudioDialog.Action(R.string.done, false, null),
                new StudioDialog.Action(R.string.live_stop, true, stop));
        details.setOnDismissListener(dialog -> details = null);
        update(stream);
        return details;
    }

    private void addOutput(LinearLayout choices, int id, String text) {
        Button button = ui.button(text, SECTION, SURFACE, LINE);
        button.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        button.setTextSize(11);
        button.setMinHeight(ui.dp(39));
        ui.select(button, selected == id);
        button.setOnClickListener(v -> {
            selected = id;
            for (int i = 0; i < choices.getChildCount(); i++) {
                Button option = (Button) choices.getChildAt(i);
                ui.select(option, option == v);
            }
        });
        choices.addView(button, row(1));
    }

    private void paragraph(LinearLayout body, int text, int color) {
        TextView label = ui.text(activity.getString(text), 12, color);
        label.setLineSpacing(ui.dp(2), 1);
        body.addView(label, row(10));
    }

    private LinearLayout.LayoutParams row(int margin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
        lp.bottomMargin = ui.dp(margin);
        return lp;
    }

    void update(PlaybackMonitor stream) {
        if (details == null || !details.isShowing()) return;
        if (stream == null) {
            details.dismiss();
            return;
        }
        PlayerInstrument.set(output, name(stream.routedDevice));
        PlayerInstrument.set(signal, activity.getString(stream.hasSignal() ? R.string.live_signal : R.string.live_wait));
        PlayerInstrument.set(levels, activity.getString(R.string.live_levels, db(stream.peakLeft), db(stream.peakRight)));
    }

    private static String db(float peak) {
        return peak < .00001f ? "−∞" : String.format(Locale.getDefault(), "%.1f", 20 * Math.log10(peak));
    }

    @SuppressLint("SwitchIntDef") // Unrecognized device types use the generic output label.
    String name(AudioDeviceInfo device) {
        if (device == null) return activity.getString(R.string.live_connecting);
        int kind = switch (device.getType()) {
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE -> R.string.live_speaker;
            case AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> R.string.live_wired;
            case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET,
                    AudioDeviceInfo.TYPE_BLE_SPEAKER -> R.string.live_bluetooth;
            case AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_ACCESSORY,
                    AudioDeviceInfo.TYPE_USB_HEADSET -> R.string.live_usb;
            default -> R.string.live_external;
        };
        String label = activity.getString(kind);
        CharSequence model = device.getProductName();
        return kind == R.string.live_speaker || model == null || model.length() == 0 ? label
                : activity.getString(R.string.live_device, label, model);
    }
}
