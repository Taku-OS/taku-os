package android.content;
public class Context {
    public java.io.File getFilesDir() { return new java.io.File(System.getProperty("java.io.tmpdir"), "private"); }
    public int starts;
    public String request;
    public void startActivity(Intent intent) { starts++; request = intent.request; }
    public int checkSelfPermission(String permission) { return 0; }
}
