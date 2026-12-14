package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.function.Predicate;
import java.util.function.Function;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * One lazy client per registered ACP driver. Never start a client just to stop
 * work, check admission, resolve an MCP ticket, or clean up an old conversation.
 */
final class AcpDrivers {
    static final AcpDrivers SHARED = new AcpDrivers(RuntimeRegistry.BUILTINS,
            driver -> installed(driver, driver.binary()), AcpDrivers::productionClient);
    private final RuntimeRegistry registry;
    private final Predicate<RuntimeAdapter> available;
    private final Function<RuntimeAdapter, AgyAcpRuntime> factory;
    private final ConcurrentHashMap<String, AgyAcpRuntime> clients = new ConcurrentHashMap<>();

    AcpDrivers(RuntimeRegistry registry, Predicate<RuntimeAdapter> available, Function<RuntimeAdapter, AgyAcpRuntime> factory) {
        this.registry = registry;
        this.available = available;
        this.factory = factory;
    }

    private static final ScheduledExecutorService reaper = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "acp-idle");
        thread.setDaemon(true);
        return thread;
    });

    RuntimeAdapter require(String id) throws IOException {
        RuntimeAdapter driver = registry.require(id);
        if (!driver.acp()) throw new IOException("INVALID_RUNTIME");
        return driver;
    }

    private static boolean installed(RuntimeAdapter driver, String binary) {
        File file = new File(binary);
        return AgyGemini.trustedExecutable(file) && (driver.companion().isEmpty()
                || AgyGemini.trustedExecutable(new File(file.getParentFile(),driver.companion())));
    }

    boolean installed(RuntimeAdapter driver) { return available.test(driver); }

    AgyAcpRuntime client(String id) throws IOException {
        RuntimeAdapter driver = require(id);
        return clients.computeIfAbsent(id, key -> factory.apply(driver));
    }

    private static AgyAcpRuntime productionClient(RuntimeAdapter driver) {
        String binary = driver.binary();
        AgyAcpRuntime.Launcher checked = (args, environment, cwd) -> {
            if (!binary.equals(args.get(0)) || !installed(driver, binary))
                throw new IOException("AGY_BINARY_UNTRUSTED");
            return AgyAcpRuntime.PROCESS.start(args, environment, cwd);
        };
        AgyAcpRuntime client = new AgyAcpRuntime(checked, binary,
                NativeBridge.agySessions.forDriver(driver.id), AgyAcpChat.HOST, System.getenv());
        reaper.scheduleWithFixedDelay(() -> {
            try { client.retireIdle(); } catch (RuntimeException ignored) {}
        }, 1, 1, TimeUnit.MINUTES);
        return client;
    }

    boolean busy() {
        for (AgyAcpRuntime runtime : clients.values()) if (runtime.anyRunning()) return true;
        return false;
    }

    String activeTurn(String thread) {
        for (AgyAcpRuntime runtime : clients.values()) {
            String turn = runtime.activeTurn(thread);
            if (!turn.isEmpty()) return turn;
        }
        return "";
    }

    void cancel(String thread, String turn) {
        for (AgyAcpRuntime runtime : clients.values()) runtime.cancel(thread, turn);
    }

    void release(String thread) {
        for (AgyAcpRuntime runtime : clients.values()) {
            runtime.cancel(thread, "");
            runtime.release(thread);
        }
    }

    AgyAcpRuntime.Ticket bind(String thread, Object owner) {
        try {
            AgyAcpRuntime client = clients.get(NativeBridge.runtimeFor(thread));
            return client == null ? null : client.bind(thread, owner);
        } catch (IOException unavailable) { return null; }
    }

    JSONObject status(RuntimeAdapter driver) throws Exception {
        if (!driver.needsAuthStatus()) throw new IOException("INVALID_RUNTIME");
        if (!installed(driver)) return new JSONObject().put("installed", false).put("state","missing");
        try {
            JSONObject probe = client(driver.id).authStatus();
            return new JSONObject().put("installed", true).put("state", probe.getString("state"))
                    .put("protocolVersion", probe.optInt("protocolVersion"))
                    .put("agentVersion", probe.optString("agentVersion"))
                    .put("loadSession", probe.optBoolean("loadSession"));
        } catch (Exception failure) {
            return new JSONObject().put("installed", true).put("state","unavailable");
        }
    }

    String prepare(String id, String model) throws Exception {
        RuntimeAdapter driver = require(id);
        if (driver.usesCatalog()) return AgyGemini.prepareUse(model);
        if (!model.isEmpty()) throw new IOException("INVALID_ARGUMENT");
        switch (status(driver).getString("state")) {
            case "ready": return "";
            case "needs_login": throw new IOException(driver.errorPrefix + "_SIGN_IN_REQUIRED");
            case "missing": throw new IOException(driver.errorPrefix + "_NOT_INSTALLED");
            default: throw new IOException(driver.errorPrefix + "_UNAVAILABLE");
        }
    }

    JSONObject models(String id) throws Exception {
        RuntimeAdapter driver = require(id);
        if (driver.usesCatalog()) return AgyAcpChat.models();
        JSONObject catalog = client(id).catalog();
        JSONArray data = AgyAcpChat.composerCatalog(catalog.optJSONArray("models"),
                catalog.optJSONArray("efforts"), catalog.optString("currentModel"), catalog.optString("currentEffort"));
        if (data.length() == 0) data.put(new JSONObject().put("model", "default")
                .put("displayName", driver.name).put("isDefault", true));
        return new JSONObject().put("data", data).put("nextCursor", JSONObject.NULL);
    }

    private static final ExecutorService probes = Executors.newFixedThreadPool(2, job -> {
        Thread t = new Thread(job, "acp-status");
        t.setDaemon(true);
        return t;
    });
    private static final class Probe {
        final CompletableFuture<JSONObject> result;
        final long started = System.nanoTime();
        Probe(CompletableFuture<JSONObject> result) { this.result = result; }
    }
    private final ConcurrentHashMap<String, Probe> summaries = new ConcurrentHashMap<>();

    /** The inbox never waits on each installed process. Only rendering uses these hints.
     * Selection, workspace admission and the actual prompt perform independent live checks. */
    private JSONObject summary(RuntimeAdapter driver) throws Exception {
        if (!installed(driver)) {
            summaries.remove(driver.id);
            return new JSONObject().put("installed", false).put("state","missing");
        }
        Probe current = summaries.compute(driver.id, (id, prior) -> {
            if (prior != null && (!prior.result.isDone() ||
                    System.nanoTime() - prior.started < TimeUnit.SECONDS.toNanos(10))) return prior;
            return new Probe(CompletableFuture.supplyAsync(() -> {
                try { return status(driver); } catch (Exception unavailable) { return null; }
            }, probes));
        });
        JSONObject result = current.result.getNow(null);
        return result != null ? new JSONObject(result.toString()) : new JSONObject().put("installed", true)
                .put("state", current.result.isDone() ? "unavailable" : "checking");
    }

    /** Expose only allowlisted status fields. Keep legacy AGY and Claude fields for older apps. */
    JSONObject describe(JSONObject reply) throws Exception {
        JSONArray runtimes = new JSONArray();
        for (RuntimeAdapter driver : registry.adapters) {
            String state = "configured";
            if (driver.setup == RuntimeAdapter.Setup.GOOGLE) {
                JSONObject google = reply.optJSONObject("agy");
                if (google == null) google = AgyAcpChat.connectionView();
                state = google.optBoolean("installed") ? google.optString("state", "unavailable") : "missing";
                reply.put("agyStatus", google.optString("state", "unavailable"));
            } else if (driver.needsAuthStatus()) {
                JSONObject probe = summary(driver);
                state = probe.getString("state");
                if (driver.id.equals(RuntimeRegistry.CLAUDE.id)) reply.put("claude", probe);
            }
            runtimes.put(driver.describe(state));
        }
        return reply.put("runtimes", runtimes).put("choices",registry.choices());
    }
}
