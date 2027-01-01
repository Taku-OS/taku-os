package org.agentos.notebook;

import android.content.Context;
import java.io.IOException;
import org.json.JSONException;
import org.json.JSONObject;

/** The saved library's settings in one place, so Memory can show and change both halves together. */
public final class NotebookSettings {
    private static final String FILING = "aiFiling";

    private NotebookSettings() {}

    public static JSONObject read(Context context) throws JSONException {
        return new JSONObject().put("screenshots", NotebookScreenshotService.settings(context).getBoolean("enabled", false))
                .put("placeReminders", NotebookArrivals.enabled(context))
                .put(FILING, filing(context))
                .put("appearance", NotebookAppearance.read(context).getString("theme"));
    }

    /** Everything is checked before anything is written. */
    public static JSONObject apply(Context context, JSONObject change) throws IOException, JSONException {
        for (var keys = change.keys(); keys.hasNext();) {
            String key = keys.next();
            boolean valid = switch (key) {
                case "screenshots", "placeReminders", FILING -> change.get(key) instanceof Boolean;
                case "appearance" -> java.util.List.of("light", "dark", "system").contains(change.get(key));
                default -> false;
            };
            if (!valid) throw new IllegalArgumentException("INVALID_LIBRARY_SETTING");
        }
        // The only one that can be refused, for want of notification permission, goes first.
        if (change.has("placeReminders")) NotebookArrivals.setEnabled(context, change.getBoolean("placeReminders"));
        if (change.has("appearance")) NotebookAppearance.set(context, change.getString("appearance"));
        if (change.has("screenshots")) NotebookScreenshotService.setEnabled(context, change.getBoolean("screenshots"));
        if (change.has(FILING) && !NotebookScreenshotService.settings(context).edit()
                .putBoolean(FILING, change.getBoolean(FILING)).commit()) throw new IOException("LIBRARY_SETTINGS_NOT_SAVED");
        return read(context);
    }

    /** Off: new screenshots stay in the inbox until the user files them. */
    static boolean filing(Context context) {
        return NotebookScreenshotService.settings(context).getBoolean(FILING, true);
    }
}
