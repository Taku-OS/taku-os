package org.agentos.notebook;

import org.json.JSONException;
import org.json.JSONObject;

final class NotebookPlaceCache {
    static final int MATCH_VERSION = 3;

    private NotebookPlaceCache() {}

    static String key(String name, String locality, String category) {
        String[] parts = PlaceLocality.parts(locality);
        // A normalized part contains no newline. The count distinguishes a missing hint
        // from a supplied hint whose only component normalized to an empty string.
        return "v" + MATCH_VERSION + "\n" + PlaceLocality.normalize(name) + "\n" + parts.length + "\n"
                + String.join("\n", parts) + "\n" + category;
    }

    static JSONObject read(String record, String query) {
        try {
            var saved = new JSONObject(record);
            int version = saved.optInt("matchVersion");
            String savedKey = saved.optString("query");
            if (version == MATCH_VERSION && query.equals(savedKey)) return saved;
            if (version >= MATCH_VERSION || !"resolved".equals(saved.optString("status"))) return null;

            // Older keys lost comma boundaries. Keep only a resolved, unambiguous hint
            // whose original fields still agree. Compound results need fresh matching.
            var place = saved.getJSONObject("place");
            String name = place.getString("name");
            String locality = place.getString("locality");
            String category = place.getString("category");
            String[] parts = PlaceLocality.parts(locality);
            if (parts.length > 1 || (parts.length == 1 && parts[0].isEmpty())) return null;
            String legacyKey = PlaceLocality.normalize(name) + "\n" + PlaceLocality.normalize(locality)
                    + "\n" + category;
            if (savedKey.equals(legacyKey) && query.equals(key(name, locality, category))) {
                return saved.put("query", query).put("matchVersion", MATCH_VERSION);
            }
        } catch (JSONException invalid) {
            return null;
        }
        return null;
    }
}
