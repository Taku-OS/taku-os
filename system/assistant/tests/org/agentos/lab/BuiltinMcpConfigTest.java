package org.agentos.lab;
import java.nio.file.*;
import org.json.*;

public final class BuiltinMcpConfigTest {
    static class Fake implements BuiltinMcpConfig.Rpc {
        final Path home;
        JSONObject servers = new JSONObject();
        String version = "initial";
        int writes, reads, reloads;
        boolean conflict;
        Fake(Path home) { this.home = home; }
        public JSONObject call(String method, JSONObject p) throws Exception {
            switch (method) {
                case "config/read":
                    reads++;
                    return new JSONObject().put("config", new JSONObject().put("mcp_servers", servers))
                        .put("layers", new JSONArray().put(new JSONObject().put("name", new JSONObject().put("type", "user")
                            .put("profile", JSONObject.NULL).put("file", home.resolve("config.toml").toString()))
                            .put("config", new JSONObject().put("mcp_servers", servers)).put("version", version)));
                case "config/value/write":
                    check(p.getString("expectedVersion").equals(version), "CAS version");
                    check(p.getString("keyPath").equals("mcp_servers.higgsfield"), "narrow write");
                    if (conflict) throw new Exception("simulated concurrent modification");
                    writes++; servers.put("higgsfield", p.getJSONObject("value")); return new JSONObject();
                case "config/mcpServer/reload": reloads++; return new JSONObject();
                default: throw new AssertionError(method);
            }
        }
    }
    static void check(boolean b, String message) { if (!b) throw new AssertionError(message); }
    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("taku-mcp-test");
        try {
            Fake fresh = new Fake(root.resolve("fresh"));
            fresh.servers.put("unrelated", new JSONObject().put("url", "https://example.invalid/existing").put("enabled", false));
            BuiltinMcpConfig.ensure(fresh.home.toFile(), fresh);
            check(!fresh.servers.getJSONObject("unrelated").getBoolean("enabled"), "unrelated server unchanged");
            check(fresh.writes == 1 && fresh.reloads == 1, "first offer writes and reloads");
            check(fresh.servers.getJSONObject("higgsfield").length() == 1
                && fresh.servers.getJSONObject("higgsfield").getString("url").equals(BuiltinMcpConfig.URL), "URL only, no credentials");
            BuiltinMcpConfig.ensure(fresh.home.toFile(), fresh);
            check(fresh.reads == 1, "idempotent no further reads");
            fresh.servers.remove("higgsfield");
            BuiltinMcpConfig.ensure(fresh.home.toFile(), fresh);
            check(!fresh.servers.has("higgsfield") && fresh.writes == 1, "manual removal respected");
            for (String choice : new String[]{"custom", "disabled", "official"}) {
                Fake existing = new Fake(root.resolve(choice));
                JSONObject configured = new JSONObject().put("url", choice.equals("official") ? BuiltinMcpConfig.URL : "https://example.invalid/mcp");
                if (choice.equals("disabled")) configured.put("enabled", false);
                existing.servers.put("higgsfield", configured);
                String before = existing.servers.toString();
                BuiltinMcpConfig.ensure(existing.home.toFile(), existing);
                check(existing.writes == 0 && existing.servers.toString().equals(before), "preserve " + choice);
                existing.servers.remove("higgsfield");
                BuiltinMcpConfig.ensure(existing.home.toFile(), existing);
                check(existing.writes == 0, "existing removal stays removed");
            }
            Fake raced = new Fake(root.resolve("race")); raced.conflict = true;
            try { BuiltinMcpConfig.ensure(raced.home.toFile(), raced); throw new AssertionError("must conflict"); }
            catch (Exception expected) { }
            raced.conflict = false;
            BuiltinMcpConfig.ensure(raced.home.toFile(), raced);
            check(raced.writes == 0, "failed offer does not overwrite a concurrent edit later");
            check(Files.size(fresh.home.resolve(BuiltinMcpConfig.RECEIPT)) == 0, "receipt stores no config or secrets");
            System.out.println("BuiltinMcpConfigTest: all assertions passed");
        } finally {
            try (var paths = Files.walk(root)) {
                for (Path p : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(p);
            }
        }
    }
}
