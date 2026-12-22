package org.agentos.assistant;

import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

public final class SourceExamplesTest {
    private static final Set<String> CONSTANTS = Set.of(
        "sensor.heading/reference", "usage.apps/coverage", "usage.apps/apps/*/coverage");

    static void compare(String path, Object a, Object b) {
        if (a instanceof JSONObject obj) {
            if (!obj.keySet().equals(((JSONObject)b).keySet())) throw new AssertionError(path);
            for (String key : obj.keySet()) compare(path + "/" + key, obj.get(key), ((JSONObject)b).get(key));
        } else if (a instanceof JSONArray list) {
            compare(path + "/*", list.get(0), ((JSONArray)b).get(0));
        } else if (a.equals(b) != CONSTANTS.contains(path)) throw new AssertionError(path);
    }

    public static void main(String[] args) {
        var sources = SourceDescription.Companion.getAll();
        for (var source : sources.values()) {
            var examples = source.json().getJSONArray("examples");
            compare(source.getId(), examples.get(0), examples.get(1));
        }
        var usage = sources.get("usage.apps");
        var field = usage.getArgs().getJSONObject("package");
        field.put("enum", new JSONArray().put("a"));
        try {
            usage.json();
            throw new AssertionError("published unsupported keyword");
        } catch (IllegalArgumentException expected) {
            // The directory must also reject the same constraint at read time.
            try {
                usage.validateArgs(new JSONObject().put("package","b"));
                throw new AssertionError("ignored unsupported keyword");
            } catch (IllegalArgumentException ok) { }
        } finally { field.remove("enum"); }
        System.out.println("Checked paired examples for " + sources.size() + " sources");
    }
}
