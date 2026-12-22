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

    private static JSONObject described(JSONObject schema, String path) {
        for (String key : path.substring(1).split("/"))
            schema = key.matches("\\d+") ? schema.getJSONArray("prefixItems").getJSONObject(Integer.parseInt(key)) : schema.getJSONObject("properties").getJSONObject(key);
        return schema;
    }

    private static void place(String name, String expected, String... results) {
        var all = new JSONArray();
        for (String result : results) {
            var parts = result.split("[|]", -1);
            all.put(new JSONObject().put("name",parts[0]).put("admin1",parts[1]).put("country",parts[2]).put("latitude",all.length()).put("longitude",0));
        }
        var found = WeatherPlace.Companion.pick(name, all, null, text -> text.replace("東","东").replace("紐約","纽约").replace("臺灣","台湾"));
        if (!java.util.Objects.equals(expected, found == null ? null : found.getAt() + " " + found.getLabel())) throw new AssertionError(name + ": " + (found == null ? null : found.getLabel()));
    }

    /** A display that names a value the source does not have would show nothing for ever. */
    static void display(JSONObject source) {
        var display = source.optJSONObject("display");
        if (display == null) return;
        var value = source.getJSONArray("examples").getJSONObject(0);
        var schema = source.getJSONObject("valueSchema");
        schema.getString("title");
        var asks = display.optJSONObject("asks");
        if (asks != null) source.getJSONObject("argsSchema").getJSONObject("properties").getJSONObject(asks.getString("arg"));
        if (display.has("about")) at(value, display.getString("about"));
        var fields = display.optJSONArray("fields");
        if (fields != null) for (Object item : fields) {
            var field = (JSONObject)item;
            for (String key : new String[] {"path","of","unitAt"}) if (field.has(key)) at(value, field.getString(key));
            var about = described(schema, field.getString("path"));
            about.getString("title");
            about.getString("description");
            // Every code of the examples has its word.
            var codes = about.optJSONArray("oneOf");
            if (codes != null && codes.toList().stream().noneMatch(code -> at(value, field.getString("path")).equals(((java.util.Map<?,?>)code).get("const"))))
                throw new AssertionError(source.getString("id") + field.getString("path"));
        }
        var rows = display.optJSONObject("rows");
        if (rows == null) return;
        schema.getString("description");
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
        // Cards stored before places had names are still read.
        accepts(sources.get("weather.current"), "resourceId", true, "48.86,2.35", "-33.87,151.21", "25.03, 121.56", "0,0", "90,-180");
        accepts(sources.get("weather.current"), "resourceId", false, "current", "default", "device", "", "Taipei", "91,0", "10,181", "10", "{{loc.latitude}},{{loc.longitude}}");
        if (sources.get("weather.current").json().getJSONObject("argsSchema").toString().contains("resourceId")) throw new AssertionError("coordinates are offered to authors");
        accepts(sources.get("weather.current"), "name", false, "成都");
        for (var bad : new String[] {"30.67,104.07","current","","{{place}}"}) {
            try { sources.get("weather.current").validateArgs(new JSONObject().put("name","成都").put("place",bad)); } catch (IllegalArgumentException ok) { continue; }
            throw new AssertionError(bad);
        }
        sources.get("weather.current").validateArgs(new JSONObject().put("name","西安").put("place","Xi'an, Shaanxi, China"));
        // Names and orders as Open-Meteo answered on 22 December 2026.
        place("苏州", "1.0,0.0 苏州 · 江苏 · 中国", "宿州市|安徽|中国", "苏州|江苏|中国");
        place("东京", null, "京都|京都府|日本", "Kyoto|卡蓋拉區|坦桑尼亚");
        place("东京", "0.0,0.0 东京 · 日本", "東京|东京都|日本");
        place("纽约", "0.0,0.0 纽约市 · 美国", "紐約市|纽约州|美国");
        place("台北", "0.0,0.0 台北市 · 台湾省", "台北市|臺灣省 or 台灣省|台湾");
        place("大理", "0.0,0.0 大理市 · 云南 · 中国", "大理市|云南|中国", "大连市|辽宁|中国");
        place("成都市", "0.0,0.0 成都 · 四川 · 中国", "成都|四川|中国");
        place("首尔", "0.0,0.0 首尔特别市 · 韩国", "首尔特别市||韩国");
        place("内蒙古呼伦贝尔", "0.0,0.0 呼伦贝尔 · 内蒙古 · 中国", "呼伦贝尔|内蒙古|中国");
        place("北京朝阳", null, "朝阳市|辽宁|中国", "朝阳|重庆市|中国");
        place("上海浦东", "0.0,0.0 浦东新区 · 上海市 · 中国", "浦东新区|上海市|中国");
        var kunshan = new JSONArray("""
            [{"id":1,"name":"Kunshan","admin1":"Taiwan","country":"Taiwan"},{"id":2,"name":"Kunshan","admin1":"Jiangsu","admin2":"Suzhou Shi","country":"China"}]""");
        for (var region : new String[] {"Kunshan, Jiangsu, China", "Kunshan, Suzhou, China"})
            if (!WeatherPlace.Companion.within(region, kunshan).equals(Set.of(2L))) throw new AssertionError(region);
        place("Paris", "0.0,0.0 Paris · Île-de-France · France", "Paris|Île-de-France|France");
        place("Springfield, Illinois", "1.0,0.0 Springfield · Illinois · United States", "Springfield|Missouri|United States", "Springfield|Illinois|United States");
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
            var place = weather.getArgs().getJSONObject("name");
            var said = place.remove(hidden);
            try {
                weather.json();
            } catch (IllegalArgumentException ok) { continue; } finally { place.put(hidden,said); }
            throw new AssertionError("published an argument without its " + hidden);
        }
        System.out.println("Checked paired examples for " + sources.size() + " sources");
    }
}
