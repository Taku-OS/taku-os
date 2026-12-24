package android.content;
import android.database.Cursor;
import android.net.Uri;
import java.util.ArrayList;
public abstract class ContentResolver {
    public abstract Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort);
    public abstract ContentProviderResult[] applyBatch(String authority, ArrayList<ContentProviderOperation> operations) throws Exception;
}
