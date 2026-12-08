package org.agentos.hardware;
/** Scriptable stand-in for Camera2: counts opens/closes, can fail configure, can run hooks mid-call. */
class Camera2Backend implements CameraHub.Backend {
    static final int MAX_LONG_SIDE = 1280;
    interface Surfaces { android.view.Surface surface(String id); }
    interface Lost { void lost(String reason); }
    interface BufferLost { void bufferLost(String id); }
    volatile int opened, closed, failConfigures;
    volatile boolean open;
    volatile Runnable beforeOpen = () -> {}, afterRepeat = () -> {};
    private final Surfaces surfaces;
    Camera2Backend(android.content.Context c, Surfaces s, FrameFanout f, Lost l) { surfaces = s; }
    @Override public boolean available(String id) { android.view.Surface s = surfaces.surface(id); return s != null && s.isValid(); }
    void onBufferLost(BufferLost l) {}
    public void open() { beforeOpen.run(); opened++; open = true; }
    public void close() { if (open) closed++; open = false; }
    public void configure(java.util.List<String> outputs) throws HardwareError {
        if (failConfigures > 0) { failConfigures--; throw new HardwareError(HardwareError.CAMERA_UNAVAILABLE, "configuration rejected"); }
        for (String id : outputs) {
            if (!CameraHub.READER.equals(id) && surfaces.surface(id) == null) throw new HardwareError(HardwareError.CAMERA_UNAVAILABLE, "output " + id + " is gone");
        }
    }
    public void repeat(java.util.List<String> targets) { afterRepeat.run(); }
    android.util.Size size() { return new android.util.Size(); }
    java.util.List<android.util.Size> consumerSizes() { return java.util.List.of(size()); }
    int sensorOrientation() { return 90; }
    int timestampSource() { return 1; }
}
