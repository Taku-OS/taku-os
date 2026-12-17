package org.agentos.lab;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.json.JSONArray;
import org.json.JSONObject;

/** Only inputs submitted to this turn and actual Hyper3D download results issue media capabilities. */
final class TurnMedia {
    private volatile List<String> images = List.of();
    private final Map<String, GeneratedFiles.FileRef> previews = new ConcurrentHashMap<>();

    List<String> images() { return images; }

    void submitted(JSONArray input) {
        List<String> paths = new ArrayList<>();
        for (int i = 0; input != null && i < input.length(); i++) {
            JSONObject item = input.optJSONObject(i);
            if (item != null && "localImage".equals(item.optString("type"))) paths.add(item.optString("path"));
        }
        if (!paths.isEmpty()) images = List.copyOf(paths);
    }

    void downloaded(GeneratedFiles files, JSONObject call, JSONObject result) {
        if (!"hyper3d".equals(call.optString("service")) || !"/download".equals(call.optString("path"))) return;
        JSONArray saved = result.optJSONArray("saved");
        for (int i = 0; saved != null && i < saved.length(); i++) {
            JSONObject item = saved.optJSONObject(i);
            if (item == null) continue;
            String path = item.optString("path");
            try {
                GeneratedFiles.FileRef ref = files.generatedImage(path);
                if (ref.size() == item.optLong("bytes")) previews.put(path, ref);
            } catch (IOException unavailable) {
                // Non-image artifacts and other save directories are still valid service results.
            }
        }
    }

    GeneratedFiles.FileRef preview(String path) throws IOException {
        GeneratedFiles.FileRef ref = previews.get(path);
        if (ref == null) throw new IOException("PREVIEW_NOT_DOWNLOADED");
        return ref;
    }
}
