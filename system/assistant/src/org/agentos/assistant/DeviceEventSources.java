package org.agentos.assistant;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.provider.ContactsContract;
import android.util.Log;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.json.JSONObject;

/**
 * Shared plumbing for the Android device proactive event sources the Assistant observes (screenshot,
 * file_download, sms, device_context, missed_call), and the receiver that arms the MediaStore and call
 * log observers on boot, unlock and update.
 *
 * <p>Every producer here is thin: it reads the platform record, sends the fields it observed over the
 * native socket as producer {@code org.agentos.assistant}, and forgets them. The task service clips the
 * fields, applies the safety rules (one-time codes, Taku's own and sensitive packages, unknown callers),
 * deduplicates and routes only to bindings the user created. Nothing here retries: a lost event is not
 * worth a second copy of private data waiting on disk.
 */
public final class DeviceEventSources extends BroadcastReceiver {
    static final String TAG = "TakuEvents";
    static final String PRODUCER = "org.agentos.assistant";
    private static final String PREFS = "device_event_sources";

    @Override public void onReceive(Context context, Intent intent) {
        // Boot, unlock and package replacement: (re)arm the content-trigger observers. Their first run only
        // records where each collection ends, so history is never announced as new.
        MediaEventSourceJob.schedule(context.getApplicationContext());
        // START_STICKY does not survive a reboot. Use the existing owner-unlock receiver
        // to restore an explicitly enabled rail, including upgrades from selection-only builds.
        Context app = context.getApplicationContext();
        if (ComposerState.userError(app, android.os.Process.myUid()) != null) return;
        PendingResult pending = goAsync();
        new Thread(() -> {
            try {
                ShortcutCommands.restoreSidekick(app);
            } catch (Exception unavailable) {
                Log.w(TAG, "Sidekick restore unavailable");
            } finally {
                pending.finish();
            }
        }, "SidekickRestore").start();
    }

    /** Send one observation to the task service. Never throws; the reply is logged by reason code only. */
    static boolean publish(String source, JSONObject fields) {
        try {
            JSONObject answer = NativeClient.exchange(new JSONObject().put("op", "proactiveEventSource").put("producer", PRODUCER)
                    .put("source", source).put("fields", fields), 10_000);
            if (answer.optBoolean("skipped")) Log.d(TAG, source + " event skipped: " + answer.optString("reason"));
            return true;
        } catch (Exception failure) {
            Log.w(TAG, source + " event not published: " + failure.getMessage());
            return false;
        }
    }

    static boolean albumPhotoEnabled() throws Exception {
        return NativeClient.exchange(new JSONObject().put("op", "proactiveAlbumPhotoEnabled"), 1_000).getBoolean("enabled");
    }

    /** The highest row ID already handled for {@code collection}, or -1 before the first scan. */
    static long watermark(Context context, String collection) {
        return prefs(context).getLong(collection, -1);
    }

    static void setWatermark(Context context, String collection, long id) {
        prefs(context).edit().putLong(collection, id).apply();
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** The contact name saved for {@code number}, or "" when the number is not in the user's contacts. */
    static String contactName(Context context, String number) {
        if (number == null || number.isBlank()) return "";
        Uri lookup = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number));
        try (Cursor row = context.getContentResolver().query(lookup, new String[]{ContactsContract.PhoneLookup.DISPLAY_NAME}, null, null, null)) {
            if (row != null && row.moveToFirst() && !row.isNull(0)) return row.getString(0);
        } catch (Exception unavailable) {
            Log.w(TAG, "Contacts unavailable: " + unavailable.getMessage());
        }
        return "";
    }

    /** A stable, non-reversible device identifier (hardware addresses never leave the app). */
    static String hashed(String value) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < 8; i++) hex.append(String.format("%02x", hash[i]));
            return hex.toString();
        } catch (Exception impossible) {
            return "";
        }
    }

    static String text(Cursor row, int column) {
        return row.isNull(column) ? "" : row.getString(column);
    }
}
