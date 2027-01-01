package org.agentos.notebook;

import android.content.Context;
import android.content.SharedPreferences;

/** Derived text that can be computed again. Values are sealed; what an older version left in plain text is removed. */
final class SealedCache {
    private SealedCache() {}

    static SharedPreferences open(Context context, String name, String plainName) {
        SharedPreferences sealed = context.getSharedPreferences("sealed_" + name, Context.MODE_PRIVATE);
        if (!sealed.contains("ready")) {
            context.deleteSharedPreferences(plainName);
            sealed.edit().putBoolean("ready", true).apply();
        }
        return sealed;
    }

    static String seal(Context context, String key, String value) {
        return LibraryCipher.get(context).sealText("cache|" + key, value);
    }

    static String get(Context context, SharedPreferences sealed, String key, String absent) {
        String value = sealed.getString(key, null);
        return value == null ? absent : LibraryCipher.get(context).openText("cache|" + key, value);
    }
}
