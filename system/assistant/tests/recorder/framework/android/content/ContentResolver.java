package android.content;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.CancellationSignal;
import java.io.OutputStream;
/** MediaStore boundary only; production RecorderStore drives every operation. */
public abstract class ContentResolver {
    public static final String QUERY_ARG_SQL_SELECTION = "android:query-arg-sql-selection";
    public static final String QUERY_ARG_SQL_SELECTION_ARGS = "android:query-arg-sql-selection-args";
    public abstract Cursor query(Uri uri, String[] columns, Bundle args, CancellationSignal signal);
    public abstract int update(Uri uri, ContentValues values, String selection, String[] args);
    public abstract int update(Uri uri, ContentValues values, Bundle extras);
    public abstract Uri insert(Uri uri, ContentValues values);
    public abstract int delete(Uri uri, String selection, String[] args);
    public abstract OutputStream openOutputStream(Uri uri);
}
