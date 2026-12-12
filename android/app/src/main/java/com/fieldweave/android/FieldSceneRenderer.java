package com.fieldweave.android;

import android.opengl.GLSurfaceView;
import android.util.Log;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

import static android.opengl.GLES30.*;

final class FieldSceneRenderer implements GLSurfaceView.Renderer {
    private static final String TAG = "FieldWeaveScene";
    private static final int PHONE_PARTICLES = 6500;
    private static final int TABLET_PARTICLES = 12000;

    private static final String BACKDROP_VERTEX = """
            #version 300 es
            void main() {
                vec2 vertex = vec2((gl_VertexID == 1) ? 3.0 : -1.0,
                                   (gl_VertexID == 2) ? 3.0 : -1.0);
                gl_Position = vec4(vertex, 0.0, 1.0);
            }
            """;

    private static final String BACKDROP_FRAGMENT = """
            #version 300 es
            precision highp float;
            uniform vec2 uViewport;
            uniform float uUnit;
            uniform vec4 uLayers;
            uniform vec4 uCenter;
            uniform float uGlow;
            out vec4 fragment;
            float fogAt(vec2 coord, vec2 fieldPosition) {
                float radius = min(uViewport.x, uViewport.y) * .19;
                vec2 projected = uViewport * .5 + vec2(fieldPosition.x, -fieldPosition.y * .94) * uUnit;
                return max(0., 1. - distance(coord, projected) / radius);
            }
            void main() {
                vec2 p = vec2(gl_FragCoord.x, uViewport.y - gl_FragCoord.y);
                float t = clamp(distance(p, uViewport * vec2(.50, .52)) / (uViewport.x * .65), 0., 1.);
                vec3 color = mix(vec3(.031, .078, .125), vec3(.016, .039, .055), t);
                color += uGlow * (
                    vec3(.349, .698, 1.) * .05 * uLayers.z *
                      (fogAt(p, vec2(-.57, .57)) + fogAt(p, vec2(.57, .57))) +
                    vec3(.529, .859, .651) * .035 * uLayers.y *
                      (fogAt(p, vec2(-.49, .16)) + fogAt(p, vec2(.49, .16))) +
                    vec3(1., .471, .231) * .035 * uLayers.x * fogAt(p, vec2(0., -.38)) +
                    vec3(.722, .580, .980) * .04 * fogAt(p, vec2(uCenter.x * .32, .43 + uCenter.w))
                );
                fragment = vec4(color, 1.);
            }
            """;

    private static final String FIELD_VERTEX = """
            #version 300 es
            precision highp float;
            layout(location=0) in vec3 aPosition;
            layout(location=1) in vec4 aColor;
            layout(location=2) in vec3 aMeta;
            uniform vec2 uViewport;
            uniform float uUnit;
            uniform float uTime;
            uniform vec3 uWidths;
            uniform vec4 uLayers;
            uniform vec4 uCenter;
            uniform vec4 uEffects;
            uniform highp int uPass;
            out vec4 vColor;
            float driftHash(float x) { return fract(sin(x * 127.1 + 311.7) * 43758.5453); }
            vec3 driftRandom(float x) {
                return vec3(driftHash(x + 1.), driftHash(x + 23.), driftHash(x + 57.));
            }
            vec3 boundedDrift(float seed, float time, float layer) {
                float t = max(0., time) * 3. / (14. + driftHash(seed + 17.) * 14.);
                float segment = floor(t), f = fract(t);
                float easing = f*f*f*(f*(f*6.-15.)+10.);
                float radius = layer < .5 ? .020 : layer < 2.5 ? .028 : layer < 4.5 ? .003 : .018;
                return (mix(driftRandom(seed + segment * 17.),
                        driftRandom(seed + (segment + 1.) * 17.), easing) - driftRandom(seed)) * radius;
            }
            void main() {
                vec3 p = aPosition;
                float band = aMeta.y;
                float level = 1.;
                bool points = uPass > 0;
                if (band < .5) { p.x *= .72 + .28 * uWidths.x; level = uLayers.x; }
                else if (band < 1.5) { p.x *= .72 + .28 * uWidths.y; level = uLayers.y; }
                else if (band < 2.5) { p.x *= .72 + .28 * uWidths.z; level = uLayers.z; }
                if (points && band < 5.5) p += boundedDrift(aMeta.z * 137., uTime, band);
                bool center = band > 2.5 && band < 3.5;
                if (center) {
                    p.x += uCenter.x * .32;
                    p.y += uCenter.w;
                    level = uCenter.y;
                }
                p.z *= .7 + .3 * uEffects.x;
                float perspective = 1. / (1. + p.z * .12);
                vec2 offset = vec2(p.x, p.y * .94 - p.z * .33) * uUnit * perspective;
                gl_Position = vec4(offset * 2. / uViewport, 0., 1.);
                float amplitude = .11 + (points ? uCenter.z * .025 : 0.);
                float scintillation = 1. + sin(uTime * .6 + aMeta.z) * amplitude;
                float size = max(1.25, aMeta.x * 1.2) * uEffects.z *
                        clamp(uUnit / (350. * uEffects.z), .85, 1.35);
                gl_PointSize = uPass == 2 ? size * 4. : size;
                float fade = center ? 1. - smoothstep(.29, .38, abs(aPosition.x)) : 1.;
                float gain = center ? 1.6 : band < 3. ? 1.55 : 1.;
                if (points && band < .5) gain *= .95;
                vColor = vec4(aColor.rgb * (.82 + .18 * uEffects.y),
                        aColor.a * level * scintillation * fade * gain);
            }
            """;

    private static final String FIELD_FRAGMENT = """
            #version 300 es
            precision highp float;
            in vec4 vColor;
            uniform highp int uPass;
            uniform vec4 uEffects;
            out vec4 fragment;
            void main() {
                float alpha = vColor.a;
                vec3 color = vColor.rgb;
                if (alpha <= .001) discard;
                if (uPass > 0) {
                    float r = length(gl_PointCoord * 2. - 1.);
                    if (r > 1.) discard;
                    if (uPass == 2) alpha *= exp(-r * r * 5.) * .21 * uEffects.y;
                    else {
                        alpha *= 1. - smoothstep(.18, 1., r);
                        color = mix(color, vec3(1.), exp(-r * r * 15.) * .48);
                    }
                }
                fragment = vec4(color, alpha);
            }
            """;

    private final FieldSceneView view;
    private Backdrop backdrop;
    private FieldProgram field;
    private Mesh phoneParticles;
    private Mesh tabletParticles;
    private Mesh contours;
    private Mesh surfaces;
    private int width;
    private int height;
    private long lastFrame;
    private float animationTime;
    private boolean ready;

    FieldSceneRenderer(FieldSceneView view) {
        this.view = view;
    }

    @Override
    public void onSurfaceCreated(GL10 gl, EGLConfig config) {
        ready = false;
        lastFrame = 0;
        try {
            String version = glGetString(GL_VERSION);
            if (version == null || version.startsWith("OpenGL ES 2.") || version.startsWith("OpenGL ES 1.")) {
                view.post(view::showCanvasFallback);
                return;
            }
            backdrop = new Backdrop(link(BACKDROP_VERTEX, BACKDROP_FRAGMENT));
            field = new FieldProgram(link(FIELD_VERTEX, FIELD_FRAGMENT));
            int[] arrays = new int[1];
            glGenVertexArrays(1, arrays, 0);
            glBindVertexArray(arrays[0]);
            FieldSceneGeometry geometry = FieldSceneGeometry.shared();
            phoneParticles = upload(geometry.particles(PHONE_PARTICLES));
            tabletParticles = upload(geometry.particles(TABLET_PARTICLES));
            contours = upload(geometry.contours);
            surfaces = upload(geometry.surfaces);
            glDisable(GL_DEPTH_TEST);
            glDisable(GL_CULL_FACE);
            glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE, GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
            int error = glGetError();
            if (error != GL_NO_ERROR) throw new IllegalStateException("OpenGL setup error " + error);
            ready = true;
        } catch (RuntimeException error) {
            Log.w(TAG, "OpenGL sound field could not initialize", error);
            view.post(view::showCanvasFallback);
        }
    }

    @Override
    public void onSurfaceChanged(GL10 gl, int width, int height) {
        this.width = width;
        this.height = height;
        glViewport(0, 0, width, height);
    }

    @Override
    public void onDrawFrame(GL10 gl) {
        if (!ready || width <= 0 || height <= 0) return;

        FieldSceneView.Options options = view.getOptions();
        FieldSceneView.Field fieldValues = view.getField();
        float unit = Math.min(width / 2.36f, height / 1.88f);
        float low = options.low() ? 1 : 0;
        float mid = options.mid() ? 1 : 0;
        float high = options.high() ? 1 : 0;
        float centerHeight = fieldValues.elevation() / 45f * .30f;
        float centerLevel = fieldValues.gain();
        long now = System.nanoTime();
        if (lastFrame != 0 && options.motion()) {
            animationTime += Math.min(.06f, (now - lastFrame) / 1_000_000_000f);
        }
        lastFrame = now;

        glDisable(GL_BLEND);
        glUseProgram(backdrop.program);
        glUniform2f(backdrop.viewport, width, height);
        glUniform1f(backdrop.unit, unit);
        glUniform4f(backdrop.layers, low, mid, high, 0);
        glUniform4f(backdrop.center, fieldValues.pan(), centerLevel, 0, centerHeight);
        glUniform1f(backdrop.glow, options.glow());
        glDrawArrays(GL_TRIANGLES, 0, 3);

        glEnable(GL_BLEND);
        glUseProgram(field.program);
        glUniform2f(field.viewport, width, height);
        glUniform1f(field.unit, unit);
        glUniform1f(field.time, animationTime);
        glUniform3f(field.widths, fieldValues.low() / 1.2f, fieldValues.mid() / 1.1f,
                fieldValues.high() / 1.3f);
        glUniform4f(field.layers, low, mid, high, 0);
        glUniform4f(field.center, fieldValues.pan(), centerLevel, view.getSignal(), centerHeight);
        glUniform4f(field.effects, options.depth(), options.glow(), view.getDensity(), 0);
        draw(surfaces, GL_TRIANGLES, 0);
        if (options.contours()) draw(contours, GL_LINES, 0);

        Mesh particles = view.isTablet() ? tabletParticles : phoneParticles;
        if (options.glow() > .001f) draw(particles, GL_POINTS, 2);
        draw(particles, GL_POINTS, 1);
    }

    private void draw(Mesh mesh, int primitive, int pass) {
        glUniform1i(field.pass, pass);
        glBindBuffer(GL_ARRAY_BUFFER, mesh.buffer);
        int stride = FieldSceneGeometry.STRIDE * Float.BYTES;
        glEnableVertexAttribArray(0);
        glEnableVertexAttribArray(1);
        glEnableVertexAttribArray(2);
        glVertexAttribPointer(0, 3, GL_FLOAT, false, stride, 0);
        glVertexAttribPointer(1, 4, GL_FLOAT, false, stride, 3 * Float.BYTES);
        glVertexAttribPointer(2, 3, GL_FLOAT, false, stride, 7 * Float.BYTES);
        glDrawArrays(primitive, 0, mesh.count);
    }

    private static Mesh upload(float[] values) {
        int[] buffers = new int[1];
        glGenBuffers(1, buffers, 0);
        glBindBuffer(GL_ARRAY_BUFFER, buffers[0]);
        int size = values.length * Float.BYTES;
        FloatBuffer data = ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder()).asFloatBuffer();
        data.put(values).position(0);
        glBufferData(GL_ARRAY_BUFFER, size, data, GL_STATIC_DRAW);
        return new Mesh(buffers[0], values.length / FieldSceneGeometry.STRIDE);
    }

    private static int compile(int type, String source) {
        int shader = glCreateShader(type);
        glShaderSource(shader, source);
        glCompileShader(shader);
        int[] status = new int[1];
        glGetShaderiv(shader, GL_COMPILE_STATUS, status, 0);
        if (status[0] != 0) return shader;
        String details = glGetShaderInfoLog(shader);
        glDeleteShader(shader);
        throw new IllegalStateException(details);
    }

    private static int link(String vertexSource, String fragmentSource) {
        int vertex = compile(GL_VERTEX_SHADER, vertexSource);
        int fragment;
        try {
            fragment = compile(GL_FRAGMENT_SHADER, fragmentSource);
        } catch (RuntimeException failed) {
            glDeleteShader(vertex);
            throw failed;
        }
        int program = glCreateProgram();
        glAttachShader(program, vertex);
        glAttachShader(program, fragment);
        glLinkProgram(program);
        glDeleteShader(vertex);
        glDeleteShader(fragment);
        int[] status = new int[1];
        glGetProgramiv(program, GL_LINK_STATUS, status, 0);
        if (status[0] != 0) return program;
        String details = glGetProgramInfoLog(program);
        glDeleteProgram(program);
        throw new IllegalStateException(details);
    }

    private record Mesh(int buffer, int count) {}

    private static final class Backdrop {
        final int program;
        final int viewport;
        final int unit;
        final int layers;
        final int center;
        final int glow;

        Backdrop(int program) {
            this.program = program;
            viewport = glGetUniformLocation(program, "uViewport");
            unit = glGetUniformLocation(program, "uUnit");
            layers = glGetUniformLocation(program, "uLayers");
            center = glGetUniformLocation(program, "uCenter");
            glow = glGetUniformLocation(program, "uGlow");
        }
    }

    private static final class FieldProgram {
        final int program;
        final int viewport;
        final int unit;
        final int time;
        final int widths;
        final int layers;
        final int center;
        final int effects;
        final int pass;

        FieldProgram(int program) {
            this.program = program;
            viewport = glGetUniformLocation(program, "uViewport");
            unit = glGetUniformLocation(program, "uUnit");
            time = glGetUniformLocation(program, "uTime");
            widths = glGetUniformLocation(program, "uWidths");
            layers = glGetUniformLocation(program, "uLayers");
            center = glGetUniformLocation(program, "uCenter");
            effects = glGetUniformLocation(program, "uEffects");
            pass = glGetUniformLocation(program, "uPass");
        }
    }
}
