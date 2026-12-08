package org.taku.plugins.host;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;

public final class MarketTest {
    public static void main(String[] args) throws Exception {
        String sha = "1f646bad2d3632a20b44299942e96b67fd40dc2e";
        String raw = "https://raw.githubusercontent.com/Taku-OS/taku-os-plugins/" + sha + "/";
        Map<String,String> responses = new HashMap<>();
        responses.put("https://api.github.com/repos/Taku-OS/taku-os-plugins/branches/main", "{\"name\":\"main\",\"commit\":{\"sha\":\"" + sha + "\"}}");
        responses.put("https://api.github.com/repos/Taku-OS/taku-os-plugins/git/trees/" + sha + "?recursive=1", "{\"truncated\":false,\"tree\":["
                + "{\"path\":\"index/hello/1.0.0.json\",\"type\":\"blob\"},{\"path\":\"index/hello/1.0.10.json\",\"type\":\"blob\"},"
                + "{\"path\":\"index/hello/1.0.10-beta.json\",\"type\":\"blob\"},{\"path\":\"index/hello/1.0.2.json\",\"type\":\"blob\"},"
                + "{\"path\":\"index/liar/1.0.0.json\",\"type\":\"blob\"},{\"path\":\"index/../x/1.0.0.json\",\"type\":\"blob\"},"
                + "{\"path\":\"packages/hello-1.0.10.zip\",\"type\":\"blob\"},{\"path\":\"index/Bad/1.0.0.json\",\"type\":\"blob\"}]}");
        responses.put(raw + "index/hello/1.0.10.json", "{\"name\":\"hello\",\"version\":\"1.0.10\",\"description\":\" Says hi \",\"author\":{\"name\":\"Taku OS\"},"
                + "\"taku\":{\"capabilities\":[\"greet\"],\"permissions\":[]},\"package\":\"packages/hello-1.0.10.zip\",\"sha256\":\"" + "a".repeat(64) + "\"}");
        responses.put(raw + "index/liar/1.0.0.json", "{\"name\":\"someone-else\",\"version\":\"1.0.0\",\"description\":\"x\",\"taku\":{}}");
        List<String> fetched = Collections.synchronizedList(new ArrayList<>());
        boolean[] offline = {false};
        long[] now = {1_000_000L};
        CommunityMarket market = new CommunityMarket((url, limit) -> {
            fetched.add(url);
            if (offline[0]) throw new IOException("network down");
            String body = responses.get(url);
            if (body == null) throw new IOException("HTTP 404 " + url);
            return body.getBytes(StandardCharsets.UTF_8);
        }, () -> now[0]);

        Map<String,Object> listing = market.list(false);
        List<?> plugins = (List<?>)listing.get("plugins");
        if (plugins.size() != 1) throw new AssertionError(listing);
        Map<?,?> hello = (Map<?,?>)plugins.get(0);
        check(hello.get("version"), "1.0.10");
        check(hello.get("versions"), List.of("1.0.10", "1.0.10-beta", "1.0.2", "1.0.0"));
        check(hello.get("author"), "Taku OS");
        check(hello.get("description"), "Says hi");
        check(hello.get("capabilities"), List.of("greet"));
        check(hello.get("packageUrl"), raw + "packages/hello-1.0.10.zip");
        check(listing.get("revision"), sha);
        check(listing.get("stale"), false);
        check(listing.get("skipped"), 1);

        // One bad newest record (missing, too large or not JSON) leaves out only its own plugin.
        Map<String,String> broken = new HashMap<>(responses);
        broken.put("https://api.github.com/repos/Taku-OS/taku-os-plugins/git/trees/" + sha + "?recursive=1", "{\"truncated\":false,\"tree\":["
                + "{\"path\":\"index/hello/1.0.10.json\",\"type\":\"blob\"},{\"path\":\"index/gone/1.0.0.json\",\"type\":\"blob\"},"
                + "{\"path\":\"index/typo/1.0.0.json\",\"type\":\"blob\"}]}");
        broken.put(raw + "index/typo/1.0.0.json", "{\"name\":\"typo\",");
        Map<String,Object> partial = new CommunityMarket((url, limit) -> {
            String body = broken.get(url);
            if (body == null) throw new IOException("HTTP 404 " + url);
            return body.getBytes(StandardCharsets.UTF_8);
        }, () -> 0).list(false);
        check(((List<?>)partial.get("plugins")).size(), 1);
        check(partial.get("skipped"), 2);

        int calls = fetched.size();
        market.list(false);
        if (fetched.size() != calls) throw new AssertionError("fresh listing was re-read");
        offline[0] = true;
        Map<String,Object> stale = market.list(true);
        check(stale.get("stale"), true);
        check(stale.get("plugins"), plugins);
        try { new CommunityMarket((url, limit) -> { throw new IOException("network down"); }, () -> 0).list(false); throw new AssertionError("offline accepted"); }
        catch (PluginException expected) { check(expected.code, "OFFLINE"); }
        try { Protocol.execute(null, Map.of("operation", "market", "argument", "sideload")); throw new AssertionError("bad argument accepted"); }
        catch (PluginException expected) { check(expected.code, "USAGE"); }
        System.out.println("PASS: community market lists newest valid records in parallel, skips bad ones, caches, serves stale when offline");
    }

    private static void check(Object actual, Object expected) {
        if (!Objects.equals(actual, expected)) throw new AssertionError("expected " + expected + " but was " + actual);
    }
}
