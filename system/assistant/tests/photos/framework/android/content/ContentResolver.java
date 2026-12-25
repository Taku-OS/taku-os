package android.content;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.CancellationSignal;
import java.io.OutputStream;
/** Only the MediaStore boundary is substituted; PhotosStore is production code. */
public abstract class ContentResolver {
    public static final String QUERY_ARG_SQL_SORT_ORDER = "android:query-arg-sql-sort-order";
    public static final String QUERY_ARG_LIMIT = "android:query-arg-limit";
    public static final String QUERY_ARG_OFFSET = "android:query-arg-offset";
    public static final String QUERY_ARG_SQL_SELECTION = "android:query-arg-sql-selection";
    public static final String QUERY_ARG_SQL_SELECTION_ARGS = "android:query-arg-sql-selection-args";
    public abstract Cursor query(Uri uri, String[] columns, Bundle args, CancellationSignal signal);
    public abstract int update(Uri uri, ContentValues values, String selection, String[] args);
    public Uri insert(Uri uri, ContentValues values) { throw new AssertionError("Unexpected insert"); }
    public int delete(Uri uri, String selection, String[] args) { throw new AssertionError("Unexpected delete"); }
    public OutputStream openOutputStream(Uri uri) { throw new AssertionError("Unexpected byte write"); }
}
