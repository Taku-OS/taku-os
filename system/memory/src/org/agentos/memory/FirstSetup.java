package org.agentos.memory;

import android.content.SharedPreferences;
import java.io.File;
import java.util.List;
import org.agentos.notebook.NotebookStore;
import org.agentos.notebook.SealedTables;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Recording starts only after the user confirms it once. Someone who already has a library or ever changed a setting
 * keeps exactly what they have: a missing retentionDays still means "keep forever" for them.
 */
final class FirstSetup {
    private static final String KEY = "setup", NEW = "new", EXISTING = "existing", DONE = "done";
    private static final List<String> CHOICES = List.of("enabled", "takuChats", "queryEnabled", "sources", "retentionDays",
            "analysisEnabled", "proactive", "nudges", "userName");
    private static final int RETENTION_DAYS = 30;

    private FirstSetup() {}

    /** Called before the library file is first created, the only moment that still tells an old user from a new one. */
    static void recognize(SharedPreferences prefs, File library) {
        if (prefs.contains(KEY)) return;
        boolean existing = SealedTables.version(library) > 0 || CHOICES.stream().anyMatch(prefs::contains);
        if (!prefs.edit().putString(KEY, existing ? EXISTING : NEW).commit()) throw new IllegalStateException("SETTINGS_NOT_SAVED");
    }

    /** A library moved over from the old Notebook app also makes an existing user, so this waits until that move is known. */
    static boolean needed(MemoryStore store) throws Exception {
        store.getReadableDatabase();
        if (!NEW.equals(store.prefs.getString(KEY, EXISTING)) || CHOICES.stream().anyMatch(store.prefs::contains)) return false;
        NotebookStore notebook = new NotebookStore(store.context);
        return "complete".equals(notebook.transferStatus(false).getString("state")) && notebook.recent(null, 0, 1, 0).isEmpty();
    }

    /** @param sources the apps left selected on the confirmation page */
    static JSONObject confirm(MemoryStore store, JSONArray sources) throws Exception {
        synchronized (store) {
            if (!needed(store)) throw new IllegalStateException("SETUP_ALREADY_DONE");
            for (String app : Recall.strings(sources))
                if (MemoryStore.NEVER_OBSERVED.contains(app)) throw new IllegalArgumentException("INVALID_SOURCE");
            JSONObject config = store.configure(new JSONObject().put("enabled", true).put("takuChats", true)
                    .put("queryEnabled", true).put("sources", sources).put("retentionDays", RETENTION_DAYS));
            store.prefs.edit().putString(KEY, DONE).commit();
            return config;
        }
    }
}
