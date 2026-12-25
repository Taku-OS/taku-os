package android.content;
import android.net.Uri;
import java.util.LinkedHashMap;
import java.util.Map;
/** Only the platform batch data container is replaced; ContactsStore constructs every operation. */
public final class ContentProviderOperation {
    public final String type; public final Uri uri;
    public final Map<String,Object> values = new LinkedHashMap<>();
    public String selection; public String[] args; public Integer expected;
    private ContentProviderOperation(String type,Uri uri) { this.type=type;this.uri=uri; }
    public static Builder newInsert(Uri uri) { return new Builder("insert",uri); }
    public static Builder newUpdate(Uri uri) { return new Builder("update",uri); }
    public static Builder newDelete(Uri uri) { return new Builder("delete",uri); }
    public static Builder newAssertQuery(Uri uri) { return new Builder("assert",uri); }
    public static final class Builder {
        private final ContentProviderOperation op;
        private Builder(String type,Uri uri) { op=new ContentProviderOperation(type,uri); }
        public Builder withValue(String key,Object value) { op.values.put(key,value);return this; }
        public Builder withValueBackReference(String key,int value) { op.values.put(key,value);return this; }
        public Builder withSelection(String selection,String[] args) { op.selection=selection;op.args=args;return this; }
        public Builder withExpectedCount(int value) { op.expected=value;return this; }
        public ContentProviderOperation build() { return op; }
    }
}
