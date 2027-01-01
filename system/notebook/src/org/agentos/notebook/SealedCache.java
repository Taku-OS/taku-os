package org.agentos.notebook;

import android.content.Context;
import android.content.SharedPreferences;
import java.util.List;
import java.util.Set;

/**
 * Derived text that can be computed again. Values go in and come out here only, sealed to this cache and their key, so
 * no caller can leave plain text on the disk or read one cache's value as another's.
 */
final class SealedCache {
    static final String PLACES = "resolved_places", INTENTS = "arrival_intents";
    private final Context context;
    private final String name;
    private final SharedPreferences values;

    private SealedCache(Context context, String name) {
        this.context = context;
        this.name = name;
        values = context.getSharedPreferences("derived_" + name, Context.MODE_PRIVATE);
    }

    static SealedCache open(Context context, String name) { return new SealedCache(context, name); }

    /** Earlier versions kept these caches, in whole or in part, as plain text. Nothing in them is worth converting. */
    static void discardPlain(Context context) {
        for (String name : List.of(PLACES, INTENTS)) {
            context.deleteSharedPreferences("notebook_" + name);
            context.deleteSharedPreferences("sealed_" + name);
        }
    }

    private String place(String key) { return "cache|" + name + "|" + key; }

    Set<String> keys() { return values.getAll().keySet(); }

    /** A value that no longer opens is a missing value: it is computed again. */
    String get(String key) {
        String sealed = values.getString(key, null);
        if (sealed == null) return null;
        try {
            return LibraryCipher.get(context).openText(place(key), sealed);
        } catch (IllegalStateException | IllegalArgumentException damaged) {
            if (LibraryAccess.refused(damaged)) throw damaged;
            return null;
        }
    }

    /** @param dropped keys removed in the same write */
    boolean put(String key, String value, Set<String> dropped) {
        var change = values.edit();
        dropped.forEach(change::remove);
        return change.putString(key, LibraryCipher.get(context).sealText(place(key), value)).commit();
    }
}
