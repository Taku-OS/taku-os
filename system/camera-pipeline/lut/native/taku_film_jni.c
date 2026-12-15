// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
#include <jni.h>
#include <time.h>
#include <errno.h>
#include <sys/resource.h>
#include "taku_film.h"

static jlong now_ns(clockid_t clock) {
    struct timespec value;
    if(clock_gettime(clock,&value)!=0)return -1;
    return (jlong)value.tv_sec*1000000000LL+(jlong)value.tv_nsec;
}

/* Optional caller-thread counters surround the timed core. They count events,
   not off-CPU duration, and exclude native worker counters. The two samples
   enclose the clock reads too; none of these observations is an atomic boundary. */
#define FILM_SCHEDULING_FIELDS 7
#define FILM_SCHEDULING_OFFSET (7+TAKU_POOL_DIAGNOSTIC_FIELDS)
static int thread_usage_sample(struct rusage *value) {
#if defined(RUSAGE_THREAD)
    return getrusage(RUSAGE_THREAD,value);
#else
    /* Host-only JNI correctness builds may not expose a per-thread API. Never
       substitute process-wide usage; Android/NDK supplies RUSAGE_THREAD. */
    (void)value;errno=ENOSYS;return -1;
#endif
}
static int sample_preserving_errno(struct rusage *value,int *failure) {
    const int previous_errno=errno;
    const int result=thread_usage_sample(value);
    *failure=result==0?0:errno;
    errno=previous_errno;
    return result==0;
}
static void scheduling_result(jlong *result,const struct rusage *before,const struct rusage *after,
        int before_valid,int after_valid,int before_error,int after_error) {
    result[0]=0;result[1]=before_error;result[2]=after_error;
    for(int index=3;index<FILM_SCHEDULING_FIELDS;index++)result[index]=-1;
    if(!before_valid||!after_valid)return;
    const long first[4]={before->ru_nvcsw,before->ru_nivcsw,before->ru_minflt,before->ru_majflt};
    const long last[4]={after->ru_nvcsw,after->ru_nivcsw,after->ru_minflt,after->ru_majflt};
    for(int index=0;index<4;index++)if(first[index]<0||last[index]<first[index])return;
    result[0]=1;
    for(int index=0;index<4;index++)result[3+index]=(jlong)last[index]-(jlong)first[index];
}

JNIEXPORT jboolean JNICALL Java_org_taku_camera_lut_NativeFilm_prepareWorkersNative(JNIEnv *env,jclass cls) {
    (void)env;(void)cls;
    /* Called only by explicit frame-external Java preparation, never while a
       pixel array is critical. Failed resources retain the full serial path. */
    return taku_film_pool_prepare()?JNI_TRUE:JNI_FALSE;
}

JNIEXPORT void JNICALL Java_org_taku_camera_lut_NativeFilm_applyNative(JNIEnv *env,jclass cls,
    jintArray original,jintArray graded,jintArray output,jint width,jint height,jint rotation,
    jdouble grain,jint grain_size,jdouble vignette,jdouble chromatic,jdouble soft_focus,jdouble sharpen,
    jintArray textures,jintArray blends,jintArray opacities,jintArray seeds,jint frame,jboolean date,
    jint utc_offset,jint mix,jint seed,jlong wall_clock_ms,jlongArray diagnostics) {
    (void)cls;
    int modes[4],alpha[4],policy[4];
    jsize layers=(*env)->GetArrayLength(env,blends);
    if(layers>4)return;
    if(layers) {
        (*env)->GetIntArrayRegion(env,blends,0,layers,(jint*)modes);
        (*env)->GetIntArrayRegion(env,opacities,0,layers,(jint*)alpha);
        (*env)->GetIntArrayRegion(env,seeds,0,layers,(jint*)policy);
    }
    if((*env)->ExceptionCheck(env))return;
    const jsize diagnostic_count=diagnostics?(*env)->GetArrayLength(env,diagnostics):0;
    if(diagnostics&&diagnostic_count!=7&&diagnostic_count!=7+TAKU_POOL_DIAGNOSTIC_FIELDS
            &&diagnostic_count!=FILM_SCHEDULING_OFFSET+FILM_SCHEDULING_FIELDS)return;
    const int extended=diagnostic_count>7;
    const int scheduling=diagnostic_count==FILM_SCHEDULING_OFFSET+FILM_SCHEDULING_FIELDS;
    struct rusage usage_before,usage_after;int before_valid=0,after_valid=0,before_error=0,after_error=0;
    jlong times[FILM_SCHEDULING_OFFSET+FILM_SCHEDULING_FIELDS]={0},pin_wall=0,pin_cpu=0,core_wall=0,core_cpu=0,release_wall=0,release_cpu=0;
    taku_pool_diagnostics pool={0};
    if(scheduling)for(int index=3;index<FILM_SCHEDULING_FIELDS;index++)times[FILM_SCHEDULING_OFFSET+index]=-1;
    if(diagnostics) {pin_wall=now_ns(CLOCK_MONOTONIC);pin_cpu=now_ns(CLOCK_THREAD_CPUTIME_ID);}
    jboolean texture_copy=JNI_FALSE,src_copy=JNI_FALSE,look_copy=JNI_FALSE,dst_copy=JNI_FALSE;
    uint32_t *texture=NULL;
    if(layers) {texture=(*env)->GetPrimitiveArrayCritical(env,textures,diagnostics?&texture_copy:NULL);if(!texture)return;}
    uint32_t *src=(*env)->GetPrimitiveArrayCritical(env,original,diagnostics?&src_copy:NULL);
    uint32_t *look=NULL,*dst=NULL;
    if(src)look=(*env)->GetPrimitiveArrayCritical(env,graded,diagnostics?&look_copy:NULL);
    if(look)dst=(*env)->GetPrimitiveArrayCritical(env,output,diagnostics?&dst_copy:NULL);
    if(diagnostics) {times[1]=now_ns(CLOCK_THREAD_CPUTIME_ID)-pin_cpu;
        times[0]=now_ns(CLOCK_MONOTONIC)-pin_wall;
        times[6]=(texture_copy?1:0)|(src_copy?2:0)|(look_copy?4:0)|(dst_copy?8:0);}
    if(scheduling&&dst)before_valid=sample_preserving_errno(&usage_before,&before_error);
    /* Each CPU interval is enclosed by its own wall interval. Separate phase
       boundaries also prevent an interruption between clocks crossing phases. */
    if(diagnostics) {core_wall=now_ns(CLOCK_MONOTONIC);core_cpu=now_ns(CLOCK_THREAD_CPUTIME_ID);}
    if(dst) {
        /* Synchronous completion includes every pure native worker. No worker
           receives a JNIEnv or calls Java; the dispatch gate is trylock-only.
           All row jobs finish before any critical array is released below. */
        if(extended)taku_film_apply_diagnostic(src,look,dst,width,height,rotation,grain,grain_size,vignette,chromatic,soft_focus,
            sharpen,texture,modes,alpha,policy,layers,frame,date,utc_offset,mix,(uint32_t)seed,(int64_t)wall_clock_ms,&pool);
        else taku_film_apply(src,look,dst,width,height,rotation,grain,grain_size,vignette,chromatic,soft_focus,
            sharpen,texture,modes,alpha,policy,layers,frame,date,utc_offset,mix,(uint32_t)seed,(int64_t)wall_clock_ms);
    }
    if(diagnostics) {times[3]=now_ns(CLOCK_THREAD_CPUTIME_ID)-core_cpu;
        times[2]=now_ns(CLOCK_MONOTONIC)-core_wall;}
    if(scheduling&&dst) {
        after_valid=sample_preserving_errno(&usage_after,&after_error);
        scheduling_result(times+FILM_SCHEDULING_OFFSET,&usage_before,&usage_after,before_valid,after_valid,before_error,after_error);
    }
    if(diagnostics) {release_wall=now_ns(CLOCK_MONOTONIC);release_cpu=now_ns(CLOCK_THREAD_CPUTIME_ID);}
    if(dst)(*env)->ReleasePrimitiveArrayCritical(env,output,dst,0);
    if(look)(*env)->ReleasePrimitiveArrayCritical(env,graded,look,JNI_ABORT);
    if(src)(*env)->ReleasePrimitiveArrayCritical(env,original,src,JNI_ABORT);
    if(texture)(*env)->ReleasePrimitiveArrayCritical(env,textures,texture,JNI_ABORT);
    if(diagnostics) {times[5]=now_ns(CLOCK_THREAD_CPUTIME_ID)-release_cpu;
        times[4]=now_ns(CLOCK_MONOTONIC)-release_wall;
        /* No managed call or allocation occurs while any pixel array is critical. */
        if(extended)for(int i=0;i<TAKU_POOL_DIAGNOSTIC_FIELDS;i++)times[7+i]=(jlong)pool.values[i];
        /* Preserve an acquisition exception: no managed write is permitted
           with it pending, even after every critical array was released. */
        if(!(*env)->ExceptionCheck(env))
            (*env)->SetLongArrayRegion(env,diagnostics,0,diagnostic_count,times);}
}
