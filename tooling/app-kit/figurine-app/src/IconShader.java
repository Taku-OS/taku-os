package org.agentos.generated.figurine;

import org.agentos.generated.figurine.GlbScene.Image;
import org.agentos.generated.figurine.GlbScene.Mesh;
import org.agentos.generated.figurine.GlbScene.Texture;

/** The icon studio in world coordinates. Reuse per-fragment scratch across the whole render. */
final class IconShader {
    private static final double[][] LAMPS = {
            {-.2587, .7361, .6255, 2.2700, 2.1504, 2.1114},
            { .1910, .5145,-.8360, 4.1100, 3.7182, 2.7059},
            { .7537,-.2182, .6199,  .3200,  .2762,  .1746}
    };
    private static final double[] SH0 = {2.3374, 2.2942, 2.2413}, SH1 = {.7676, .7897, .8508};
    private static final double[] LINEAR = new double[256], SRGB = new double[256];
    static {
        for (int i = 0; i < 256; i++) {
            double v = i / 255.0;
            LINEAR[i] = v;
            SRGB[i] = v <= .04045 ? v / 12.92 : Math.pow((v + .055) / 1.055, 2.4);
        }
    }
    private final double[] sample = new double[3], diffuse = new double[3], f0 = new double[3];
    private final double[] spec = new double[3], rgb = new double[3];

    // Bilinear, as WebGL filters: each of the four neighbouring texels wraps along its own axis.
    private void sample(Texture map, double u, double v, double[] decode) {
        Image image = map.image;
        int w = image.w, h = image.h;
        double x = map.s.fold(u)*w - .5, y = map.t.fold(v)*h - .5;
        int column = (int) Math.floor(x), row = (int) Math.floor(y);
        x -= column;
        y -= row;
        int left = map.s.texel(column, w), right = map.s.texel(column+1, w);
        int top = map.t.texel(row, h)*w, bottom = map.t.texel(row+1, h)*w;
        int a = image.pixels[top+left], b = image.pixels[top+right];
        int c = image.pixels[bottom+left], d = image.pixels[bottom+right];
        for (int i = 0; i < 3; i++) {
            int shift = 16 - 8*i;
            sample[i] = (1-y)*((1-x)*decode[a>>shift & 255] + x*decode[b>>shift & 255])
                    + y*((1-x)*decode[c>>shift & 255] + x*decode[d>>shift & 255]);
        }
    }

    private static double length(double x, double y, double z) {
        return Math.sqrt(x*x + y*y + z*z);
    }

    private static double clamp(double v) {
        return Math.min(1, Math.max(0, v));
    }

    int shade(Mesh mesh, int a, int b, int c, double i, double j, double k, int face) {
        float[] p = mesh.vertices;
        double u = i*p[a+6]+j*p[b+6]+k*p[c+6], v = i*p[a+7]+j*p[b+7]+k*p[c+7];
        double nx = i*p[a+3]+j*p[b+3]+k*p[c+3], ny = i*p[a+4]+j*p[b+4]+k*p[c+4];
        double nz = i*p[a+5]+j*p[b+5]+k*p[c+5];
        double scale = face / length(nx, ny, nz);
        nx *= scale;
        ny *= scale;
        nz *= scale;
        if (mesh.normal != null) {
            sample(mesh.normal, u, v, LINEAR);
            double x1 = p[b]-p[a], y1 = p[b+1]-p[a+1], z1 = p[b+2]-p[a+2];
            double x2 = p[c]-p[a], y2 = p[c+1]-p[a+1], z2 = p[c+2]-p[a+2];
            double u1 = p[b+6]-p[a+6], v1 = p[b+7]-p[a+7], u2 = p[c+6]-p[a+6], v2 = p[c+7]-p[a+7];
            double px = y2*nz-z2*ny, py = z2*nx-x2*nz, pz = x2*ny-y2*nx;
            double qx = ny*z1-nz*y1, qy = nz*x1-nx*z1, qz = nx*y1-ny*x1;
            double tx = px*u1+qx*u2, ty = py*u1+qy*u2, tz = pz*u1+qz*u2;
            double bx = px*v1+qx*v2, by = py*v1+qy*v2, bz = pz*v1+qz*v2;
            double det = Math.max(tx*tx+ty*ty+tz*tz, bx*bx+by*by+bz*bz);
            double s = det == 0 ? 0 : face * mesh.normalScale / Math.sqrt(det);
            double mx = s*(2*sample[0]-1), my = -s*(2*sample[1]-1), mz = 2*sample[2]-1;
            nx = tx*mx+bx*my+nx*mz;
            ny = ty*mx+by*my+ny*mz;
            nz = tz*mx+bz*my+nz*mz;
            double len = length(nx, ny, nz);
            nx /= len;
            ny /= len;
            nz /= len;
        }
        double rough = mesh.roughness, metal = mesh.metalness;
        if (mesh.orm != null) {
            sample(mesh.orm, u, v, LINEAR);
            rough *= sample[1];
            metal *= sample[2];
        }
        if (mesh.color != null) sample(mesh.color, u, v, SRGB);
        for (int ch = 0; ch < 3; ch++) {
            double base = mesh.base[ch] * (mesh.color == null ? 1 : sample[ch]);
            diffuse[ch] = base * (1-metal) / Math.PI;
            f0[ch] = .04*(1-metal) + base*metal;
            rgb[ch] = 0;
        }
        double vx = FigurineIcon.EYE_X - (i*p[a]+j*p[b]+k*p[c]);
        double vy = FigurineIcon.EYE_Y - (i*p[a+1]+j*p[b+1]+k*p[c+1]);
        double vz = FigurineIcon.EYE_Z - (i*p[a+2]+j*p[b+2]+k*p[c+2]);
        double len = length(vx, vy, vz);
        return light(nx, ny, nz, vx/len, vy/len, vz/len, Math.max(.0525, clamp(rough)));
    }

    private int light(double nx, double ny, double nz, double vx, double vy, double vz, double rough) {
        double dot = nx*vx+ny*vy+nz*vz, nv = clamp(dot);
        double a2 = rough*rough*rough*rough;
        for (double[] lamp : LAMPS) {
            double nl = clamp(nx*lamp[0]+ny*lamp[1]+nz*lamp[2]);
            if (nl == 0) continue;
            double x = vx+lamp[0], y = vy+lamp[1], z = vz+lamp[2], len = length(x,y,z);
            double nh = clamp((nx*x+ny*y+nz*z)/len), vh = clamp((vx*x+vy*y+vz*z)/len);
            double f = 1-vh;
            f = f*f*f*f*f;
            double d = nh*nh*(a2-1)+1;
            double visibility = .5 / Math.max(1e-6, nl*Math.sqrt(a2+(1-a2)*nv*nv) + nv*Math.sqrt(a2+(1-a2)*nl*nl));
            double ggx = a2 * visibility / (Math.PI*d*d);
            for (int ch = 0; ch < 3; ch++) {
                rgb[ch] += nl*lamp[ch+3]*(diffuse[ch] + (f0[ch]+(1-f0[ch])*f)*ggx);
            }
        }
        double t = Math.min((1-rough)*(1-rough), Math.pow(2, -9.28*nv))*(1-rough) + .0425-.0275*rough;
        double remaining = 1;
        for (int ch = 0; ch < 3; ch++) {
            spec[ch] = f0[ch]*(1.04-.572*rough-1.04*t) + 1.04*t+.022*rough-.04;
            remaining = Math.min(remaining, 1-spec[ch]);
        }
        for (int ch = 0; ch < 3; ch++) {
            rgb[ch] += diffuse[ch]*remaining*irradiance(ch, nx, ny, nz)
                    + spec[ch]*irradiance(ch, 2*dot*nx-vx, 2*dot*ny-vy, 2*dot*nz-vz)/Math.PI;
            rgb[ch] *= 1.1;
        }
        return neutral();
    }

    // SH coefficients 2 through 8 are achromatic in the baked room probe.
    private static double irradiance(int ch, double x, double y, double z) {
        return Math.max(0, .886227*SH0[ch] + 1.023328*(SH1[ch]*y+.6188*z+.0873*x)
                + .858086*(.0935*x*y+.6302*y*z-.0881*x*z) + .2011*(.743125*z*z-.247708)
                - .429043*.5847*(x*x-y*y));
    }

    private int neutral() {
        double x = Math.min(rgb[0], Math.min(rgb[1], rgb[2]));
        double offset = x < .08 ? x-6.25*x*x : .04;
        double peak = Math.max(rgb[0], Math.max(rgb[1], rgb[2])) - offset;
        double scale = 1, add = 0;
        if (peak >= .76) {
            double q = 1-.0576/(peak-.52), weight = 1/(1+.15*(peak-q));
            scale = weight*q/peak;
            add = (1-weight)*q;
        }
        int color = 255;
        for (double channel : rgb) {
            double v = clamp((channel-offset)*scale+add);
            double srgb = v <= .0031308 ? 12.92*v : 1.055*Math.pow(v, 1/2.4)-.055;
            color = color<<8 | (int) Math.round(255*srgb);
        }
        return color;
    }
}
