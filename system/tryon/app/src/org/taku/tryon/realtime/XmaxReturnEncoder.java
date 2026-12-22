// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;

import android.graphics.Bitmap;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.graphics.YuvImage;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;

/** One bounded JPEG per callback. No SDK buffer is held after the return worker releases its frame. */
final class XmaxReturnEncoder {
    private static final int[] QUALITIES = {94, 88, 76, 60};

    record Encoded(byte[] jpeg, int width, int height, int quality) {}
    private XmaxReturnEncoder() {}

    static Encoded encode(int width, int height, int rotation, ByteBuffer y, int yStride,
                          ByteBuffer u, int uStride, ByteBuffer v, int vStride) {
        int[] size = FalSignalPolicy.containRemote(width, height, rotation);
        // At the standard return size avoid a full ARGB conversion, Bitmap copy and conversion
        // back to YUV. Odd dimensions and downscales retain the exact bitmap crop and filter.
        if ((width & 1) == 0 && (height & 1) == 0 && size[0] == width && size[1] == height) {
            byte[] nv21 = RtcPixelConversion.i420ToJpegNv21(width, height, y, yStride, u, uStride, v, vStride);
            var pixels = new YuvPlanePacking.Packed(width, height, nv21);
            if (rotation != 0) pixels = YuvPlanePacking.orient(pixels, Math.floorMod(rotation, 360), false);
            YuvImage image = new YuvImage(pixels.nv21, ImageFormat.NV21, pixels.width, pixels.height, null);
            Rect bounds = new Rect(0, 0, pixels.width, pixels.height);
            return compress(pixels.width, pixels.height, (quality, out) -> image.compressToJpeg(bounds, quality, out));
        }

        int[] argb = RtcPixelConversion.i420ToArgb(width, height, y.slice(), yStride, u.slice(), uStride, v.slice(), vStride);
        Bitmap source = Bitmap.createBitmap(argb, width, height, Bitmap.Config.ARGB_8888);
        Bitmap upright = source, scaled = null;
        try {
            if (rotation != 0) {
                Matrix matrix = new Matrix();
                matrix.postRotate(rotation);
                upright = Bitmap.createBitmap(source, 0, 0, width, height, matrix, true);
            }
            boolean turned = Math.floorMod(rotation, 180) != 0;
            scaled = Bitmap.createScaledBitmap(upright, turned ? size[1] : size[0], turned ? size[0] : size[1], true);
            Bitmap output = scaled;
            return compress(output.getWidth(), output.getHeight(),
                    (quality, out) -> output.compress(Bitmap.CompressFormat.JPEG, quality, out));
        } finally {
            if (scaled != null && scaled != source && scaled != upright) scaled.recycle();
            if (upright != source) upright.recycle();
            source.recycle();
        }
    }

    private interface Compressor {
        boolean encode(int quality, ByteArrayOutputStream output);
    }

    private static Encoded compress(int width, int height, Compressor compressor) {
        ByteArrayOutputStream output = new ByteArrayOutputStream(96 * 1024);
        for (int quality : QUALITIES) {
            output.reset();
            if (compressor.encode(quality, output) && output.size() >= 4 && output.size() <= FalSignalPolicy.MAX_JPEG)
                return new Encoded(output.toByteArray(), width, height, quality);
        }
        throw new IllegalArgumentException("return_frame_failed");
    }
}
