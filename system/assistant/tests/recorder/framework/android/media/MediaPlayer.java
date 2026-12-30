package android.media;
import android.content.Context;
import android.net.Uri;
public final class MediaPlayer {
    public interface OnCompletionListener { void onCompletion(MediaPlayer player); }
    public interface OnErrorListener { boolean onError(MediaPlayer player, int what, int extra); }
    public interface OnSeekCompleteListener { void onSeekComplete(MediaPlayer player); }
    public interface OnPreparedListener { void onPrepared(MediaPlayer player); }
    public static volatile MediaPlayer last;
    public static volatile boolean delayPrepare, delaySeek;
    public static volatile int starts;
    public volatile OnPreparedListener prepared;
    public void setOnPreparedListener(OnPreparedListener listener) { prepared = listener; }
    public static int live;
    public static boolean failPrepare, failStart;
    public OnCompletionListener completion;
    public OnErrorListener error;
    public volatile OnSeekCompleteListener seek;
    public boolean released, playing;
    private int position;
    public MediaPlayer() { last = this; live++; if (live != 1) throw new AssertionError("Prior player must be released first"); }
    public void setAudioAttributes(AudioAttributes attributes) { }
    public void setDataSource(Context context, Uri uri) { if (!uri.toString().startsWith("content://media/external/audio/media/")) throw new AssertionError(uri); }
    public void prepareAsync() {
        if (failPrepare) throw new IllegalStateException("Decoder unavailable");
        if (!delayPrepare) prepared.onPrepared(this);
    }
    public void start() { if (failStart) throw new IllegalStateException("Output unavailable"); playing = true; starts++; }
    public void pause() { if (!playing) throw new AssertionError(); playing = false; }
    public void release() { if (released) throw new AssertionError("Double release"); released = true; playing = false; live--; }
    public boolean isPlaying() { return playing; }
    public int getDuration() { return 1234; }
    public int getCurrentPosition() { return position; }
    public void seekTo(long position, int mode) { this.position = (int) position; if (seek != null && !delaySeek) seek.onSeekComplete(this); }
    public void setOnCompletionListener(OnCompletionListener callback) { completion = callback; }
    public void setOnErrorListener(OnErrorListener callback) { error = callback; }
    public void setOnSeekCompleteListener(OnSeekCompleteListener callback) { seek = callback; }
}
