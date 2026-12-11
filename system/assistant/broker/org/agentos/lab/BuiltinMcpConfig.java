package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.json.JSONArray;
import org.json.JSONObject;

/** Retires the URL-only Higgsfield configuration offered by earlier builds. */
final class BuiltinMcpConfig {
    static final String SERVER = "higgsfield";
    static final String URL = "https://mcp.higgsfield.ai/mcp";
    static final String RECEIPT = "taku-higgsfield-mcp.offered-v1";
    interface Rpc { JSONObject call(String method, JSONObject params) throws Exception; }

    static void retireLegacyOffer(File home, Rpc rpc) throws Exception {
        Path receipt = new File(home, RECEIPT).toPath();
        if (Files.notExists(receipt)) return;
        if (!Files.isRegularFile(receipt)) throw new IOException("MCP_MIGRATION_UNAVAILABLE");
        JSONObject read = rpc.call("config/read", new JSONObject().put("includeLayers", true));
        JSONArray layers = read.getJSONArray("layers");
        for (int i = 0; i < layers.length(); i++) {
            JSONObject layer = layers.getJSONObject(i);
            JSONObject name = layer.getJSONObject("name");
            if (!"user".equals(name.optString("type")) || !name.isNull("profile")
                    || !new File(home, "config.toml").getAbsolutePath().equals(name.optString("file"))) continue;
            JSONObject configured = layer.getJSONObject("config").optJSONObject("mcp_servers");
            JSONObject server = configured == null ? null : configured.optJSONObject(SERVER);
            if (server == null || server.length() != 1 || !URL.equals(server.optString("url"))) return;
            String version = layer.getString("version");
            if (version.isEmpty()) throw new IOException("MCP_MIGRATION_UNAVAILABLE");
            rpc.call("config/value/write", new JSONObject().put("keyPath", "mcp_servers." + SERVER + ".enabled")
                    .put("mergeStrategy", "upsert").put("expectedVersion", version).put("value", false));
            rpc.call("config/mcpServer/reload", new JSONObject());
            return;
        }
        if (!Files.notExists(new File(home, "config.toml").toPath()))
            throw new IOException("MCP_MIGRATION_UNAVAILABLE");
    }

    static void requireDirectCallPermission(String server, String mode) throws IOException {
        // Out-of-turn calls bypass Codex's tool-approval UI.
        if (SERVER.equals(server) && !"full".equals(mode)) throw new IOException("MCP_TOOL_PERMISSION_DENIED");
    }
}
