// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package android.graphics;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.OutputStream;
import javax.imageio.ImageIO;

/** Java2D-backed host double; this does not verify Android rendering. */
public final class Bitmap {
    public enum Config { ARGB_8888 }
    public enum CompressFormat { JPEG }
    final BufferedImage image;
    private final boolean mutable;
    private boolean recycled;
    Bitmap(BufferedImage image, boolean mutable) { this.image = image; this.mutable = mutable; }
    public static Bitmap createBitmap(int width, int height, Config config) {
        return new Bitmap(new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB), true);
    }
    public int getWidth() { return image.getWidth(); }
    public int getHeight() { return image.getHeight(); }
    public boolean isRecycled() { return recycled; }
    public boolean isMutable() { return mutable; }
    public void recycle() { recycled = true; }
    public int getPixel(int x, int y) { return image.getRGB(x, y); }
    public Bitmap copy(Config config, boolean mutable) {
        BufferedImage result = new BufferedImage(getWidth(), getHeight(), BufferedImage.TYPE_INT_RGB);
        java.awt.Graphics2D canvas = result.createGraphics();
        try { canvas.drawImage(image, 0, 0, null); } finally { canvas.dispose(); }
        return new Bitmap(result, mutable);
    }
    public boolean compress(CompressFormat format, int quality, OutputStream output) {
        try { return ImageIO.write(image, "jpeg", output); }
        catch (IOException failure) { return false; }
    }
}
