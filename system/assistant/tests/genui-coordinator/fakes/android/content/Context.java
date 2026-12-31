package android.content;

import android.os.Bundle;
import java.io.File;

/** An app's files and its way to other providers. */
public class Context {
    private final File files;
    private final ContentResolver resolver;

    public Context(File files, ContentResolver resolver) {
        this.files = files;
        this.resolver = resolver;
    }

    public Context getApplicationContext() { return this; }
    public File getFilesDir() { return files; }
    public ContentResolver getContentResolver() { return resolver; }
    public void startActivity(Intent intent, Bundle options) { throw new UnsupportedOperationException(); }
}
