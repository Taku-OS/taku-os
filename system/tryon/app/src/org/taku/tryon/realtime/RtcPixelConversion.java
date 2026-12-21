// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;

import java.nio.ByteBuffer;

/** CPU BT.601 limited-range conversion; explicit stride and odd-dimension handling. */
final class RtcPixelConversion {
    private RtcPixelConversion() {}
    private static int clip(int value) { return Math.max(0, Math.min(255, value)); }
    // I420 is video range. Android's NV21 JPEG encoder expects full-range samples.
    private static final byte[] LUMA = new byte[256], CHROMA = new byte[256];
    static {
        for (int i = 0; i < 256; i++) {
            LUMA[i] = (byte) clip(Math.round((i - 16) * 255f / 219f));
            CHROMA[i] = (byte) clip(Math.round((i - 128) * 255f / 224f + 128f));
        }
    }

    /** Read only the visible part of each plane, including a final row without stride padding. */
    static byte[] i420ToJpegNv21(int width, int height, ByteBuffer y, int yStride,
            ByteBuffer u, int uStride, ByteBuffer v, int vStride) {
        if (width < 2 || height < 2 || width > 2048 || height > 2048
                || (width & 1) != 0 || (height & 1) != 0 || (long) width * height > 2_100_000)
            throw new IllegalArgumentException("invalid_jpeg_size");
        y = plane(y, yStride, width, height);
        u = plane(u, uStride, width / 2, height / 2);
        v = plane(v, vStride, width / 2, height / 2);
        int pixels = width * height;
        byte[] data = new byte[pixels + pixels / 2];
        if (yStride == width) y.get(data, 0, pixels);
        else for (int row = 0; row < height; row++) {
            y.position(row * yStride);
            y.get(data, row * width, width);
        }
        for (int i = 0; i < pixels; i++) data[i] = LUMA[data[i] & 255];
        byte[] us = new byte[width / 2], vs = new byte[width / 2];
        int next = pixels;
        for (int row = 0; row < height / 2; row++) {
            u.position(row * uStride);
            v.position(row * vStride);
            u.get(us);
            v.get(vs);
            for (int column = 0; column < us.length; column++) {
                data[next++] = CHROMA[vs[column] & 255];
                data[next++] = CHROMA[us[column] & 255];
            }
        }
        return data;
    }

    private static ByteBuffer plane(ByteBuffer plane, int stride, int width, int height) {
        if (plane == null || stride < width || (long) (height - 1) * stride + width > plane.remaining())
            throw new IllegalArgumentException("short_video_plane");
        return plane.slice();
    }

    static void argbToI420(int[] pixels, int width, int height, ByteBuffer yPlane, int yStride,
            ByteBuffer uPlane, int uStride, ByteBuffer vPlane, int vStride) {
        for (int y = 0; y < height; y++) for (int x = 0; x < width; x++) {
            int p = pixels[y * width + x], r = p >> 16 & 255, g = p >> 8 & 255, b = p & 255;
            yPlane.put(y * yStride + x, (byte) clip(((66 * r + 129 * g + 25 * b + 128) >> 8) + 16));
        }
        for (int y = 0; y < height; y += 2) for (int x = 0; x < width; x += 2) {
            int r = 0, g = 0, b = 0, count = 0;
            for (int j = y; j < Math.min(y + 2, height); j++) for (int i = x; i < Math.min(x + 2, width); i++) {
                int p = pixels[j * width + i]; r += p >> 16 & 255; g += p >> 8 & 255; b += p & 255; count++;
            }
            r /= count; g /= count; b /= count;
            uPlane.put((y / 2) * uStride + x / 2, (byte) clip(((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128));
            vPlane.put((y / 2) * vStride + x / 2, (byte) clip(((112 * r - 94 * g - 18 * b + 128) >> 8) + 128));
        }
    }
    static int[] i420ToArgb(int width, int height, ByteBuffer yPlane, int yStride,
            ByteBuffer uPlane, int uStride, ByteBuffer vPlane, int vStride) {
        int[] pixels = new int[width * height];
        for (int y = 0; y < height; y++) for (int x = 0; x < width; x++) {
            int luma = Math.max(0, (yPlane.get(y * yStride + x) & 255) - 16);
            int u = (uPlane.get((y / 2) * uStride + x / 2) & 255) - 128;
            int v = (vPlane.get((y / 2) * vStride + x / 2) & 255) - 128;
            int r = clip((298 * luma + 409 * v + 128) >> 8);
            int g = clip((298 * luma - 100 * u - 208 * v + 128) >> 8);
            int b = clip((298 * luma + 516 * u + 128) >> 8);
            pixels[y * width + x] = 0xff000000 | r << 16 | g << 8 | b;
        }
        return pixels;
    }
}
