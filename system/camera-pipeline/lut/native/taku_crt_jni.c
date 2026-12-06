// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
#include <jni.h>
#include "taku_crt.h"

JNIEXPORT void JNICALL Java_org_taku_camera_lut_NativeCrt_applyNative(
    JNIEnv *env, jclass cls, jintArray original, jintArray graded, jintArray output,
    jint width, jint height, jint rotation, jint pixel, jint period, jint scan, jint noise,
    jint grainSize, jint grainRoughness, jdouble curvature, jintArray palette, jint mix, jint seed) {
    (void)cls;
    /* Copy the tiny palette before pinning. No JVM calls/allocations inside the pixel loop. */
    uint32_t colors[8];
    jsize count = (*env)->GetArrayLength(env, palette);
    if (count > 8) return; /* Public Java entry bounds all inputs. */
    if (count) (*env)->GetIntArrayRegion(env, palette, 0, count, (jint *)colors);
    if ((*env)->ExceptionCheck(env)) return;
    uint32_t *src = (*env)->GetPrimitiveArrayCritical(env, original, NULL);
    if (!src) return;
    uint32_t *look = (*env)->GetPrimitiveArrayCritical(env, graded, NULL);
    if (!look) { (*env)->ReleasePrimitiveArrayCritical(env, original, src, JNI_ABORT); return; }
    uint32_t *dst = (*env)->GetPrimitiveArrayCritical(env, output, NULL);
    if (dst) {
        taku_crt_apply(src, look, dst, width, height, rotation, pixel, period, scan, noise,
            grainSize, grainRoughness, curvature, colors, count, mix, (uint32_t)seed);
        (*env)->ReleasePrimitiveArrayCritical(env, output, dst, 0);
    }
    (*env)->ReleasePrimitiveArrayCritical(env, graded, look, JNI_ABORT);
    (*env)->ReleasePrimitiveArrayCritical(env, original, src, JNI_ABORT);
}
