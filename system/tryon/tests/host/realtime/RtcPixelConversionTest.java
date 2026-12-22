// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;

import java.nio.ByteBuffer;
import java.util.Arrays;

import static org.taku.tryon.realtime.RtcPixelConversion.i420ToJpegNv21;

public final class RtcPixelConversionTest {
    public static void main(String[] args) {
        // The tightest valid input has one chroma sample for the four luminance samples.
        byte[] neutral = i420ToJpegNv21(2, 2, ByteBuffer.wrap(new byte[]{16, (byte) 235, 0, -1}), 2,
                ByteBuffer.wrap(new byte[]{-128}), 1, ByteBuffer.wrap(new byte[]{-128}), 1);
        if (!Arrays.equals(neutral, new byte[]{0, -1, 0, -1, -128, -128}))
            throw new AssertionError("Black, white, clipping or neutral chroma");

        // A portrait frame has two separate chroma rows, each with a single VU pair.
        byte[] portrait = i420ToJpegNv21(2, 4, ByteBuffer.wrap(new byte[]{16, 16, 16, 16, 16, 16, 16, 16}), 2,
                ByteBuffer.wrap(new byte[]{16, -128}), 1, ByteBuffer.wrap(new byte[]{-16, 0}), 1);
        if (!Arrays.equals(portrait, new byte[]{0, 0, 0, 0, 0, 0, 0, 0, -1, 1, 0, -128}))
            throw new AssertionError("Portrait chroma row order or rounding");

        verifyPlanes(false);
        verifyPlanes(true);
        rejectMalformedPlanes();
        System.out.println("RTC I420 to JPEG NV21: all sample values, VU order, padded planes and bounds passed");
    }

    private static void verifyPlanes(boolean readOnly) {
        // Cover all byte values for each plane. V and U run in opposite directions to detect swaps.
        ByteBuffer y = plane(32, 37, 3, false, readOnly);
        ByteBuffer u = plane(16, 19, 7, false, readOnly);
        ByteBuffer v = plane(16, 23, 5, true, readOnly);
        byte[] oldY = bytes(y), oldU = bytes(u), oldV = bytes(v);
        byte[] result = i420ToJpegNv21(32, 32, y, 37, u, 19, v, 23);
        if (result.length != 1536) throw new AssertionError("Output must contain no padding");
        for (int i = 0; i < 1024; i++) expect(result, i, ((i & 255) - 16) * 255.0 / 219);
        for (int i = 0; i < 256; i++) {
            expect(result, 1024 + 2 * i, (255 - i - 128) * 255.0 / 224 + 128);
            expect(result, 1025 + 2 * i, (i - 128) * 255.0 / 224 + 128);
        }
        unchanged(y, 3, oldY);
        unchanged(u, 7, oldU);
        unchanged(v, 5, oldV);
    }

    private static ByteBuffer plane(int size, int stride, int offset, boolean reverse, boolean readOnly) {
        // The final row has no trailing stride padding. Position and limit delimit the entire plane.
        int limit = offset + (size - 1) * stride + size;
        ByteBuffer data = ByteBuffer.allocateDirect(limit + 3);
        for (int i = 0; i < size * size; i++)
            data.put(offset + (i / size) * stride + i % size, (byte) (reverse ? 255 - i : i));
        data.position(offset).limit(limit);
        return readOnly ? data.asReadOnlyBuffer() : data;
    }

    private static byte[] bytes(ByteBuffer input) {
        byte[] result = new byte[input.capacity()];
        input.duplicate().clear().get(result);
        return result;
    }

    private static void unchanged(ByteBuffer input, int offset, byte[] before) {
        if (input.position() != offset || input.limit() != before.length - 3 || !Arrays.equals(before, bytes(input)))
            throw new AssertionError("Conversion modified a source plane");
    }

    private static void expect(byte[] actual, int index, double sample) {
        long expected = Math.max(0, Math.min(255, Math.round(sample)));
        if ((actual[index] & 255) != expected)
            throw new AssertionError("Byte " + index + ": expected " + expected + ", got " + (actual[index] & 255));
    }

    private static void rejectMalformedPlanes() {
        ByteBuffer p = ByteBuffer.allocate(32);
        ByteBuffer shortY = p.duplicate().position(5).limit(20);
        ByteBuffer shortC = p.duplicate().position(5).limit(8);
        reject(() -> i420ToJpegNv21(3, 4, p, 4, p, 2, p, 2));
        reject(() -> i420ToJpegNv21(4, 3, p, 4, p, 2, p, 2));
        reject(() -> i420ToJpegNv21(0, 4, p, 4, p, 2, p, 2));
        reject(() -> i420ToJpegNv21(4, -2, p, 4, p, 2, p, 2));
        reject(() -> i420ToJpegNv21(4, 4, null, 4, p, 2, p, 2));
        reject(() -> i420ToJpegNv21(4, 4, p, 3, p, 2, p, 2));
        reject(() -> i420ToJpegNv21(4, 4, p, 4, p, 1, p, 2));
        reject(() -> i420ToJpegNv21(4, 4, p, 4, p, 2, p, 1));
        reject(() -> i420ToJpegNv21(4, 4, shortY, 4, p, 2, p, 2));
        reject(() -> i420ToJpegNv21(4, 4, p, 4, shortC, 2, p, 2));
        reject(() -> i420ToJpegNv21(4, 4, p, 4, p, 2, shortC, 2));
        reject(() -> i420ToJpegNv21(4, 4, p, Integer.MAX_VALUE, p, 2, p, 2));
        reject(() -> i420ToJpegNv21(65536, 65536, p, 65536, p, 32768, p, 32768));
    }

    private static void reject(Runnable action) {
        try { action.run(); }
        catch (IllegalArgumentException expected) { return; }
        throw new AssertionError("Malformed plane accepted");
    }
}
