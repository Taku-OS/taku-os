package android.content;
import android.database.Cursor;
import android.net.Uri;
import java.io.OutputStream;
/** MediaStore boundary; the publication/rollback algorithm under test is CameraStore. */
public abstract class ContentResolver {
    public abstract Cursor query(Uri uri, String[] columns, String selection, String[] args, String order);
    public abstract int update(Uri uri, ContentValues values, String selection, String[] args);
    public abstract Uri insert(Uri uri, ContentValues values);
    public abstract int delete(Uri uri, String selection, String[] args);
    public abstract OutputStream openOutputStream(Uri uri);
}
