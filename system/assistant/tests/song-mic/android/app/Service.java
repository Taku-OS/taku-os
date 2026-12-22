package android.app;
import android.content.Context;
import android.content.Intent;
public abstract class Service extends Context {
    public static boolean running, reject;
    public static int starts;
    public void startForeground(int id, Notification notification, int type) {
        if (reject) throw new SecurityException("private framework details");
        if (type != 128 || running || id == 107) throw new AssertionError("wrong FGS type/lifecycle");
        starts++;
        running = true;
    }
    public void stopForeground(int flags) { running = false; }
    public void stopSelf() { running = false; }
    public void stopSelf(int id) { stopSelf(); }
    public void onDestroy() { running = false; }
}
