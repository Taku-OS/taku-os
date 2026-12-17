package org.agentos.lab;

import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/** Only inputs submitted to this turn issue media capabilities. */
final class TurnMedia {
    private volatile List<String> images = List.of();

    List<String> images() { return images; }

    void submitted(JSONArray input) {
        List<String> paths = new ArrayList<>();
        for (int i = 0; input != null && i < input.length(); i++) {
            JSONObject item = input.optJSONObject(i);
            if (item != null && "localImage".equals(item.optString("type"))) paths.add(item.optString("path"));
        }
        if (!paths.isEmpty()) images = List.copyOf(paths);
    }
}
