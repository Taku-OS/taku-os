package org.agentos.lab;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/** tooling/printer-sim/printer_sim.py on a free loopback port, with its /_sim/ counters and controls. */
final class PrinterSim implements AutoCloseable {
    final Process process;
    final int port;

    private PrinterSim(Process process, int port) {
        this.process = process;
        this.port = port;
    }

    static PrinterSim start(String mode, String... options) throws Exception {
        List<String> command = new ArrayList<>(List.of("python3", "-B", "tooling/printer-sim/printer_sim.py",
                "--mode", mode, "--host", "127.0.0.1", "--port", "0"));
        command.addAll(List.of(options));
        Process process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        BufferedReader out = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
        String line;
        try {
            line = CompletableFuture.supplyAsync(() -> {
                try { return out.readLine(); } catch (Exception unreadable) { return null; }
            }).get(15, TimeUnit.SECONDS);
        } catch (Exception slow) {
            process.destroyForcibly();
            throw new AssertionError("printer simulator did not start", slow);
        }
        if (line == null || !line.startsWith("LISTENING ")) {
            process.destroyForcibly();
            throw new AssertionError("printer simulator did not start: " + line);
        }
        return new PrinterSim(process, Integer.parseInt(line.substring(10).trim()));
    }

    JSONObject state() throws Exception {
        return exchange("GET", "/_sim/state", null);
    }

    JSONObject control(JSONObject command) throws Exception {
        return exchange("POST", "/_sim/control", command);
    }

    private JSONObject exchange(String method, String path, JSONObject body) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL("http", "127.0.0.1", port, path).openConnection(Proxy.NO_PROXY);
        connection.setRequestMethod(method);
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(5000);
        if (body != null) {
            byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setFixedLengthStreamingMode(bytes.length);
            try (OutputStream out = connection.getOutputStream()) { out.write(bytes); }
        }
        if (connection.getResponseCode() != 200) throw new AssertionError("simulator control failed: " + connection.getResponseCode());
        try (var in = connection.getInputStream()) {
            return new JSONObject(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        } finally {
            connection.disconnect();
        }
    }

    @Override
    public void close() throws Exception {
        process.destroy();
        if (!process.waitFor(5, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            process.waitFor(5, TimeUnit.SECONDS);
        }
    }
}
