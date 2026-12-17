package org.agentos.lab;

import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/** Only inputs submitted to this turn issue media capabilities. */
final class TurnMedia {
    private volatile List<GeneratedFiles.Submitted> pictures = List.of();

    List<GeneratedFiles.Submitted> pictures() { return pictures; }

    /**
     * Each picture's file identity, taken before the request carrying it is built or the runtime reads
     * the file, so a file replaced while the runtime reads it is never taken for the one submitted.
     */
    static List<GeneratedFiles.Submitted> capture(GeneratedFiles files, JSONArray input) {
        List<String> paths = new ArrayList<>();
        for (int i = 0; input != null && i < input.length(); i++) {
            JSONObject item = input.optJSONObject(i);
            if (item != null && "localImage".equals(item.optString("type"))) paths.add(item.optString("path"));
        }
        return files.submitted(paths);
    }

    void submitted(List<GeneratedFiles.Submitted> captured) {
        if (!captured.isEmpty()) pictures = captured;
    }
}
