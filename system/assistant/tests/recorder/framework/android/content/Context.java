package android.content;
import java.io.File;
public final class Context {
    private final ContentResolver resolver;
    private final File cache;
    public boolean micGranted = true;
    public Context(ContentResolver resolver, File cache) { this.resolver = resolver; this.cache = cache; }
    public ContentResolver getContentResolver() { return resolver; }
    public Context getApplicationContext() { return this; }
    public File getNoBackupFilesDir() { return cache; }
    public File getCacheDir() { return cache; }
    public int checkSelfPermission(String permission) {
        if (permission.equals("android.permission.READ_MEDIA_AUDIO")) return 0;
        if (!permission.equals("android.permission.RECORD_AUDIO")) throw new AssertionError(permission);
        return micGranted ? 0 : -1;
    }
}
