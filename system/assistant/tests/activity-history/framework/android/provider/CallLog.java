package android.provider;

import android.net.Uri;

public final class CallLog {
    public static final class Calls {
        public static final Uri CONTENT_URI = Uri.parse("content://call_log/calls");
        public static final String _ID = "_id";
        public static final String DATE = "date";
        public static final String TYPE = "type";
        public static final String IS_READ = "is_read";
        public static final String DURATION = "duration";
    }
}
