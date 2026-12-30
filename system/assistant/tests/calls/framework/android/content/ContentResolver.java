package android.content;
import android.database.Cursor;
import android.net.Uri;
public abstract class ContentResolver {
    public abstract Cursor query(Uri uri,String[] p,String s,String[] a,String sort);
}
