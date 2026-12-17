package org.agentos.lab;

import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.os.Looper;
import android.provider.CalendarContract;
import org.json.JSONObject;

/** Explicit device acceptance writer. Only CalendarContract IPC; no Assistant or event-bus calls. */
public final class CalendarExternalWrite {
    private static final String PREFIX = "Taku Item2 - ";

    public static void main(String[] args) throws Exception {
        if (args.length != 2 || !args[0].equals("--allow-calendar-test-writes"))
            throw new IllegalArgumentException("Explicit calendar test-write flag required");
        Looper.prepareMainLooper();
        Class<?> activity = Class.forName("android.app.ActivityThread");
        Object thread = activity.getMethod("systemMain").invoke(null);
        Context context = (Context) activity.getMethod("getSystemContext").invoke(thread);
        // A CLI process is not an ActivityManager-registered app. Acquire the external provider
        // exactly as Android's `content` command does, then use its standard client API.
        Object manager = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null);
        Class<?> service = Class.forName("android.app.IActivityManager");
        android.os.IBinder token = new android.os.Binder();
        Object holder = service.getMethod("getContentProviderExternal", String.class, int.class, android.os.IBinder.class, String.class)
                .invoke(manager, "com.android.calendar", 0, token, "calendar-acceptance");
        Object provider = holder.getClass().getField("provider").get(holder);
        var constructor = ContentProviderClient.class.getDeclaredConstructor(ContentResolver.class,
                Class.forName("android.content.IContentProvider"), boolean.class);
        constructor.setAccessible(true);
        ContentProviderClient client = constructor.newInstance(context.getContentResolver(), provider, true);
        ContentResolver resolver = ContentResolver.wrap(client);
        JSONObject input = new JSONObject(args[1]);
        String action = input.getString("action");
        Uri uri = CalendarContract.Events.CONTENT_URI;
        if (!action.equals("insert")) {
            uri = ContentUris.withAppendedId(uri, input.getLong("eventId"));
            try (Cursor row = resolver.query(uri, new String[]{"title"}, null, null, null)) {
                if (row == null || !row.moveToFirst() || !row.getString(0).startsWith(PREFIX))
                    throw new IllegalArgumentException("Only the explicitly labelled acceptance event may be changed");
            }
        }
        ContentValues values = new ContentValues();
        if (action.equals("insert")) {
            values.put("calendar_id", input.getLong("calendarId"));
            values.put("eventTimezone", "Asia/Shanghai");
        }
        for (String field : new String[]{"dtstart", "dtend"}) if (input.has(field)) values.put(field, input.getLong(field));
        for (String field : new String[]{"title", "description", "eventLocation"}) if (input.has(field)) values.put(field, input.getString(field));
        if (values.containsKey("title") && !values.getAsString("title").startsWith(PREFIX))
            throw new IllegalArgumentException("Acceptance title prefix required");
        if (action.equals("insert") && !values.containsKey("title")) throw new IllegalArgumentException("Acceptance title required");
        JSONObject result = new JSONObject().put("writeStartedAt", System.currentTimeMillis());
        switch (action) {
            case "insert" -> { uri = resolver.insert(uri, values); if (uri == null) throw new IllegalStateException("Insert returned null"); }
            case "update" -> { if (resolver.update(uri, values, null, null) != 1) throw new IllegalStateException("Update count != 1"); }
            case "delete" -> { if (resolver.delete(uri, null, null) != 1) throw new IllegalStateException("Delete count != 1"); }
            default -> throw new IllegalArgumentException("Unsupported action");
        }
        System.out.println(result.put("completedAt", System.currentTimeMillis()).put("uri", uri.toString())
                .put("eventId", ContentUris.parseId(uri)).put("action", action));
        service.getMethod("removeContentProviderExternalAsUser", String.class, android.os.IBinder.class, int.class)
                .invoke(manager, "com.android.calendar", token, 0);
    }
}
