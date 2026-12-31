package android.graphics;
import java.io.ByteArrayInputStream;
import javax.imageio.ImageIO;
/** Host JPEG header inspection, never a full pixel decode. */
public final class BitmapFactory {
    public static final class Options {
        public boolean inJustDecodeBounds;
        public String outMimeType;
        public int outWidth = -1, outHeight = -1;
    }
    public static Bitmap decodeByteArray(byte[] data, int offset, int length, Options options) {
        if (!options.inJustDecodeBounds) throw new AssertionError("Must not allocate decoded pixels");
        try (var input = ImageIO.createImageInputStream(new ByteArrayInputStream(data, offset, length))) {
            var readers = ImageIO.getImageReaders(input);
            if (readers.hasNext()) {
                var reader = readers.next();
                try { reader.setInput(input); options.outWidth = reader.getWidth(0); options.outHeight = reader.getHeight(0); options.outMimeType = "image/" + reader.getFormatName().toLowerCase(java.util.Locale.ROOT); }
                finally { reader.dispose(); }
            }
        } catch (Exception ignored) { /* Android reports invalid dimensions for a bad header. */ }
        return null;
    }
}
