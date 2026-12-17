package org.agentos.generated.figurine;

import static org.agentos.generated.figurine.GlbScene.Mesh.STRIDE;
import static org.agentos.generated.figurine.GlbScene.check;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CancellationException;
import org.agentos.generated.figurine.GlbScene.Mesh;

/** One 108 dp frame, sampled at 16 px/dp. Only a quarter of the frame needs to be resident. */
final class FigurineIcon {
    static final int SIZE = 432;
    private static final int SS = 4, SIDE = SIZE*SS, BAND = SIDE/4;
    private static final double SA = Math.sin(Math.toRadians(24)), CA = Math.cos(Math.toRadians(24));
    private static final double SE = Math.sin(Math.toRadians(17)), CE = Math.cos(Math.toRadians(17));
    private static final double DISTANCE = 54 / Math.tan(Math.toRadians(12)), FOCAL = DISTANCE*16;
    private static final double EYE_RADIUS = CE*DISTANCE - SE*16;
    static final double EYE_X = SA*EYE_RADIUS, EYE_Y = 1 + SE*DISTANCE + CE*16, EYE_Z = CA*EYE_RADIUS;

    private final IconShader shader = new IconShader();
    private final float[] depth = new float[SIDE*BAND];
    private final int[] colors = new int[SIDE*BAND];
    private int top;
    private boolean probing;

    private static void project(float[] out, int at, double x, double y, double z) {
        double radial = SA*x + CA*z;
        double distance = DISTANCE - CE*radial - SE*(y-1);
        check(distance > 1 && Double.isFinite(distance), "Model outside camera range");
        out[at] = (float) (SIDE/2 + FOCAL*(CA*x - SA*z)/distance);
        out[at+1] = (float) (SIDE/2 - FOCAL*(CE*(y-1) - SE*radial - 16)/distance);
        out[at+2] = (float) (1/distance);
    }

    private static final class Projection {
        final Mesh mesh;
        final float[] screen;
        int minY, maxY;

        Projection(Mesh mesh) {
            this.mesh = mesh;
            screen = new float[mesh.vertices.length/STRIDE*3];
        }

        void resize(double scale, double cx, double floor, double cz) {
            minY = SIDE;
            maxY = -1;
            float[] p = mesh.vertices;
            for (int i = 0, j = 0; i < p.length; i += STRIDE, j += 3) {
                p[i] = (float) ((p[i]-cx)*scale);
                p[i+1] = (float) ((p[i+1]-floor)*scale + 1);
                p[i+2] = (float) ((p[i+2]-cz)*scale);
                project(screen, j, p[i], p[i+1], p[i+2]);
                minY = Math.min(minY, (int) screen[j+1]);
                maxY = Math.max(maxY, (int) screen[j+1]);
            }
        }
    }

    int[] render(List<Mesh> meshes) {
        Projection[] body = new Projection[meshes.size()];
        double[] min = {Double.MAX_VALUE, Double.MAX_VALUE, Double.MAX_VALUE};
        double[] max = {-Double.MAX_VALUE, -Double.MAX_VALUE, -Double.MAX_VALUE};
        for (int m = 0; m < meshes.size(); m++) {
            body[m] = new Projection(meshes.get(m));
            float[] p = meshes.get(m).vertices;
            for (int i = 0; i < p.length; i += STRIDE) {
                for (int j = 0; j < 3; j++) {
                    min[j] = Math.min(min[j], p[i+j]);
                    max[j] = Math.max(max[j], p[i+j]);
                }
            }
        }
        check(max[1] > min[1], "Empty figurine height");
        for (Projection part : body) {
            part.resize(24/(max[1]-min[1]), (max[0]+min[0])/2, min[1], (max[2]+min[2])/2);
        }
        probing = true;
        double height = 24;
        for (int pass = 0; pass < 2; pass++) {
            double factor = measure(body);
            height *= factor;
            for (Projection part : body) part.resize(factor, 0, 1, 0);
        }
        probing = false;
        Shadow shadow = new Shadow(meshes, height);
        int[] pixels = new int[SIZE*SIZE];
        boolean visible = false;
        for (top = 0; top < SIDE; top += BAND) {
            Arrays.fill(colors, 0);
            Arrays.fill(depth, 0);
            dish();
            draw(body);
            shadow.draw();
            for (int y = top; y < top+BAND; y += SS) {
                for (int x = 0; x < SIDE; x += SS) {
                    int color = resolve((y-top)*SIDE+x);
                    pixels[y/SS*SIZE+x/SS] = color;
                    visible |= (color >>> 24) >= 128;
                }
            }
        }
        check(visible, "No visible figurine");
        return pixels;
    }

    private double measure(Projection[] body) {
        int left = SIZE, right = -1, first = SIZE, last = -1, area = 0;
        for (top = 0; top < SIDE; top += BAND) {
            Arrays.fill(colors, 0);
            draw(body);
            for (int y = top; y < top+BAND; y += SS) {
                for (int x = 0; x < SIDE; x += SS) {
                    int coverage = 0;
                    for (int row = 0; row < SS; row++) {
                        int at = (y-top+row)*SIDE+x;
                        coverage += colors[at]+colors[at+1]+colors[at+2]+colors[at+3];
                    }
                    if (coverage < 8) continue;
                    area++;
                    left = Math.min(left, x/SS);
                    right = Math.max(right, x/SS);
                    first = Math.min(first, y/SS);
                    last = Math.max(last, y/SS);
                }
            }
        }
        check(area > 0, "Empty silhouette");
        double box = Math.min(46.0*4/(right-left+1), 42.0*4/(last-first+1));
        // The reference rounds the measured area to hundredths of a square dp before each fit.
        double areaDp = Math.round(area*100.0/16)/100.0;
        return Math.min(box, Math.sqrt(820/areaDp));
    }

    private void draw(Projection[] body) {
        for (Projection part : body) {
            if (part.maxY < top || part.minY >= top+BAND) continue;
            int[] faces = part.mesh.indices;
            for (int i = 0; i < faces.length; i += 3) {
                if ((i & 4095) == 0 && Thread.interrupted()) throw new CancellationException();
                triangle(part.screen, faces[i]/STRIDE*3, faces[i+1]/STRIDE*3, faces[i+2]/STRIDE*3, part.mesh);
            }
        }
    }

    // Screen Y increases downwards. Counter-clockwise front faces have negative signed area.
    private void triangle(float[] p, int a, int b, int c, Mesh mesh) {
        double ax = p[a], ay = p[a+1], bx = p[b], by = p[b+1], cx = p[c], cy = p[c+1];
        double det = (by-cy)*(ax-cx) + (cx-bx)*(ay-cy);
        if (det == 0 || det > 0 && (mesh == null || !mesh.twoSided)) return;
        int y0 = Math.max(top, (int) Math.min(ay, Math.min(by, cy)));
        int y1 = Math.min(top+BAND-1, (int) Math.max(ay, Math.max(by, cy)));
        if (y1 < y0) return;
        int x0 = Math.max(0, (int) Math.min(ax, Math.min(bx, cx)));
        int x1 = Math.min(SIDE-1, (int) Math.max(ax, Math.max(bx, cx)));
        for (int y = y0; y <= y1; y++) {
            double dy = y+.5-cy;
            for (int x = x0; x <= x1; x++) {
                double dx = x+.5-cx;
                double i = ((by-cy)*dx+(cx-bx)*dy)/det, j = ((cy-ay)*dx+(ax-cx)*dy)/det;
                double k = 1-i-j;
                if (i < 0 || j < 0 || k < 0) continue;
                int at = (y-top)*SIDE+x;
                if (probing) {
                    colors[at] = 1;
                    continue;
                }
                i *= p[a+2];
                j *= p[b+2];
                k *= p[c+2];
                double z = i+j+k;
                if (z <= depth[at]) continue;
                depth[at] = (float) z;
                if (mesh != null) colors[at] = shader.shade(mesh, a/3*STRIDE, b/3*STRIDE, c/3*STRIDE,
                        i/z, j/z, k/z, det < 0 ? 1 : -1);
            }
        }
    }

    // The glazed dish is already painted in the template. Its lathe only occludes the subject.
    private static final double[] PROFILE = {
            0,.1, .62,.1, .64,0, .7,0, .72,.14, .9,.62, .975,.9, .995,1.04, .998,1.18,
            .991,1.32, .976,1.37, .958,1.31, .946,1.25, .925,1.16, .87,1.05, .79,1, 0,1
    };

    private void dish() {
        int stride = PROFILE.length/2*3;
        float[] ring = new float[2*stride];
        for (int s = 0; s <= 180; s++) {
            double angle = s*Math.PI/90;
            int start = s%2*stride;
            for (int j = 0; j < PROFILE.length; j += 2) {
                double r = PROFILE[j]*20;
                int a = start+j/2*3, b = stride-start+j/2*3;
                project(ring, a, r*Math.sin(angle), PROFILE[j+1], r*Math.cos(angle));
                if (s == 0 || j == 0) continue;
                triangle(ring, b-3, a-3, b, null);
                triangle(ring, a-3, a, b, null);
            }
        }
    }

    private final class Shadow {
        double cx, cz, rx = 2, rz = 2;

        Shadow(List<Mesh> meshes, double height) {
            int n = 0;
            for (Mesh mesh : meshes) {
                float[] p = mesh.vertices;
                int step = STRIDE*Math.max(1, p.length/STRIDE/6000);
                for (int i = 0; i < p.length; i += step) {
                    if (p[i+1] > 1+.12*height) continue;
                    cx += p[i];
                    cz += p[i+2];
                    rx = Math.max(rx, Math.abs(p[i]));
                    rz = Math.max(rz, Math.abs(p[i+2]));
                    n++;
                }
            }
            cx /= Math.max(1,n);
            cz /= Math.max(1,n);
            rx *= 1.25;
            rz *= 1.25;
        }

        void draw() {
            for (int y = top; y < top+BAND; y++) {
                double up = (SIDE/2-y-.5)/FOCAL, t = (EYE_Y-1.02)/(SE-up*CE);
                double radial = EYE_RADIUS - t*(CE+up*SE);
                if (Math.abs(radial-SA*cx-CA*cz) > Math.max(rx,rz)) continue;
                for (int x = 0; x < SIDE; x++) {
                    int at = (y-top)*SIDE+x;
                    if (colors[at] != 0 || 1/t < depth[at]) continue;
                    double right = (x+.5-SIDE/2)*t/FOCAL;
                    double dx = (radial*SA+right*CA-cx)/rx, dz = (radial*CA-right*SA-cz)/rz;
                    double d = Math.sqrt(dx*dx+dz*dz);
                    if (d > 1) continue;
                    double fall = Math.max(0, d-.3)/.7, alpha = .42*Math.exp(-4.5*fall*fall);
                    colors[at] = (int) Math.round(255*alpha)<<24 | (int) Math.round(107*alpha)<<16
                            | (int) Math.round(52*alpha)<<8 | (int) Math.round(26*alpha);
                }
            }
        }
    }

    private int resolve(int at) {
        int a = 0, r = 0, g = 0, b = 0;
        for (int row = 0; row < SS; row++, at += SIDE) {
            for (int x = 0; x < SS; x++) {
                int pixel = colors[at+x];
                a += pixel>>>24;
                r += pixel>>16 & 255;
                g += pixel>>8 & 255;
                b += pixel & 255;
            }
        }
        if (a == 0) return 0;
        return ((a+8)/16)<<24 | ((255*r+a/2)/a)<<16 | ((255*g+a/2)/a)<<8 | (255*b+a/2)/a;
    }
}
