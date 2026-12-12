package com.fieldweave.android;

import java.util.Arrays;
import java.util.function.DoubleFunction;

/** Fixed-origin geometry from the Swift sound field. Volumes use the same deterministic seed. */
final class FieldSceneGeometry {
    static final int STRIDE = 10;
    static final int LOW = 0xff783b;
    static final int MID = 0x87dba6;
    static final int HIGH = 0x59b2ff;
    static final int CENTER = 0xb894fa;
    static final int EAR = 0xa8c9ff;

    private static final double TAU = Math.PI * 2;
    private final float[] particles;
    final float[] contours;
    final float[] surfaces;

    private FieldSceneGeometry(float[] particles, float[] contours, float[] surfaces) {
        this.particles = particles;
        this.contours = contours;
        this.surfaces = surfaces;
    }

    static FieldSceneGeometry shared() {
        return Shared.INSTANCE;
    }

    float[] particles(int budget) {
        int count = particles.length / STRIDE;
        int samples = Math.min(budget, count);
        float[] selected = new float[samples * STRIDE];
        // Keep the two fixed-axis points as well as equal coverage of the other particle groups.
        for (int i = 0; i < samples - 2; i++) {
            int source = (int) ((long) i * (count - 2) / (samples - 2));
            System.arraycopy(particles, source * STRIDE, selected, i * STRIDE, STRIDE);
        }
        System.arraycopy(particles, (count - 2) * STRIDE, selected, (samples - 2) * STRIDE, 2 * STRIDE);
        return selected;
    }

    private static final class Shared {
        private static final FieldSceneGeometry INSTANCE = new Builder().build();
    }

    private record Point(double x, double y, double z) {}

    private static final class Vertices {
        private float[] data;
        private int next;

        Vertices(int capacity) {
            data = new float[capacity * STRIDE];
        }

        void add(Point p, int color, double alpha, double size, int layer, double phase) {
            add(p, (color >> 16 & 255) / 255.0, (color >> 8 & 255) / 255.0, (color & 255) / 255.0,
                    alpha, size, layer, phase);
        }

        void add(Point p, double r, double g, double b, double alpha, double size, int layer, double phase) {
            if (next == data.length) data = Arrays.copyOf(data, data.length * 2);
            data[next++] = (float) p.x;
            data[next++] = (float) p.y;
            data[next++] = (float) p.z;
            data[next++] = (float) r;
            data[next++] = (float) g;
            data[next++] = (float) b;
            data[next++] = (float) alpha;
            data[next++] = (float) size;
            data[next++] = layer;
            data[next++] = (float) phase;
        }

        float[] finish() {
            return Arrays.copyOf(data, next);
        }
    }

    private static final class Builder {
        private int seed = 4021;
        private final Vertices particles = new Vertices(25842);
        private final Vertices contours = new Vertices(28000);
        private final Vertices surfaces = new Vertices(42000);

        FieldSceneGeometry build() {
            bass();
            highs();
            mids();
            stars();
            shell();
            ears();
            ridge();
            origin();
            return new FieldSceneGeometry(particles.finish(), contours.finish(), surfaces.finish());
        }

        private double random() {
            seed = 1664525 * seed + 1013904223;
            return Integer.toUnsignedLong(seed) / 4294967296.0;
        }

        private double normal() {
            return Math.sqrt(-2 * Math.log(Math.max(random(), 1e-8))) * Math.cos(TAU * random());
        }

        private void particle(Point point, int color, double alpha, double size, int layer) {
            particles.add(point, color, alpha, size, layer, random() * TAU);
        }

        private void path(int count, int color, double alpha, int layer, DoubleFunction<Point> shape) {
            for (int i = 0; i < count; i++) {
                contours.add(shape.apply(i / (double) count), color, alpha, 1, layer, random() * TAU);
                contours.add(shape.apply((i + 1.0) / count), color, alpha, 1, layer, random() * TAU);
            }
        }

        private void bass() {
            for (int i = 0; i < 5900; i++) {
                double t = random() * TAU;
                double radius = .87 + normal() * .047;
                double front = (Math.sin(t) + 1) / 2;
                Point p = new Point(Math.cos(t) * radius, -.385 + normal() * .021,
                        Math.sin(t) * radius * .73);
                double size = .55 + Math.pow(random(), 5) * 3.4;
                random(); // Preserve the Swift seed sequence for the unused flow component.
                particle(p, LOW, .28 + front * .62, size, 0);
            }
            for (int i = 0; i < 1600; i++) {
                double t = random() * TAU;
                double radius = .89 + normal() * .095;
                Point p = new Point(Math.cos(t) * radius, -.40 + normal() * .057,
                        Math.sin(t) * radius * .77);
                particle(p, LOW, .12 + random() * .27, .4 + random() * 1.1, 0);
            }
            for (int i = 0; i < 2100; i++) {
                double t = random() * TAU;
                double radius = .89 + normal() * .075;
                Point p = new Point(radius * Math.cos(t), -.48 + normal() * .063,
                        radius * .76 * Math.sin(t));
                particle(p, LOW, .09 + random() * .25, .6 + Math.pow(random(), 4) * 2.2, 0);
            }
            for (int side = -1; side <= 1; side += 2) {
                for (int i = 0; i < 750; i++) {
                    Point p = new Point(side * (.36 + normal() * .077), -.24 + normal() * .045,
                            normal() * .16);
                    particle(p, LOW, .2 + random() * .65, .6 + Math.pow(random(), 4) * 3.3, 0);
                }
            }
        }

        private void highs() {
            for (int i = 0; i < 4000; i++) {
                double t = random() * TAU;
                double y = .03 + random() * .69;
                double radius = Math.sqrt(Math.max(.08, 1 - square((y - .03) / .86))) * (.89 + normal() * .025);
                double alpha = (square(Math.sin(t)) * .65 + .12) * (1 - y / .95 * .18);
                particle(new Point(Math.cos(t) * radius, y, Math.sin(t) * radius * .72),
                        HIGH, alpha, .5 + Math.pow(random(), 5) * 2.7, 2);
            }
            for (int side = -1; side <= 1; side += 2) {
                for (int i = 0; i < 1200; i++) {
                    Point p = new Point(side * (.56 + normal() * .072), .565 + normal() * .047,
                            normal() * .14);
                    particle(p, HIGH, .4 + random() * .65, .65 + Math.pow(random(), 3) * 2.5, 2);
                }
            }
        }

        private void mids() {
            for (int side = -1; side <= 1; side += 2) {
                for (int i = 0; i < 1800; i++) {
                    double spread = random() < .65 ? .055 : .12;
                    Point p = new Point(side * (.455 + normal() * spread), .15 + normal() * .05,
                            normal() * .15);
                    particle(p, MID, .25 + random() * .58, .5 + Math.pow(random(), 4) * 2.4, 1);
                }
            }
            for (int i = 0; i < 1300; i++) {
                double t = random() * TAU;
                double radius = .85 + normal() * .04;
                Point p = new Point(radius * Math.cos(t), .025 + normal() * .035,
                        radius * .62 * Math.sin(t));
                particle(p, MID, .1 + random() * .23, .45 + random(), 1);
            }
        }

        private void stars() {
            for (int i = 0; i < 15; i++) {
                double t = .12 + Math.PI * i / 14;
                Point p = new Point(.88 * Math.cos(t), -.385, .88 * .73 * Math.sin(t));
                particle(p, LOW, .85, 6.5 + random() * 2.5, 0);
                for (int j = 0; j < 45; j++) {
                    Point neighbor = new Point(p.x + normal() * .012, p.y + normal() * .012, p.z + normal() * .012);
                    particle(neighbor, LOW, .45, 1 + random(), 0);
                }
            }
            for (int i = 0; i < 1450; i++) {
                Point p = new Point((random() - .5) * 2.35, (random() - .5) * 1.77,
                        (random() - .5) * 1.65);
                particle(p, i % 3 == 0 ? LOW : HIGH, .06 + random() * .26,
                        .3 + Math.pow(random(), 9) * 1.3, 5);
            }
        }

        private void shell() {
            for (int i = 0; i < 15; i++) {
                double y = -.64 + i * .09;
                double r = .90 * Math.sqrt(Math.max(.2, 1 - square((y - .03) / .98)));
                path(160, 0x407099, (i % 3 == 0 ? .20 : .09) * 1.10, 6,
                        t -> new Point(r * Math.cos(t * TAU), y, r * .75 * Math.sin(t * TAU)));
            }
            for (int i = 0; i < 9; i++) {
                double angle = i * Math.PI / 9;
                path(170, 0x30577d, .05, 6, t -> new Point(
                        .94 * Math.cos(t * TAU) * Math.cos(angle), .015 + .75 * Math.sin(t * TAU),
                        .71 * Math.cos(t * TAU) * Math.sin(angle)));
            }
            for (int k = 0; k < 7; k++) {
                double ring = k;
                double r = .81 + k * .035;
                path(180, LOW, k % 2 == 1 ? .08 : .17, 0, t -> new Point(
                        r * Math.cos(t * TAU), -.39 + Math.sin(t * TAU * 3 + ring) * .018,
                        r * .75 * Math.sin(t * TAU)));
            }
        }

        private static Point earPoint(double side, double r, double t) {
            double shape = 1 + .055 * Math.cos(3 * t) - .025 * Math.sin(2 * t);
            return new Point(side * (.625 + .075 * r * Math.cos(t)) + .102 * r * Math.sin(t) * shape,
                    -.035 + .325 * r * Math.cos(t), .08 + .13 * (1 - r * r) + .025 * Math.sin(t));
        }

        private void ears() {
            int segments = 120;
            int rings = 17;
            for (int side : new int[]{-1, 1}) {
                for (int k = 1; k <= rings; k++) {
                    double r = k / (double) rings;
                    path(segments, EAR, k == rings ? .95 : .16 + .16 * r, 4,
                            t -> earPoint(side, r, t * TAU));
                }
                for (int k = 0; k < rings; k++) {
                    double r = k / (double) rings;
                    double r1 = (k + 1.0) / rings;
                    for (int i = 0; i < segments; i++) {
                        double t = i / (double) segments * TAU;
                        double t1 = (i + 1.0) / segments * TAU;
                        Point a = earPoint(side, r, t);
                        Point b = earPoint(side, r1, t);
                        Point c = earPoint(side, r1, t1);
                        Point d = earPoint(side, r, t1);
                        earTriangle(a, b, c, r1);
                        earTriangle(a, c, d, r1);
                    }
                }
                for (int i = 0; i < 12; i++) {
                    double z = .095 + i * .003;
                    double r = .35 + i * .043;
                    path(100, CENTER, .065, 4, t -> {
                        Point p = earPoint(side, r, t * TAU);
                        return new Point(p.x, p.y, z + .08 * Math.sin(t * TAU));
                    });
                }
                for (int i = 0; i < 650; i++) {
                    double t = random() * TAU;
                    double r = .985 + normal() * .012;
                    particle(earPoint(side, r, t), Math.cos(t) > .05 ? EAR : CENTER,
                            .25 + random() * .55, .65 + Math.pow(random(), 3) * 1.4, 4);
                }
            }
        }

        private void earTriangle(Point a, Point b, Point c, double r) {
            double red = .53 + .20 * r;
            double green = .63 + .18 * r;
            double blue = .84 + .12 * r;
            double alpha = .055 + .14 * Math.pow(r, 4);
            surfaces.add(a, red, green, blue, alpha, 1, 4, random() * TAU);
            surfaces.add(b, red, green, blue, alpha, 1, 4, random() * TAU);
            surfaces.add(c, red, green, blue, alpha, 1, 4, random() * TAU);
        }

        private static double vocalHeight(double x, double z) {
            return .355 + z * .10 + peak(x, z, -.035, .055, .155)
                    + peak(x, z, .185, .072, .095) + peak(x, z, -.22, .064, .055)
                    - peak(x, z, .095, .055, .025)
                    + .008 * Math.cos(z * 29 + x * 24) * Math.exp(-Math.pow(x / .35, 4));
        }

        private static double peak(double x, double z, double center, double sigma, double gain) {
            return gain * Math.exp(-square((x - center - z * .23) / sigma));
        }

        private void ridge() {
            int nx = 112;
            int nz = 26;
            for (int j = 0; j < nz; j++) {
                double z = -.11 + j / (double) (nz - 1) * .22;
                path(nx, CENTER, .12 + .25 * j / nz, 3, t -> {
                    double x = -.38 + t * .76;
                    return new Point(x, vocalHeight(x, z), z);
                });
            }
            for (int i = 0; i <= nx; i += 3) {
                double x = -.38 + i / (double) nx * .76;
                path(nz, CENTER, .16, 3, t -> {
                    double z = -.11 + t * .22;
                    return new Point(x, vocalHeight(x, z), z);
                });
            }
            for (int j = 0; j < nz - 1; j++) {
                double z = -.11 + j / (double) (nz - 1) * .22;
                double z1 = -.11 + (j + 1.0) / (nz - 1) * .22;
                for (int i = 0; i < nx; i++) {
                    double x = -.38 + i / (double) nx * .76;
                    double x1 = -.38 + (i + 1.0) / nx * .76;
                    ridgeVertex(x, z);
                    ridgeVertex(x1, z);
                    ridgeVertex(x1, z1);
                    ridgeVertex(x, z);
                    ridgeVertex(x1, z1);
                    ridgeVertex(x, z1);
                }
            }
        }

        private void ridgeVertex(double x, double z) {
            surfaces.add(new Point(x, vocalHeight(x, z), z), CENTER, .023, 1, 3, random() * TAU);
        }

        private void origin() {
            for (int i = 0; i < 5; i++) {
                double ring = i;
                path(130, 0x2e69a1, .11, 6, t -> new Point(
                        Math.cos(t * TAU) * (.13 + ring * .046), -.15 - ring * .067,
                        Math.sin(t * TAU) * (.11 + ring * .04)));
            }
            path(120, 0x294a6e, .12, 6,
                    t -> new Point(.125 * Math.cos(t * TAU), -.02 + .21 * Math.sin(t * TAU), .08));
            particle(new Point(0, -.83, 0), 0x3d8cff, .90, 12, 6);
            particle(new Point(0, .65, 0), 0x4d8ce6, .70, 4, 6);
        }

        private static double square(double x) {
            return x * x;
        }
    }
}
