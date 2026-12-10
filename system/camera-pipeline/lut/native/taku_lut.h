// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
#ifndef TAKU_LUT_H
#define TAKU_LUT_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/**
 * Trilinear 3D LUT application over opaque ARGB pixels.
 *
 * Bit-exact with org.taku.camera.lut.CubeLut#apply. Every float operation keeps the
 * same evaluation order as the Java source and callers must compile with
 * -ffp-contract=off so no FMA contraction changes a rounding step. Any divergence is
 * a bug in this file, not an acceptable difference.
 *
 * @param src       source pixels, opaque ARGB
 * @param dst       destination pixels, opaque ARGB
 * @param n         pixel count
 * @param samples   cube storage, blue-fastest, size^3*3 floats
 * @param size      cube edge length, 2..65
 * @param intensity 0..1 mix against identity
 * @param identity  optional Mix 0% endpoint, n pixels, may be NULL
 */
void taku_lut_apply(const unsigned int *src, unsigned int *dst, size_t n,
                    const float *samples, int size, float intensity,
                    const unsigned int *identity);

/* Optional preallocated pool diagnostics; absent on the default path. Values
 * are duration ns except mode/reason/worker count. CPU is each named thread's
 * own CPU time, never total process CPU. Worker start delay has wall only:
 * clocks belonging to different threads cannot be subtracted. */
enum { TAKU_POOL_DIAGNOSTIC_FIELDS=24, TAKU_POOL_SERIAL_MAX=640*480 };
enum {
    TAKU_POOL_MODE=0, TAKU_POOL_REASON,
    TAKU_POOL_CALLER_WALL, TAKU_POOL_CALLER_CPU,
    TAKU_POOL_WORKER0_DELAY, TAKU_POOL_WORKER0_WALL, TAKU_POOL_WORKER0_CPU,
    TAKU_POOL_WORKER1_DELAY, TAKU_POOL_WORKER1_WALL, TAKU_POOL_WORKER1_CPU,
    TAKU_POOL_RECLAIM_LOCK_WALL, TAKU_POOL_RECLAIM_LOCK_CPU,
    TAKU_POOL_CONDITION_WALL, TAKU_POOL_CONDITION_CPU,
    TAKU_POOL_JOIN_WALL, TAKU_POOL_JOIN_CPU, TAKU_POOL_DISPATCH_WALL,
    TAKU_POOL_RERENDER_WALL, TAKU_POOL_RERENDER_CPU, TAKU_POOL_WORKER_COUNT,
    TAKU_POOL_PUBLISH_LOCK_WALL, TAKU_POOL_PUBLISH_LOCK_CPU,
    TAKU_POOL_TOTAL_WALL, TAKU_POOL_TOTAL_CPU
};
enum {
    TAKU_POOL_USED=0, TAKU_POOL_SMALL=1, TAKU_POOL_ZERO_MIX=2,
    TAKU_POOL_ALIAS=3, TAKU_POOL_INVALID=4, TAKU_POOL_UNLINKED=5,
    TAKU_POOL_BUSY=6, TAKU_POOL_UNPREPARED=7,
    TAKU_POOL_ENV_CAPTURE=8, TAKU_POOL_ENV_APPLY=9
};
typedef struct { int64_t values[TAKU_POOL_DIAGNOSTIC_FIELDS]; } taku_pool_diagnostics;
void taku_lut_apply_diagnostic(const unsigned int *src, unsigned int *dst, size_t n,
                    const float *samples, int size, float intensity,
                    const unsigned int *identity, taku_pool_diagnostics *diagnostics);

/** Optional synchronous executor supplied by the already-prepared Film pool.
 * Pure-native callbacks write disjoint ranges and must not call Java/JNI.
 * Context/buffers remain borrowed until return. Zero means no job scheduled:
 * unavailable, unprepared or busy; caller then performs its complete serial pass.
 * This function never prepares or creates workers. */
typedef void (*taku_row_range_fn)(const void *context, size_t begin, size_t end);
int taku_row_pool_try_run(taku_row_range_fn run, const void *context, size_t units);
int taku_row_pool_try_run_diagnostic(taku_row_range_fn run, const void *context,
                    size_t units, taku_pool_diagnostics *diagnostics);

/** Trilinear lookup for one colour. Bit-exact with CubeLut#lookup. */
void taku_lut_lookup(const float *samples, int size, float r, float g, float b,
                     float out[3]);

#ifdef __cplusplus
}
#endif

#endif
