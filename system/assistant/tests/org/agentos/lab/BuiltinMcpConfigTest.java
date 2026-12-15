package org.agentos.lab;
import java.io.IOException;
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
        void legacyReceipt() throws IOException {
            Files.createDirectories(home);
            Files.createFile(home.resolve(BuiltinMcpConfig.RECEIPT));
        }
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
                    check(p.getString("keyPath").equals("mcp_servers.higgsfield.enabled"), "narrow write");
                    if (conflict) throw new IOException("simulated concurrent modification");
                    writes++; servers.getJSONObject("higgsfield").put("enabled", p.getBoolean("value")); return new JSONObject();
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
            BuiltinMcpConfig.retireLegacyOffer(fresh.home.toFile(), fresh);
            check(fresh.reads == 0 && fresh.writes == 0 && fresh.reloads == 0, "fresh install never seeds");
            check(!fresh.servers.has("higgsfield"), "fresh installs have no Higgsfield connector");

            Fake migrated = new Fake(root.resolve("migrated"));
            migrated.legacyReceipt();
            migrated.servers.put("higgsfield", new JSONObject().put("url", BuiltinMcpConfig.URL));
            BuiltinMcpConfig.retireLegacyOffer(migrated.home.toFile(), migrated);
            check(migrated.writes == 1 && migrated.reloads == 1, "legacy URL-only seed disabled before use");
            check(!migrated.servers.getJSONObject("higgsfield").getBoolean("enabled")
                    && BuiltinMcpConfig.URL.equals(migrated.servers.getJSONObject("higgsfield").getString("url")),
                    "only enablement changed");
            BuiltinMcpConfig.retireLegacyOffer(migrated.home.toFile(), migrated);
            check(migrated.writes == 1, "already disabled on another boot");
            migrated.servers.remove("higgsfield");
            BuiltinMcpConfig.retireLegacyOffer(migrated.home.toFile(), migrated);
            check(!migrated.servers.has("higgsfield") && migrated.writes == 1, "manual removal respected");

            for (String choice : new String[]{"custom", "disabled", "opt-in", "manual"}) {
                Fake existing = new Fake(root.resolve(choice));
                if (!choice.equals("manual")) existing.legacyReceipt();
                JSONObject configured = new JSONObject().put("url", choice.equals("custom")
                        ? "https://example.invalid/mcp" : BuiltinMcpConfig.URL);
                if (choice.equals("disabled")) configured.put("enabled", false);
                if (choice.equals("opt-in")) configured.put("enabled", true).put("default_tools_approval_mode", "prompt");
                existing.servers.put("higgsfield", configured);
                String before = existing.servers.toString();
                BuiltinMcpConfig.retireLegacyOffer(existing.home.toFile(), existing);
                check(existing.writes == 0 && existing.servers.toString().equals(before), "preserve " + choice);
            }
            Fake raced = new Fake(root.resolve("race")); raced.conflict = true;
            raced.legacyReceipt();
            raced.servers.put("higgsfield", new JSONObject().put("url", BuiltinMcpConfig.URL));
            try {
                BuiltinMcpConfig.retireLegacyOffer(raced.home.toFile(), raced);
                throw new AssertionError("fail closed on config collision");
            } catch (IOException expected) { }
            raced.conflict = false;
            raced.servers.getJSONObject("higgsfield").put("default_tools_approval_mode", "prompt");
            BuiltinMcpConfig.retireLegacyOffer(raced.home.toFile(), raced);
            check(raced.writes == 0, "retry preserves a concurrent user opt-in");

            for (String mode : new String[]{null, "readOnly", "ask", "unknown"}) {
                try {
                    BuiltinMcpConfig.requireDirectCallPermission("higgsfield", mode);
                    throw new AssertionError("raw RPC must require full mode");
                } catch (IOException denied) {
                    check(denied.getMessage().equals("MCP_TOOL_PERMISSION_DENIED"), "wrong policy error");
                }
            }
            BuiltinMcpConfig.requireDirectCallPermission("higgsfield", "full");
            BuiltinMcpConfig.requireDirectCallPermission("unrelated", null);
            System.out.println("BuiltinMcpConfigTest: all assertions passed");
        } finally {
            try (var paths = Files.walk(root)) {
                for (Path p : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(p);
            }
        }
    }
}
