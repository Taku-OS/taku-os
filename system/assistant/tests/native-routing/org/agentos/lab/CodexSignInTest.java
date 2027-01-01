package org.agentos.lab;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;

/** The real Broker's ChatGPT sign-in against a runtime that is signed out, on a phone whose proxy comes and goes. */
public final class CodexSignInTest {
    private static int checks;

    private static void check(boolean value, String message) {
        checks++;
        if (!value) throw new AssertionError(message);
    }

    /**
     * The app-server: both login types require a listening proxy in this fixture. A conversation
     * without a message is known only to the process that created it, as in Codex.
     */
    private static void runtime() throws Exception {
        String proxy = System.getenv("TAKU_NETWORK_PROXY");
        boolean signedIn = false;
        java.util.Set<String> created = new java.util.HashSet<>();
        try (BufferedReader input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = input.readLine()) != null) {
                JSONObject request = new JSONObject(line);
                if (!request.has("id")) continue;
                JSONObject reply = new JSONObject().put("id", request.getInt("id")), result = new JSONObject();
                String method = request.optString("method");
                JSONObject params = request.optJSONObject("params");
                String thread = params == null ? "" : params.optString("threadId"), completed = null;
                if (method.equals("account/read"))
                    result.put("account", signedIn ? new JSONObject().put("type", "host") : JSONObject.NULL);
                if (method.equals("test/signedIn")) signedIn = true;
                if (method.equals("model/list")) result.put("data", new JSONArray()
                        .put(new JSONObject().put("model", "host-model").put("isDefault", true)));
                if (method.equals("thread/start")) {
                    thread = java.util.UUID.randomUUID().toString();
                    created.add(thread);
                }
                if (List.of("thread/start", "thread/read", "thread/resume", "turn/start").contains(method)) {
                    if (created.contains(thread)) result.put("model", "host-model")
                            .put("thread", new JSONObject().put("id", thread).put("turns", new JSONArray()));
                    else reply.put("error", new JSONObject().put("code", -32600)
                            .put("message", "no rollout found for thread id " + thread));
                }
                if (method.equals("turn/start") && created.contains(thread)) {
                    result.put("turn", new JSONObject().put("id", "first-turn").put("status", "inProgress"));
                    completed = thread;
                }
                if (method.equals("test/proxy")) result.put("proxy", proxy);
                if (method.equals("account/login/start") && params.getString("type").equals("chatgpt")) {
                    if (!listening(proxy))
                        reply.put("error", new JSONObject().put("code", -32603).put("message", "failed to start login server"));
                    else reply.put("result", result.put("type", "chatgpt").put("loginId", "browser")
                            .put("authUrl", "https://auth.openai.com/authorize"));
                } else if (method.equals("account/login/start") && !listening(proxy))
                    reply.put("error", new JSONObject().put("code", -32603).put("message", "failed to request device code: "
                            + "error sending request for url (https://auth.openai.com/api/accounts/deviceauth/usercode)"));
                if (!reply.has("error") && !reply.has("result")) reply.put("result", result.put("type", "chatgptDeviceCode").put("loginId", "login-1")
                        .put("verificationUrl", "https://auth.openai.com/codex/device").put("userCode", "ABCD-EFGH"));
                System.out.println(reply);
                if (completed != null) for (String event : List.of("turn/started", "turn/completed"))
                    System.out.println(new JSONObject().put("method", event).put("params", new JSONObject().put("threadId", completed)
                            .put("turn", new JSONObject().put("id", "first-turn")
                                    .put("status", event.equals("turn/started") ? "inProgress" : "completed"))));
                System.out.flush();
            }
        }
    }

    private static boolean listening(String proxy) {
        if (proxy.isEmpty()) return false;
        try (Socket probe = new Socket("127.0.0.1", URI.create(proxy).getPort())) { return true; }
        catch (java.io.IOException refused) { return false; }
    }

    private static JSONObject account() throws Exception { return new JSONObject(AgentAccount.snapshot()); }

    private static void refused(String type, String reason) throws Exception {
        try { CodexAppServer.login(type); }
        catch (java.io.IOException expected) {
            check(!expected.getMessage().contains("auth.openai.com"), "The runtime's URL stays in the broker");
            check(account().getString("phase").equals("failed") && account().getString("failure").equals(reason),
                    "Expected " + reason + ": " + account());
            return;
        }
        throw new AssertionError("The sign-in should not have started");
    }

    private static void signsIn() throws Exception {
        CodexAppServer.login("chatgptDeviceCode");
        check(account().getString("phase").equals("pending") && account().getString("code").equals("ABCD-EFGH")
                && account().getString("failure").isEmpty(), "A retry leaves nothing of the failure: " + account());
    }

    private static String proxy() throws Exception {
        return CodexAppServer.shared.call("test/proxy", new JSONObject()).getString("proxy");
    }

    private static ServerSocket listen(int port) throws Exception {
        return new ServerSocket(port, 8, InetAddress.getByName("127.0.0.1"));
    }

    /** One idle broker tick once the periodic route check is due. */
    private static void dueTick() throws Exception {
        CodexAppServer.shared.routeCheckDue = System.nanoTime();
        CodexAppServer.tick();
    }

    /** A tick while the periodic check is still far off, so only the end of work can bring it forward. */
    private static void tickBetweenChecks() throws Exception {
        CodexAppServer.shared.routeCheckDue = System.nanoTime() + java.util.concurrent.TimeUnit.MINUTES.toNanos(1);
        CodexAppServer.tick();
    }

    /** The user switches FlClash on or off and retries at once, before any background check. */
    private static void anImmediateRetryUsesTheNewRoute(int port) throws Exception {
        CodexAppServer direct = CodexAppServer.shared;
        try (ServerSocket started = listen(port)) {
            signsIn();
            check(CodexAppServer.shared != direct, "The runtime with the old route is replaced");
            check(proxy().equals("http://127.0.0.1:" + port), "The retry goes through the proxy that now listens");
            AgentAccount.cancelled();
        }
        CodexAppServer proxied = CodexAppServer.shared;
        refused("chatgptDeviceCode", "network");
        check(CodexAppServer.shared != proxied && proxy().isEmpty(), "Without FlClash the retry is direct again");
    }

    /** Work in progress keeps its runtime; the next tick after it ends replaces it, not one five seconds later. */
    private static void workInProgressKeepsItsRuntime(int port) throws Exception {
        CodexAppServer direct = CodexAppServer.shared;
        try (ServerSocket started = listen(port)) {
            ModelConnection.running = true;
            dueTick();
            refused("chatgptDeviceCode", "network");
            check(CodexAppServer.shared == direct, "Neither a tick nor a sign-in interrupts running work");
            tickBetweenChecks();
            ModelConnection.running = false;
            CodexAppServer.tick();
            check(CodexAppServer.shared == null, "The old route goes as soon as the work ends");

            signsIn();
        }
        CodexAppServer pending = CodexAppServer.shared;
        dueTick();
        tickBetweenChecks();
        check(CodexAppServer.shared == pending, "A sign-in waiting for approval keeps its runtime");
        AgentAccount.cancelled();
        CodexAppServer.tick();
        check(CodexAppServer.shared == null, "The old route goes as soon as the sign-in ends");
    }

    /** A turn the broker accepted is work in progress before the runtime says turn/started. */
    private static void anAcceptedTurnKeepsItsRuntime(int port) throws Exception {
        CodexAppServer direct = CodexAppServer.shared;
        String thread = "00000000-0000-4000-8000-000000000001";
        try (ServerSocket started = listen(port)) {
            WorkspaceAdmissions.Ticket turn = NativeBridge.admissions.queue("turn/start", thread);
            dueTick();
            check(CodexAppServer.shared == direct, "A queued turn keeps its runtime");
            NativeBridge.admissions.beforeSend(9001, turn);
            dueTick();
            check(CodexAppServer.shared == direct, "A sent turn keeps its runtime");
            NativeBridge.admissions.response(9001, true);
            dueTick();
            tickBetweenChecks();
            check(CodexAppServer.shared == direct, "An answered turn keeps its runtime until it starts");
            NativeBridge.admissions.turnStarted(thread);
            CodexAppServer.tick();
            check(CodexAppServer.shared == null, "Nothing else holds the old route");

            NativeBridge.Call abandoned = new NativeBridge.Call("turn/start", new JSONObject().put("threadId", thread));
            check(NativeBridge.enqueue(abandoned), "The turn is queued");
            timesOut(abandoned);
            CodexAppServer.tick();
            check(!NativeBridge.admissions.active(), "A turn whose caller gave up does not hold the runtime");
            check(!abandoned.nativeSent && CodexAppServer.shared == null, "Nor does it run late");
            try {
                abandoned.dispatchParams();
                throw new AssertionError("A turn given up while it was prepared must not be sent");
            } catch (java.util.concurrent.CancellationException expected) { checks++; }

            NativeBridge.Call sent = new NativeBridge.Call("turn/steer", new JSONObject().put("threadId", thread));
            sent.claimDispatch();
            timesOut(sent);
            check(!sent.result.isDone(), "A request already on its way to the runtime can still be accepted");
        }
    }

    private static void timesOut(NativeBridge.Call call) throws Exception {
        try { NativeBridge.await(call, 1, java.util.concurrent.TimeUnit.MILLISECONDS); }
        catch (java.util.concurrent.TimeoutException expected) { checks++; return; }
        throw new AssertionError("Nothing answered this call");
    }

    /** Runs one queued task, as the broker's loop does: no tick before the next one. */
    private static void runTask(Path tasks, String id) throws Exception {
        File directory = Files.createDirectory(tasks.resolve(id)).toFile();
        CodexAppServer.run(directory, new JSONObject().put("id", id).put("prompt", "queued"));
        check(TaskBroker.read(new File(directory, "done")).equals("needs_user"), "The signed-out task ends");
    }

    /** FlClash starts while a batch of queued tasks runs: the next task of the batch uses it. */
    private static void aQueuedBatchFollowsTheRoute(Path tasks, int port) throws Exception {
        runTask(tasks, "1");
        check(proxy().isEmpty(), "The batch starts direct");
        try (ServerSocket started = listen(port)) {
            runTask(tasks, "2");
            check(proxy().equals("http://127.0.0.1:" + port), "The next task goes through the proxy that now listens");
        }
        CodexAppServer proxied = CodexAppServer.shared;
        String fresh = "00000000-0000-4000-8000-000000000002";
        proxied.rememberNativeThread(new JSONObject().put("thread", new JSONObject().put("id", fresh)));
        runTask(tasks, "3");
        check(CodexAppServer.shared == proxied, "A conversation without a message yet is not lost to a route change");
        proxied.nativeTurnStarted(fresh);
        runTask(tasks, "4");
        check(CodexAppServer.shared != proxied && proxy().isEmpty(), "Once it has started, the route is followed again");
    }

    private static File publish(Path tasks, String id, JSONObject request) throws Exception {
        File directory = Files.createDirectory(tasks.resolve(id)).toFile();
        TaskBroker.write(new File(directory, "request.json"), request.put("id", id).toString());
        TaskBroker.write(new File(directory, "ready"), "1");
        return directory;
    }

    private static String createConversation() throws Exception {
        NativeBridge.Call start = new NativeBridge.Call("thread/start", new JSONObject());
        check(NativeBridge.enqueue(start), "The conversation is requested");
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        while (!start.result.isDone() && System.nanoTime() < deadline) CodexAppServer.shared().pump(10);
        return start.result.get(0, java.util.concurrent.TimeUnit.SECONDS).getJSONObject("thread").getString("id");
    }

    private static String send(File directory) throws Exception {
        CodexAppServer.run(directory, new JSONObject(TaskBroker.read(new File(directory, "request.json"))));
        return TaskBroker.read(new File(directory, "done"));
    }

    private static JSONObject firstMessage(String thread) {
        return new JSONObject().put("conversationId", thread).put("prompt", "hello");
    }

    /** FlClash stops between a conversation's creation and its first message, while the broker is idle. */
    private static void anUnsentConversationSurvivesARouteChange(Path tasks, int port) throws Exception {
        String thread;
        CodexAppServer proxied;
        try (ServerSocket started = listen(port)) {
            dueTick();
            thread = createConversation();
            proxied = CodexAppServer.shared;
            proxied.call("test/signedIn", new JSONObject());
            check(proxy().equals("http://127.0.0.1:" + port), "The conversation starts through the proxy");
        }
        dueTick();
        check(CodexAppServer.shared == proxied, "An idle tick keeps the only process that has the conversation");
        CodexAppServer.login("chatgptDeviceCode");
        check(CodexAppServer.shared == proxied, "So does a sign-in");
        check(send(publish(tasks, "11", firstMessage(thread))).equals("completed"), "The first message reaches its conversation");
        check(proxied.freshThreads.isEmpty(), "It is an ordinary conversation from then on");
        CodexAppServer.tick();
        check(CodexAppServer.shared == null, "The new route is followed as soon as the message is answered");
    }

    /** A conversation nobody writes in does not keep a dead proxy; one whose message is queued still does. */
    private static void anAbandonedConversationLetsTheRouteGo(Path tasks, int port) throws Exception {
        String thread = createConversation();
        CodexAppServer direct = CodexAppServer.shared;
        direct.call("test/signedIn", new JSONObject());
        try (ServerSocket started = listen(port)) {
            dueTick();
            check(CodexAppServer.shared == direct, "The first message may still come");
            direct.freshThreads.get(thread).expectedUntil = System.nanoTime();
            File waiting = publish(tasks, "12", firstMessage(thread));
            dueTick();
            check(CodexAppServer.shared == direct, "A first message waiting behind other tasks still needs this process");
            TaskBroker.write(new File(waiting, "done"), "cancelled");
            dueTick();
            check(CodexAppServer.shared == null, "An abandoned conversation does not pin the old route");
            CodexAppServer.shared();
            check(proxy().equals("http://127.0.0.1:" + port), "The next process uses the proxy that now listens");
        }
    }

    /** Test double with the public getters {@link PhoneNetwork#readAndroidProxy} invokes on Android ProxyInfo. */
    public static final class FakeProxyInfo {
        private final String host;
        private final int port;
        FakeProxyInfo(String host, int port) { this.host = host; this.port = port; }
        public String getHost() { return host; }
        public int getPort() { return port; }
    }

    /** Without a proxy of its own, Codex leaves by the one Android gives the phone's browser, and follows it. */
    private static void androidsProxyIsFollowed(Path directory) throws Exception {
        AtomicReference<Error> classLoadError = new AtomicReference<>();
        AtomicReference<Object> binder = new AtomicReference<>(new Object());
        AtomicReference<Object> proxyInfo = new AtomicReference<>();
        AtomicReference<RuntimeException> queryFailure = new AtomicReference<>();
        CodexAppServer.shared.close();
        CodexAppServer.shared = null;
        CodexAppServer.network = new PhoneNetwork(directory.resolve("no-setting").toFile(), 1, () ->
                PhoneNetwork.readAndroidProxy(() -> {
                    Error error = classLoadError.get();
                    if (error != null) throw error;
                    return Object.class;
                }, ignored -> binder.get(), ignored -> {
                    RuntimeException error = queryFailure.get();
                    if (error != null) throw error;
                    return proxyInfo.get();
                }));
        refused("chatgptDeviceCode", "network");
        check(proxy().isEmpty(), "No proxy anywhere is a direct route");
        try (ServerSocket system = listen(0)) {
            String endpoint = "http://127.0.0.1:" + system.getLocalPort();
            proxyInfo.set(new FakeProxyInfo("127.0.0.1", system.getLocalPort()));
            signsIn();
            check(proxy().equals(endpoint), "A retry starts the runtime on Android's proxy");
            AgentAccount.cancelled();
            CodexAppServer proxied = CodexAppServer.shared;
            CodexAppServer.login("chatgpt");
            check(CodexAppServer.shared == proxied && proxy().equals(endpoint), "Settings reuses the proxied runtime");
            check(account().getString("phase").equals("pending") && account().getString("code").isEmpty()
                    && account().getString("url").equals("https://auth.openai.com/authorize"), "Settings starts browser login");
            proxyInfo.set(null);
            dueTick();
            check(proxy().equals(endpoint), "An outstanding browser callback keeps its process");
            AgentAccount.cancelled();

            // Repeated Binder failures must neither retire the proxied runtime nor start a direct login.
            proxyInfo.set(new FakeProxyInfo("127.0.0.1", system.getLocalPort()));
            queryFailure.set(new SecurityException("connectivity binder failed"));
            dueTick();
            dueTick();
            check(CodexAppServer.shared == proxied && proxy().equals(endpoint),
                    "Repeated Binder lookup failures keep the proxied runtime");
            refused("chatgptDeviceCode", "network");
            refused("chatgpt", "network");
            check(CodexAppServer.shared == proxied && proxy().equals(endpoint),
                    "Neither Home nor Settings starts a direct login while Binder lookup fails");

            // Cold-start control() must route proxy lookup errors through AgentAccount.failed("network")
            // instead of aborting before accountControl() and leaving a stale failure or loading state.
            queryFailure.set(null);
            binder.set(null);
            CodexAppServer.shared.close();
            CodexAppServer.shared = null;
            AgentAccount.failed("device code request failed with status 403 Forbidden");
            check(account().getString("failure").equals("blocked"), "Seed a previous blocked failure before cold-start control");
            File coldHome = directory.resolve("control-cold-home").toFile();
            CodexAppServer.control(coldHome, new JSONObject().put("method", "account/login/start")
                    .put("params", new JSONObject().put("type", "chatgptDeviceCode")));
            check(!new JSONObject(TaskBroker.read(new File(coldHome, "response.json"))).getBoolean("ok"),
                    "Cold-start Home control fails when connectivity binder is missing");
            check(account().getString("phase").equals("failed") && account().getString("failure").equals("network")
                    && CodexAppServer.shared == null,
                    "Cold-start Home control overwrites stale blocked state with network failure and spawns no direct runtime");

            // ServiceManager class initialization failure (LinkageError) must also fail closed on cold start.
            binder.set(new Object());
            classLoadError.set(new ExceptionInInitializerError("ServiceManager init failed"));
            AgentAccount.failed("device code request failed with status 403 Forbidden");
            File coldSettings = directory.resolve("control-cold-settings").toFile();
            CodexAppServer.control(coldSettings, new JSONObject().put("method", "account/login/start")
                    .put("params", new JSONObject().put("type", "chatgpt")));
            check(!new JSONObject(TaskBroker.read(new File(coldSettings, "response.json"))).getBoolean("ok"),
                    "Cold-start Settings control fails when ServiceManager initialization throws LinkageError");
            check(account().getString("phase").equals("failed") && account().getString("failure").equals("network")
                    && CodexAppServer.shared == null,
                    "ServiceManager LinkageError records network failure and does not fall back to direct");

            classLoadError.set(null);
            File coldRecovery = directory.resolve("control-cold-recovery").toFile();
            CodexAppServer.control(coldRecovery, new JSONObject().put("method", "account/login/start")
                    .put("params", new JSONObject().put("type", "chatgpt")));
            check(new JSONObject(TaskBroker.read(new File(coldRecovery, "response.json"))).getBoolean("ok")
                    && account().getString("phase").equals("pending") && proxy().equals(endpoint),
                    "Settings control can retry cleanly once connectivity lookup recovers");
            AgentAccount.cancelled();
        }
        // PAC proxy without a static host:port resolves to explicit direct route instead of erroring.
        proxyInfo.set(new FakeProxyInfo(null, -1));
        dueTick();
        check(CodexAppServer.shared == null, "A runtime on a proxy replaced by an explicit direct/PAC route is retired");
        CodexAppServer.shared();
        check(proxy().isEmpty(), "The next one is direct again");
    }

    /**
     * A cold broker's initial account/read probe must stay in phase="loading" when proxy lookup is
     * transiently unavailable so AccountStatus.refreshColdAccount() can auto-retry and recover.
     */
    private static void coldAccountReadKeepsLoadingOnProxyOutage(Path directory) throws Exception {
        AtomicReference<Object> binder = new AtomicReference<>();
        CodexAppServer.network = new PhoneNetwork(directory.resolve("cold-no-setting").toFile(), 1, () ->
                PhoneNetwork.readAndroidProxy(() -> Object.class, ignored -> binder.get(), ignored -> null));
        check(account().getString("phase").equals("loading") && CodexAppServer.shared == null,
                "Cold broker starts in loading phase");
        File failedProbe = directory.resolve("control-cold-read-fail").toFile();
        CodexAppServer.control(failedProbe, new JSONObject().put("method", "account/read"));
        check(!new JSONObject(TaskBroker.read(new File(failedProbe, "response.json"))).getBoolean("ok")
                && CodexAppServer.shared == null,
                "Cold account/read fails cleanly without spawning a direct runtime while binder is unavailable");
        check(account().getString("phase").equals("loading"),
                "Cold account/read keeps phase=loading so AccountStatus auto-retry can recover");
        binder.set(new Object());
        File recoveredProbe = directory.resolve("control-cold-read-recover").toFile();
        CodexAppServer.control(recoveredProbe, new JSONObject().put("method", "account/read"));
        check(new JSONObject(TaskBroker.read(new File(recoveredProbe, "response.json"))).getBoolean("ok")
                && account().getString("phase").equals("disconnected"),
                "Cold account/read settles once connectivity binder recovers");
        if (CodexAppServer.shared != null) {
            CodexAppServer.shared.close();
            CodexAppServer.shared = null;
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].equals("runtime")) { runtime(); return; }
        ModelConnection.runtime = CodexSignInTest.class.getName();
        Path directory = Files.createTempDirectory("codex-sign-in");
        Path setting = directory.resolve("network-proxy"), marker = directory.resolve("network-proxy.auto");
        Path tasks = Files.createDirectory(directory.resolve("tasks"));
        int port;
        try (ServerSocket flClash = listen(0)) { port = flClash.getLocalPort(); }
        Files.writeString(setting, "http://127.0.0.1:" + port + "\n");
        Files.createFile(marker);
        File root = TaskBroker.ROOT;
        TaskBroker.ROOT = directory.toFile();
        try {
            coldAccountReadKeepsLoadingOnProxyOutage(directory);
            CodexAppServer.network = new PhoneNetwork(setting.toFile(), port);
            refused("chatgptDeviceCode", "network");
            CodexAppServer direct = CodexAppServer.shared;
            check(proxy().isEmpty(), "An automatic proxy nobody listens on is not handed to the runtime");
            refused("chatgpt", "unavailable");
            dueTick();
            check(CodexAppServer.shared == direct, "An unchanged route keeps the runtime");

            anImmediateRetryUsesTheNewRoute(port);
            workInProgressKeepsItsRuntime(port);
            refused("chatgptDeviceCode", "network");
            anAcceptedTurnKeepsItsRuntime(port);
            aQueuedBatchFollowsTheRoute(tasks, port);
            anUnsentConversationSurvivesARouteChange(tasks, port);
            anAbandonedConversationLetsTheRouteGo(tasks, port);

            Files.delete(marker);
            refused("chatgptDeviceCode", "network");
            check(proxy().equals("http://127.0.0.1:" + port), "A proxy the user set is used, and reported, even when unreachable");
            androidsProxyIsFollowed(directory);
        } finally {
            if (CodexAppServer.shared != null) CodexAppServer.shared.close();
            CodexAppServer.shared = null;
            CodexAppServer.network = PhoneNetwork.SYSTEM;
            TaskBroker.ROOT = root;
            try (var paths = Files.walk(directory)) {
                for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
        System.out.println("CodexSignInTest passed " + checks + " checks");
    }
}
