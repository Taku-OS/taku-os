package android.content;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.CancellationSignal;
import java.io.IOException;
import java.io.InputStream;
/** Host substitute for the MediaStore boundary, after compiling production against the SDK. */
public abstract class ContentResolver {
    public static final String QUERY_ARG_SQL_SELECTION = "android:query-arg-sql-selection";
    public static final String QUERY_ARG_SQL_SELECTION_ARGS = "android:query-arg-sql-selection-args";
    public abstract Cursor query(Uri uri, String[] columns, Bundle args, CancellationSignal signal);
    public abstract int update(Uri uri, ContentValues values, Bundle args);
    public int update(Uri uri, ContentValues values, String selection, String[] args) { throw new AssertionError("Unexpected relocation"); }
    public Uri insert(Uri uri, ContentValues values) { throw new AssertionError("Unexpected insert"); }
    public java.io.OutputStream openOutputStream(Uri uri) { throw new AssertionError("Unexpected copy output"); }
    public int delete(Uri uri, String selection, String[] args) { throw new AssertionError("Unexpected cleanup"); }
    public abstract InputStream openInputStream(Uri uri) throws IOException;
}
