package android.media;
import android.content.Context;
import android.net.Uri;
import java.util.Map;
public final class MediaExtractor {
    public static String[] tracks={"video/avc"};
    public static Runnable onRelease=()->{};
    public void setDataSource(Context context,Uri uri,Map<String,String> headers) {
        if (!uri.toString().endsWith("/43")) throw new AssertionError("Expected pending output");
    }
    public int getTrackCount(){return tracks.length;}
    public MediaFormat getTrackFormat(int i){return new MediaFormat(tracks[i]);}
    public void release(){onRelease.run();}
}
