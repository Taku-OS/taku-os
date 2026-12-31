package android.provider;
import android.net.Uri;
public final class MediaStore {
    public static final String QUERY_ARG_MATCH_TRASHED = "android:query-arg-match-trashed";
    public static final int MATCH_INCLUDE = 1;
    public static final class Images {
        public static final class Media {
            public static final Uri EXTERNAL_CONTENT_URI = Uri.parse("content://media/external/images/media");
            public static Uri getContentUri(String volume) { return Uri.parse("content://media/" + volume + "/images/media"); }
        }
    }
    public static final class Video {
        public static final class Media {
            public static final Uri EXTERNAL_CONTENT_URI = Uri.parse("content://media/external/video/media");
            public static Uri getContentUri(String volume) { return Uri.parse("content://media/" + volume + "/video/media"); }
        }
    }
}
