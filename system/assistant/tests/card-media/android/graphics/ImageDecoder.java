package android.graphics;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import javax.imageio.ImageIO;

/** Exercise the production header listener and its target-size-before-crop ordering on host pixels. */
public final class ImageDecoder {
    public static final int ALLOCATOR_SOFTWARE = 1;
    public record Size(int getWidth, int getHeight) {}
    public record ImageInfo(Size getSize, String getMimeType, boolean isAnimated) {}
    public interface Listener { void onHeaderDecoded(ImageDecoder decoder, ImageInfo info, ByteBuffer source); }
    private Rect crop;
    private int width, height;
    public static ByteBuffer createSource(ByteBuffer data) { return data; }
    public static Bitmap decodeBitmap(ByteBuffer data, Listener listener) throws IOException {
        byte[] file = data.array();
        String type = switch (file[0]) { case 'R' -> "image/webp"; case 'G' -> "image/gif"; case (byte) 0xff -> "image/jpeg"; default -> "image/png"; };
        var image = type.equals("image/webp") ? lossless(data) : ImageIO.read(new ByteArrayInputStream(file));
        if (image == null) throw new IOException("Failed to create image decoder");
        ImageDecoder decoder = new ImageDecoder();
        listener.onHeaderDecoded(decoder, new ImageInfo(new Size(image.getWidth(), image.getHeight()), type, false), data);
        Bitmap scaled = Bitmap.createScaledBitmap(new Bitmap(image), decoder.width, decoder.height, true);
        Rect r = decoder.crop;
        return r == null ? scaled : Bitmap.createBitmap(scaled, r.left(), r.top(), r.width(), r.height());
    }
    /** ImageIO knows no WebP: a clear picture of the size a lossless file states. */
    private static BufferedImage lossless(ByteBuffer data) {
        int bits = data.duplicate().order(ByteOrder.LITTLE_ENDIAN).getInt(21);
        return new BufferedImage((bits & 0x3fff) + 1, (bits >>> 14 & 0x3fff) + 1, BufferedImage.TYPE_INT_ARGB);
    }
    public void setAllocator(int allocator) { if (allocator != ALLOCATOR_SOFTWARE) throw new AssertionError(); }
    public void setTargetSize(int width, int height) { this.width = width; this.height = height; }
    public void setCrop(Rect rect) { crop = rect; }
}
