package com.fieldweave.android;

import android.app.ActivityManager;
import android.content.Context;
import android.content.pm.ConfigurationInfo;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.opengl.GLSurfaceView;
import android.os.Build;
import android.os.PowerManager;
import android.util.Log;
import android.view.Choreographer;
import android.view.View;
import android.widget.FrameLayout;

import javax.microedition.khronos.egl.EGL10;
import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.egl.EGLContext;
import javax.microedition.khronos.egl.EGLDisplay;

/** Native GLES scene with an instrument overlay and a static Canvas fallback. */
final class FieldSceneView extends FrameLayout {
    private static final int EGL_OPENGL_ES3_BIT_KHR = 0x0040;
    private static final int EGL_OPENGL_ES2_BIT = 0x0004;
    private static final int EGL_CONTEXT_CLIENT_VERSION = 0x3098;
    record Options(boolean motion, boolean contours, boolean grid, float depth, float glow,
                   boolean low, boolean mid, boolean high) {
        static Options defaults() {
            return new Options(true, true, false, 1, 1, true, true, true);
        }
    }

    record Field(float low, float mid, float high, float pan, float elevation, float gain) {}

    private volatile Options options = Options.defaults();
    private volatile Field field = new Field(1, 1, 1, 0, 0, 1);
    private volatile float signal;
    private volatile boolean tablet;
    private volatile float deviceDensity;
    private final GLSurfaceView surface;
    private final Axes axes;
    private final Choreographer choreographer;
    private final Choreographer.FrameCallback nextFrame = this::onVsync;
    private boolean frameQueued;
    private boolean resumed;
    private boolean aggregatedVisible;
    private boolean fallback;
    private long lastAnimatedFrame;
    private long minimumFrameNanos;
    private ThermalMonitor thermalMonitor;

    FieldSceneView(Context context) {
        super(context);
        choreographer = Choreographer.getInstance();
        updateDensityAndBudget(context.getResources().getConfiguration());
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
        setContentDescription(context.getString(R.string.visual_description));
        setBackgroundColor(0xff060a0f);

        if (supportsGles3(context)) {
            surface = new GLSurfaceView(context);
            surface.setEGLContextClientVersion(3);
            surface.setEGLConfigChooser(FieldSceneView::chooseSurfaceConfig);
            surface.setEGLContextFactory(new ContextFactory());
            surface.setPreserveEGLContextOnPause(true);
            surface.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            surface.setRenderer(new FieldSceneRenderer(this));
            surface.setRenderMode(GLSurfaceView.RENDERMODE_WHEN_DIRTY);
            addView(surface, fullSize());
        } else {
            surface = null;
            fallback = true;
        }
        axes = new Axes(context);
        addView(axes, fullSize());
    }

    void setOptions(Options options) {
        if (this.options.equals(options)) return;
        this.options = options;
        axes.invalidate();
        requestFrame();
        scheduleAnimation();
    }

    void setField(double lowWidth, double midWidth, double highWidth, double pan,
                  double elevationDegrees, double midGainDb) {
        Field next = new Field((float) lowWidth, (float) midWidth, (float) highWidth, (float) pan,
                (float) Math.max(-45, Math.min(45, elevationDegrees)), (float) Math.pow(10, midGainDb / 20));
        if (field.equals(next)) return;
        field = next;
        if (fallback) axes.invalidate();
        requestFrame();
    }

    void setSignal(float peakLeft, float peakRight) {
        float next = Math.min(1, Math.max(0, Math.max(peakLeft, peakRight)));
        if (Math.abs(next - signal) < .0125f && next != 0) return;
        if (next == signal) return;
        signal = next;
        if (!options.motion()) requestFrame();
    }

    void onResume() {
        if (resumed) return;
        resumed = true;
        if (surface != null && !fallback) surface.onResume();
        startThermalMonitoring();
        requestFrame();
        scheduleAnimation();
    }

    void onPause() {
        if (!resumed) return;
        resumed = false;
        stopThermalMonitoring();
        scheduleAnimation();
        if (surface != null && !fallback) surface.onPause();
    }

    Options getOptions() { return options; }
    Field getField() { return field; }
    float getSignal() { return signal; }
    float getDensity() { return deviceDensity; }
    boolean isTablet() { return tablet; }

    void showCanvasFallback() {
        if (fallback) return;
        fallback = true;
        stopThermalMonitoring();
        if (surface != null) {
            surface.setVisibility(GONE);
            surface.onPause();
        }
        scheduleAnimation();
        axes.invalidate();
    }

    @Override
    public void onVisibilityAggregated(boolean isVisible) {
        super.onVisibilityAggregated(isVisible);
        aggregatedVisible = isVisible;
        if (isVisible) requestFrame();
        scheduleAnimation();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        startThermalMonitoring();
    }

    @Override
    protected void onDetachedFromWindow() {
        aggregatedVisible = false;
        stopThermalMonitoring();
        scheduleAnimation();
        super.onDetachedFromWindow();
    }

    @Override
    protected void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
        updateDensityAndBudget(configuration);
        axes.invalidate();
        requestFrame();
    }

    private void updateDensityAndBudget(Configuration configuration) {
        tablet = configuration.screenWidthDp >= 600;
        deviceDensity = Math.max(.5f, getResources().getDisplayMetrics().density);
    }

    private boolean canDraw() {
        return surface != null && !fallback && resumed && aggregatedVisible;
    }

    private void requestFrame() {
        if (canDraw()) surface.requestRender();
    }

    private void onVsync(long frameTimeNanos) {
        frameQueued = false;
        if (frameTimeNanos - lastAnimatedFrame >= minimumFrameNanos) {
            lastAnimatedFrame = frameTimeNanos;
            requestFrame();
        }
        scheduleAnimation();
    }

    private void scheduleAnimation() {
        if (choreographer == null) return;
        boolean shouldAnimate = canDraw() && options.motion();
        if (shouldAnimate && !frameQueued) {
            choreographer.postFrameCallback(nextFrame);
            frameQueued = true;
        } else if (!shouldAnimate && frameQueued) {
            choreographer.removeFrameCallback(nextFrame);
            frameQueued = false;
        }
    }

    private static boolean supportsGles3(Context context) {
        ActivityManager manager = context.getSystemService(ActivityManager.class);
        ConfigurationInfo info = manager == null ? null : manager.getDeviceConfigurationInfo();
        return info != null && info.reqGlEsVersion >= 0x30000;
    }

    private static EGLConfig chooseSurfaceConfig(EGL10 egl, EGLDisplay display) {
        // Both RGBX and RGBA windows are useful, depending on the driver's EGL configurations.
        EGLConfig chosen = findSurfaceConfig(egl, display, EGL_OPENGL_ES3_BIT_KHR, 8);
        if (chosen == null) chosen = findSurfaceConfig(egl, display, EGL_OPENGL_ES3_BIT_KHR, 0);
        // A device can advertise GLES 3 for offscreen targets only. Open a GLES 2
        // window in that case so the renderer can switch to Canvas on the UI thread.
        if (chosen == null) chosen = findSurfaceConfig(egl, display, EGL_OPENGL_ES2_BIT, 0);
        if (chosen == null) throw new IllegalStateException("No EGL window configuration for the sound field");
        return chosen;
    }

    private static EGLConfig findSurfaceConfig(EGL10 egl, EGLDisplay display, int renderable, int bits) {
        int[] criteria = {EGL10.EGL_RED_SIZE, bits, EGL10.EGL_GREEN_SIZE, bits, EGL10.EGL_BLUE_SIZE, bits,
                EGL10.EGL_SURFACE_TYPE, EGL10.EGL_WINDOW_BIT,
                EGL10.EGL_RENDERABLE_TYPE, renderable, EGL10.EGL_NONE
        };
        EGLConfig[] result = new EGLConfig[1];
        int[] count = new int[1];
        return egl.eglChooseConfig(display, criteria, result, result.length, count) && count[0] > 0
                ? result[0] : null;
    }

    private static final class ContextFactory implements GLSurfaceView.EGLContextFactory {
        @Override
        public EGLContext createContext(EGL10 egl, EGLDisplay display, EGLConfig config) {
            EGLContext context = create(egl, display, config, 3);
            if (context != null && context != EGL10.EGL_NO_CONTEXT) return context;
            egl.eglGetError();
            return create(egl, display, config, 2);
        }

        @Override
        public void destroyContext(EGL10 egl, EGLDisplay display, EGLContext context) {
            if (!egl.eglDestroyContext(display, context)) {
                Log.w("FieldWeaveScene", "Could not destroy the EGL context");
            }
        }

        private EGLContext create(EGL10 egl, EGLDisplay display, EGLConfig config, int version) {
            return egl.eglCreateContext(display, config, EGL10.EGL_NO_CONTEXT,
                    new int[]{EGL_CONTEXT_CLIENT_VERSION, version, EGL10.EGL_NONE});
        }
    }

    private void startThermalMonitoring() {
        if (Build.VERSION.SDK_INT >= 29 && isAttachedToWindow() && resumed && !fallback && thermalMonitor == null) {
            PowerManager power = getContext().getSystemService(PowerManager.class);
            if (power == null) return;
            try {
                thermalMonitor = new ThermalMonitor(power);
            } catch (RuntimeException unavailable) {
                Log.d("FieldWeaveScene", "Thermal status unavailable", unavailable);
            }
        }
    }

    private void stopThermalMonitoring() {
        if (Build.VERSION.SDK_INT >= 29 && thermalMonitor != null) {
            thermalMonitor.close();
            thermalMonitor = null;
            minimumFrameNanos = 0;
        }
    }

    @android.annotation.TargetApi(29)
    private final class ThermalMonitor {
        private final PowerManager power;
        private final PowerManager.OnThermalStatusChangedListener listener;

        ThermalMonitor(PowerManager power) {
            this.power = power;
            listener = status -> minimumFrameNanos = status >= PowerManager.THERMAL_STATUS_SEVERE
                    ? 32_000_000L
                    : status >= PowerManager.THERMAL_STATUS_MODERATE ? 16_000_000L : 0;
            listener.onThermalStatusChanged(power.getCurrentThermalStatus());
            power.addThermalStatusListener(getContext().getMainExecutor(), listener);
        }

        void close() {
            power.removeThermalStatusListener(listener);
        }
    }

    private static LayoutParams fullSize() {
        return new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT);
    }

    private final class Axes extends View {
        private static final int AXIS_TINT = 0x0087abc4;
        private static final int LABEL_TINT = 0xffbfd1de;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final PorterDuffXfermode additive = new PorterDuffXfermode(PorterDuff.Mode.ADD);
        private final float[] first = new float[2];
        private final float[] second = new float[2];
        private final Path centerMesh = new Path();
        private final Path earMesh = new Path();
        private final String[] labels;
        private final Typeface labelFont = Typeface.create("monospace", Typeface.NORMAL);
        private float[] fallbackParticles;
        private Field meshField;
        private float meshDepth;
        private int meshWidth;
        private int meshHeight;
        private float unit;

        Axes(Context context) {
            super(context);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            labels = new String[]{context.getString(R.string.field_axis_height),
                    context.getString(R.string.field_axis_front), context.getString(R.string.field_axis_left),
                    context.getString(R.string.field_axis_right), context.getString(R.string.field_axis_depth)};
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (getWidth() == 0 || getHeight() == 0) return;
            Options opts = options;
            unit = Math.min(getWidth() / 2.36f, getHeight() / 1.88f);
            if (fallback) drawFallback(canvas, opts);

            if (opts.grid()) {
                for (int i = -10; i <= 10; i++) {
                    float fraction = i / 10f;
                    drawAxis(canvas, fraction, -.48f, -1, fraction, -.48f, 1, .09f);
                    drawAxis(canvas, -1, -.48f, fraction, 1, -.48f, fraction, .09f);
                }
            }
            drawAxis(canvas, 0, -.85f, 0, 0, .89f, 0, .48f);
            drawAxis(canvas, -1.03f, -.015f, 0, 1.03f, -.015f, 0, .21f);
            drawAxis(canvas, 0, -.36f, -.94f, 0, -.36f, .97f, .18f);
            label(canvas, labels[0], 0, .89f, 0, 0, -15);
            label(canvas, labels[1], 0, -.85f, 0, 0, 16);
            label(canvas, labels[2], -1.03f, -.015f, 0, -8, 0);
            label(canvas, labels[3], 1.03f, -.015f, 0, 10, 0);
            label(canvas, labels[4], .98f, -.37f, -.18f, 0, 0);
        }

        private void project(float x, float y, float z, float[] out) {
            z *= .7f + .3f * options.depth();
            float perspective = 1 / (1 + z * .12f);
            out[0] = getWidth() * .5f + x * unit * perspective;
            out[1] = getHeight() * .5f - (y * .94f - z * .33f) * unit * perspective;
        }

        private void drawAxis(Canvas canvas, float x, float y, float z, float x1, float y1, float z1,
                              float alpha) {
            project(x, y, z, first);
            project(x1, y1, z1, second);
            paint.setColor(AXIS_TINT | (Math.round(alpha * 255) << 24));
            paint.setStrokeWidth(.65f * deviceDensity);
            canvas.drawLine(first[0], first[1], second[0], second[1], paint);
        }

        private void label(Canvas canvas, String label, float x, float y, float z, int dx, int dy) {
            project(x, y, z, first);
            paint.setColor(LABEL_TINT);
            paint.setTypeface(labelFont);
            paint.setTextAlign(Paint.Align.CENTER);
            paint.setTextSize(9 * deviceDensity);
            float xPad = Math.max(24 * deviceDensity, paint.measureText(label) * .5f + 5 * deviceDensity);
            float yPad = 12 * deviceDensity;
            float anchorX = Math.max(xPad, Math.min(getWidth() - xPad, first[0] + dx * deviceDensity));
            float anchorY = Math.max(yPad, Math.min(getHeight() - yPad, first[1] + dy * deviceDensity));
            canvas.drawText(label, anchorX, anchorY - (paint.ascent() + paint.descent()) / 2, paint);
        }

        private void drawFallback(Canvas canvas, Options opts) {
            paint.setShader(new RadialGradient(getWidth() * .5f, getHeight() * .52f, getWidth() * .65f,
                    0xff081420, 0xff040a0e, Shader.TileMode.CLAMP));
            canvas.drawRect(0, 0, getWidth(), getHeight(), paint);
            paint.setShader(null);
            paint.setXfermode(additive);

            FieldSceneGeometry geometry = FieldSceneGeometry.shared();
            drawFallbackSurfaces(canvas, geometry.surfaces);
            if (opts.contours()) {
                float[] lines = geometry.contours;
                for (int i = 0; i < lines.length; i += 2 * FieldSceneGeometry.STRIDE) {
                    if (!setGeometryColor(lines, i, .87f)) continue;
                    projectVertex(lines, i, first);
                    projectVertex(lines, i + FieldSceneGeometry.STRIDE, second);
                    paint.setStrokeWidth(Math.max(1, .55f * deviceDensity));
                    canvas.drawLine(first[0], first[1], second[0], second[1], paint);
                }
            }
            float[] particles = fallbackPoints();
            for (int i = 0; i < particles.length; i += FieldSceneGeometry.STRIDE) {
                if (!setGeometryColor(particles, i, .84f)) continue;
                projectVertex(particles, i, first);
                canvas.drawCircle(first[0], first[1], Math.max(.52f, particles[i + 7] * .54f) * deviceDensity, paint);
            }
            paint.setXfermode(null);
        }

        private void drawFallbackSurfaces(Canvas canvas, float[] surfaces) {
            if (!field.equals(meshField) || options.depth() != meshDepth
                    || getWidth() != meshWidth || getHeight() != meshHeight) {
                meshField = field;
                meshDepth = options.depth();
                meshWidth = getWidth();
                meshHeight = getHeight();
                centerMesh.rewind();
                earMesh.rewind();
                int stride = FieldSceneGeometry.STRIDE;
                for (int i = 0; i < surfaces.length; i += 3 * stride) {
                    Path destination = (int) surfaces[i + 8] == 3 ? centerMesh : earMesh;
                    projectVertex(surfaces, i, first);
                    destination.moveTo(first[0], first[1]);
                    projectVertex(surfaces, i + stride, first);
                    destination.lineTo(first[0], first[1]);
                    projectVertex(surfaces, i + 2 * stride, first);
                    destination.lineTo(first[0], first[1]);
                    destination.close();
                }
            }
            paint.setColor(0x19000000 | FieldSceneGeometry.EAR);
            canvas.drawPath(earMesh, paint);
            int centerAlpha = Math.min(255, Math.round(39 * field.gain()));
            paint.setColor((centerAlpha << 24) | FieldSceneGeometry.CENTER);
            canvas.drawPath(centerMesh, paint);
        }

        private float[] fallbackPoints() {
            if (fallbackParticles == null) fallbackParticles = FieldSceneGeometry.shared().particles(2400);
            return fallbackParticles;
        }

        private boolean setGeometryColor(float[] vertices, int position, float opacity) {
            int layer = (int) vertices[position + 8];
            if (layer == 0 && !options.low() || layer == 1 && !options.mid() || layer == 2 && !options.high()) {
                return false;
            }
            float alpha = vertices[position + 6] * opacity;
            if (layer == 3) alpha *= field.gain();
            int r = Math.round(vertices[position + 3] * 255);
            int g = Math.round(vertices[position + 4] * 255);
            int b = Math.round(vertices[position + 5] * 255);
            paint.setARGB(Math.min(255, Math.round(alpha * 255)), r, g, b);
            return true;
        }

        private void projectVertex(float[] vertices, int position, float[] out) {
            float x = vertices[position];
            float y = vertices[position + 1];
            switch ((int) vertices[position + 8]) {
                case 0 -> x *= .72f + .28f * field.low() / 1.2f;
                case 1 -> x *= .72f + .28f * field.mid() / 1.1f;
                case 2 -> x *= .72f + .28f * field.high() / 1.3f;
                case 3 -> {
                    x += field.pan() * .32f;
                    y += field.elevation() / 45f * .30f;
                }
                default -> {}
            }
            project(x, y, vertices[position + 2], out);
        }
    }
}
