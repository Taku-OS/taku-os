package android.media;
import java.io.FileDescriptor;
/** Metadata boundary used by the real video publication code. */
public final class MediaMetadataRetriever implements AutoCloseable {
    public static String duration = "5000", width = "1920", height = "1080", audio = "yes";
    public void setDataSource(String path) { if (!path.endsWith(".mp4")) throw new AssertionError(path); }
    public void setDataSource(FileDescriptor fd) { if (fd == null || !fd.valid()) throw new AssertionError("invalid fd"); }
    public static Runnable onAudio;
    public String extractMetadata(int key) {
        if (key == 16 && onAudio != null) onAudio.run();
        return switch (key) { case 9 -> duration; case 18 -> width; case 19 -> height; case 16 -> audio; default -> null; };
    }
    @Override public void close() { }
}
