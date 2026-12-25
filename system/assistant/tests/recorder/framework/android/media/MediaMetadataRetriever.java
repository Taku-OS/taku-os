package android.media;
import android.content.Context;
import android.net.Uri;
public final class MediaMetadataRetriever implements AutoCloseable {
    public static int reads;
    public static volatile boolean fail;
    public void setDataSource(Context context, Uri uri) {
        if (!uri.toString().startsWith("content://media/external/audio/media/")) throw new AssertionError("Read the published URI");
    }
    public String extractMetadata(int key) { reads++; return fail ? null : "1234"; }
    @Override public void close() {}
}
