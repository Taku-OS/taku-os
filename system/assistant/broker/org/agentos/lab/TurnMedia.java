package org.agentos.lab;

import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/** Only inputs submitted to this turn issue media capabilities. */
final class TurnMedia {
    private final GeneratedFiles files;
    private volatile List<GeneratedFiles.Submitted> pictures = List.of();

    TurnMedia(GeneratedFiles files) { this.files = files; }

    List<GeneratedFiles.Submitted> pictures() { return pictures; }

    // Each picture's file identity is taken now, when the user submits it, not when a tool reads it.
    void submitted(JSONArray input) {
        List<String> paths = new ArrayList<>();
        for (int i = 0; input != null && i < input.length(); i++) {
            JSONObject item = input.optJSONObject(i);
            if (item != null && "localImage".equals(item.optString("type"))) paths.add(item.optString("path"));
        }
        if (!paths.isEmpty()) pictures = files.submitted(paths);
    }
}
