package com.fieldweave.android;

import android.Manifest;
import android.app.Activity;
import android.app.Dialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.drawable.ColorDrawable;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.provider.Settings;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.util.Linkify;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import com.fieldweave.android.dsp.SpatialDsp;
import com.fieldweave.android.playback.AudioPlayer;
import com.fieldweave.android.playback.PlaybackMonitor;
import com.fieldweave.android.playback.PlayerLink;

import java.io.IOException;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.DoubleConsumer;
import java.util.function.DoubleFunction;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
import static com.fieldweave.android.PlayerInstrument.set;
import static com.fieldweave.android.StudioStyle.*;

public final class MainActivity extends Activity {
    private static final int PICK_AUDIO = 16;
    private static final int PICK_WAV = 17;
    private static final int SAVE_WAV = 18;
    private static final int MONITOR_PERMISSIONS = 19;
    private static final int MONITOR_CONSENT = 20;
    private static final int PREVIEW_RATE = 48000;
    private static final String PREFS = "fieldweave";

    private record Layout(int columns, int sceneHeight, boolean compactKnobs) {}
    private record RangeBinding(Param param, FieldRangeView view) {}
    private enum Metric { HEADROOM, PEAK, DELAY, WIDTH_ERROR, MATRIX_TAPS }
    private enum DisplayControl { MOTION, CONTOURS, GRID, DEPTH, GLOW, LOW, MID, HIGH }
    private enum Param {
        LOW_WIDTH(0, 2, 1, .01, LOW), MID_WIDTH(0, 2, 1, .01, MID), HIGH_WIDTH(0, 2, 1, .01, HIGH),
        PAN(-1, 1, 0, .01, CENTER), ELEVATION(-45, 45, 0, 1, CENTER),
        MID_LEVEL(-12, 6, 0, .1, CENTER), PREAMP(-60, 0, -3, .5, HIGH),
        MIX(0, .30, .12, .01, MID), DELAY(0, 2, .25, .05, MID);

        final double min, max, neutral, step;
        final int color;

        Param(double min, double max, double neutral, double step, int color) {
            this.min = min;
            this.max = max;
            this.neutral = neutral;
            this.step = step;
            this.color = color;
        }
    }

    private StudioStyle ui;
    private SharedPreferences preferences;
    private Session session;
    private SpatialDsp dsp;
    private Tuning tuning;
    private List<SpatialDsp.Preset> presets;
    private FieldSceneView.Options display;
    private final List<PresetChip> chips = new ArrayList<>();
    private final List<Button> modeButtons = new ArrayList<>();
    private final List<RangeBinding> ranges = new ArrayList<>();
    private final List<Button> recenterButtons = new ArrayList<>();
    private final EnumMap<Metric, TextView> metrics = new EnumMap<>(Metric.class);
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService previewWorker = Executors.newSingleThreadExecutor();
    private final Runnable saveTuning = () -> tuning.save(preferences);
    private final Runnable saveDisplay = this::persistDisplay;
    private final Runnable compilePreview = this::startPreviewCompile;

    private FrameLayout root;
    private Layout layout;
    private FieldSceneView scene;
    private FrequencyPlotView chart;
    private Button fieldTab;
    private Button chartTab;
    private Button trackMode;
    private Switch headroom;
    private Switch enableCrossfeed;
    private TextView crossfeedAvailability;
    private TextView status;
    private TextView format;
    private View statusLight;
    private PlayerInstrument player;
    private MonitorPanel monitorPanel;
    private int pendingOutput;
    private PlayerLink link;
    private final Runnable liveMeter = this::refreshMonitor;
    private SpatialDsp.Kernel previewKernel;
    private SpatialDsp.Kernel shownKernel;
    private boolean previewPending;
    private boolean previewFailed;
    private long previewGeneration;
    private boolean curveSelected;
    private boolean centerExpanded;
    private boolean outputExpanded;
    private boolean refreshing;
    private boolean resumed;
    private PopupWindow popup;
    private Dialog sheet;
    private Dialog exportDialog;
    private ProgressBar exportProgress;
    private WavExport.Status exportDialogStatus;

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        ui = new StudioStyle(this);
        if (Build.VERSION.SDK_INT >= 29) monitorPanel = new MonitorPanel(this);
        preferences = getSharedPreferences(PREFS, MODE_PRIVATE);
        try {
            dsp = new SpatialDsp(getAssets());
        } catch (IOException ex) {
            Log.e("FieldWeave", "Cannot read bundled HRTF catalog", ex);
            TextView error = ui.title(getString(R.string.preset_error), 16);
            error.setGravity(Gravity.CENTER);
            setContentView(error);
            return;
        }
        presets = dsp.getPresets();
        tuning = new Tuning(preferences, dsp.getDefaultPresetId(), presets);
        display = new FieldSceneView.Options(
                preferences.getBoolean("motion", true), preferences.getBoolean("contours", true),
                preferences.getBoolean("grid", false), preferences.getFloat("depth", 1),
                preferences.getFloat("glow", 1), preferences.getBoolean("show_low", true),
                preferences.getBoolean("show_mid", true), preferences.getBoolean("show_high", true));
        if (state != null) {
            pendingOutput = state.getInt("monitor_output");
            curveSelected = state.getBoolean("curve");
            centerExpanded = state.getBoolean("center_expanded");
            outputExpanded = state.getBoolean("output_expanded");
        }

        session = (Session) getLastNonConfigurationInstance();
        boolean isNew = session == null;
        if (isNew) {
            session = new Session(getApplicationContext());
            session.export.restorePickerState(state);
        }
        session.activity = this;
        session.player.setSettings(tuning.settings());

        root = new FrameLayout(this);
        root.setBackgroundColor(BACKGROUND);
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            root.setOnApplyWindowInsetsListener((view, insets) -> {
                Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
                return WindowInsets.CONSUMED;
            });
        }
        root.addOnLayoutChangeListener((view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            int w = right - left - root.getPaddingLeft() - root.getPaddingRight();
            int h = bottom - top - root.getPaddingTop() - root.getPaddingBottom();
            if (w <= 0 || h <= 0) return;
            float density = getResources().getDisplayMetrics().density;
            Layout measured = layoutFor(Math.round(w / density), Math.round(h / density));
            if (!measured.equals(layout)) {
                root.post(() -> {
                    if (!isDestroyed() && !measured.equals(layout)) build(measured);
                });
            }
        });
        setContentView(root);
        var config = getResources().getConfiguration();
        build(layoutFor(config.screenWidthDp, config.screenHeightDp));
        schedulePreview();
        if (isNew) handleAudioIntent(getIntent());
        if (Build.VERSION.SDK_INT >= 29) {
            link = PlayerLink.from(this);
            if (link != null && state == null) root.post(this::showMonitor);
        }
    }

    @Override
    public Object onRetainNonConfigurationInstance() {
        return session;
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        outState.putInt("monitor_output", pendingOutput);
        outState.putBoolean("curve", curveSelected);
        outState.putBoolean("center_expanded", centerExpanded);
        outState.putBoolean("output_expanded", outputExpanded);
        if (session != null) session.export.savePickerState(outState);
        super.onSaveInstanceState(outState);
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        refreshMonitor();
        updateSceneRunning();
        refreshExport();
    }

    @Override
    protected void onPause() {
        resumed = false;
        main.removeCallbacks(liveMeter);
        updateSceneRunning();
        if (popup != null) popup.dismiss();
        super.onPause();
    }

    @Override
    protected void onStop() {
        super.onStop();
        main.removeCallbacks(saveTuning);
        main.removeCallbacks(saveDisplay);
        if (tuning != null) tuning.save(preferences);
        if (display != null) persistDisplay();
        if (session != null && !isChangingConfigurations()) session.player.pause();
    }

    @Override
    protected void onDestroy() {
        main.removeCallbacks(compilePreview);
        previewGeneration++;
        previewWorker.shutdownNow();
        dismissExportProgress();
        if (sheet != null) sheet.dismiss();
        if (session != null && session.activity == this) {
            session.activity = null;
            if (!isChangingConfigurations()) {
                session.player.close();
                session.export.close();
            }
        }
        super.onDestroy();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleAudioIntent(intent);
    }

    private void handleAudioIntent(Intent intent) {
        if (session != null && Intent.ACTION_VIEW.equals(intent.getAction())) loadAudio(intent.getData());
    }

    private static Layout layoutFor(int width, int height) {
        if (width >= 840) return new Layout(3, 0, false);
        if (width >= 600) return new Layout(2, 0, false);
        return new Layout(1, Math.min(270, Math.max(96, Math.round(height * .35f))), width < 400);
    }

    private void build(Layout next) {
        if (scene != null) scene.onPause();
        if (popup != null) popup.dismiss();
        layout = next;
        scene = null;
        shownKernel = null;
        chips.clear();
        modeButtons.clear();
        ranges.clear();
        recenterButtons.clear();
        metrics.clear();
        trackMode = null;
        enableCrossfeed = null;
        headroom = null;
        crossfeedAvailability = null;

        root.removeAllViews();
        LinearLayout page = ui.column();
        root.addView(page, new FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT));
        page.addView(header(), new LinearLayout.LayoutParams(MATCH_PARENT, ui.dp(phone() ? 48 : 52)));
        addHLine(page);

        switch (next.columns) {
            case 1 -> buildPhone(page);
            case 2 -> buildMedium(page);
            case 3 -> buildWide(page);
            default -> throw new IllegalStateException("Invalid workspace layout");
        }
        page.addView(statusBar(), new LinearLayout.LayoutParams(MATCH_PARENT, ui.dp(phone() ? 20 : 26)));
        refreshTuning();
        showSelectedView();
        refreshPlayback(session.player.getState());
    }

    private void buildPhone(LinearLayout page) {
        page.addView(stage(), new LinearLayout.LayoutParams(MATCH_PARENT, ui.dp(layout.sceneHeight)));
        addHLine(page);
        page.addView(presetStrip(), new LinearLayout.LayoutParams(MATCH_PARENT, ui.dp(46)));
        addHLine(page);

        LinearLayout controls = ui.column();
        controls.setPadding(0, 0, 0, ui.dp(7));
        controls.addView(knobDeck(), full());
        controls.addView(mobileFold(R.string.center_crossfeed, centerExpanded, expanded -> centerExpanded = expanded,
                centerAndCrossfeed()), inset(9, 4, 9, 0));
        controls.addView(mobileFold(R.string.output_fir, outputExpanded, expanded -> outputExpanded = expanded,
                outputContents()), inset(9, 5, 9, 0));
        page.addView(scroll(controls), new LinearLayout.LayoutParams(MATCH_PARENT, 0, 1));

        addHLine(page);
        player = newPlayer(true);
        page.addView(player.view, full());
        addHLine(page);
    }

    private void buildMedium(LinearLayout page) {
        LinearLayout workspace = ui.row();
        LinearLayout center = ui.column();
        center.addView(stage(), new LinearLayout.LayoutParams(MATCH_PARENT, 0, 1));
        addHLine(center);
        center.addView(knobDeck(), full());
        LinearLayout extra = widthSliders();
        addHLine(extra);
        extra.addView(centerAndCrossfeed(), full());
        center.addView(mobileFold(R.string.fine_controls, centerExpanded, expanded -> centerExpanded = expanded,
                scrollWithLimit(extra, 202)), inset(10, 2, 10, 9));
        workspace.addView(center, new LinearLayout.LayoutParams(0, MATCH_PARENT, 1));
        addVLine(workspace);

        LinearLayout right = sideRail();
        right.addView(card(R.string.hrtf, presetGrid()), cardPosition());
        right.addView(card(R.string.input_mode, modeSegments()), cardPosition());
        player = newPlayer(false);
        right.addView(card(R.string.player, player.view), cardPosition());
        right.addView(card(R.string.output_headroom, outputContents()), cardPosition());
        workspace.addView(scroll(right), new LinearLayout.LayoutParams(ui.dp(240), MATCH_PARENT));
        page.addView(workspace, new LinearLayout.LayoutParams(MATCH_PARENT, 0, 1));
        addHLine(page);
    }

    private void buildWide(LinearLayout page) {
        LinearLayout workspace = ui.row();
        LinearLayout left = sideRail();
        left.addView(card(R.string.input_mode, modeSegments()), cardPosition());
        left.addView(card(R.string.hrtf, presetGrid()), cardPosition());
        left.addView(card(R.string.frequency_width, widthSliders()), cardPosition());
        LinearLayout centerSliders = ui.column();
        centerSliders.addView(panWithReset(), full());
        left.addView(card(R.string.mid_center, centerSliders), cardPosition());
        workspace.addView(scroll(left), new LinearLayout.LayoutParams(ui.dp(240), MATCH_PARENT));
        addVLine(workspace);

        LinearLayout center = ui.column();
        center.addView(stage(), new LinearLayout.LayoutParams(MATCH_PARENT, 0, 1));
        addHLine(center);
        center.addView(knobDeck(), full());
        workspace.addView(center, new LinearLayout.LayoutParams(0, MATCH_PARENT, 1));
        addVLine(workspace);

        LinearLayout right = sideRail();
        player = newPlayer(false);
        right.addView(card(R.string.player, player.view), cardPosition());
        right.addView(card(R.string.crossfeed, crossfeedContents(true)), cardPosition());
        right.addView(card(R.string.output_headroom, outputContents()), cardPosition());
        workspace.addView(scroll(right), new LinearLayout.LayoutParams(ui.dp(268), MATCH_PARENT));
        page.addView(workspace, new LinearLayout.LayoutParams(MATCH_PARENT, 0, 1));
        addHLine(page);
    }

    private PlayerInstrument newPlayer(boolean dock) {
        return new PlayerInstrument(this, session.player, dock, this::openFilePicker,
                () -> {
                    PlaybackMonitor live = LiveAudioService.current();
                    if (live != null) {
                        live.bypassed = !live.bypassed;
                        player.setBypassed(live.bypassed);
                        return;
                    }
                    session.bypassed = !session.bypassed;
                    session.player.setBypassed(session.bypassed);
                    player.setBypassed(session.bypassed);
                }, this::showMonitor, () -> {
                    if (LiveAudioService.current() != null) stopMonitor();
                    else session.player.toggle();
                }, detail -> showMessage(R.string.audio_notice, detail));
    }

    private View header() {
        LinearLayout header = ui.row();
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(ui.dp(phone() ? 10 : 16), 0, ui.dp(phone() ? 4 : 10), 0);
        TextView logo = ui.data("FIELDWEAVE", 15, TEXT);
        logo.setLetterSpacing(.28f);
        logo.setSingleLine(true);
        header.addView(logo, new LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT));

        FrameLayout middle = new FrameLayout(this);
        LinearLayout picker = ui.row();
        picker.setPadding(ui.dp(2), ui.dp(2), ui.dp(2), ui.dp(2));
        picker.setBackground(ui.surface(PANEL, 6, LINE));
        fieldTab = tab(phone() ? R.string.view_field_phone : R.string.view_field_wide, () -> selectCurve(false));
        chartTab = tab(phone() ? R.string.view_frequency_phone : R.string.view_frequency_wide, () -> selectCurve(true));
        picker.addView(fieldTab, new LinearLayout.LayoutParams(WRAP_CONTENT, ui.dp(29)));
        picker.addView(chartTab, new LinearLayout.LayoutParams(WRAP_CONTENT, ui.dp(29)));
        middle.addView(picker, new FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER));
        header.addView(middle, new LinearLayout.LayoutParams(0, MATCH_PARENT, 1));

        if (layout.columns == 3) {
            Button displayButton = button(R.string.display);
            displayButton.setOnClickListener(v -> showDisplay(v));
            header.addView(displayButton, new LinearLayout.LayoutParams(WRAP_CONTENT, ui.dp(38)));
        }
        StudioGlyph settings = new StudioGlyph(this, StudioGlyph.SETTINGS, SECTION);
        settings.setFocusable(true);
        settings.setContentDescription(getString(R.string.settings));
        settings.setTooltipText(getString(R.string.settings));
        settings.setBackground(ui.touchSurface(Color.TRANSPARENT, 6, Color.TRANSPARENT));
        settings.setOnClickListener(v -> showSettings());
        header.addView(settings, new LinearLayout.LayoutParams(ui.dp(43), ui.dp(44)));
        return header;
    }

    private Button tab(int title, Runnable action) {
        Button button = button(title);
        button.setSingleLine(true);
        button.setTextSize(phone() ? 9 : 10);
        button.setLetterSpacing(.06f);
        button.setPadding(ui.dp(phone() ? 6 : 14), 0, ui.dp(phone() ? 6 : 14), 0);
        button.setOnClickListener(v -> action.run());
        return button;
    }

    private View stage() {
        FrameLayout stage = new FrameLayout(this);
        stage.setBackgroundColor(BACKGROUND);
        scene = new FieldSceneView(this);
        scene.setOptions(display);
        stage.addView(scene, new FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT));

        chart = new FrequencyPlotView(this, (frequencies, widths) -> {
            tuning.setWidthAnchors(frequencies, widths);
            commitTuning();
        });
        if (phone()) chart.setBottomOverlayInset(27);
        stage.addView(chart, new FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT));
        if (layout.columns < 3) {
            Button displayButton = ui.button(getString(R.string.display), SECTION, 0xb30b1015, LINE);
            displayButton.setOnClickListener(v -> showDisplay(v));
            FrameLayout.LayoutParams position = new FrameLayout.LayoutParams(WRAP_CONTENT, ui.dp(32),
                    Gravity.TOP | Gravity.END);
            position.topMargin = ui.dp(7);
            position.setMarginEnd(ui.dp(9));
            stage.addView(displayButton, position);
        }
        if (phone()) {
            trackMode = ui.button("", SECTION, 0xe60b1015, LINE);
            trackMode.setOnClickListener(this::showModeMenu);
            FrameLayout.LayoutParams position = new FrameLayout.LayoutParams(WRAP_CONTENT, ui.dp(30),
                    Gravity.BOTTOM | Gravity.START);
            position.bottomMargin = ui.dp(7);
            position.setMarginStart(ui.dp(9));
            stage.addView(trackMode, position);
        }
        return stage;
    }

    private void selectCurve(boolean selected) {
        if (curveSelected == selected) return;
        curveSelected = selected;
        showSelectedView();
    }

    private void showSelectedView() {
        chart.setVisibility(curveSelected ? View.VISIBLE : View.GONE);
        updateSceneRunning();
        ui.select(fieldTab, !curveSelected);
        ui.select(chartTab, curveSelected);
    }

    private void updateSceneRunning() {
        if (scene == null) return;
        scene.setVisibility(curveSelected ? View.GONE : View.VISIBLE);
        if (resumed && !curveSelected) scene.onResume();
        else scene.onPause();
    }

    private View presetStrip() {
        HorizontalScrollView scroll = new HorizontalScrollView(this);
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.setClipToPadding(false);
        scroll.setFillViewport(false);
        LinearLayout strip = ui.row();
        strip.setGravity(Gravity.CENTER_VERTICAL);
        strip.setPadding(ui.dp(9), 0, ui.dp(9), 0);
        for (SpatialDsp.Preset preset : presets) {
            PresetChip chip = new PresetChip(preset, true);
            LinearLayout.LayoutParams position = new LinearLayout.LayoutParams(ui.dp(63), ui.dp(34));
            position.setMarginEnd(ui.dp(5));
            strip.addView(chip, position);
        }
        scroll.addView(strip, new HorizontalScrollView.LayoutParams(WRAP_CONTENT, MATCH_PARENT));
        scroll.post(() -> {
            for (PresetChip chip : chips) {
                if (chip.preset.id.equals(tuning.presetId) && chip.getParent() == strip) {
                    int right = chip.getRight();
                    if (right + ui.dp(9) > scroll.getWidth()) {
                        scroll.scrollTo(right + ui.dp(9) - scroll.getWidth(), 0);
                    }
                    break;
                }
            }
        });
        return scroll;
    }

    private View presetGrid() {
        LinearLayout grid = ui.column();
        for (int i = 0; i < presets.size(); i += 2) {
            LinearLayout row = ui.row();
            for (int column = 0; column < 2; column++) {
                int index = i + column;
                View child = index < presets.size() ? new PresetChip(presets.get(index), false) : new View(this);
                LinearLayout.LayoutParams position = new LinearLayout.LayoutParams(0, ui.dp(39), 1);
                if (column == 1) position.setMarginStart(ui.dp(5));
                row.addView(child, position);
            }
            LinearLayout.LayoutParams position = full();
            position.topMargin = ui.dp(i == 0 ? 0 : 4);
            grid.addView(row, position);
        }
        return grid;
    }

    private final class PresetChip extends LinearLayout {
        final SpatialDsp.Preset preset;
        private final StudioGlyph dot;
        private final TextView id;
        private final TextView donor;

        PresetChip(SpatialDsp.Preset preset, boolean strip) {
            super(MainActivity.this);
            this.preset = preset;
            setOrientation(HORIZONTAL);
            setGravity(Gravity.CENTER_VERTICAL);
            setPadding(ui.dp(5), 0, ui.dp(5), 0);
            setFocusable(true);
            boolean isDefault = preset.id.equals(dsp.getDefaultPresetId());
            setContentDescription(getString(isDefault ? R.string.preset_default_accessibility
                    : R.string.preset_accessibility, preset.id, preset.donor));
            setOnClickListener(v -> {
                if (!preset.id.equals(tuning.presetId)
                        || tuning.mode != SpatialDsp.Mode.VIRTUAL_SPEAKERS) {
                    tuning.presetId = preset.id;
                    tuning.mode = SpatialDsp.Mode.VIRTUAL_SPEAKERS;
                    commitTuning();
                }
            });
            dot = new StudioGlyph(MainActivity.this, StudioGlyph.RADIO, MUTED);
            dot.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            addView(dot, new LinearLayout.LayoutParams(ui.dp(strip ? 14 : 19), ui.dp(25)));

            LinearLayout names = ui.column();
            names.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            id = ui.data(preset.id, strip ? 10 : 11, TEXT);
            names.addView(id, full());
            donor = ui.data(preset.donor, 9, MUTED);
            names.addView(donor, full());
            addView(names, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
            chips.add(this);
        }

        void update(boolean active, boolean available) {
            if (isSelected() != active || getBackground() == null) {
                setSelected(active);
                dot.setSelected(active);
                dot.invalidate();
                id.setTextColor(active ? HIGH : TEXT);
                setBackground(ui.touchSurface(active ? 0x1a59b2ff : PANEL, 6,
                        active ? HIGH : LINE, active ? ui.dp(1) : 1));
            }
            setAlpha(available ? 1f : .40f);
        }

        @Override
        public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
            super.onInitializeAccessibilityNodeInfo(info);
            info.setClassName("android.widget.RadioButton");
            info.setCheckable(true);
            info.setChecked(isSelected());
        }
    }

    private View modeSegments() {
        LinearLayout segment = ui.row();
        segment.setPadding(ui.dp(2), ui.dp(2), ui.dp(2), ui.dp(2));
        segment.setBackground(ui.surface(BACKGROUND, 6, LINE));
        for (SpatialDsp.Mode mode : SpatialDsp.Mode.values()) {
            int label = switch (mode) {
                case STEREO -> R.string.mode_stereo_short;
                case VIRTUAL_SPEAKERS -> R.string.mode_virtual_short;
                case BINAURAL -> R.string.mode_binaural_short;
            };
            Button choice = button(label);
            choice.setContentDescription(getString(modeLabel(mode)));
            choice.setTextSize(9);
            choice.setPadding(0, 0, 0, 0);
            choice.setTag(mode);
            choice.setOnClickListener(v -> setMode(mode));
            segment.addView(choice, new LinearLayout.LayoutParams(0, ui.dp(34), 1));
            modeButtons.add(choice);
        }
        return segment;
    }

    private void showModeMenu(View anchor) {
        LinearLayout choices = ui.column();
        for (SpatialDsp.Mode mode : SpatialDsp.Mode.values()) {
            Button choice = button(modeLabel(mode));
            choice.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
            choice.setTextSize(11);
            ui.select(choice, tuning.mode == mode);
            choice.setOnClickListener(v -> {
                if (popup != null) popup.dismiss();
                setMode(mode);
            });
            choices.addView(choice, new LinearLayout.LayoutParams(MATCH_PARENT, ui.dp(42)));
        }
        showPopup(anchor, choices, 194, false);
    }

    private View knobDeck() {
        LinearLayout deck = ui.column();
        deck.setBackgroundColor(SURFACE);
        deck.setPadding(ui.dp(phone() ? 7 : 8), ui.dp(4), ui.dp(phone() ? 7 : 8), ui.dp(5));

        LinearLayout first = ui.row();
        deck.addView(first, full());
        addKnob(first, Param.LOW_WIDTH, R.string.knob_low);
        addKnob(first, Param.MID_WIDTH, R.string.knob_mid);
        addKnob(first, Param.HIGH_WIDTH, R.string.knob_high);
        LinearLayout last = first;
        if (layout.compactKnobs) {
            last = ui.row();
            deck.addView(last, full());
        }
        addKnob(last, Param.ELEVATION, R.string.knob_height);
        addKnob(last, Param.MID_LEVEL, R.string.knob_mid_level);
        if (layout.compactKnobs) {
            LinearLayout pan = ui.column();
            pan.setGravity(Gravity.CENTER);
            pan.setPadding(ui.dp(5), 0, ui.dp(5), 0);
            pan.addView(parameterSlider(Param.PAN, R.string.knob_pan), full());
            pan.addView(recenter(), new LinearLayout.LayoutParams(WRAP_CONTENT, ui.dp(30)));
            last.addView(pan, new LinearLayout.LayoutParams(0, ui.dp(94), 1));
        }
        return deck;
    }

    private void addKnob(LinearLayout row, Param param, int label) {
        FieldKnobView knob = new FieldKnobView(this, getString(label), param.min, param.max,
                param.neutral, param.color, value -> displayValue(param, value));
        bind(param, knob);
        row.addView(knob, new LinearLayout.LayoutParams(0, ui.dp(phone() && !layout.compactKnobs ? 90 : 94), 1));
    }

    private FieldSliderView parameterSlider(Param param, int label) {
        FieldSliderView slider = new FieldSliderView(this, getString(label), param.min, param.max,
                param.neutral, param.color, value -> displayValue(param, value));
        bind(param, slider);
        return slider;
    }

    private LinearLayout widthSliders() {
        LinearLayout section = ui.column();
        section.addView(parameterSlider(Param.LOW_WIDTH, R.string.low_width), full());
        section.addView(parameterSlider(Param.MID_WIDTH, R.string.mid_width), full());
        section.addView(parameterSlider(Param.HIGH_WIDTH, R.string.high_width), full());
        return section;
    }

    private void bind(Param param, FieldRangeView view) {
        ranges.add(new RangeBinding(param, view));
        view.setStep(param.step);
        view.setOnValueChangeListener((item, value) -> {
            if (Double.compare(value, read(param)) == 0) return;
            write(param, value);
            commitTuning();
        });
    }

    private double read(Param param) {
        return switch (param) {
            case LOW_WIDTH -> tuning.low;
            case MID_WIDTH -> tuning.mid;
            case HIGH_WIDTH -> tuning.high;
            case PAN -> tuning.pan;
            case ELEVATION -> tuning.elevation;
            case MID_LEVEL -> tuning.centerGain;
            case PREAMP -> tuning.preamp;
            case MIX -> tuning.crossfeed;
            case DELAY -> tuning.crossfeedDelay;
        };
    }

    private void write(Param param, double value) {
        switch (param) {
            case LOW_WIDTH -> tuning.setBandWidth(0, value);
            case MID_WIDTH -> tuning.setBandWidth(1, value);
            case HIGH_WIDTH -> tuning.setBandWidth(2, value);
            case PAN -> tuning.pan = value;
            case ELEVATION -> tuning.elevation = value;
            case MID_LEVEL -> tuning.centerGain = value;
            case PREAMP -> tuning.preamp = value;
            case MIX -> tuning.crossfeed = value;
            case DELAY -> tuning.crossfeedDelay = value;
        }
    }

    private String displayValue(Param param, double value) {
        return switch (param) {
            case LOW_WIDTH, MID_WIDTH, HIGH_WIDTH, MIX -> getString(R.string.percent, (int) Math.round(value * 100));
            case PAN -> Math.abs(value) < .005 ? getString(R.string.centered)
                    : getString(R.string.pan_value, getString(value < 0 ? R.string.left : R.string.right),
                            getString(R.string.percent, (int) Math.round(Math.abs(value) * 100)));
            case ELEVATION -> Math.abs(value) < .05 ? "0°" : String.format(Locale.getDefault(), "%+.0f°", value);
            case MID_LEVEL, PREAMP -> db(value);
            case DELAY -> getString(R.string.milliseconds, number("%.2f", value));
        };
    }

    private LinearLayout centerAndCrossfeed() {
        LinearLayout body = ui.column();
        body.addView(panWithReset(), full());
        addHLine(body);
        body.addView(crossfeedContents(false), full());
        return body;
    }

    private View panWithReset() {
        LinearLayout center = ui.row();
        center.setGravity(Gravity.CENTER_VERTICAL);
        center.addView(parameterSlider(Param.PAN, R.string.center_pan),
                new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
        LinearLayout.LayoutParams position = new LinearLayout.LayoutParams(WRAP_CONTENT, ui.dp(34));
        position.setMarginStart(ui.dp(5));
        center.addView(recenter(), position);
        return center;
    }

    private Button recenter() {
        Button center = button(R.string.center_reset);
        center.setOnClickListener(v -> {
            tuning.pan = 0;
            commitTuning();
        });
        recenterButtons.add(center);
        return center;
    }

    private LinearLayout crossfeedContents(boolean showAvailability) {
        LinearLayout body = ui.column();
        enableCrossfeed = toggle(R.string.crossfeed_enable, tuning.crossfeedEnabled, enabled -> {
            tuning.crossfeedEnabled = enabled;
            commitTuning();
        });
        body.addView(enableCrossfeed, full());
        if (showAvailability) {
            crossfeedAvailability = ui.text(getString(R.string.crossfeed_mode_hint), 10, MUTED);
            body.addView(crossfeedAvailability, full());
        }
        body.addView(parameterSlider(Param.MIX, R.string.crossfeed_amount), full());
        body.addView(parameterSlider(Param.DELAY, R.string.crossfeed_delay), full());
        return body;
    }

    private LinearLayout outputContents() {
        LinearLayout output = ui.column();
        output.addView(parameterSlider(Param.PREAMP, R.string.preamp), full());
        headroom = toggle(R.string.auto_headroom, tuning.autoHeadroom, enabled -> {
            tuning.autoHeadroom = enabled;
            commitTuning();
        });
        output.addView(headroom, full());
        addHLine(output);

        addMetric(output, Metric.HEADROOM, R.string.auto_headroom_db);
        addMetric(output, Metric.PEAK, R.string.peak_bound);
        addMetric(output, Metric.DELAY, R.string.common_delay);
        addMetric(output, Metric.WIDTH_ERROR, R.string.width_error);
        if (!phone()) addMetric(output, Metric.MATRIX_TAPS, R.string.matrix_taps);

        Button render = ui.button(getString(R.string.export_wav), HIGH, SURFACE_RAISED, LINE);
        render.setOnClickListener(v -> pickWavSource());
        LinearLayout.LayoutParams lp = full();
        lp.topMargin = ui.dp(8);
        output.addView(render, lp);
        return output;
    }

    private void addMetric(LinearLayout box, Metric key, int label) {
        LinearLayout row = ui.row();
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, ui.dp(4), 0, ui.dp(3));
        row.addView(ui.text(getString(label), 10, MUTED),
                new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
        TextView value = ui.data("—", 10, key == Metric.WIDTH_ERROR ? MID : HIGH);
        row.addView(value, new LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT));
        box.addView(row, full());
        metrics.put(key, value);
    }

    private View mobileFold(int title, boolean expanded, Consumer<Boolean> onExpand, View detail) {
        LinearLayout shell = ui.column();
        shell.setBackground(ui.surface(PANEL, 10, LINE));
        LinearLayout heading = ui.row();
        heading.setGravity(Gravity.CENTER_VERTICAL);
        heading.setPadding(ui.dp(11), 0, ui.dp(11), 0);
        TextView caption = ui.section(getString(title));
        heading.addView(caption, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
        TextView disclosure = ui.data(expanded ? "−" : "+", 14, HIGH);
        heading.addView(disclosure, new LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT));
        heading.setFocusable(true);
        heading.setContentDescription(getString(title));
        heading.setBackground(ui.touchSurface(Color.TRANSPARENT, 6, Color.TRANSPARENT));
        heading.setSelected(expanded);
        shell.addView(heading, new LinearLayout.LayoutParams(MATCH_PARENT, ui.dp(40)));
        FrameLayout inner = new FrameLayout(this);
        inner.setPadding(ui.dp(11), 0, ui.dp(11), ui.dp(8));
        inner.addView(detail, new FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        inner.setVisibility(expanded ? View.VISIBLE : View.GONE);
        shell.addView(inner, full());
        heading.setOnClickListener(v -> {
            boolean open = !heading.isSelected();
            heading.setSelected(open);
            inner.setVisibility(open ? View.VISIBLE : View.GONE);
            disclosure.setText(open ? "−" : "+");
            onExpand.accept(open);
        });
        return shell;
    }

    private View statusBar() {
        LinearLayout strip = ui.row();
        strip.setGravity(Gravity.CENTER_VERTICAL);
        strip.setBackgroundColor(BACKGROUND);
        strip.setPadding(ui.dp(phone() ? 9 : 13), 0, ui.dp(phone() ? 9 : 13), 0);
        statusLight = new View(this);
        statusLight.setBackground(ui.surface(MID, 8, Color.TRANSPARENT));
        strip.addView(statusLight, new LinearLayout.LayoutParams(ui.dp(5), ui.dp(5)));
        status = ui.data("", phone() ? 9 : 10, MUTED);
        ui.ellipsize(status);
        LinearLayout.LayoutParams statusParams = new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1);
        statusParams.setMarginStart(ui.dp(6));
        strip.addView(status, statusParams);
        format = ui.data("", phone() ? 8.5f : 9, MUTED);
        format.setSingleLine(true);
        LinearLayout.LayoutParams formatParams = new LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT);
        formatParams.setMarginStart(ui.dp(5));
        strip.addView(format, formatParams);
        return strip;
    }

    private void refreshTuning() {
        if (scene == null) return;
        refreshing = true;
        boolean spatial = tuning.mode != SpatialDsp.Mode.BINAURAL;
        boolean virtual = tuning.mode == SpatialDsp.Mode.VIRTUAL_SPEAKERS;
        boolean stereo = tuning.mode == SpatialDsp.Mode.STEREO;
        for (PresetChip chip : chips) chip.update(virtual && chip.preset.id.equals(tuning.presetId), virtual);
        for (Button mode : modeButtons) ui.select(mode, mode.getTag() == tuning.mode);
        if (trackMode != null) {
            set(trackMode, virtual ? getString(R.string.mode_candidate, getString(R.string.virtual_speakers),
                    tuning.presetId) : getString(modeLabel(tuning.mode)));
        }
        for (RangeBinding binding : ranges) {
            binding.view.setValue(read(binding.param));
            boolean enabled = switch (binding.param) {
                case PREAMP -> true;
                case MIX, DELAY -> stereo && tuning.crossfeedEnabled;
                default -> spatial;
            };
            binding.view.setEnabled(enabled);
        }
        for (Button button : recenterButtons) {
            button.setEnabled(spatial);
            button.setAlpha(spatial ? 1f : .45f);
        }
        if (enableCrossfeed != null) {
            enableCrossfeed.setChecked(tuning.crossfeedEnabled);
            enableCrossfeed.setEnabled(stereo);
        }
        if (crossfeedAvailability != null) crossfeedAvailability.setVisibility(stereo ? View.GONE : View.VISIBLE);
        if (headroom != null) headroom.setChecked(tuning.autoHeadroom);
        chart.setEditingEnabled(spatial);
        chart.setAnchors(tuning.getAnchorFrequencies(), spatial ? tuning.getAnchorWidths() : new double[]{1, 1, 1, 1, 1});
        if (spatial) scene.setField(tuning.low, tuning.mid, tuning.high, tuning.pan, tuning.elevation, tuning.centerGain);
        else scene.setField(1, 1, 1, 0, 0, 0);
        refreshing = false;
    }

    private void setMode(SpatialDsp.Mode mode) {
        if (tuning.mode == mode) return;
        tuning.mode = mode;
        commitTuning();
    }

    private void commitTuning() {
        main.removeCallbacks(saveTuning);
        main.postDelayed(saveTuning, 180);
        SpatialDsp.Settings latest = tuning.settings();
        session.player.setSettings(latest);
        LiveAudioService.tune(latest);
        if (session.player.getState().getSampleRateHz() <= 0 && LiveAudioService.current() == null) {
            schedulePreview();
        }
        refreshTuning();
    }

    private void schedulePreview() {
        previewGeneration++;
        previewPending = true;
        previewFailed = false;
        main.removeCallbacks(compilePreview);
        main.postDelayed(compilePreview, 95);
        refreshStatus(session.player.getState());
    }

    private void startPreviewCompile() {
        if (isDestroyed()) return;
        long requested = previewGeneration;
        SpatialDsp.Settings snapshot = tuning.settings();
        previewWorker.submit(() -> {
            try {
                SpatialDsp.Kernel result = dsp.compile(snapshot, PREVIEW_RATE);
                main.post(() -> {
                    if (requested != previewGeneration || isDestroyed()) return;
                    previewKernel = result;
                    previewPending = false;
                    refreshPlayback(session.player.getState());
                });
            } catch (IOException | RuntimeException error) {
                Log.w("FieldWeave", "Could not compile the preview FIR", error);
                main.post(() -> {
                    if (requested != previewGeneration || isDestroyed()) return;
                    previewPending = false;
                    previewFailed = true;
                    refreshPlayback(session.player.getState());
                });
            }
        });
    }

    private void refreshPlayback(AudioPlayer.PlaybackState state) {
        if (player == null) return;
        PlaybackMonitor live = LiveAudioService.current();
        if (monitorPanel != null) monitorPanel.update(live);
        SpatialDsp.Kernel report;
        if (live != null) {
            String output = live.link != null
                    ? getString(live.attenuated ? R.string.link_on : R.string.link_dry)
                    : live.deviceId == PlaybackMonitor.DEFAULT_ROUTE
                            ? getString(live.bypassed ? R.string.link_dry : R.string.live_overlay)
                            : monitorPanel.name(live.routedDevice);
            player.showMonitor(live, output);
            scene.setSignal(live.peakLeft, live.peakRight);
            report = live.kernel;
        } else {
            player.setBypassed(session.bypassed);
            player.show(state);
            boolean playing = state.getStatus() == AudioPlayer.PlaybackStatus.PLAYING;
            scene.setSignal(playing ? state.getPeakLeft() : 0, playing ? state.getPeakRight() : 0);
            report = state.getSampleRateHz() > 0 ? state.getKernel() : previewKernel;
        }
        if (report != shownKernel || chart != null && report == null) {
            shownKernel = report;
            chart.setResponse(report == null ? null : report.widthResponse);
            renderMetrics(report);
        }
        refreshStatus(state);
    }

    private void renderMetrics(SpatialDsp.Kernel report) {
        for (var item : metrics.entrySet()) {
            TextView value = item.getValue();
            String text = report == null ? "—" : switch (item.getKey()) {
                case HEADROOM -> db(report.headroomGainDb);
                case PEAK -> number("%.4f", report.peakBound);
                case DELAY -> getString(R.string.milliseconds, number("%.2f", report.designDelayMs));
                case WIDTH_ERROR -> number("%.2f%%", report.widthResponse.maxMagnitudeError * 100);
                case MATRIX_TAPS -> getResources().getQuantityString(R.plurals.tap_value, report.taps, report.taps);
            };
            set(value, text);
            if (item.getKey() == Metric.PEAK) {
                value.setTextColor(report != null && report.peakBound > report.ceiling + .00001 ? ERROR : HIGH);
            }
        }
    }

    private void refreshStatus(AudioPlayer.PlaybackState state) {
        if (status == null) return;
        boolean hasSource = state.getSampleRateHz() > 0;
        SpatialDsp.Kernel report = hasSource ? state.getKernel() : previewKernel;
        AudioPlayer.PlaybackStatus current = state.getStatus();
        boolean failed = current == AudioPlayer.PlaybackStatus.ERROR || state.getError() != null
                || (!hasSource && previewFailed);
        boolean pending = (hasSource ? state.isKernelPending() : previewPending)
                || current == AudioPlayer.PlaybackStatus.LOADING;
        int lineText = failed ? R.string.status_failed : pending ? R.string.status_compiling
                : current == AudioPlayer.PlaybackStatus.PLAYING ? R.string.status_playing
                : current == AudioPlayer.PlaybackStatus.PAUSED ? R.string.status_paused : R.string.status_ready;
        PlaybackMonitor live = LiveAudioService.current();
        if (live != null) {
            failed = false;
            pending = live.pending;
            report = live.kernel;
            lineText = pending ? R.string.status_compiling
                    : live.hasSignal() ? R.string.live_signal : R.string.live_wait;
        }
        int light = failed ? ERROR : pending ? HIGH : live != null && !live.hasSignal() ? MUTED : MID;
        if (!Integer.valueOf(light).equals(statusLight.getTag())) {
            statusLight.setTag(light);
            statusLight.setBackground(ui.surface(light, 8, Color.TRANSPARENT));
        }
        set(status, getString(lineText));
        String sampleRate = PlayerInstrument.formatRate(live == null && hasSource ? state.getSampleRateHz() : PREVIEW_RATE);
        int taps = report == null ? 0 : phone() && report.widthDesignTaps > 0 ? report.widthDesignTaps : report.taps;
        set(format, taps > 0 ? getString(R.string.fir_status, sampleRate, taps)
                : getString(R.string.fir_rate_only, sampleRate));
    }

    private void showDisplay(View anchor) {
        LinearLayout items = ui.column();
        items.addView(ui.section(getString(R.string.display)), inset(5, 7, 5, 3));
        items.addView(toggle(R.string.display_motion, display.motion(),
                value -> adjustDisplay(DisplayControl.MOTION, value, 0)), full());
        items.addView(toggle(R.string.display_contours, display.contours(),
                value -> adjustDisplay(DisplayControl.CONTOURS, value, 0)), full());
        items.addView(toggle(R.string.display_grid, display.grid(),
                value -> adjustDisplay(DisplayControl.GRID, value, 0)), full());
        items.addView(displaySlider(R.string.display_depth, .3, 2, display.depth(),
                value -> adjustDisplay(DisplayControl.DEPTH, false, value)), full());
        items.addView(displaySlider(R.string.display_glow, 0, 2, display.glow(),
                value -> adjustDisplay(DisplayControl.GLOW, false, value)), full());
        addHLine(items);
        items.addView(toggle(R.string.display_low, display.low(),
                value -> adjustDisplay(DisplayControl.LOW, value, 0)), full());
        items.addView(toggle(R.string.display_mid, display.mid(),
                value -> adjustDisplay(DisplayControl.MID, value, 0)), full());
        items.addView(toggle(R.string.display_high, display.high(),
                value -> adjustDisplay(DisplayControl.HIGH, value, 0)), full());
        showPopup(anchor, scrollWithLimit(items, Math.max(140, getResources().getConfiguration().screenHeightDp - 108)),
                232, true);
    }

    private FieldSliderView displaySlider(int caption, double min, double max, float value, DoubleConsumer onChange) {
        FieldSliderView slider = new FieldSliderView(this, getString(caption), min, max, 1, HIGH,
                level -> number("%.2f", level));
        slider.setStep(.05);
        slider.setValue(value);
        slider.setOnValueChangeListener((v, changed) -> onChange.accept(changed));
        return slider;
    }

    private void adjustDisplay(DisplayControl item, boolean flag, double level) {
        display = new FieldSceneView.Options(
                item == DisplayControl.MOTION ? flag : display.motion(),
                item == DisplayControl.CONTOURS ? flag : display.contours(),
                item == DisplayControl.GRID ? flag : display.grid(),
                item == DisplayControl.DEPTH ? (float) level : display.depth(),
                item == DisplayControl.GLOW ? (float) level : display.glow(),
                item == DisplayControl.LOW ? flag : display.low(),
                item == DisplayControl.MID ? flag : display.mid(),
                item == DisplayControl.HIGH ? flag : display.high());
        scene.setOptions(display);
        main.removeCallbacks(saveDisplay);
        main.postDelayed(saveDisplay, 180);
    }

    private void persistDisplay() {
        preferences.edit().putBoolean("motion", display.motion()).putBoolean("contours", display.contours())
                .putBoolean("grid", display.grid()).putFloat("depth", display.depth()).putFloat("glow", display.glow())
                .putBoolean("show_low", display.low()).putBoolean("show_mid", display.mid())
                .putBoolean("show_high", display.high()).apply();
    }

    private void showPopup(View anchor, View content, int size, boolean right) {
        if (popup != null) popup.dismiss();
        LinearLayout body = ui.column();
        body.setPadding(ui.dp(10), ui.dp(5), ui.dp(10), ui.dp(5));
        body.setBackground(ui.surface(SURFACE, 10, LINE));
        body.addView(content, full());
        popup = new PopupWindow(body, ui.dp(size), WRAP_CONTENT, true);
        popup.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        popup.setOutsideTouchable(true);
        popup.setElevation(ui.dp(7));
        popup.showAsDropDown(anchor, 0, ui.dp(4), right ? Gravity.END : Gravity.START);
    }

    private void showSettings() {
        LinearLayout options = dialogContents();
        if (monitorPanel != null) {
            Button monitor = ui.button(getString(R.string.live_title), HIGH, SURFACE_RAISED, LINE);
            monitor.setMinHeight(ui.dp(40));
            monitor.setOnClickListener(v -> showMonitor());
            options.addView(monitor, inset(0, 0, 0, 14));
        }
        options.addView(ui.section(getString(R.string.input_mode)), inset(0, 0, 0, 6));
        for (SpatialDsp.Mode mode : SpatialDsp.Mode.values()) {
            Button choice = button(modeLabel(mode));
            choice.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
            choice.setTextSize(11);
            ui.select(choice, tuning.mode == mode);
            choice.setOnClickListener(v -> {
                dismissSheet();
                setMode(mode);
            });
            options.addView(choice, new LinearLayout.LayoutParams(MATCH_PARENT, ui.dp(39)));
        }
        options.addView(ui.text(getString(switch (tuning.mode) {
            case VIRTUAL_SPEAKERS -> R.string.virtual_description;
            case BINAURAL -> R.string.binaural_description;
            case STEREO -> R.string.stereo_description;
        }), 11, MUTED), inset(0, 9, 0, 11));
        addHLine(options);
        Button reset = button(R.string.restore_defaults);
        reset.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        reset.setOnClickListener(v -> showReset());
        options.addView(reset, new LinearLayout.LayoutParams(MATCH_PARENT, ui.dp(42)));
        Button credits = button(R.string.data_credits);
        credits.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        credits.setOnClickListener(v -> showDataCredits());
        options.addView(credits, new LinearLayout.LayoutParams(MATCH_PARENT, ui.dp(42)));
        openSheet(R.string.settings, options, new StudioDialog.Action(R.string.done, true, null));
    }

    private void showReset() {
        LinearLayout body = dialogContents();
        body.addView(ui.text(getString(R.string.reset_confirm), 13, SECTION), full());
        openSheet(R.string.restore_defaults, body,
                new StudioDialog.Action(R.string.cancel, false, null),
                new StudioDialog.Action(R.string.reset, true, () -> {
                    tuning.restoreDefaults();
                    commitTuning();
                }));
    }

    private void showDataCredits() {
        TextView credit = ui.text(getString(R.string.hrtf_attribution), 12, SECTION);
        credit.setPadding(ui.dp(16), ui.dp(14), ui.dp(16), ui.dp(14));
        credit.setTextIsSelectable(true);
        credit.setLinkTextColor(HIGH);
        Linkify.addLinks(credit, Linkify.WEB_URLS);
        openSheet(R.string.data_credits, credit, new StudioDialog.Action(R.string.done, true, null));
    }

    private void showMessage(int title, String detail) {
        LinearLayout body = dialogContents();
        if (detail != null && !detail.trim().isEmpty()) body.addView(ui.text(detail, 13, SECTION), full());
        openSheet(title, body, new StudioDialog.Action(R.string.done, true, null));
    }

    private void openSheet(int title, View contents, StudioDialog.Action... actions) {
        dismissSheet();
        sheet = StudioDialog.show(this, title, contents, phone(), true, actions);
    }

    private void dismissSheet() {
        if (sheet != null) sheet.dismiss();
        sheet = null;
    }

    private void refreshExport() {
        if (!resumed || session == null) return;
        WavExport.Status status = session.export.getStatus();
        if (status == WavExport.Status.RENDERING || status == WavExport.Status.SAVING) {
            showExportProgress(status);
            return;
        }
        dismissExportProgress();
        switch (status) {
            case READY -> pickWavDestination();
            case DONE -> {
                session.export.cancel();
                Toast.makeText(this, R.string.wav_saved, Toast.LENGTH_LONG).show();
            }
            case ERROR -> {
                String detail = session.export.getError();
                session.export.cancel();
                showMessage(R.string.wav_export_error, detail);
            }
            default -> {}
        }
    }

    private void showExportProgress(WavExport.Status status) {
        if (exportDialogStatus != status) {
            dismissExportProgress();
            boolean saving = status == WavExport.Status.SAVING;
            LinearLayout body = dialogContents();
            body.addView(ui.text(getString(saving ? R.string.saving_wav : R.string.rendering_wav), 12, SECTION), full());
            exportProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
            exportProgress.setIndeterminate(saving);
            exportProgress.setProgressTintList(ColorStateList.valueOf(HIGH));
            exportProgress.setMax(100);
            body.addView(exportProgress, inset(0, 10, 0, 0));
            exportDialogStatus = status;
            exportDialog = saving ? StudioDialog.show(this, R.string.export_wav, body, phone(), false)
                    : StudioDialog.show(this, R.string.export_wav, body, phone(), true,
                            new StudioDialog.Action(R.string.cancel, false, () -> session.export.cancel()));
            if (!saving) exportDialog.setOnCancelListener(dialog -> session.export.cancel());
        }
        exportProgress.setProgress(session.export.getProgress());
    }

    private void dismissExportProgress() {
        if (exportDialog != null) exportDialog.dismiss();
        exportDialog = null;
        exportProgress = null;
        exportDialogStatus = null;
    }

    private void refreshMonitor() {
        main.removeCallbacks(liveMeter);
        if (session == null || !resumed) return;
        if (LiveAudioService.current() == null && player != null && player.isMonitoring()
                && session.player.getState().getSampleRateHz() <= 0) schedulePreview();
        refreshPlayback(session.player.getState());
        if (LiveAudioService.current() != null) main.postDelayed(liveMeter, 90);
    }

    private void showMonitor() {
        if (monitorPanel == null) return;
        dismissSheet();
        sheet = monitorPanel.show(phone(), link, this::requestMonitor, this::stopMonitor);
    }

    private void stopMonitor() {
        LiveAudioService.stop(this);
        refreshMonitor();
    }

    private void requestMonitor(int deviceId) {
        pendingOutput = deviceId;
        List<String> permissions = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            permissions.add(Manifest.permission.RECORD_AUDIO);
        }
        if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!permissions.isEmpty()) requestPermissions(permissions.toArray(new String[0]), MONITOR_PERMISSIONS);
        else requestProjection();
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request != MONITOR_PERMISSIONS || results.length == 0) return;
        // A declined notification permission does not revoke permission to process playback.
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            requestProjection();
        } else {
            LinearLayout body = dialogContents();
            body.addView(ui.text(getString(R.string.live_denied), 13, SECTION), full());
            openSheet(R.string.live_title, body,
                    new StudioDialog.Action(R.string.cancel, false, null),
                    new StudioDialog.Action(R.string.live_audio_settings, true, () ->
                            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                    Uri.parse("package:" + getPackageName())))));
        }
    }

    private void requestProjection() {
        try {
            MediaProjectionManager manager = getSystemService(MediaProjectionManager.class);
            Intent consent = Build.VERSION.SDK_INT >= 34
                    ? manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                    : manager.createScreenCaptureIntent();
            startActivityForResult(consent, MONITOR_CONSENT);
        } catch (RuntimeException error) {
            showMessage(R.string.live_title, getString(R.string.live_error));
        }
    }

    private void openFilePicker() {
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        picker.addCategory(Intent.CATEGORY_OPENABLE);
        picker.setType("audio/*");
        try {
            startActivityForResult(picker, PICK_AUDIO);
        } catch (ActivityNotFoundException error) {
            Toast.makeText(this, R.string.no_file_picker, Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (session == null) return;
        Uri uri = resultCode == RESULT_OK && data != null ? data.getData() : null;
        switch (requestCode) {
            case MONITOR_CONSENT -> {
                if (resultCode != RESULT_OK || data == null || Build.VERSION.SDK_INT < 29) return;
                try {
                    session.player.pause();
                    LiveAudioService.start(this, data, pendingOutput, link, tuning.settings());
                    refreshMonitor();
                } catch (RuntimeException failure) {
                    Log.w("FieldWeave", "Cannot start system audio monitor", failure);
                    showMessage(R.string.live_title, getString(R.string.live_error));
                }
            }
            case PICK_AUDIO -> loadAudio(uri);
            case PICK_WAV -> {
                if (uri != null) session.export.render(uri, tuning.settings());
            }
            case SAVE_WAV -> {
                if (uri != null) session.export.save(uri);
                else session.export.cancel();
            }
            default -> {}
        }
    }

    private void loadAudio(Uri uri) {
        if (uri == null) return;
        if (LiveAudioService.current() != null) stopMonitor();
        session.player.load(uri, getString(R.string.audio_file));
    }

    private void pickWavSource() {
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        picker.addCategory(Intent.CATEGORY_OPENABLE);
        picker.setType("audio/*");
        picker.putExtra(Intent.EXTRA_MIME_TYPES,
                new String[]{"audio/wav", "audio/x-wav", "audio/wave", "audio/vnd.wave"});
        try {
            startActivityForResult(picker, PICK_WAV);
        } catch (ActivityNotFoundException error) {
            Toast.makeText(this, R.string.no_file_picker, Toast.LENGTH_LONG).show();
        }
    }

    private void pickWavDestination() {
        session.export.chooseDestination();
        Intent writer = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        writer.addCategory(Intent.CATEGORY_OPENABLE);
        writer.setType("audio/wav");
        writer.putExtra(Intent.EXTRA_TITLE, "FieldWeave-rendered.wav");
        try {
            startActivityForResult(writer, SAVE_WAV);
        } catch (ActivityNotFoundException error) {
            session.export.cancel();
            Toast.makeText(this, R.string.no_file_picker, Toast.LENGTH_LONG).show();
        }
    }

    private Switch toggle(int title, boolean value, Consumer<Boolean> change) {
        Switch toggle = new Switch(this);
        toggle.setText(title);
        toggle.setTextSize(11);
        toggle.setTextColor(SECTION);
        toggle.setMinHeight(ui.dp(40));
        toggle.setChecked(value);
        toggle.setOnCheckedChangeListener((button, checked) -> {
            if (!refreshing) change.accept(checked);
        });
        return toggle;
    }

    private Button button(int title) {
        return ui.button(getString(title), SECTION, Color.TRANSPARENT, Color.TRANSPARENT);
    }

    private int modeLabel(SpatialDsp.Mode mode) {
        return switch (mode) {
            case STEREO -> R.string.stereo;
            case VIRTUAL_SPEAKERS -> R.string.virtual_speakers;
            case BINAURAL -> R.string.binaural;
        };
    }

    private String db(double value) {
        return getString(R.string.decibels, number(value > 0 ? "%+.1f" : "%.1f",
                Math.abs(value) < .049 ? 0 : value));
    }

    private static String number(String pattern, double value) {
        return String.format(Locale.getDefault(), pattern, value);
    }

    private boolean phone() {
        return layout.columns == 1;
    }

    private LinearLayout sideRail() {
        LinearLayout rail = ui.column();
        rail.setPadding(ui.dp(10), ui.dp(10), ui.dp(10), ui.dp(2));
        return rail;
    }

    private LinearLayout.LayoutParams cardPosition() {
        return inset(0, 0, 0, 8);
    }

    private LinearLayout card(int title, View child) {
        LinearLayout card = ui.column();
        card.setPadding(ui.dp(10), ui.dp(11), ui.dp(10), ui.dp(9));
        card.setBackground(ui.surface(PANEL, 10, LINE));
        TextView heading = ui.section(getString(title));
        if (Build.VERSION.SDK_INT >= 28) heading.setAccessibilityHeading(true);
        card.addView(heading, inset(0, 0, 0, 8));
        card.addView(child, full());
        return card;
    }

    private LinearLayout dialogContents() {
        LinearLayout contents = ui.column();
        contents.setPadding(ui.dp(16), ui.dp(14), ui.dp(16), ui.dp(14));
        return contents;
    }

    private ScrollView scroll(View child) {
        ScrollView pane = new ScrollView(this);
        pane.setVerticalScrollBarEnabled(false);
        pane.addView(child, new ScrollView.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        return pane;
    }

    private ScrollView scrollWithLimit(View child, int maxDp) {
        ScrollView view = new ScrollView(this) {
            @Override
            protected void onMeasure(int widthSpec, int heightSpec) {
                int limit = MeasureSpec.getMode(heightSpec) == MeasureSpec.UNSPECIFIED ? ui.dp(maxDp)
                        : Math.min(ui.dp(maxDp), MeasureSpec.getSize(heightSpec));
                super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST));
            }
        };
        view.setVerticalScrollBarEnabled(false);
        view.addView(child, new ScrollView.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        return view;
    }

    private void addHLine(LinearLayout parent) {
        parent.addView(ui.separator(), new LinearLayout.LayoutParams(MATCH_PARENT, 1));
    }

    private void addVLine(LinearLayout parent) {
        parent.addView(ui.separator(), new LinearLayout.LayoutParams(1, MATCH_PARENT));
    }

    private static LinearLayout.LayoutParams full() {
        return new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
    }

    private LinearLayout.LayoutParams inset(int start, int top, int end, int bottom) {
        LinearLayout.LayoutParams lp = full();
        lp.setMarginStart(ui.dp(start));
        lp.setMarginEnd(ui.dp(end));
        lp.topMargin = ui.dp(top);
        lp.bottomMargin = ui.dp(bottom);
        return lp;
    }

    private static final class Session {
        final AudioPlayer player;
        final WavExport export;
        MainActivity activity;
        boolean bypassed;

        Session(android.content.Context context) {
            player = new AudioPlayer(context, state -> {
                if (activity != null) activity.refreshPlayback(state);
            });
            export = new WavExport(context, () -> {
                if (activity != null) activity.refreshExport();
            });
        }
    }
}
