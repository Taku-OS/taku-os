package android.content;
import android.net.Uri;
public final class ContentUris {
    public static Uri withAppendedId(Uri uri, long id) { return Uri.parse(uri + "/" + id); }
    public static long parseId(Uri uri) { return Long.parseLong(uri.toString().substring(uri.toString().lastIndexOf('/') + 1)); }
}
