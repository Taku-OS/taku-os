// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
#include "taku_crt.h"

static int clamp(int n) { return n < 0 ? 0 : n > 255 ? 255 : n; }
static uint32_t hash(uint32_t n) {
    n ^= n >> 16; n *= UINT32_C(0x7feb352d);
    n ^= n >> 15; n *= UINT32_C(0x846ca68b); return n ^ (n >> 16);
}

void taku_crt_apply(const uint32_t *original, const uint32_t *graded, uint32_t *output,
    int width, int height, int rotation, int pixel, int period, int scan, int noise,
    int grain_size, int grain_rough, double curvature, const uint32_t *palette, int colors,
    int mix, uint32_t seed) {
    const int turned = rotation == 90 || rotation == 270;
    const int w = turned ? height : width, h = turned ? width : height;
    const double inverse_w = 2.0 / w, inverse_h = 2.0 / h;
    for (int y = 0; y < height; y++) for (int x = 0; x < width; x++) {
        const int index = y * width + x;
        int u = x, v = y;
        if (rotation == 90) { u = height - 1 - y; v = x; }
        else if (rotation == 180) { u = width - 1 - x; v = height - 1 - y; }
        else if (rotation == 270) { u = y; v = width - 1 - x; }
        int su = u, sv = v, outside = 0;
        if (curvature > 0) {
            const double nx = (u + .5) * inverse_w - 1.0, ny = (v + .5) * inverse_h - 1.0;
            const double factor = 1.0 + curvature * (nx * nx + ny * ny);
            const double a = (u + .5 - w * .5) * factor + w * .5;
            const double b = (v + .5 - h * .5) * factor + h * .5;
            outside = a < 0 || a >= w || b < 0 || b >= h;
            if (!outside) { su = (int)a; sv = (int)b; }
        }
        uint32_t color = 0;
        if (!outside) {
            if (pixel > 1) {
                su = (su / pixel) * pixel + pixel / 2; if (su >= w) su = w - 1;
                sv = (sv / pixel) * pixel + pixel / 2; if (sv >= h) sv = h - 1;
            }
            int sx = su, sy = sv;
            if (rotation == 90) { sx = sv; sy = height - 1 - su; }
            else if (rotation == 180) { sx = width - 1 - su; sy = height - 1 - sv; }
            else if (rotation == 270) { sx = width - 1 - sv; sy = su; }
            color = graded[sy * width + sx];
            if (colors) {
                int best = 0, distance = 3 * 255 * 255 + 1;
                for (int c = 0; c < colors; c++) {
                    const int dr = (int)((color >> 16) & 255) - (int)((palette[c] >> 16) & 255);
                    const int dg = (int)((color >> 8) & 255) - (int)((palette[c] >> 8) & 255);
                    const int db = (int)(color & 255) - (int)(palette[c] & 255);
                    const int d = dr * dr + dg * dg + db * db;
                    if (d < distance) { distance = d; best = c; }
                }
                color = palette[best];
            }
        }
        const int gain = v % period >= period / 2 ? 65536 - scan : 65536;
        int grain = 0;
        if (noise && !outside) {
            uint32_t random;
            if (grain_size > 1) {
                /* Block grain repeats on a grid of grain_size upright pixels. */
                random = hash((uint32_t)((u / grain_size) * 8192 + v / grain_size) ^ hash(seed));
                if (grain_rough > 0) {
                    const uint32_t fine = hash((uint32_t)index ^ hash(seed + UINT32_C(1)));
                    random = (random * (uint32_t)(255 - grain_rough) + fine * (uint32_t)grain_rough + 127u) / 255u;
                }
            } else {
                random = hash((uint32_t)index ^ hash(seed));
            }
            const int centered = (int)(random % (uint32_t)(noise * 2 + 1)) - noise;
            /* Film grain peaks in the midtones and falls away toward black and white. */
            const int luma = (int)(((((color >> 16) & 255) * 77 + ((color >> 8) & 255) * 150 + (color & 255) * 29) >> 8));
            grain = (centered * (4 * luma * (255 - luma) / 255)) / 255;
        }
        uint32_t result = original[index] & UINT32_C(0xff000000);
        for (int shift = 0; shift <= 16; shift += 8) {
            const int channel = clamp((((int)((color >> shift) & 255) * gain + 32768) >> 16) + grain);
            const int base = (original[index] >> shift) & 255;
            result |= (uint32_t)((base * (65536 - mix) + channel * mix + 32768) >> 16) << shift;
        }
        output[index] = result;
    }
}
