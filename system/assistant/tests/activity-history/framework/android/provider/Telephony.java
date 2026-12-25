package android.provider;

import android.net.Uri;

public final class Telephony {
    public static final class Sms {
        public static final Uri CONTENT_URI = Uri.parse("content://sms");
        public static final String _ID = "_id";
        public static final String DATE = "date";
        public static final String TYPE = "type";
        public static final String READ = "read";
    }
}
