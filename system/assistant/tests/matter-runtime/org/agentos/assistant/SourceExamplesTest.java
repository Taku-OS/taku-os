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

    private static Object at(Object value, String path) {
        for (String key : path.substring(1).split("/")) value = value instanceof JSONArray list ? list.get(Integer.parseInt(key)) : ((JSONObject)value).get(key);
        return value;
    }

    /** A display that names a value the source does not have would show nothing for ever. */
    static void display(JSONObject source) {
        var display = source.optJSONObject("display");
        if (display == null) return;
        var value = source.getJSONArray("examples").getJSONObject(0);
        var asks = display.optJSONObject("asks");
        if (asks != null) source.getJSONObject("argsSchema").getJSONObject("properties").getJSONObject(asks.getString("arg"));
        var fields = display.optJSONArray("fields");
        if (fields != null) for (Object item : fields) {
            var field = (JSONObject)item;
            for (String key : new String[] {"path","of","unitAt"}) if (field.has(key)) at(value, field.getString(key));
        }
        var rows = display.optJSONObject("rows");
        if (rows == null) return;
        var row = ((JSONArray)at(value, rows.getString("path"))).get(0);
        at(row, rows.getJSONObject("name").getString("path"));
        for (Object item : rows.getJSONArray("detail")) at(row, ((JSONObject)item).getString("path"));
        for (String key : new String[] {"order","size"}) if (rows.has(key)) at(row, rows.getString(key));
    }

    static void accepts(SourceDescription source, String name, boolean expected, String... values) {
        for (String value : values) {
            boolean accepted = true;
            try { source.validateArgs(new JSONObject().put(name,value)); } catch (IllegalArgumentException refused) { accepted = false; }
            if (accepted != expected) throw new AssertionError(source.getId() + " " + value);
        }
    }

    public static void main(String[] args) {
        var sources = SourceDescription.Companion.getAll();
        for (var source : sources.values()) {
            var examples = source.json().getJSONArray("examples");
            compare(source.getId(), examples.get(0), examples.get(1));
            display(source.json());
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
        accepts(sources.get("weather.current"), "resourceId", true, "48.86,2.35", "-33.87,151.21", "25.03, 121.56", "0,0", "90,-180");
        accepts(sources.get("weather.current"), "resourceId", false, "current", "default", "device", "", "Taipei", "91,0", "10,181", "10", "{{loc.latitude}},{{loc.longitude}}");
        accepts(sources.get("memory.query"), "resourceId", true, "e12", "n3", "0b0e8a52-3d6c-4f0e-9d3a-6a1c2b3d4e5f", "m-0b0e8a52-3d6c-4f0e-9d3a-6a1c2b3d4e5f");
        accepts(sources.get("memory.query"), "resourceId", false, "blood_pressure", "rps-game", "latest");
        var shortcut = new JSONObject().put("shortcutId","0b0e8a52-3d6c-4f0e-9d3a-6a1c2b3d4e5f").put("appId","example.a/.Main").put("output","order").put("revision",1);
        sources.get("shortcut.result").validateArgs(shortcut);
        for (var bad : new String[][] {{"appId","example.a"},{"shortcutId","my-shortcut-that-is-36-letters-long!"}}) {
            try {
                sources.get("shortcut.result").validateArgs(new JSONObject(shortcut.toString()).put(bad[0],bad[1]));
            } catch (IllegalArgumentException ok) { continue; }
            throw new AssertionError(bad[1]);
        }
        // No source may take a text and keep to itself which ones it accepts.
        for (var hidden : new String[] {"description","pattern"}) {
            var weather = sources.get("weather.current");
            var place = weather.getArgs().getJSONObject("resourceId");
            var said = place.remove(hidden);
            try {
                weather.json();
            } catch (IllegalArgumentException ok) { continue; } finally { place.put(hidden,said); }
            throw new AssertionError("published an argument without its " + hidden);
        }
        System.out.println("Checked paired examples for " + sources.size() + " sources");
    }
}
