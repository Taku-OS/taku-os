package android.provider;
import android.net.Uri;
public final class MediaStore {
    public static boolean mounted = true;
    public static java.util.Set<String> getExternalVolumeNames(android.content.Context context) {
        return mounted ? java.util.Set.of("external_primary") : java.util.Set.of();
    }
    public static final class Files {
        public static Uri getContentUri(String volume, long id) {
            return Uri.parse("content://media/" + volume + "/file/" + id);
        }
    }
    public static final class Audio {
        public static final class Media {
            public static final Uri EXTERNAL_CONTENT_URI = Uri.parse("content://media/external/audio/media");
        }
    }
}
