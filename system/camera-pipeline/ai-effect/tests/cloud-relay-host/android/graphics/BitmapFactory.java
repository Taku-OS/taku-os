// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package android.graphics;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import javax.imageio.ImageIO;

/** JPEG decoding uses host ImageIO, not Android's decoder. */
public final class BitmapFactory {
    public static final class Options {
        public boolean inJustDecodeBounds;
        public int outWidth = -1, outHeight = -1;
        public String outMimeType;
        public Bitmap.Config inPreferredConfig;
    }
    public static Bitmap decodeByteArray(byte[] bytes, int offset, int length, Options options) {
        try {
            BufferedImage image = ImageIO.read(new ByteArrayInputStream(bytes, offset, length));
            if (image == null) return null;
            options.outWidth = image.getWidth(); options.outHeight = image.getHeight();
            options.outMimeType = length >= 2 && (bytes[offset] & 255) == 255 && (bytes[offset + 1] & 255) == 216
                    ? "image/jpeg" : "image/png";
            return options.inJustDecodeBounds ? null : new Bitmap(image, false);
        } catch (IOException failure) { return null; }
    }
}
