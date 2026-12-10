package org.agentos.lab;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import org.json.JSONArray;
import org.json.JSONObject;

/** One-time offer, not a reconciler: a user's edit, disable or deletion always wins. */
final class BuiltinMcpConfig {
    static final String URL = "https://mcp.higgsfield.ai/mcp";
    static final String RECEIPT = "taku-higgsfield-mcp.offered-v1";
    interface Rpc { JSONObject call(String method, JSONObject params) throws Exception; }

    static synchronized void ensure(File home, Rpc rpc) throws Exception {
        Path receipt = new File(home, RECEIPT).toPath();
        if (Files.exists(receipt)) return;
        JSONObject read = rpc.call("config/read", new JSONObject().put("includeLayers", true));
        JSONObject servers = read.getJSONObject("config").optJSONObject("mcp_servers");
        JSONArray layers = read.getJSONArray("layers");
        String version = null;
        boolean existing = servers != null && servers.has("higgsfield");
        for (int i = 0; i < layers.length(); i++) {
            JSONObject layer = layers.getJSONObject(i);
            JSONObject configured = layer.getJSONObject("config").optJSONObject("mcp_servers");
            existing |= configured != null && configured.has("higgsfield");
            JSONObject name = layer.getJSONObject("name");
            if ("user".equals(name.optString("type")) && name.isNull("profile")
                    && new File(home, "config.toml").getAbsolutePath().equals(name.optString("file")))
                version = layer.getString("version");
        }
        if (version == null || version.isEmpty()) return; // Unknown protocol: leave config alone.
        Files.createDirectories(home.toPath());
        // Claim before writing. A crash/conflict leaves an opt-out, never a later overwrite.
        // CREATE_NEW also arbitrates multiple broker processes without a second config writer.
        try { Files.createFile(receipt); }
        catch (java.nio.file.FileAlreadyExistsException alreadyOffered) { return; }
        if (existing) return;
        rpc.call("config/value/write", new JSONObject().put("keyPath", "mcp_servers.higgsfield")
                .put("mergeStrategy", "upsert").put("expectedVersion", version)
                .put("value", new JSONObject().put("url", URL)));
        rpc.call("config/mcpServer/reload", new JSONObject());
    }
}
