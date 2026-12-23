package android.content;
public class Context {
 public final ContentResolver resolver = new ContentResolver();
 public ContentResolver getContentResolver(){ return resolver; }
 public <T> T getSystemService(Class<T> type){return type.cast(new android.app.NotificationManager());}
}
