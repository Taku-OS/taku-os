package android.content;
public class Context {
    public final android.app.KeyguardManager keyguard = new android.app.KeyguardManager();
    public Context getApplicationContext() { return this; }
    public <T> T getSystemService(Class<T> type) { return type.cast(keyguard); }
    public android.content.pm.PackageManager getPackageManager() { return new android.content.pm.PackageManager(); }
    public String getPackageName() { return "org.agentos.hardware"; }
    public ContentResolver getContentResolver() { return new ContentResolver(); }
    public void startActivity(Intent intent) {}
}
