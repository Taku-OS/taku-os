package org.agentos.hardware;
/** Same registry surface as the device class, without Camera2 images. */
class FrameFanout {
    static final String JPEG = "jpeg", YUV = "yuv";
    volatile long lastImageNanos;
    static class Subscriber { final FrameRing ring; Subscriber(String format, int fps, int queue) { ring = new FrameRing(queue); } }
    final java.util.Map<String, Subscriber> items = new java.util.concurrent.ConcurrentHashMap<>();
    void add(String id, Subscriber s) { items.put(id, s); }
    Subscriber remove(String id) { return items.remove(id); }
    Subscriber get(String id) { return items.get(id); }
}
