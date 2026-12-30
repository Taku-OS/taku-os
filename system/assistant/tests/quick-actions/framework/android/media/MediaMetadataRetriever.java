package android.media;
import android.content.Context;
import android.net.Uri;
public final class MediaMetadataRetriever implements AutoCloseable {
    public void setDataSource(String path){}
    public void setDataSource(Context context,Uri uri){}
    public static String audio, duration="1234";
    public String extractMetadata(int key){return key==16?audio:key==9?duration:key==18?"128":"256";}
    public static Runnable onClose=()->{};
    public void close(){onClose.run();}
}
