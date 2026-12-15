// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.camera.lut;

/** Bounded allocation-free spatial/texture/layout pass after the full-strength SDR LUT. */
public final class NativeFilm {
    /** pin wall/CPU, core wall/CPU, release wall/CPU, copied-array bitmask.
     * CPU intervals cover the caller only and exclude native worker CPU. */
    public static final int LEGACY_DIAGNOSTIC_FIELDS = 7;
    public static final int POOL_DIAGNOSTIC_FIELDS = 24;
    /** The original seven JNI fields precede the optional fixed pool schema.
     * Worker work CPU is measured by that worker; caller CPU is not total CPU.
     * Dispatch-to-worker-start delay is wall time only, never cross-thread CPU. */
    public static final int DIAGNOSTIC_FIELDS = LEGACY_DIAGNOSTIC_FIELDS + POOL_DIAGNOSTIC_FIELDS;
    /** Opt-in caller scheduling/fault counters after the unchanged 31 JNI/pool
     * entries: valid, before errno, after errno, nvcsw, nivcsw, minflt, majflt.
     * Counts are missing (-1) unless valid==1; they are not off-CPU durations. */
    public static final int SCHEDULING_DIAGNOSTIC_OFFSET = DIAGNOSTIC_FIELDS;
    public static final int SCHEDULING_DIAGNOSTIC_FIELDS = 7;
    public static final int EXTENDED_DIAGNOSTIC_FIELDS = DIAGNOSTIC_FIELDS + SCHEDULING_DIAGNOSTIC_FIELDS;
    private static volatile int preparedWorkerCount;
    private NativeFilm() { }
    /** Explicit frame-external preparation. Resource failure keeps the complete serial pass. */
    public static synchronized boolean prepareWorkers() {
        NativeLut.requireAvailable();
        if (preparedWorkerCount == 2) return true;
        if (!prepareWorkersNative()) return false;
        preparedWorkerCount = 2;
        return true;
    }
    /** Successful native preparation observed by this process; zero does not relax the library requirement. */
    public static int preparedWorkerCount() { return preparedWorkerCount; }
    private static native boolean prepareWorkersNative();
    public static void apply(int[] original,int[] graded,int[] output,int width,int height,int rotation,
            FilmPreset preset,float mix,long timestampMs) {
        apply(original,graded,output,width,height,rotation,preset,mix,timestampMs,System.currentTimeMillis());
    }
    /** Explicit wall time makes date placement and calendar boundaries independently testable. */
    public static void apply(int[] original,int[] graded,int[] output,int width,int height,int rotation,
            FilmPreset preset,float mix,long timestampMs,long wallClockMs) {
        apply(original,graded,output,width,height,rotation,preset,mix,timestampMs,wallClockMs,null);
    }
    /** Optional caller-owned diagnostics; null leaves the production path uninstrumented. */
    public static void apply(int[] original,int[] graded,int[] output,int width,int height,int rotation,
            FilmPreset preset,float mix,long timestampMs,long wallClockMs,long[] diagnostics) {
        NativeLut.requireAvailable();
        if(diagnostics!=null&&diagnostics.length!=LEGACY_DIAGNOSTIC_FIELDS&&diagnostics.length!=DIAGNOSTIC_FIELDS&&diagnostics.length!=EXTENDED_DIAGNOSTIC_FIELDS)
            throw new IllegalArgumentException("Film diagnostic buffer must have 7, 31 or 38 entries");
        if(preset==null||original==null||graded==null||output==null)throw new IllegalArgumentException("Film preset and buffers required");
        if(width<1||height<1||width>1280||height>960||original.length!=width*height
                ||graded.length!=original.length||output.length!=original.length)throw new IllegalArgumentException("Film dimensions/buffer mismatch");
        if(output==original||output==graded)throw new IllegalArgumentException("Film output must not alias inputs");
        if(rotation!=0&&rotation!=90&&rotation!=180&&rotation!=270)throw new IllegalArgumentException("Film rotation must be 0/90/180/270");
        if(!Float.isFinite(mix)||mix<0||mix>1||timestampMs<0||wallClockMs<0||wallClockMs>253402300799999L)
            throw new IllegalArgumentException("Film mix/time outside range");
        if(diagnostics!=null) {
            java.util.Arrays.fill(diagnostics,0);
            if(diagnostics.length==EXTENDED_DIAGNOSTIC_FIELDS)
                java.util.Arrays.fill(diagnostics,SCHEDULING_DIAGNOSTIC_OFFSET+3,EXTENDED_DIAGNOSTIC_FIELDS,-1);
        }
        if(mix==0) {System.arraycopy(original,0,output,0,output.length);return;}
        applyNative(original,graded,output,width,height,rotation,preset.grainAmount,preset.grainSize,
            preset.vignette,preset.chromaticAberration,preset.softFocus,preset.sharpen,
            preset.texturePixels,preset.layerBlends,preset.layerOpacities,preset.layerSeeds,
            preset.frame,preset.dateEnabled,preset.utcOffsetMinutes,(int)Math.round((double)mix*65536),
            (int)(timestampMs/33),wallClockMs,diagnostics);
    }
    private static native void applyNative(int[] original,int[] graded,int[] output,int width,int height,int rotation,
        double grain,int grainSize,double vignette,double chromatic,double softFocus,double sharpen,
        int[] textures,int[] blends,int[] opacities,int[] seeds,int frame,boolean date,int utcOffset,
        int mix,int seed,long wallClockMs,long[] diagnostics);
}
