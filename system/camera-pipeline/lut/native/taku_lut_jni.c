// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
#include <jni.h>
#include <time.h>
#include "taku_lut.h"

/*
 * Thin JNI glue around taku_lut_apply. One call per frame, so the JNI boundary cost is
 * amortised over ~900k pixels and does not need to be worked around.
 *
 * Arrays are pinned with GetPrimitiveArrayCritical: the call is short, purely
 * computational, and never calls back into the JVM, which is the contract JNI requires
 * for that pair.
 */

/* Optional diagnostics deliberately use a separate JNI entry. The original
 * applyCritical body below is unchanged and performs no extra clock reads.
 * Thread CPU measures the caller, not total process or native worker CPU. */
static jlong now_ns(clockid_t clock) {
    struct timespec value;
    if (clock_gettime(clock, &value) != 0) return -1;
    return (jlong)value.tv_sec * 1000000000LL + (jlong)value.tv_nsec;
}

JNIEXPORT void JNICALL
Java_org_taku_camera_lut_NativeLut_applyCritical(
        JNIEnv *env, jclass cls,
        jintArray src, jintArray dst, jint n,
        jfloatArray samples, jint size, jfloat intensity, jintArray identity) {
    (void) cls;
    if (src == NULL || dst == NULL || samples == NULL) return;
    if (n <= 0) return;

    unsigned int *srcPtr = (*env)->GetPrimitiveArrayCritical(env, src, NULL);
    if (srcPtr == NULL) return;
    unsigned int *dstPtr = (*env)->GetPrimitiveArrayCritical(env, dst, NULL);
    if (dstPtr == NULL) {
        (*env)->ReleasePrimitiveArrayCritical(env, src, srcPtr, JNI_ABORT);
        return;
    }
    float *cubePtr = (*env)->GetPrimitiveArrayCritical(env, samples, NULL);
    if (cubePtr == NULL) {
        (*env)->ReleasePrimitiveArrayCritical(env, dst, dstPtr, 0);
        (*env)->ReleasePrimitiveArrayCritical(env, src, srcPtr, JNI_ABORT);
        return;
    }
    unsigned int *identityPtr = NULL;
    if (identity != NULL) {
        identityPtr = (*env)->GetPrimitiveArrayCritical(env, identity, NULL);
    }

    taku_lut_apply(srcPtr, dstPtr, (size_t) n, cubePtr, (int) size,
                   (float) intensity, identityPtr);

    if (identityPtr != NULL) (*env)->ReleasePrimitiveArrayCritical(env, identity, identityPtr, JNI_ABORT);
    (*env)->ReleasePrimitiveArrayCritical(env, samples, cubePtr, JNI_ABORT);
    (*env)->ReleasePrimitiveArrayCritical(env, dst, dstPtr, 0);
    (*env)->ReleasePrimitiveArrayCritical(env, src, srcPtr, JNI_ABORT);
}

JNIEXPORT void JNICALL
Java_org_taku_camera_lut_NativeLut_applyCriticalDiagnostic(
        JNIEnv *env, jclass cls,
        jintArray src, jintArray dst, jint n,
        jfloatArray samples, jint size, jfloat intensity, jintArray identity,
        jlongArray diagnostics) {
    if (diagnostics == NULL) {
        Java_org_taku_camera_lut_NativeLut_applyCritical(
            env, cls, src, dst, n, samples, size, intensity, identity);
        return;
    }
    if (src == NULL || dst == NULL || samples == NULL || n <= 0) return;

    const jsize diagnostic_count=(*env)->GetArrayLength(env,diagnostics);
    if(diagnostic_count!=7&&diagnostic_count!=7+TAKU_POOL_DIAGNOSTIC_FIELDS)return;
    const int extended=diagnostic_count>7;
    jlong times[7+TAKU_POOL_DIAGNOSTIC_FIELDS]={0};
    taku_pool_diagnostics pool={0};
    jboolean src_copy = JNI_FALSE, dst_copy = JNI_FALSE;
    jboolean cube_copy = JNI_FALSE, identity_copy = JNI_FALSE;
    unsigned int *srcPtr = NULL, *dstPtr = NULL, *identityPtr = NULL;
    float *cubePtr = NULL;
    const jlong pin_wall = now_ns(CLOCK_MONOTONIC);
    const jlong pin_cpu = now_ns(CLOCK_THREAD_CPUTIME_ID);
    srcPtr = (*env)->GetPrimitiveArrayCritical(env, src, &src_copy);
    if (srcPtr != NULL) dstPtr = (*env)->GetPrimitiveArrayCritical(env, dst, &dst_copy);
    if (dstPtr != NULL) cubePtr = (*env)->GetPrimitiveArrayCritical(env, samples, &cube_copy);
    if (cubePtr != NULL && identity != NULL)
        identityPtr = (*env)->GetPrimitiveArrayCritical(env, identity, &identity_copy);
    times[1] = now_ns(CLOCK_THREAD_CPUTIME_ID) - pin_cpu;
    times[0] = now_ns(CLOCK_MONOTONIC) - pin_wall;
    times[6] = (src_copy ? 1 : 0) | (dst_copy ? 2 : 0)
             | (cube_copy ? 4 : 0) | (identity_copy ? 8 : 0);

    if (cubePtr != NULL) {
        /* Independent W/C boundaries keep each CPU interval inside its wall
         * interval, even when interrupted between adjacent clock reads. */
        const jlong core_wall = now_ns(CLOCK_MONOTONIC);
        const jlong core_cpu = now_ns(CLOCK_THREAD_CPUTIME_ID);
        if(extended)taku_lut_apply_diagnostic(srcPtr,dstPtr,(size_t)n,cubePtr,(int)size,
                                              (float)intensity,identityPtr,&pool);
        else taku_lut_apply(srcPtr,dstPtr,(size_t)n,cubePtr,(int)size,(float)intensity,identityPtr);
        times[3] = now_ns(CLOCK_THREAD_CPUTIME_ID) - core_cpu;
        times[2] = now_ns(CLOCK_MONOTONIC) - core_wall;
    }

    const jlong release_wall = now_ns(CLOCK_MONOTONIC);
    const jlong release_cpu = now_ns(CLOCK_THREAD_CPUTIME_ID);
    if (identityPtr != NULL)
        (*env)->ReleasePrimitiveArrayCritical(env, identity, identityPtr, JNI_ABORT);
    if (cubePtr != NULL)
        (*env)->ReleasePrimitiveArrayCritical(env, samples, cubePtr, JNI_ABORT);
    if (dstPtr != NULL)
        (*env)->ReleasePrimitiveArrayCritical(env, dst, dstPtr, 0);
    if (srcPtr != NULL)
        (*env)->ReleasePrimitiveArrayCritical(env, src, srcPtr, JNI_ABORT);
    times[5] = now_ns(CLOCK_THREAD_CPUTIME_ID) - release_cpu;
    times[4] = now_ns(CLOCK_MONOTONIC) - release_wall;
    /* No managed diagnostics access occurs until every critical array is released.
     * Preserve a pending array-acquisition exception instead of making a forbidden
     * managed-array write with that exception pending. Java already cleared times. */
    if(extended)for(int i=0;i<TAKU_POOL_DIAGNOSTIC_FIELDS;i++)times[7+i]=(jlong)pool.values[i];
    if (!(*env)->ExceptionCheck(env))
        (*env)->SetLongArrayRegion(env, diagnostics, 0, diagnostic_count, times);
}

/** Single-colour lookup, used by the bit-exact comparison test. */
JNIEXPORT void JNICALL
Java_org_taku_camera_lut_NativeLut_lookup(
        JNIEnv *env, jclass cls,
        jfloatArray samples, jint size, jfloat r, jfloat g, jfloat b,
        jfloatArray out) {
    (void) cls;
    if (samples == NULL || out == NULL) return;
    float *cubePtr = (*env)->GetPrimitiveArrayCritical(env, samples, NULL);
    if (cubePtr == NULL) return;
    float *outPtr = (*env)->GetPrimitiveArrayCritical(env, out, NULL);
    if (outPtr == NULL) {
        (*env)->ReleasePrimitiveArrayCritical(env, samples, cubePtr, JNI_ABORT);
        return;
    }
    taku_lut_lookup(cubePtr, (int) size, (float) r, (float) g, (float) b, outPtr);
    (*env)->ReleasePrimitiveArrayCritical(env, out, outPtr, 0);
    (*env)->ReleasePrimitiveArrayCritical(env, samples, cubePtr, JNI_ABORT);
}
