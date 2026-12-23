package android.app;
import android.content.Context;
import android.graphics.drawable.Icon;
public class Notification {
    public static int smallIcon;
    public static int color;
    public static class Action {
        public static class Builder {
            public Builder(Icon icon, CharSequence title, PendingIntent intent) {}
            public Action build() { return new Action(); }
        }
    }
    public static class Builder {
        public Builder(Context context, String id) {}
        public Builder setSmallIcon(int icon) { smallIcon = icon; return this; }
        public Builder setColor(int argb) { color = argb; return this; }
        public Builder setContentText(CharSequence text) { return this; }
        public Builder setContentTitle(CharSequence title) { return this; }
        public Builder setForegroundServiceBehavior(int behavior) { return this; }
        public Builder setOngoing(boolean value) { return this; }
        public Builder addAction(Action action) { return this; }
        public Notification build() { return new Notification(); }
    }
}
