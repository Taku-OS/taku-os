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
    public static byte[][] samples={};
    private final java.util.List<Integer> selected=new java.util.ArrayList<>();
    private int index;
    public void selectTrack(int track){selected.add(track);}
    public int getSampleTrackIndex(){return index<samples.length?selected.get(index%selected.size()):-1;}
    public long getSampleSize(){return index<samples.length?samples[index].length:-1;}
    public int readSampleData(java.nio.ByteBuffer buffer,int offset){
        buffer.put(offset,samples[index]);
        return samples[index].length;
    }
    public boolean advance(){return ++index<samples.length;}
    public void release(){onRelease.run();}
}
