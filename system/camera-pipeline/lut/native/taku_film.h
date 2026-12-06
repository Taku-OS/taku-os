// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
#ifndef TAKU_FILM_H
#define TAKU_FILM_H
#include <stdint.h>
#include "taku_lut.h"
/* Encoded-sRGB, opaque builtin 128x128 textures; Java validates and preloads the contract.
 * Upright coordinates orient the overlays; source dimensions and pixel order are preserved.
 * Every operator uses the fully graded image; only the final result is mixed with original. */
void taku_film_apply(const uint32_t *original,const uint32_t *graded,uint32_t *output,
    int width,int height,int rotation,double grain,int grain_size,double vignette,
    double chromatic,double soft_focus,double sharpen,const uint32_t *textures,
    const int *blends,const int *opacities,const int *seeds,int layers,int frame,
    int date,int utc_offset,int mix,uint32_t seed,int64_t wall_clock_ms);
void taku_film_apply_diagnostic(const uint32_t *original,const uint32_t *graded,uint32_t *output,
    int width,int height,int rotation,double grain,int grain_size,double vignette,
    double chromatic,double soft_focus,double sharpen,const uint32_t *textures,
    const int *blends,const int *opacities,const int *seeds,int layers,int frame,
    int date,int utc_offset,int mix,uint32_t seed,int64_t wall_clock_ms,
    taku_pool_diagnostics *diagnostics);
/* Shared LUT/Film workers: prepare only outside captured frame work; failure retains serial output. */
int taku_film_pool_prepare(void);
void taku_film_pool_shutdown(void);
#endif
