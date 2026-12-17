package android.graphics;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import javax.imageio.ImageIO;

/** Exercise the production header listener and its target-size-before-crop ordering on host pixels. */
public final class ImageDecoder {
    public static final int ALLOCATOR_SOFTWARE = 1;
    public record Size(int getWidth, int getHeight) {}
    public record ImageInfo(Size getSize) {}
    public interface Listener { void onHeaderDecoded(ImageDecoder decoder, ImageInfo info, ByteBuffer source); }
    private Rect crop;
    private int width, height;
    public static ByteBuffer createSource(ByteBuffer data) { return data; }
    public static Bitmap decodeBitmap(ByteBuffer data, Listener listener) throws IOException {
        var image = ImageIO.read(new ByteArrayInputStream(data.array()));
        if (image == null) throw new IOException("IMAGE_UNREADABLE");
        ImageDecoder decoder = new ImageDecoder();
        listener.onHeaderDecoded(decoder, new ImageInfo(new Size(image.getWidth(), image.getHeight())), data);
        Bitmap scaled = Bitmap.createScaledBitmap(new Bitmap(image), decoder.width, decoder.height, true);
        Rect r = decoder.crop;
        return r == null ? scaled : Bitmap.createBitmap(scaled, r.left(), r.top(), r.width(), r.height());
    }
    public void setAllocator(int allocator) { if (allocator != ALLOCATOR_SOFTWARE) throw new AssertionError(); }
    public void setTargetSize(int width, int height) { this.width = width; this.height = height; }
    public void setCrop(Rect rect) { crop = rect; }
}
