package org.agentos.lab;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import org.json.*;

/** Isolated device acceptance entry point. Never opens the real Codex home or paid tools. */
public final class SpeedupDeviceProbe {
    private static final class Runtime implements AutoCloseable, BuiltinMcpConfig.Rpc {
        final Process process;
        final BufferedReader reader;
        final BufferedWriter writer;
        int id;
        Runtime(Path home) throws Exception {
            Files.createDirectories(home);
            ProcessBuilder builder = new ProcessBuilder("/system_ext/bin/codex-aarch64-unknown-linux-musl", "app-server");
            builder.environment().put("HOME", home.getParent().toString());
            builder.environment().put("CODEX_HOME", home.toString());
            builder.environment().put("TMPDIR", home.getParent().toString());
            builder.redirectError(new File("/dev/null"));
            process = builder.start();
            reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
            writer = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
            call("initialize", new JSONObject().put("clientInfo", new JSONObject().put("name", "speedup-test").put("version", "1")));
        }
        public JSONObject call(String method, JSONObject params) throws Exception {
            int requestId = ++id;
            writer.write(new JSONObject().put("id", requestId).put("method", method).put("params", params).toString() + "\n");
            writer.flush();
            String line;
            while ((line = reader.readLine()) != null) {
                JSONObject response = new JSONObject(line);
                if (response.optInt("id", -1) != requestId) continue;
                if (response.has("error")) throw new IOException("Fixture RPC failed: " + method);
                return response.getJSONObject("result");
            }
            throw new IOException("Fixture runtime stopped");
        }
        public void close() throws Exception { writer.close(); process.destroy(); process.waitFor(); }
    }
    public static void main(String[] args) throws Exception {
        if (args[0].equals("relay")) {
            MagpieWorkerRelay relay = new MagpieWorkerRelay(0, Integer.parseInt(args[1]), () -> "Bearer synthetic-upstream-fixture");
            relay.startServer();
            System.out.println(new JSONObject().put("port", relay.port()).put("token", relay.issueWorkerToken("fixture")));
            System.out.flush();
            System.in.read();
            relay.stopServer();
            return;
        }
        Path home = Path.of(args[1]);
        if (!home.toString().startsWith("/data/local/tmp/taku-speedup-")) throw new IOException("Isolated home required");
        Files.createDirectories(home);
        Files.writeString(home.resolve("config.toml"), "# fixture user comment\nmodel = \"fixture-existing-model\"\n");
        try (Runtime runtime = new Runtime(home)) {
            BuiltinMcpConfig.ensure(home.toFile(), runtime);
            String config = Files.readString(home.resolve("config.toml"));
            if (!config.contains("fixture-existing-model") || !config.contains("# fixture user comment")) throw new AssertionError("unrelated config preserved");
            if (!config.contains(BuiltinMcpConfig.URL) || config.contains("token") || config.contains("secret")) throw new AssertionError("URL-only default");
            BuiltinMcpConfig.ensure(home.toFile(), runtime);
            if (!config.equals(Files.readString(home.resolve("config.toml")))) throw new AssertionError("idempotence");
            JSONObject read = runtime.call("config/read", new JSONObject());
            JSONObject server = read.getJSONObject("config").getJSONObject("mcp_servers").getJSONObject("higgsfield");
            if (!BuiltinMcpConfig.URL.equals(server.getString("url"))) throw new AssertionError("effective config");
            Files.writeString(home.resolve("config.toml"), "model = \"fixture-user-choice\"\n");
            BuiltinMcpConfig.ensure(home.toFile(), runtime);
            if (Files.readString(home.resolve("config.toml")).contains("higgsfield")) throw new AssertionError("manual removal");
            System.out.println("Pixel config: native config/read + CAS write + reload, URL only, idempotence and removal passed");
        }
    }
}
