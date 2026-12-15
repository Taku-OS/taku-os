// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
#ifndef TAKU_CRT_H
#define TAKU_CRT_H
#include <stdint.h>
/* Caller validates bounded dimensions and distinct output before entering the loop. */
void taku_crt_apply(const uint32_t *original, const uint32_t *graded, uint32_t *output,
    int width, int height, int rotation, int pixel, int period, int scan, int noise,
    int grain_size, int grain_rough, double curvature, const uint32_t *palette, int colors,
    int mix, uint32_t seed);
#endif
