package org.agentos.lab;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import javax.imageio.*;
import javax.imageio.stream.ImageInputStream;
import org.json.*;

import static org.agentos.lab.ObservedActionTest.*;

public final class PhoneSubgoalActorTest {
    static final String DONE = "{\"action\":\"done\",\"reason\":\"visible\"}";
    static final String BLOCKED = "{\"action\":\"blocked\",\"reason\":\"private model text\"}";
    static final String SWIPE = swipe(120, 320, 550, 320);
    static int cases;

    static String tap(int x, int y) { return "{\"action\":\"tap\",\"reason\":\"visible\",\"x\":" + x + ",\"y\":" + y + "}"; }
    static String swipe(int x, int y, int toX, int toY) {
        return "{\"action\":\"swipe\",\"reason\":\"visible\",\"fromX\":" + x + ",\"fromY\":" + y
                + ",\"toX\":" + toX + ",\"toY\":" + toY + ",\"durationMs\":100}";
    }

    static JSONObject args() { return new JSONObject().put("goal", "Go to the next verified page"); }
    static JSONObject envelope(String action) {
        return new JSONObject().put("status", "completed").put("output", new JSONArray()
                .put(new JSONObject().put("type", "reasoning"))
                .put(new JSONObject().put("type", "message").put("role", "assistant").put("content", new JSONArray()
                        .put(new JSONObject().put("type", "output_text").put("text", action)))));
    }

    static JSONObject expect(JSONObject result, String status, String code, int count, String state, boolean frame) {
        check(result != null, "tool replied");
        JSONObject text = body(result);
        check(text.getString("status").equals(status) && text.getString("reasonCode").equals(code)
                && text.getInt("stepsExecuted") == count && text.getString("lastActionState").equals(state), text.toString());
        check(result.getBoolean("success") == !Set.of("rejected_before_input", "takeover").contains(status),
                "tool success follows the status contract");
        check(result.getJSONArray("contentItems").length() == (frame ? 2 : 1)
                && text.isNull("finalFrame") != frame, "final image matches metadata: " + text);
        check(text.getJSONArray("trace").length() == count, "one trace entry per attempted step");
        if (frame) {
            JSONObject finalFrame = text.getJSONObject("finalFrame");
            check(finalFrame.getInt("actionStep") == count && finalFrame.length() == 5, "only safe final metadata");
            check(result.getJSONArray("contentItems").getJSONObject(1).getString("imageUrl").startsWith("data:image/jpeg;base64,"),
                    "one compact final JPEG");
        }
        return text;
    }

    static void awaitLatch(CountDownLatch latch) throws InterruptedException {
        check(latch.await(4, TimeUnit.SECONDS), "fixture reached expected synchronization point");
    }

    @FunctionalInterface interface Responder { void respond(HttpExchange exchange) throws Exception; }

    static final class Fixture implements AutoCloseable, PhoneGestures.ActorFrames {
        final HttpServer server;
        final ExecutorService responders = Executors.newCachedThreadPool();
        final BlockingQueue<Responder> replies = new LinkedBlockingQueue<>();
        final List<JSONObject> bodies = new CopyOnWriteArrayList<>();
        final List<String> requestIds = new CopyOnWriteArrayList<>();
        final List<String> sessions = new CopyOnWriteArrayList<>();
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final AtomicLong frames = new AtomicLong();
        final int startInjections;
        final PhoneSubgoalActor.Dependencies deps;
        final List<String> delivered = new CopyOnWriteArrayList<>();
        volatile int page, progress, color, localChange, tapFailure;
        volatile boolean still, missing, black, unsafe, taskMissing, repeatProgress;
        volatile String settings;
        volatile CountDownLatch holdTap, tapEntered;
        volatile java.lang.Process unconfirmedProcess;
        volatile Runnable beforeInput;

        Fixture() throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(responders);
            server.createContext("/v1/responses", this::request);
            server.start();
            startTurn(new PhoneTasks() {
                @Override public List<Task> list() {
                    return taskMissing ? List.of() : List.of(new Task(42, DiningBookingInput.PACKAGE, 7));
                }
                @Override public void remove(int id) {}
            });
            startInjections = injections;
            PhoneGestures.actorFrames = this;
            deps = new PhoneSubgoalActor.Dependencies(deadline -> settings, new PhoneSubgoalModel(server.getAddress().getPort()),
                    this::surface, PhoneSubgoalActorTest::decode, this::tap);
            phases.clear();
            phaseHook = phase -> {
                if (phase.equals("UP")) {
                    delivered.add("swipe");
                    advanced();
                }
            };
        }

        private PhoneSubgoalSurface.Snapshot surface(PhoneExecutionScreens.Screen screen, String pkg,
                List<PhoneSubgoalSurface.Profile> profiles, PhoneSubgoalDeadline deadline) throws Exception {
            deadline.check();
            if (unsafe) throw new IOException("SURFACE_UNVERIFIED");
            return new PhoneSubgoalSurface.Snapshot("page-" + page, 42, "page-" + page + "-selected-" + progress,
                    List.of(new PhoneSubgoalSurface.Region("tap-" + (repeatProgress ? progress : page), 10, 10, 710, 1270,
                                    PhoneSubgoalModel.Kind.TAP),
                            new PhoneSubgoalSurface.Region("swipe", 10, 10, 710, 1270, PhoneSubgoalModel.Kind.SWIPE)), progress);
        }

        private void advanced() {
            if (!still) color++;
            if (repeatProgress) progress++;
        }

        private void tap(PhoneExecutionScreens.Screen screen, int x, int y, PhoneSubgoalDeadline deadline,
                         java.util.function.Consumer<java.lang.Process> unconfirmed) throws Exception {
            check(screen.displayId == 7 && !NativeBridge.lockHeld(), "display-scoped tap outside the bridge lock");
            injected();
            delivered.add("tap " + x + "," + y);
            if (beforeInput != null) beforeInput.run();
            if (tapEntered != null) tapEntered.countDown();
            if (holdTap != null) awaitLatch(holdTap);
            if (unconfirmedProcess != null) unconfirmed.accept(unconfirmedProcess);
            if (tapFailure != 0) throw new IOException("Synthetic uncertain acknowledgement");
            advanced();
        }

        @Override public long sequence() { return frames.get(); }

        @Override
        public PhoneExecutionScreens.Frame capture(PhoneExecutionScreens.Screen screen, String mode, long sequence, long end)
                throws Exception {
            check(!NativeBridge.lockHeld() && !DedicatedScreensOnDevice.shared().lockHeld()
                    && !PhoneTextInput.AUTOMATION_LOCK.isHeldByCurrentThread(), "capture avoids global locks");
            check(mode.equals("compact"), "every actor frame uses compact capture");
            if (sequence >= 0 && missing) return null;
            long now = System.nanoTime(), next = frames.incrementAndGet();
            var selection = ModelCapture.parse(new String[]{"model-capture", screen.generation, mode,
                    Long.toString(sequence), Long.toString(end)});
            check(sequence < 0 || end >= lastInputNanos && selection.accepts(next, now, now), "production frame-selection fence");
            byte[] jpeg = jpeg(black ? 0 : 32 + (color % 10) * 20, localChange != 0);
            JSONObject metadata = screen.json().put("pid", 41).put("uid", 0)
                    .put("name", "Taku-Independent-Screen-" + screen.screenKey)
                    .put("width", 720).put("height", 1280).put("frameSequence", next)
                    .put("frameTimestampNanos", now).put("frameElapsedMs", 250)
                    .put("captureRequestId", "route1-host").put("displayState", "ON");
            byte[] packet = selection.packet(metadata, jpeg, output -> { throw new AssertionError("unexpected PNG"); });
            return PhoneExecutionScreens.Frame.decode(packet, screen, 41, 0, mode, sequence, end);
        }

        private void request(HttpExchange exchange) throws IOException {
            try (exchange) {
                JSONObject request = new JSONObject(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                check(exchange.getRequestMethod().equals("POST"), "nonstreaming responses route");
                check("phone_subgoal".equals(exchange.getRequestHeaders().getFirst("X-Taku-Purpose"))
                        && "taku-phone-subgoal/1".equals(exchange.getRequestHeaders().getFirst("User-Agent")), "actor ledger headers");
                sessions.add(exchange.getRequestHeaders().getFirst("X-Taku-Session"));
                requestIds.add(exchange.getRequestHeaders().getFirst("X-Client-Request-Id"));
                bodies.add(request);
                Responder responder = replies.poll();
                if (responder == null) throw new AssertionError("unexpected extra model request");
                responder.respond(exchange);
            } catch (AssertionError failed) {
                failure.compareAndSet(null, failed);
            } catch (IOException disconnected) {
                // A deadline or turn stop may intentionally close the client while the fixture waits.
            } catch (Exception failed) {
                failure.compareAndSet(null, failed);
            }
        }

        void model(String... actions) { for (String action : actions) reply(exchange -> send(exchange, 200, envelope(action))); }
        void reply(Responder responder) { replies.add(responder); }

        PhoneNativeTools.Dispatch bind(JSONObject call, boolean approved, long received) {
            return PhoneNativeTools.bindForDispatch(call, approved, received, deps);
        }

        JSONObject run(JSONObject arguments) throws Exception {
            JSONObject call = call("act_subgoal", arguments);
            var dispatch = bind(call, false, System.nanoTime());
            try { return dispatch.finalizeReply(dispatch.run()); }
            finally { dispatch.close(); }
        }

        int inputCount() { return injections - startInjections; }
        @Override public void close() throws Exception {
            server.stop(0);
            responders.shutdownNow();
            responders.awaitTermination(2, TimeUnit.SECONDS);
            phaseHook = null;
            PhoneGestures.actorFrames = null;
            if (failure.get() != null) throw new AssertionError("HTTP fixture failed", failure.get());
        }
    }

    static void send(HttpExchange exchange, int status, JSONObject payload) throws IOException {
        byte[] bytes = payload.toString().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    static byte[] jpeg(int shade, boolean local) throws IOException {
        BufferedImage image = new BufferedImage(720, 1280, BufferedImage.TYPE_INT_RGB);
        Graphics2D painter = image.createGraphics();
        try {
            painter.setColor(new Color(shade, shade, shade));
            painter.fillRect(0, 0, 720, 1280);
            if (local) {
                painter.setColor(Color.WHITE);
                painter.fillRect(88, 188, 25, 25);
            }
        } finally {
            painter.dispose();
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        ImageWriter writer = ImageIO.getImageWritersByFormatName("jpeg").next();
        try (var output = ImageIO.createImageOutputStream(bytes)) {
            writer.setOutput(output);
            ImageWriteParam options = writer.getDefaultWriteParam();
            options.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            options.setCompressionQuality(.78f);
            writer.write(null, new IIOImage(image, null, null), options);
        } finally {
            writer.dispose();
        }
        return bytes.toByteArray();
    }

    static PhoneSubgoalSurface.Luma decode(byte[] jpeg) throws IOException {
        ImageReader reader = ImageIO.getImageReadersByFormatName("jpeg").next();
        try (ImageInputStream input = ImageIO.createImageInputStream(new ByteArrayInputStream(jpeg))) {
            reader.setInput(input);
            check(reader.getWidth(0) == 720 && reader.getHeight(0) == 1280, "fixture is a full-sized JPEG");
            ImageReadParam options = reader.getDefaultReadParam();
            options.setSourceSubsampling(8, 8, 0, 0);
            BufferedImage image = reader.read(0, options);
            int width = image.getWidth(), height = image.getHeight();
            byte[] pixels = new byte[width * height];
            for (int y = 0; y < height; y++) for (int x = 0; x < width; x++)
                pixels[y * width + x] = PhoneSubgoalSurface.Luma.luma(image.getRGB(x, y));
            return new PhoneSubgoalSurface.Luma(width, height, pixels);
        } finally {
            reader.dispose();
        }
    }

    static void requestShape(JSONObject request, String model, String effort, int recent) throws Exception {
        check(request.length() == 6 && model.equals(request.getString("model"))
                && effort.equals(request.getJSONObject("reasoning").getString("effort"))
                && !request.getBoolean("stream") && !request.getBoolean("store")
                && request.getInt("max_output_tokens") == 256, "pinned stateless route and generation settings");
        JSONArray inputs = request.getJSONArray("input");
        JSONArray content = inputs.getJSONObject(1).getJSONArray("content");
        check(inputs.length() == 2 && inputs.getJSONObject(0).getString("role").equals("system")
                && content.length() == 2 && content.getJSONObject(0).getString("type").equals("input_text")
                && content.getJSONObject(1).getString("type").equals("input_image"), "one JPEG and current text");
        String text = content.getJSONObject(0).getString("text");
        String history = text.substring(text.indexOf("\nRecent: ") + "\nRecent: ".length());
        check(history.lines().count() == recent && !text.contains("private model text"), "last two broker summaries only");
        String url = content.getJSONObject(1).getString("image_url"), prefix = "data:image/jpeg;base64,";
        check(url.startsWith(prefix) && content.getJSONObject(1).getString("detail").equals("auto"), "compact data URL");
        decode(Base64.getDecoder().decode(url.substring(prefix.length())));
    }

    private static void whiteList() throws Exception {
        for (String[] route : List.of(new String[]{"chatgpt-api/gpt-6.1-terra", "low"},
                new String[]{"chatgpt-api/gpt-6.1-terra", "medium"}, new String[]{"openai/gpt-5.4-mini", "low"})) {
            try (var fixture = new Fixture()) {
                fixture.model(DONE);
                JSONObject args = route[1].equals("low") && route[0].startsWith("chatgpt-api") ? args()
                        : args().put("model", route[0]).put("effort", route[1]);
                expect(fixture.run(args), "done", "GOAL_VISIBLE", 0, "rejected_before_input", true);
                requestShape(fixture.bodies.get(0), route[0], route[1], 0);
            }
        }
        try (var fixture = new Fixture()) {
            for (JSONObject args : List.of(args().put("effort", "high"), args().put("model", "GPT-6.1"),
                    args().put("model", "openai/gpt-5.4-mini").put("effort", "medium"))) {
                expect(fixture.run(args), "rejected_before_input", "MODEL_NOT_ALLOWED", 0, "rejected_before_input", false);
            }
            fixture.settings = new JSONObject().put("model", "openai/gpt-5.4-mini").put("effort", "low")
                    .put("allowedModelEfforts", new JSONObject().put("openai/gpt-5.4-mini", new JSONArray().put("low"))).toString();
            fixture.model(DONE);
            expect(fixture.run(args().put("returnFinalFrame", false)), "done", "GOAL_VISIBLE", 0, "rejected_before_input", false);
            requestShape(fixture.bodies.get(0), "openai/gpt-5.4-mini", "low", 0);
            expect(fixture.run(args().put("model", "chatgpt-api/gpt-6.1-terra")), "rejected_before_input", "MODEL_NOT_ALLOWED", 0,
                    "rejected_before_input", false);
            fixture.settings = "{\"enabled\":false}";
            expect(fixture.run(args()), "rejected_before_input", "MODEL_NOT_ALLOWED", 0, "rejected_before_input", false);
            check(fixture.bodies.size() == 1 && fixture.inputCount() == 0, "forbidden models and disabled tool never requested");
        }
        cases++;
    }

    private static void argumentAndOutputValidation() throws Exception {
        var defaults = PhoneSubgoalActor.parse(args());
        check(defaults.maxSteps() == 6 && defaults.timeoutMs() == 25000 && defaults.returnFinalFrame(), "runtime defaults");
        try (var fixture = new Fixture()) {
            for (JSONObject args : List.of(new JSONObject(), args().put("goal", "  "), args().put("goal", "😀".repeat(1001)),
                    args().put("timeoutMs", 45001), args().put("timeoutMs", 999), args().put("maxSteps", 0),
                    args().put("maxSteps", 11), args().put("maxSteps", 1.0), args().put("maxSteps", "1"),
                    args().put("returnFinalFrame", "true"), args().put("displayId", 7))) {
                expect(fixture.run(args), "rejected_before_input", "INVALID_ARGUMENT", 0, "rejected_before_input", false);
            }
            check(fixture.frames.get() == 0 && fixture.bodies.isEmpty(), "invalid arguments stop before observation");
        }
        try (var fixture = new Fixture()) {
            for (String bad : List.of(DONE + " {}", "[1]", "null", "{action:\"done\",reason:\"x\"}", "{'action':'done','reason':'x'}",
                    "{\"action\":\"done\",\"action\":\"tap\",\"reason\":\"x\"}",
                    tap(720, 200), tap(42, -1), tap(110, 200).replace("110", "1.0"), tap(110, 200).replace("110", "01"),
                    tap(110, 200).replace("110", "1e2"), tap(110, 200).replace("110", "\"110\""),
                    SWIPE.replace("100}", "1201}"), DONE.replace("visible", "x".repeat(121)))) {
                fixture.model(bad);
                expect(fixture.run(args()), "needs_brain", "MODEL_INVALID", 0, "rejected_before_input", true);
            }
            fixture.reply(http -> send(http, 200, envelope(DONE).put("status", "incomplete")));
            expect(fixture.run(args()), "needs_brain", "MODEL_INVALID", 0, "rejected_before_input", true);
            fixture.reply(http -> send(http, 200, envelope(DONE).put("output", new JSONArray()
                    .put(new JSONObject().put("type", "function_call")))));
            expect(fixture.run(args()), "needs_brain", "MODEL_INVALID", 0, "rejected_before_input", true);
            fixture.reply(http -> send(http, 429, new JSONObject().put("error", "private model text")));
            JSONObject failed = fixture.run(args());
            expect(failed, "needs_brain", "UPSTREAM_ERROR", 0, "rejected_before_input", true);
            check(!body(failed).toString().contains("private model text"), "upstream body omitted from result");
        }
        cases++;
    }

    private static void budget() throws Exception {
        for (int limit : List.of(1, 10)) {
            try (var fixture = new Fixture()) {
                for (int step = 0; step <= limit; step++) fixture.model(tap(25 + step * 30, 100));
                expect(fixture.run(args().put("maxSteps", limit).put("timeoutMs", 45000)), "budget_exhausted", "STEP_LIMIT",
                        limit, "dispatched", true);
                check(fixture.inputCount() == limit && fixture.bodies.size() == limit + 1, "one final verdict after the step budget");
            }
        }
        try (var fixture = new Fixture()) {
            fixture.model(tap(100, 200), DONE);
            expect(fixture.run(args().put("maxSteps", 1)), "done", "GOAL_VISIBLE", 1, "dispatched", true);
        }
        AtomicLong now = new AtomicLong(2000);
        var testClock = new PhoneSubgoalDeadline(now::get, now.get(), now.get() + TimeUnit.SECONDS.toNanos(45));
        check(testClock.remainingMs() == 45000 && testClock.cap(8000).remainingMs() == 8000, "monotonic deadline and HTTP cap");
        now.addAndGet(TimeUnit.SECONDS.toNanos(45));
        check(testClock.expired() && testClock.elapsedMs() == 45000, "deadline expires exactly at the configured limit");
        cases++;
    }

    private static void repetitionAndProgress() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.still = true;
            fixture.model(tap(100, 200), tap(140, 200));
            expect(fixture.run(args()), "blocked", "NO_VISUAL_PROGRESS", 2, "dispatched", true);
            check(fixture.inputCount() == 2 && fixture.bodies.size() == 2, "static screen stops after two fresh frames");
        }
        for (String[] repeated : List.of(new String[]{tap(100, 200), tap(111, 210)},
                new String[]{tap(100, 200), tap(200, 200), tap(104, 207)},
                new String[]{SWIPE, swipe(125, 330, 545, 325)},
                new String[]{SWIPE, swipe(550, 320, 120, 320)})) {
            try (var fixture = new Fixture()) {
                fixture.model(repeated);
                int previous = repeated.length - 1;
                expect(fixture.run(args()), "blocked", "REPEATED_ACTION", previous, "dispatched", true);
                check(fixture.inputCount() == previous, "repeated candidate never sent");
            }
        }
        try (var fixture = new Fixture()) {
            fixture.beforeInput = () -> fixture.page++;
            fixture.model(tap(100, 200), tap(100, 200), DONE);
            expect(fixture.run(args()), "done", "GOAL_VISIBLE", 2, "dispatched", true);
        }
        try (var fixture = new Fixture()) {
            fixture.repeatProgress = true;
            fixture.still = true;
            fixture.model(tap(100, 200), tap(100, 200), DONE);
            expect(fixture.run(args()), "done", "GOAL_VISIBLE", 2, "dispatched", true);
        }
        PhoneSubgoalSurface.Luma plain = decode(jpeg(32, false)), local = decode(jpeg(32, true));
        check(!plain.unchanged(local) && !plain.neighborhoodUnchanged(local, 100, 200)
                && plain.neighborhoodUnchanged(local, 600, 1000), "local badge movement beats global average");
        cases++;
    }

    private static void handBack() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.model(BLOCKED);
            JSONObject blocked = fixture.run(args());
            expect(blocked, "blocked", "MODEL_BLOCKED", 0, "rejected_before_input", true);
            check(!body(blocked).toString().contains("private model text"), "model reason stays in worker");
            fixture.model("{\"action\":\"back\",\"reason\":\"navigation\"}");
            expect(fixture.run(args()), "needs_brain", "ACTION_REQUIRES_BRAIN", 0, "rejected_before_input", true);
            String type = "{\"action\":\"type_text\",\"reason\":\"write\",\"text\":\"東京 café\"}";
            fixture.model(type);
            expect(fixture.run(args().put("goal", "Type the line\nTEXT_JSON=\"東京 café\"")), "needs_brain",
                    "ACTION_REQUIRES_BRAIN", 0, "rejected_before_input", true);
            fixture.model(type);
            expect(fixture.run(args().put("goal", "TEXT_JSON=\"a different line\"")), "needs_brain",
                    "MODEL_INVALID", 0, "rejected_before_input", true);
            fixture.model(tap(100, 200));
            fixture.tapFailure = 1;
            expect(fixture.run(args()), "needs_brain", "INPUT_UNCERTAIN", 1, "unknown", false);
            fixture.tapFailure = 0;
            fixture.missing = true;
            fixture.model(tap(100, 200));
            expect(fixture.run(args()), "needs_brain", "NO_NEW_FRAME", 1, "dispatched", false);
            fixture.black = true;
            expect(fixture.run(args()), "needs_brain", "NO_NEW_FRAME", 0, "rejected_before_input", false);
            check(fixture.bodies.size() == 6 && fixture.inputCount() == 2, "nothing executed after failure");
        }
        cases++;
    }

    private static void configuredSurface() throws Exception {
        String pkg = "com.example.fixture";
        String anchor = pkg + ":id/title", button = pkg + ":id/details";
        String signature = PhoneSubgoalSurface.hash("verified fixture tree");
        JSONObject page = new JSONObject().put("name", "fixture").put("packageName", pkg)
                .put("versionCode", 42).put("anchorId", anchor).put("anchorLabel", "List")
                .put("windowSignature", signature).put("controls", new JSONArray()
                        .put(new JSONObject().put("id", button).put("label", "Details").put("action", "tap")));
        var profiles = PhoneSubgoalSurface.profiles(new JSONArray().put(page));
        JSONObject window = new JSONObject().put("window", 22).put("signature", signature).put("nodes", new JSONArray()
                .put(new JSONArray().put(anchor).put(PhoneSubgoalSurface.hash("List")).put(0).put(0)
                        .put(720).put(120).put(false).put(false))
                .put(new JSONArray().put(button).put(PhoneSubgoalSurface.hash("Details")).put(10).put(120)
                        .put(220).put(220).put(true).put(false)));
        var safe = PhoneSubgoalSurface.match(window, profiles);
        check(safe.region(PhoneSubgoalModel.parseAction(tap(100, 200))).identity().startsWith(button), "approved static window and control");
        for (String invalid : List.of("coordinate", "overlay", "disabled")) {
            try {
                if (invalid.equals("coordinate")) safe.region(PhoneSubgoalModel.parseAction(tap(350, 460)));
                if (invalid.equals("overlay")) {
                    var overlaid = new JSONObject(window.toString()).put("signature", PhoneSubgoalSurface.hash("overlay"));
                    PhoneSubgoalSurface.match(overlaid, profiles);
                }
                if (invalid.equals("disabled")) {
                    var disabled = new JSONObject(window.toString());
                    disabled.getJSONArray("nodes").getJSONArray(1).put(6, false);
                    PhoneSubgoalSurface.match(disabled, profiles);
                }
                throw new AssertionError("unsafe surface accepted: " + invalid);
            } catch (IOException denied) { check(denied.getMessage().equals("SURFACE_UNVERIFIED"), "unsafe profile proof rejected"); }
        }
        cases++;
    }

    public static void main(String[] args) throws Exception {
        TaskBroker.ROOT = Files.createTempDirectory("subgoal-actor-").toFile();
        try {
            whiteList();
            argumentAndOutputValidation();
            budget();
            repetitionAndProgress();
            handBack();
            configuredSurface();
        } finally { SkillUninstall.deleteTree(TaskBroker.ROOT.toPath()); }
        System.out.println("PhoneSubgoalActorTest: " + cases + " cases, " + checks + " host checks passed");
    }
}
