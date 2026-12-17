package android.graphics;

import java.awt.image.BufferedImage;
import java.io.OutputStream;
import java.io.IOException;
import javax.imageio.ImageIO;

/** Host pixels for the broker tests. JPEG encoding uses ImageIO, not Android's codec. */
public final class Bitmap {
    public enum CompressFormat { JPEG }
    final BufferedImage image;
    Bitmap(BufferedImage image) { this.image = image; }
    public int getWidth() { return image.getWidth(); }
    public int getHeight() { return image.getHeight(); }
    public static Bitmap createBitmap(Bitmap src, int x, int y, int w, int h) {
        return new Bitmap(src.image.getSubimage(x, y, w, h));
    }
    public static Bitmap createScaledBitmap(Bitmap src, int width, int height, boolean filter) {
        BufferedImage result = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        var graphics = result.createGraphics();
        try { graphics.drawImage(src.image, 0, 0, width, height, null); } finally { graphics.dispose(); }
        return new Bitmap(result);
    }
    public boolean compress(CompressFormat format, int quality, OutputStream output) {
        try { return ImageIO.write(image, "jpg", output); } catch (IOException failure) { return false; }
    }
    public void recycle() { image.flush(); }
}
