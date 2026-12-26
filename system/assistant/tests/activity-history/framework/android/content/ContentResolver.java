package android.content;

import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.CancellationSignal;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/** Host substitute for the ContentResolver boundary after real-SDK compilation. */
public abstract class ContentResolver {
    public static final String QUERY_ARG_SQL_SORT_ORDER = "android:query-arg-sql-sort-order";
    public static final String QUERY_ARG_LIMIT = "android:query-arg-limit";
    public static final String QUERY_ARG_OFFSET = "android:query-arg-offset";
    public static final String QUERY_ARG_SQL_SELECTION = "android:query-arg-sql-selection";
    public static final String QUERY_ARG_SQL_SELECTION_ARGS = "android:query-arg-sql-selection-args";

    public Cursor query(Uri uri, String[] columns, Bundle args, CancellationSignal signal) {
        throw new AssertionError("Unexpected bundle query: " + uri);
    }

    public Cursor query(Uri uri, String[] columns, String selection, String[] args, String sortOrder) {
        throw new AssertionError("Unexpected SQL query: " + uri);
    }

    public Bundle call(Uri uri, String method, String arg, Bundle extras) {
        throw new AssertionError("Unexpected call: " + uri);
    }

    public int update(Uri uri, ContentValues values, String selection, String[] args) {
        throw new AssertionError("Unexpected update");
    }

    public int update(Uri uri, ContentValues values, Bundle args) {
        throw new AssertionError("Unexpected update");
    }

    public Uri insert(Uri uri, ContentValues values) {
        throw new AssertionError("Unexpected insert");
    }

    public int delete(Uri uri, String selection, String[] args) {
        throw new AssertionError("Unexpected delete");
    }

    public InputStream openInputStream(Uri uri) throws IOException {
        throw new AssertionError("Unexpected byte read");
    }

    public OutputStream openOutputStream(Uri uri) {
        throw new AssertionError("Unexpected byte write");
    }
}
