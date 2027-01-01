package org.agentos.memory;

import android.database.Cursor;
import java.util.HashSet;
import java.util.Set;
import org.agentos.notebook.SensitiveText;
import org.json.JSONArray;
import org.json.JSONObject;

/** What the user typed about themselves, and which people the Agent may hear about. */
final class PersonalCard {
    private static final int MAX_VALUE = 200, MAX_ITEMS = 40;
    private final MemoryStore store;

    PersonalCard(MemoryStore store) { this.store = store; }

    /** An empty value removes the entry. */
    JSONObject set(String key, String value, boolean allowed) throws Exception {
        if (!key.matches("[A-Za-z][A-Za-z0-9_]{0,31}")) throw new IllegalArgumentException("INVALID_PROFILE_KEY");
        String text = SensitiveText.accept(value.strip());
        if (text.length() > MAX_VALUE) throw new IllegalArgumentException("PROFILE_VALUE_TOO_LONG");
        synchronized (store) {
            var db = store.getWritableDatabase();
            if (text.isEmpty()) db.delete("routine", "key=?", new String[]{key});
            else {
                if (items(false).length() >= MAX_ITEMS) throw new IllegalArgumentException("PROFILE_FULL");
                db.execSQL("INSERT OR REPLACE INTO routine(key,value,allowed,learned) VALUES(?,?,?,0)",
                        new Object[]{key, text, allowed ? 1 : 0});
            }
            changed();
            // Only what this call did: the other entries may be private.
            return text.isEmpty() ? new JSONObject().put("key", key).put("removed", true)
                    : new JSONObject().put("key", key).put("saved", true).put("allowed", allowed);
        }
    }

    JSONObject allow(String person, boolean allowed) throws Exception {
        String name = person.strip();
        if (name.isEmpty() || name.length() > 60) throw new IllegalArgumentException("INVALID_PERSON");
        synchronized (store) {
            store.getWritableDatabase().execSQL("INSERT OR REPLACE INTO person_grants(person_key,allowed) VALUES(?,?)",
                    new Object[]{key(name), allowed ? 1 : 0});
            changed();
            return new JSONObject().put("name", name).put("allowed", allowed);
        }
    }

    boolean any() throws Exception { return items(true).length() > 0; }

    JSONArray items(boolean sharedOnly) throws Exception {
        JSONArray items = new JSONArray();
        synchronized (store) {
            try (Cursor rows = store.getReadableDatabase().rawQuery("SELECT key,value,allowed,learned FROM routine"
                    + (sharedOnly ? " WHERE allowed=1" : "") + " ORDER BY key", null)) {
                while (rows.moveToNext()) items.put(new JSONObject().put("key", rows.getString(0)).put("value", rows.getString(1))
                        .put("allowed", rows.getInt(2) == 1).put("learned", rows.getInt(3) == 1));
            }
        }
        return items;
    }

    /** The card as a model may see it. Every rendering for a model passes here. */
    JSONObject shared(JSONObject profile) throws Exception {
        Set<String> refused = new HashSet<>();
        synchronized (store) {
            try (Cursor rows = store.getReadableDatabase().rawQuery("SELECT person_key FROM person_grants WHERE allowed=0", null)) {
                while (rows.moveToNext()) refused.add(rows.getString(0));
            }
        }
        JSONObject card = new JSONObject(profile.toString());
        JSONArray people = card.optJSONArray("people"), kept = new JSONArray();
        for (int i = 0; people != null && i < people.length(); i++) {
            JSONObject person = people.getJSONObject(i);
            Set<String> names = Recall.strings(person.optJSONArray("aliases"));
            names.add(person.optString("name"));
            boolean hidden = false;
            for (String name : names) hidden |= refused.contains(key(name));
            if (!hidden) kept.put(person);
        }
        JSONArray me = card.optJSONArray("me"), known = items(true);
        if (me == null) me = new JSONArray();
        for (int i = 0; i < known.length(); i++)
            me.put(new JSONObject().put("item", known.getJSONObject(i).getString("key") + ": " + known.getJSONObject(i).getString("value")));
        return card.put("people", kept).put("me", me);
    }

    private static String key(String name) { return MemoryStore.blind("person\n" + Privacy.norm(name)); }

    private void changed() {
        Recall.clearProfileCache();
        store.markRevoked();
        store.changed();
    }
}
