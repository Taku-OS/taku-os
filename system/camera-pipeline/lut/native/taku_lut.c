// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
#ifndef _POSIX_C_SOURCE
#define _POSIX_C_SOURCE 200809L
#endif
#include "taku_lut.h"
#include <string.h>
#include <time.h>
#include <stdint.h>

/*
 * The Java reference evaluates the cube corner lerps in one fixed order:
 *   bottom = lerp(lerp(c000, c100, tx), lerp(c010, c110, tx), ty)
 *   top    = lerp(lerp(c001, c101, tx), lerp(c011, c111, tx), ty)
 *   out    = lerp(bottom, top, tz)
 * with lerp(a,b,t) = a + (b-a)*t, computed in 32-bit float throughout.
 *
 * Matching it bit for bit means: keep -ffp-contract=off (no FMA), never reassociate,
 * and never switch the accumulator to double. The tests compare against the Java
 * output pixel by pixel, so any change here that looks like a harmless optimisation
 * will fail them.
 */

static inline float lerp32(float a, float b, float t) {
    return a + (b - a) * t;
}

static inline float clamp01(float v) {
    return v <= 0.0f ? 0.0f : (v >= 1.0f ? 1.0f : v);
}

/* Java's toByte: scale, bias by .5, truncate, clamp to 0..255. */
static inline unsigned int to_byte(float v) {
    float scaled = v * 255.0f + 0.5f;
    const float lower = scaled > 0.0f ? scaled : 0.0f;
    const float bounded = lower >= 255.0f ? 255.0f : lower;
    return (unsigned int) bounded;
}

/*
 * Java's mix is evaluated entirely in 32-bit float:
 *   Math.round(base + (graded - base) * intensity)
 * where Math.round(float) is floor(x + 0.5f). Computing this in double would round
 * differently for some inputs, so the float type here is deliberate.
 */
static inline unsigned int mix_byte(unsigned int base, unsigned int graded, float intensity) {
    const float value = (float) base + ((float) graded - (float) base) * intensity;
    const float shifted = value + 0.5f;
    return (unsigned int) (int) shifted;
}

static inline void lookup_cell(const float *samples, int base, int dx, int dy,
                               float tx, float ty, float tz, float out[3]) {
    const int dz = 3;
    for (int channel = 0; channel < 3; channel++) {
        const float c000 = samples[base + channel];
        const float c100 = samples[base + dx + channel];
        const float c010 = samples[base + dy + channel];
        const float c110 = samples[base + dx + dy + channel];
        const float c001 = samples[base + dz + channel];
        const float c101 = samples[base + dx + dz + channel];
        const float c011 = samples[base + dy + dz + channel];
        const float c111 = samples[base + dx + dy + dz + channel];
        const float bottom = lerp32(lerp32(c000, c100, tx), lerp32(c010, c110, tx), ty);
        const float top = lerp32(lerp32(c001, c101, tx), lerp32(c011, c111, tx), ty);
        out[channel] = lerp32(bottom, top, tz);
    }
}

void taku_lut_lookup(const float *samples, int size, float r, float g, float b,
                     float out[3]) {
    const int last = size - 1;
    const float x = clamp01(r) * (float) last;
    const float y = clamp01(g) * (float) last;
    const float z = clamp01(b) * (float) last;
    int x0 = (int) x, y0 = (int) y, z0 = (int) z;
    if (x0 >= last) x0 = last - 1;
    if (y0 >= last) y0 = last - 1;
    if (z0 >= last) z0 = last - 1;
    const float tx = x - (float) x0;
    const float ty = y - (float) y0;
    const float tz = z - (float) z0;
    const int s = size;
    const int s2 = size * size;
    const int base = (x0 * s2 + y0 * s + z0) * 3;
    lookup_cell(samples, base, s2 * 3, s * 3, tx, ty, tz, out);
}

static int lut_ranges_overlap(const void *left, size_t left_bytes,
                              const void *right, size_t right_bytes) {
    if (left == NULL || right == NULL) return 1;
    const uintptr_t a = (uintptr_t)left, b = (uintptr_t)right;
    if (left_bytes > UINTPTR_MAX - a || right_bytes > UINTPTR_MAX - b) return 1;
    return a < b + right_bytes && b < a + left_bytes;
}
static void taku_lut_apply_serial(const unsigned int *src, unsigned int *dst, size_t n,
                    const float *samples, int size, float intensity,
                    const unsigned int *identity) {
    // Zero mix is an opaque identity pass; do not evaluate the 3D table merely
    // to discard it. This is identical to the Java reference's final 0% branch.
    if (intensity == 0.0f) {
        const unsigned int *base = identity != NULL ? identity : src;
        for (size_t i = 0; i < n; i++) dst[i] = base[i] | 0xff000000u;
        return;
    }
    if (n == 0) return;
    // apply receives 8-bit channels, so each axis has exactly 256 coordinates.
    // Evaluate the original float operations once per value; this 4 KiB stack
    // table belongs to this call and never changes arbitrary-float lookup.
    struct byte_coordinate { int red, green, blue; float weight; } coordinates[256];
    const int last = size - 1, dx = size * size * 3, dy = size * 3;
    for (unsigned int value = 0; value < 256; value++) {
        const float channel = (float) value / 255.0f;
        const float scaled = clamp01(channel) * (float) last;
        int index = (int) scaled;
        if (index >= last) index = last - 1;
        coordinates[value].red = index * dx;
        coordinates[value].green = index * dy;
        coordinates[value].blue = index * 3;
        coordinates[value].weight = scaled - (float) index;
    }
    float rgb[3];
    const int cache_allowed=size>=2&&size<=65&&n<=SIZE_MAX/sizeof(*dst)
        &&!lut_ranges_overlap(dst,n*sizeof(*dst),src,n*sizeof(*src))
        &&!lut_ranges_overlap(dst,n*sizeof(*dst),samples,(size_t)size*size*size*3*sizeof(*samples))
        &&(identity==NULL||!lut_ranges_overlap(dst,n*sizeof(*dst),identity,n*sizeof(*identity)));
    unsigned int previous_rgb=0,previous_graded=0;int previous_valid=0;
    for (size_t i = 0; i < n; i++) {
        const unsigned int argb = src[i];
        const unsigned int rgb_key=argb&0x00ffffffu;
        unsigned int graded;
        if(cache_allowed&&previous_valid&&rgb_key==previous_rgb)graded=previous_graded;
        else {
        const struct byte_coordinate *r = &coordinates[(argb >> 16) & 255u];
        const struct byte_coordinate *g = &coordinates[(argb >> 8) & 255u];
        const struct byte_coordinate *b = &coordinates[argb & 255u];
        lookup_cell(samples, r->red + g->green + b->blue, dx, dy,
                    r->weight, g->weight, b->weight, rgb);
        graded = 0xff000000u
               | to_byte(rgb[0]) << 16
               | to_byte(rgb[1]) << 8
               | to_byte(rgb[2]);
        if(cache_allowed){previous_rgb=rgb_key;previous_graded=graded;previous_valid=1;}
        }
        if (intensity == 1.0f) {
            dst[i] = graded;
        } else {
            const unsigned int base = identity != NULL ? identity[i] : src[i];
            dst[i] = 0xff000000u
                   | mix_byte((base >> 16) & 255u, (graded >> 16) & 255u, intensity) << 16
                   | mix_byte((base >> 8) & 255u, (graded >> 8) & 255u, intensity) << 8
                   | mix_byte(base & 255u, graded & 255u, intensity);
        }
    }
}

/* A defined weak fallback keeps standalone C/JNI link flags unchanged on
 * Mach-O and ELF. The full runtime's Film object supplies the strong executor.
 * noinline also makes actual strong-over-weak dispatch directly testable. */
#if defined(__GNUC__) || defined(__clang__)
__attribute__((weak,noinline))
int taku_row_pool_try_run(taku_row_range_fn run,const void *context,size_t units) {
    (void)run;(void)context;(void)units;return 0;
}
__attribute__((weak,noinline))
int taku_row_pool_try_run_diagnostic(taku_row_range_fn run,const void *context,size_t units,
                                   taku_pool_diagnostics *diagnostics) {
    (void)run;(void)context;(void)units;
    if(diagnostics) {memset(diagnostics,0,sizeof(*diagnostics));diagnostics->values[TAKU_POOL_REASON]=TAKU_POOL_UNLINKED;}
    return 0;
}
#define TAKU_HAS_OPTIONAL_ROW_POOL 1
#else
#define TAKU_HAS_OPTIONAL_ROW_POOL 0
#endif
#if TAKU_HAS_OPTIONAL_ROW_POOL
typedef struct {
    const unsigned int *src, *identity;
    unsigned int *dst;
    const float *samples;
    int size;
    float intensity;
} LutJob;
static void lut_pixels(const void *context, size_t begin, size_t end) {
    const LutJob *job = (const LutJob *)context;
    taku_lut_apply_serial(job->src + begin, job->dst + begin, end - begin,
        job->samples, job->size, job->intensity,
        job->identity != NULL ? job->identity + begin : NULL);
}
#endif
static int64_t lut_diagnostic_now(clockid_t clock) {
    struct timespec value;
    if(clock_gettime(clock,&value)!=0)return -1;
    return (int64_t)value.tv_sec*1000000000LL+value.tv_nsec;
}
static int64_t lut_diagnostic_delta(int64_t end,int64_t start) {
    return start>=0&&end>=start?end-start:-1;
}
static void lut_apply(const unsigned int *src,unsigned int *dst,size_t n,
    const float *samples,int size,float intensity,const unsigned int *identity,
    taku_pool_diagnostics *diagnostics) {
    int64_t total_wall=0,total_cpu=0;
    if(diagnostics) {
        memset(diagnostics,0,sizeof(*diagnostics));
        total_wall=lut_diagnostic_now(CLOCK_MONOTONIC);
        total_cpu=lut_diagnostic_now(CLOCK_THREAD_CPUTIME_ID);
    }
#if TAKU_HAS_OPTIONAL_ROW_POOL
    int reason=n<=TAKU_POOL_SERIAL_MAX?TAKU_POOL_SMALL:
        intensity==0.0f?TAKU_POOL_ZERO_MIX:TAKU_POOL_INVALID;
    /* Preserve original whole-loop semantics whenever read/write ranges may
     * overlap; this also makes failed-worker serial rerender safe. */
    if(n>TAKU_POOL_SERIAL_MAX&&n<=SIZE_MAX/sizeof(*dst)&&size>=2&&size<=65
            &&intensity>0.0f&&intensity<=1.0f) {
        const size_t bytes=n*sizeof(*dst);
        const size_t cube_bytes=(size_t)size*(size_t)size*(size_t)size*3u*sizeof(*samples);
        if(!lut_ranges_overlap(dst,bytes,src,bytes)
                &&!lut_ranges_overlap(dst,bytes,samples,cube_bytes)
                &&(identity==NULL||!lut_ranges_overlap(dst,bytes,identity,bytes))) {
            const LutJob job={.src=src,.identity=identity,.dst=dst,.samples=samples,
                              .size=size,.intensity=intensity};
            const int completed=diagnostics?
                taku_row_pool_try_run_diagnostic(lut_pixels,&job,n,diagnostics):
                taku_row_pool_try_run(lut_pixels,&job,n);
            if(completed)goto done;
            reason=diagnostics?(int)diagnostics->values[TAKU_POOL_REASON]:TAKU_POOL_UNLINKED;
        } else reason=TAKU_POOL_ALIAS;
    }
#else
    int reason=TAKU_POOL_UNLINKED;
#endif
    if(diagnostics)diagnostics->values[TAKU_POOL_REASON]=reason;
    int64_t work_wall=0,work_cpu=0;
    if(diagnostics) {work_wall=lut_diagnostic_now(CLOCK_MONOTONIC);work_cpu=lut_diagnostic_now(CLOCK_THREAD_CPUTIME_ID);}
    taku_lut_apply_serial(src,dst,n,samples,size,intensity,identity);
    if(diagnostics) {
        diagnostics->values[TAKU_POOL_CALLER_CPU]=lut_diagnostic_delta(lut_diagnostic_now(CLOCK_THREAD_CPUTIME_ID),work_cpu);
        diagnostics->values[TAKU_POOL_CALLER_WALL]=lut_diagnostic_delta(lut_diagnostic_now(CLOCK_MONOTONIC),work_wall);
    }
done:
    if(diagnostics) {
        diagnostics->values[TAKU_POOL_TOTAL_CPU]=lut_diagnostic_delta(lut_diagnostic_now(CLOCK_THREAD_CPUTIME_ID),total_cpu);
        diagnostics->values[TAKU_POOL_TOTAL_WALL]=lut_diagnostic_delta(lut_diagnostic_now(CLOCK_MONOTONIC),total_wall);
    }
}
void taku_lut_apply(const unsigned int *src,unsigned int *dst,size_t n,
    const float *samples,int size,float intensity,const unsigned int *identity) {
    lut_apply(src,dst,n,samples,size,intensity,identity,NULL);
}
void taku_lut_apply_diagnostic(const unsigned int *src,unsigned int *dst,size_t n,
    const float *samples,int size,float intensity,const unsigned int *identity,
    taku_pool_diagnostics *diagnostics) {
    lut_apply(src,dst,n,samples,size,intensity,identity,diagnostics);
}
