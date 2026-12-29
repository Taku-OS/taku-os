package android.media;
import android.content.Context;
import android.net.Uri;
public final class MediaMetadataRetriever implements AutoCloseable {
    public void setDataSource(String path){}
    public void setDataSource(Context context,Uri uri){}
    public String extractMetadata(int key){return key==9?"1234":key==18?"128":"256";}
    public void close(){}
}
