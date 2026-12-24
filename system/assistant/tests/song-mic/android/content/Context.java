package android.content;
import android.app.NotificationManager;
import android.media.AudioManager;
public class Context {
    public String getString(int id) { return String.valueOf(id); }
    public String getString(int id, Object... args) { return String.valueOf(args[0]); }
    public int getColor(int id) { return id; }
    public int checkSelfPermission(String permission) { return 0; }
    public ComponentName startForegroundService(Intent intent) { throw new AssertionError(); }
    public boolean stopService(Intent intent) { throw new AssertionError(); }
    public <T> T getSystemService(Class<T> type) {
        return type.cast(type == AudioManager.class ? new AudioManager() : new NotificationManager());
    }
}
