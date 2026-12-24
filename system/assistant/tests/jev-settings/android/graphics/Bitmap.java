package android.graphics;

import java.io.IOException;
import java.io.OutputStream;

/** Host adapter: a screenshot whose encoding a test can act during. */
public final class Bitmap {
    public enum CompressFormat { JPEG, PNG }
    /** Runs while the JPEG for a model, or the PNG for a task, is encoded. */
    public static volatile Runnable whileEncodingForModel = () -> {}, whileEncodingForTask = () -> {};
    public int getWidth() { return 400; }
    public int getHeight() { return 800; }
    public boolean compress(CompressFormat format, int quality, OutputStream output) {
        (format == CompressFormat.JPEG ? whileEncodingForModel : whileEncodingForTask).run();
        try { output.write(new byte[] {1, 2, 3}); } catch (IOException impossible) { throw new AssertionError(impossible); }
        return true;
    }
}
