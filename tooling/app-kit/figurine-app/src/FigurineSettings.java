package org.agentos.generated.figurine;

import android.content.Context;
import android.content.SharedPreferences;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The one copy of the viewer's settings, which the page and the Agent interface both read and
 * change through [update]: height, base, finish and facing, with a revision that every change
 * raises and the print estimate the settings give.
 */
final class FigurineSettings {
    // The GUI's height slider: 60 to 150 mm in 5 mm steps.
    static final int MIN_HEIGHT = 60, MAX_HEIGHT = 150, HEIGHT_STEP = 5;
    static final List<String> FINISHES = List.of("matte", "satin", "gloss");
    private static final List<Consumer<JSONObject>> listeners = new CopyOnWriteArrayList<>();

    /** A change refused as a whole: why, and which field when one is at fault. */
    static final class Refused extends IllegalArgumentException {
        final String code, field;

        Refused(String code, String field, String message) {
            super(message);
            this.code = code;
            this.field = field;
        }
    }

    static synchronized JSONObject read(Context context) {
        SharedPreferences stored = preferences(context);
        return state(stored.getInt("height", 90), stored.getBoolean("dish", true), stored.getString("finish", "satin"),
                stored.getInt("facing", 0), stored.getLong("revision", 0));
    }

    /**
     * Applies [change], any of height, dish, finish and facing, after validating all of it. With a
     * revision, the change applies only while the settings are still at that revision.
     */
    static JSONObject update(Context context, JSONObject change) {
        JSONObject next;
        synchronized (FigurineSettings.class) {
            JSONObject current = read(context);
            if (change.has("revision")) {
                Object revision = change.opt("revision");
                if (!(revision instanceof Integer || revision instanceof Long)) {
                    throw new Refused("INVALID_ARGUMENT", "revision", "revision must be an integer");
                }
                if (((Number) revision).longValue() != current.optLong("revision")) {
                    throw new Refused("SETTINGS_CHANGED", "revision", "The settings changed since that revision");
                }
            }
            int height = current.optInt("height"), facing = current.optInt("facing");
            boolean dish = current.optBoolean("dish");
            String finish = current.optString("finish");
            boolean any = false;
            for (Iterator<String> keys = change.keys(); keys.hasNext(); ) {
                String key = keys.next();
                Object value = change.opt(key);
                switch (key) {
                    case "revision" -> { continue; }
                    case "height" -> {
                        if (!(value instanceof Integer mm) || mm < MIN_HEIGHT || mm > MAX_HEIGHT || (mm - MIN_HEIGHT) % HEIGHT_STEP != 0) {
                            throw new Refused("INVALID_ARGUMENT", key, "height must be 60 to 150 mm in steps of 5");
                        }
                        height = mm;
                    }
                    case "dish" -> {
                        if (!(value instanceof Boolean on)) throw new Refused("INVALID_ARGUMENT", key, "dish must be true or false");
                        dish = on;
                    }
                    case "finish" -> {
                        if (!(value instanceof String name) || !FINISHES.contains(name)) {
                            throw new Refused("INVALID_ARGUMENT", key, "finish must be matte, satin or gloss");
                        }
                        finish = name;
                    }
                    case "facing" -> {
                        if (!(value instanceof Integer turns) || turns < 0 || turns > 3) {
                            throw new Refused("INVALID_ARGUMENT", key, "facing must be 0 to 3 quarter turns");
                        }
                        facing = turns;
                    }
                    default -> throw new Refused("INVALID_ARGUMENT", key, "Unknown setting " + key);
                }
                any = true;
            }
            if (!any) throw new Refused("INVALID_ARGUMENT", null, "Pass at least one of height, dish, finish and facing");
            long revision = current.optLong("revision") + 1;
            boolean saved = preferences(context).edit().putInt("height", height).putBoolean("dish", dish)
                    .putString("finish", finish).putInt("facing", facing).putLong("revision", revision).commit();
            if (!saved) throw new IllegalStateException("The settings could not be saved");
            next = state(height, dish, finish, facing, revision);
        }
        for (Consumer<JSONObject> listener : listeners) listener.accept(next);
        return next;
    }

    /**
     * [update] for a caller holding the change as JSON text, the page or the Agent: the saved
     * settings as `{"ok":true,"result":…}`, or why nothing changed with the current settings.
     */
    static JSONObject change(Context context, String json) {
        try {
            JSONObject change;
            try {
                change = new JSONObject(json == null ? "" : json);
            } catch (JSONException malformed) {
                throw new Refused("INVALID_ARGUMENT", null, "Pass the change as a JSON object");
            }
            return new JSONObject().put("ok", true).put("result", update(context, change));
        } catch (Refused refused) {
            try {
                return new JSONObject().put("ok", false).put("code", refused.code).put("error", refused.getMessage())
                        .putOpt("field", refused.field).put("settings", read(context));
            } catch (JSONException e) { throw new IllegalStateException(e); }
        } catch (JSONException e) { throw new IllegalStateException(e); }
    }

    /** Hears every saved change, on the thread that made it. */
    static void listen(Consumer<JSONObject> listener) { listeners.add(listener); }

    static void unlisten(Consumer<JSONObject> listener) { listeners.remove(listener); }

    // P1S estimates for 0.2 mm layers, calibrated on a 90 mm figure with its saucer (42 g, 1 h 45 min).
    static JSONObject estimate(int height, boolean dish) {
        double ratio = height / 80.0;
        try {
            return new JSONObject().put("grams", Math.round((dish ? 31 : 25) * Math.pow(ratio, 2.6)))
                    .put("minutes", Math.round(80 * Math.pow(ratio, 2.29) * (dish ? 1 : 0.88)))
                    .put("layers", height * 5);
        } catch (JSONException e) { throw new IllegalStateException(e); }
    }

    private static JSONObject state(int height, boolean dish, String finish, int facing, long revision) {
        try {
            return new JSONObject().put("height", height).put("dish", dish).put("finish", finish).put("facing", facing)
                    .put("revision", revision).put("estimate", estimate(height, dish));
        } catch (JSONException e) { throw new IllegalStateException(e); }
    }

    private static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences("figurine", Context.MODE_PRIVATE);
    }

    private FigurineSettings() {}
}
