package android.app;
import android.content.Context;
import android.content.Intent;
public class PendingIntent {
    public static Intent cancel;
    public static PendingIntent getService(Context context, int code, Intent intent, int flags) {
        cancel = intent;
        return new PendingIntent();
    }
}
