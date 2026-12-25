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
    public abstract InputStream openInputStream(Uri uri) throws IOException;
}
