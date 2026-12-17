package org.agentos.lab;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import org.json.*;

public final class ScreenScreenshotWindowTest {
    static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
    static JSONObject image(String value) throws Exception {
        return new JSONObject().put("type", "input_image").put("image_url", "data:image/png;base64," + value);
    }
    static JSONObject screen(int i, boolean marked) throws Exception {
        JSONObject metadata = new JSONObject().put("displayId", 10).put("screenKey", "fixture-screen")
                .put("generation", "fixture-generation").put("frame", new JSONObject().put("frameSequence", i));
        if (marked) metadata.put("takuScreenshot", "background-v1");
        return new JSONObject().put("type", "function_call_output").put("call_id", "screen-" + i)
                .put("output", new JSONArray().put(new JSONObject().put("type", "input_text").put("text", metadata.toString()))
                        .put(image("frame" + i + "A".repeat(1024))));
    }
    static JSONObject fixture(int count) throws Exception {
        JSONArray input = new JSONArray();
        for (int i = 0; i < count; i++) {
            input.put(new JSONObject().put("type", "function_call").put("namespace", "taku_phone")
                    .put("name", i % 2 == 0 ? "observe_background" : "tap").put("call_id", "screen-" + i));
            input.put(screen(i, i % 2 == 0));
        }
        return new JSONObject().put("input", input).put("stream", true).put("prompt_cache_key", "fixture-cache");
    }
    static byte[] bytes(String text) { return text.getBytes(StandardCharsets.UTF_8); }
    static String trim(String text) { return new String(ScreenScreenshotWindow.trim(bytes(text)), StandardCharsets.UTF_8); }
    static byte[] largeFixture() throws Exception {
        JSONObject request = fixture(7).put("unicode", "é中文🌈");
        String largeUrl = "data:image/png;base64," + "A".repeat(4500000);
        for (int i = 0; i < 4; i++) {
            request.getJSONArray("input").getJSONObject(i * 2 + 1).getJSONArray("output").getJSONObject(1)
                    .put("image_url", largeUrl);
        }
        return bytes(request.toString());
    }
    static int images(JSONObject request) throws Exception {
        int count = 0;
        JSONArray input = request.getJSONArray("input");
        for (int i = 0; i < input.length(); i++) {
            JSONObject item = input.getJSONObject(i);
            JSONArray parts = item.optJSONArray("output");
            if (parts == null) parts = item.optJSONArray("content");
            if (parts != null) for (int j = 0; j < parts.length(); j++)
                if ("input_image".equals(parts.getJSONObject(j).optString("type"))) count++;
        }
        return count;
    }
    static void unchanged(String text, String reason) { check(trim(text).equals(text), reason); }

    public static void main(String[] args) throws Exception {
        if (args.length == 2) {
            byte[] before = Files.readAllBytes(Path.of(args[0]));
            byte[] after = ScreenScreenshotWindow.trim(before);
            Files.write(Path.of(args[1]), after);
            System.out.println("payload_bytes_before=" + before.length + " payload_bytes_after=" + after.length);
            return;
        }
        JSONObject source = fixture(6);
        JSONObject result = new JSONObject(trim(source.toString()));
        check(images(result) == 3, "retain latest three");
        check(result.getString("prompt_cache_key").equals("fixture-cache"), "cache key unchanged");
        for (int i = 0; i < 6; i++) {
            JSONArray original = source.getJSONArray("input").getJSONObject(i * 2 + 1).getJSONArray("output");
            JSONArray output = result.getJSONArray("input").getJSONObject(i * 2 + 1).getJSONArray("output");
            check(output.getJSONObject(0).toString().equals(original.getJSONObject(0).toString()), "metadata retained " + i);
            check(output.getJSONObject(1).getString("type").equals(i < 3 ? "input_text" : "input_image"), "frame order " + i);
        }
        // Users, view_image, Notebook, remote images, unknown tools and missing metadata survive.
        JSONArray in = source.getJSONArray("input");
        in.put(new JSONObject().put("role", "user").put("content", new JSONArray().put(image("USER"))));
        for (String tool : new String[]{"view_image", "notebook_open", "other"}) {
            in.put(new JSONObject().put("type", "function_call").put("name", tool).put("call_id", tool));
            in.put(screen(100, true).put("call_id", tool));
        }
        in.put(new JSONObject().put("type", "function_call_output").put("call_id", "unknown")
                .put("output", new JSONArray().put(image("UNKNOWN"))));
        result = new JSONObject(trim(source.toString()));
        check(images(result) == 8, "non-screen images survive");
        check(result.getJSONArray("input").getJSONObject(12).toString().equals(in.getJSONObject(12).toString()), "user intact");
        for (int i = 13; i < in.length(); i++)
            check(result.getJSONArray("input").getJSONObject(i).toString().equals(in.getJSONObject(i).toString()), "other tool intact");
        JSONObject custom = fixture(5);
        for (int i = 0; i < 10; i += 2) {
            custom.getJSONArray("input").getJSONObject(i).put("type", "custom_tool_call");
            custom.getJSONArray("input").getJSONObject(i + 1).put("type", "custom_tool_call_output");
        }
        check(images(new JSONObject(trim(custom.toString()))) == 3, "custom outputs");
        JSONObject noCalls = new JSONObject().put("input", new JSONArray().put(screen(1,true)).put(screen(2,true)).put(screen(3,true)).put(screen(4,true)));
        check(images(new JSONObject(trim(noCalls.toString()))) == 3, "marked history without retained calls");
        for (int n = 0; n <= 3; n++) unchanged(fixture(n).toString(), "short history");
        unchanged("{ \"input\": [], \"unknown\": 123456789012345678901234567890 }", "no images exact bytes");
        unchanged(fixture(6).put("previous_response_id", "response-fixture").toString(), "incremental fail open");
        check(images(new JSONObject(trim(fixture(6).put("previous_response_id", JSONObject.NULL).toString()))) == 3, "null previous id");
        for (String invalid : new String[]{"{", "{\"input\":[],}", "{\"input\":[],\"input\":[]}", "{input:[]}", "{\"input\":[]}tail", "[1,]", "{\"n\":01}", "{\"n\":1.}", "[".repeat(70) + "0" + "]".repeat(70)}) unchanged(invalid, "invalid JSON fail open");
        String spaced = "{\"big\":123456789012345678901234567890,\"unicode\":\"é中文🌈\", " + fixture(6).toString().substring(1);
        check(trim(spaced).startsWith("{\"big\":123456789012345678901234567890,\"unicode\":\"é中文🌈\", "), "unrelated bytes lossless");
        String escaped = fixture(6).toString().replace("\"input\"", "\"\\u0069nput\"")
                .replace("data:image/", "data:image\\/");
        check(images(new JSONObject(trim(escaped))) == 3, "escaped keys and image prefixes");
        byte[] invalidUtf8 = {(byte)0xc3, (byte)0x28};
        check(ScreenScreenshotWindow.trim(invalidUtf8) == invalidUtf8, "invalid UTF8 fail open");
        for (String malformed : new String[]{"c028", "eda080", "f4908080", "f09f8c"}) {
            // Invalid UTF-8 in an unrelated field must prevent any splice into an otherwise supported request.
            byte[] needle = java.util.HexFormat.of().parseHex(malformed);
            byte[] prefix = bytes("{\"unrelated\":\"");
            byte[] suffix = bytes("\", " + spaced.substring(1));
            byte[] invalid = java.util.Arrays.copyOf(prefix, prefix.length + needle.length + suffix.length);
            System.arraycopy(needle, 0, invalid, prefix.length, needle.length);
            System.arraycopy(suffix, 0, invalid, prefix.length + needle.length, suffix.length);
            check(ScreenScreenshotWindow.trim(invalid) == invalid, "invalid UTF8 in string " + malformed);
        }
        byte[] large = largeFixture();
        check(large.length > 16 * 1024 * 1024, "large fixture crosses previous ceiling");
        byte[] trimmed = ScreenScreenshotWindow.trim(large);
        check(trimmed.length < 16 * 1024, "old large screenshots omitted");
        check(images(new JSONObject(new String(trimmed, StandardCharsets.UTF_8))) == 3, "large body still retains last three");
        byte[] huge = new byte[ScreenScreenshotWindow.MAX_BYTES + 1];
        check(ScreenScreenshotWindow.trim(huge) == huge, "size limit fail open");
        check(trim(trim(source.toString())).equals(trim(source.toString())), "idempotent");
        JSONObject second = fixture(7);
        check(images(new JSONObject(trim(second.toString()))) == 3, "next request slides window");
        check(new String(ScreenScreenshotWindow.trim(bytes(source.toString()), 2), StandardCharsets.UTF_8).contains("latest 2 frames"), "configurable keep");
        System.out.println("ScreenScreenshotWindowTest: all assertions passed");
    }
}
