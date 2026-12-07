// SPDX-License-Identifier: Apache-2.0
package org.agentos.hardware;

import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.YuvImage;
import android.media.Image;
import android.media.ImageReader;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Turns reader images into frame records for each subscriber at its own rate. Each frame is encoded at
 * most once per format, and only when some subscriber is due, so idle subscribers cost nothing.
 */
final class FrameFanout implements ImageReader.OnImageAvailableListener {
    static final String JPEG = "jpeg";
    static final String YUV = "yuv";
    static final int JPEG_QUALITY = 85;

    static final class Subscriber {
        final String format;
        final long intervalNanos;
        final FrameRing ring;
        long lastSent = Long.MIN_VALUE / 2;

        Subscriber(String format, int fps, int queue) {
            this.format = format;
            this.intervalNanos = 1_000_000_000L / Math.max(1, fps);
            this.ring = new FrameRing(queue);
        }
    }

    private final Map<String, Subscriber> subscribers = new ConcurrentHashMap<>();
    private long sequence;
    /** elapsedRealtimeNanos of the last reader image, for stall detection. */
    volatile long lastImageNanos;

    void add(String id, Subscriber subscriber) {
        subscribers.put(id, subscriber);
    }

    Subscriber remove(String id) {
        return subscribers.remove(id);
    }

    Subscriber get(String id) {
        return subscribers.get(id);
    }

    @Override public void onImageAvailable(ImageReader reader) {
        Image image;
        try {
            image = reader.acquireLatestImage();
        } catch (IllegalStateException closed) {
            return;
        }
        if (image == null) return;
        lastImageNanos = android.os.SystemClock.elapsedRealtimeNanos();
        try {
            long timestamp = image.getTimestamp();
            byte[] jpeg = null;
            byte[] yuv = null;
            long seq = ++sequence;
            for (Subscriber subscriber : subscribers.values()) {
                if (timestamp - subscriber.lastSent < subscriber.intervalNanos - 2_000_000L) continue;
                subscriber.lastSent = timestamp;
                byte[] payload;
                int format;
                if (YUV.equals(subscriber.format)) {
                    if (yuv == null) yuv = i420(image);
                    payload = yuv;
                    format = FrameRing.FORMAT_YUV_420_888;
                } else {
                    if (jpeg == null) jpeg = jpeg(image);
                    payload = jpeg;
                    format = FrameRing.FORMAT_JPEG;
                }
                subscriber.ring.offer(new FrameRing.Frame(seq, timestamp, image.getWidth(), image.getHeight(), format, payload));
            }
        } finally {
            image.close();
        }
    }

    /** Planar I420 (Y, then U, then V) without row padding. */
    static byte[] i420(Image image) {
        int width = image.getWidth();
        int height = image.getHeight();
        byte[] out = new byte[width * height * 3 / 2];
        int offset = 0;
        for (int plane = 0; plane < 3; plane++) {
            Image.Plane p = image.getPlanes()[plane];
            int w = plane == 0 ? width : width / 2;
            int h = plane == 0 ? height : height / 2;
            ByteBuffer buffer = p.getBuffer();
            int rowStride = p.getRowStride();
            int pixelStride = p.getPixelStride();
            for (int row = 0; row < h; row++) {
                int base = row * rowStride;
                if (pixelStride == 1) {
                    buffer.position(base);
                    buffer.get(out, offset, w);
                    offset += w;
                } else {
                    for (int col = 0; col < w; col++) out[offset++] = buffer.get(base + col * pixelStride);
                }
            }
        }
        return out;
    }

    static byte[] jpeg(Image image) {
        int width = image.getWidth();
        int height = image.getHeight();
        byte[] i420 = i420(image);
        byte[] nv21 = new byte[i420.length];
        int ySize = width * height;
        int quarter = ySize / 4;
        System.arraycopy(i420, 0, nv21, 0, ySize);
        for (int i = 0; i < quarter; i++) {
            nv21[ySize + 2 * i] = i420[ySize + quarter + i];
            nv21[ySize + 2 * i + 1] = i420[ySize + i];
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(ySize / 4);
        new YuvImage(nv21, ImageFormat.NV21, width, height, null).compressToJpeg(new Rect(0, 0, width, height), JPEG_QUALITY, out);
        return out.toByteArray();
    }
}
