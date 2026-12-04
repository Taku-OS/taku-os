package org.agentos.lab;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.List;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import javax.imageio.*;
import javax.imageio.stream.ImageInputStream;
import org.json.*;

import static org.agentos.lab.ObservedActionTest.*;
import static org.agentos.lab.PhoneSubgoalModel.Kind;
import static org.agentos.lab.PhoneSubgoalSurface.*;

public final class PhoneSubgoalActorTest {
    static final String DONE = "{\"action\":\"done\",\"reason\":\"visible\"}";
    static final String BLOCKED = "{\"action\":\"blocked\",\"reason\":\"private model text\"}";
    static final String BACK = "{\"action\":\"back\",\"reason\":\"navigation\"}";
    static final String CAPTION = "東京 café\nNext line";
    static final String TYPE = new JSONObject().put("action", "type_text").put("reason", "write")
            .put("text", CAPTION).toString();
    static final String SWIPE = swipe(120, 320, 550, 320);
    static int cases;

    static String tap(int x, int y) { return "{\"action\":\"tap\",\"reason\":\"visible\",\"x\":" + x + ",\"y\":" + y + "}"; }
    static String swipe(int x, int y, int toX, int toY) {
        return "{\"action\":\"swipe\",\"reason\":\"visible\",\"fromX\":" + x + ",\"fromY\":" + y
                + ",\"toX\":" + toX + ",\"toY\":" + toY + ",\"durationMs\":100}";
    }

    static PhoneSubgoalModel.Action singleAction(String text) throws IOException {
        return PhoneSubgoalModel.parsePlan(text).actions().get(0);
    }

    static String batch(String... singleActions) {
        JSONArray items = new JSONArray();
        for (String single : singleActions) {
            JSONObject item = new JSONObject(single);
            item.remove("reason");
            items.put(item);
        }
        return new JSONObject().put("actions", items).put("reason", "same-page actions").toString();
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
        final String gatewayKey = HexFormat.of().formatHex(new SecureRandom().generateSeed(32));
        final ExecutorService responders = Executors.newCachedThreadPool();
        final BlockingQueue<Responder> replies = new LinkedBlockingQueue<>();
        final List<JSONObject> bodies = new CopyOnWriteArrayList<>();
        final List<String> requestIds = new CopyOnWriteArrayList<>();
        final List<String> sessions = new CopyOnWriteArrayList<>();
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final AtomicLong frames = new AtomicLong();
        final AtomicLong surfaceReads = new AtomicLong();
        final int startInjections;
        final PhoneSubgoalActor.Dependencies deps;
        final PhoneSubgoalProbeSession hotProbe;
        final List<String> delivered = new CopyOnWriteArrayList<>();
        volatile int page, progress, color, tapFailure;
        volatile boolean still, missing, black, localMotion, unsafe, taskMissing, repeatProgress;
        volatile String settings;
        volatile JSONObject probeScene;
        volatile boolean probeTimeout;
        boolean probeConnected;
        volatile IOException probeFailure;
        volatile boolean allowAuxiliary;
        volatile CountDownLatch holdTap, tapEntered;
        volatile java.lang.Process unconfirmedProcess;
        volatile Runnable beforeInput;
        volatile Runnable afterFencedCapture, beforeCapture;

        Fixture() throws Exception { this(DiningBookingInput.PACKAGE); }

        Fixture(String pkg) throws Exception { this(pkg, null); }

        Fixture(String pkg, PhoneSubgoalProbeSession hotProbe) throws Exception {
            this.hotProbe = hotProbe;
            var magpieRoot = Files.createTempDirectory(TaskBroker.ROOT.toPath(), "magpie-");
            Files.writeString(magpieRoot.resolve(MagpieGatewayAuth.KEY_NAME), gatewayKey);
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(responders);
            server.createContext("/v1/responses", this::request);
            server.start();
            startTurn(new PhoneTasks() {
                @Override public List<Task> list() {
                    return taskMissing ? List.of() : List.of(new Task(42, pkg, 7));
                }
                @Override public void remove(int id) {}
            }, pkg);
            startInjections = injections;
            PhoneGestures.actorFrames = this;
            PhoneSubgoalSurface.Probe probe = this::surface;
            if (hotProbe != null) {
                probe = new PhoneSubgoalSurface.Probe() {
                    @Override
                    public Snapshot inspect(PhoneExecutionScreens.Screen screen, String pkg, List<SurfaceProfile> profiles,
                                            PhoneSubgoalDeadline deadline) throws Exception {
                        JSONObject response = new JSONObject(hotProbe.read(screen.displayId, deadline.cap(PROBE_COMMAND_MS)));
                        probeConnected = true;
                        check(response.getInt("displayId") == screen.displayId, "hot probe reads the bound display");
                        return surface(screen, pkg, profiles, deadline);
                    }

                    @Override
                    public void close() throws IOException {
                        try { hotProbe.close(); }
                        finally { probeConnected = false; }
                    }
                };
            }
            deps = new PhoneSubgoalActor.Dependencies(deadline -> settings,
                    new PhoneSubgoalModel(server.getAddress().getPort(), magpieRoot.toFile()),
                    probe, PhoneSubgoalActorTest::decode, this::tap, this::auxiliary);
            phases.clear();
            phaseHook = phase -> {
                if (phase.equals("UP")) {
                    delivered.add("swipe");
                    advanced();
                }
            };
        }

        private PhoneSubgoalSurface.Snapshot surface(PhoneExecutionScreens.Screen screen, String pkg,
                List<PhoneSubgoalSurface.SurfaceProfile> profiles, PhoneSubgoalDeadline deadline) throws Exception {
            surfaceReads.incrementAndGet();
            check(screen.displayId == 7 && deadline.remainingMs() <= PhoneSubgoalSurface.INSPECT_MS && !NativeBridge.lockHeld()
                    && !DedicatedScreensOnDevice.shared().lockHeld() && PhoneTextInput.AUTOMATION_LOCK.isHeldByCurrentThread(),
                    "bounded probe holds only the input and automation locks");
            deadline.check();
            if (probeTimeout) BoundedCommand.run(TaskBroker.ROOT, deadline.cap(30), "/bin/sleep", "2");
            if (probeFailure != null) throw probeFailure;
            if (unsafe) throw new IOException("SURFACE_UNVERIFIED");
            JSONObject scene = probeScene;
            if (scene != null) {
                var rules = pkg.equals(CapCutSurfaceProfiles.PACKAGE) ? profiles : List.of(profile(pkg, allowAuxiliary));
                return match(scene.toString(), screen.displayId, pkg, rules);
            }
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

        private String auxiliary(PhoneSubgoalDeadline deadline, java.util.function.Consumer<java.lang.Process> unconfirmed,
                                 byte[] stdin, String... command) throws Exception {
            check(deadline.remainingMs() <= 1500 && !NativeBridge.lockHeld() && !DedicatedScreensOnDevice.shared().lockHeld(),
                    "input is bounded and avoids the global state locks");
            check(tapFailure != 2, "unexpected auxiliary input");
            injected();
            if (stdin == null) {
                check(List.of(command).equals(List.of("/system/bin/input", "-d", "7", "keyevent", "4"))
                        && !PhoneTextInput.AUTOMATION_LOCK.isHeldByCurrentThread(), "back uses the background display and keycode 4");
                delivered.add("back");
            } else {
                JSONObject request = new JSONObject(new String(stdin, StandardCharsets.UTF_8));
                var editor = nodes(probeScene).getJSONObject(request.getInt("nodeIndex"));
                String editorId = editor.getString("resourceId");
                check(command[command.length - 1].equals(PhoneTextInput.class.getName())
                        && !String.join(" ", command).contains(CAPTION) && request.getInt("displayId") == 7
                        && (editorId.endsWith(":id/caption") || editorId.equals(CapCutSurfaceProfiles.PACKAGE + ":id/etTextContent"))
                        && editor.getBoolean("editable") && request.getString("text").equals(CAPTION)
                        && request.getString("sceneSignature").equals(hash(probeScene.toString()))
                        && PhoneTextInput.AUTOMATION_LOCK.isHeldByCurrentThread(), "only the verified editor gets exact text on stdin");
                delivered.add("type_text");
            }
            if (beforeInput != null) beforeInput.run();
            if (tapFailure != 0) throw new IOException("Synthetic uncertain acknowledgement");
            advanced();
            return "OK\n";
        }

        @Override public long sequence() { return frames.get(); }

        @Override
        public PhoneExecutionScreens.Frame capture(PhoneExecutionScreens.Screen screen, String mode, long sequence, long end)
                throws Exception {
            check(!NativeBridge.lockHeld() && !DedicatedScreensOnDevice.shared().lockHeld()
                    && PhoneTextInput.AUTOMATION_LOCK.isHeldByCurrentThread() == probeConnected,
                    "capture holds no broker lock and preserves live probe ownership");
            check(mode.equals("compact"), "every actor frame uses compact capture");
            if (sequence >= 0 && missing) return null;
            if (beforeCapture != null) beforeCapture.run();
            long now = System.nanoTime(), next = frames.incrementAndGet();
            var selection = ModelCapture.parse(new String[]{"model-capture", screen.generation, mode,
                    Long.toString(sequence), Long.toString(end)});
            check(sequence < 0 || end >= lastInputNanos && selection.accepts(next, now, now), "production frame-selection fence");
            byte[] jpeg = jpeg(black ? 0 : 32 + (color % 10) * 20, localMotion);
            JSONObject metadata = screen.json().put("pid", 41).put("uid", 0)
                    .put("name", "Taku-Independent-Screen-" + screen.screenKey)
                    .put("width", 720).put("height", 1280).put("frameSequence", next)
                    .put("frameTimestampNanos", now).put("frameElapsedMs", 250)
                    .put("captureRequestId", "route1-host").put("displayState", "ON");
            byte[] packet = selection.packet(metadata, jpeg, output -> { throw new AssertionError("unexpected PNG"); });
            if (sequence >= 0 && afterFencedCapture != null) afterFencedCapture.run();
            return PhoneExecutionScreens.Frame.decode(packet, screen, 41, 0, mode, sequence, end);
        }

        private void request(HttpExchange exchange) throws IOException {
            try (exchange) {
                JSONObject request = new JSONObject(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                check(exchange.getRequestMethod().equals("POST"), "nonstreaming responses route");
                check(("Bearer " + gatewayKey).equals(exchange.getRequestHeaders().getFirst("Authorization")),
                        "model route uses the Magpie gateway key");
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
            responders.shutdown();
            if (!responders.awaitTermination(2, TimeUnit.SECONDS)) responders.shutdownNow();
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
                && request.getInt("max_output_tokens") == 1024, "pinned stateless route and generation settings");
        JSONArray inputs = request.getJSONArray("input");
        JSONArray content = inputs.getJSONObject(1).getJSONArray("content");
        check(inputs.length() == 2 && inputs.getJSONObject(0).getString("role").equals("system")
                && inputs.getJSONObject(0).getString("content")
                        .contains("{\"action\":\"tap\",\"x\":232,\"y\":540,\"reason\":\"Tap New video\"}")
                && content.length() == 2 && content.getJSONObject(0).getString("type").equals("input_text")
                && content.getJSONObject(1).getString("type").equals("input_image"), "one JPEG and current text");
        String text = content.getJSONObject(0).getString("text");
        check(text.contains("\nRemaining steps: "), "fast model sees the remaining input budget");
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
        var timeout = PhoneSubgoalActor.definition().getJSONObject("inputSchema").getJSONObject("properties")
                .getJSONObject("timeoutMs");
        check(timeout.getInt("maximum") == 60000 && timeout.getInt("default") == 25000,
                "tool schema advertises the runtime timeout boundary");
        check(PhoneSubgoalActor.parse(args().put("timeoutMs", 60000)).timeoutMs() == 60000,
                "runtime accepts the inclusive 60-second boundary");
        try (var fixture = new Fixture()) {
            for (JSONObject args : List.of(new JSONObject(), args().put("goal", "  "), args().put("goal", "😀".repeat(1001)),
                    args().put("timeoutMs", 60001), args().put("timeoutMs", 999), args().put("maxSteps", 0),
                    args().put("maxSteps", 17), args().put("maxSteps", 1.0), args().put("maxSteps", "1"),
                    args().put("returnFinalFrame", "true"), args().put("displayId", 7))) {
                expect(fixture.run(args), "rejected_before_input", "INVALID_ARGUMENT", 0, "rejected_before_input", false);
            }
            check(fixture.frames.get() == 0 && fixture.bodies.isEmpty(), "invalid arguments stop before observation");
        }
        try (var fixture = new Fixture()) {
            for (String bad : List.of(DONE + " {}", "[1]", "null", "{action:\"done\",reason:\"x\"}", "{'action':'done','reason':'x'}",
                    "{\"action\":\"done\",\"action\":\"tap\",\"reason\":\"x\"}",
                    tap(720, 200), tap(42, -1), tap(110, 200).replace("110", "01"),
                    tap(110, 200).replace("110", "\"110\""),
                    SWIPE.replace("100}", "1201}"), DONE.replace("visible", "😀".repeat(241)),
                    "```json\n" + DONE + "\n```\nextra text", "```\n```json\n" + DONE + "\n```\n```",
                    "```json\n" + DONE + " {}\n```",
                    "```json\n{\"action\":\"done\",\"\\u0061ction\":\"done\",\"reason\":\"x\"}\n```")) {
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

    private static void actionFormatsAndDiagnostics() throws Exception {
        var whole = singleAction(tap(232, 540).replace("232", "232.0"));
        var half = singleAction(tap(232, 540).replace("232", "232.5"));
        check(whole.x() == 232 && half.x() == 233 && half.y() == 540, "tap coordinates round to pixels");
        var swipe = singleAction("""
                {"action":"swipe","reason":"scroll","fromX":120.5,"fromY":3.2e2,
                 "toX":550.1,"toY":320.5,"durationMs":300.5}
                """).swipe();
        check(swipe.equals(new PhoneSwipe(121, 320, 550, 321, 301)), "all swipe numbers round to integers");
        String reason = "😀".repeat(150);
        try (var fixture = new Fixture()) {
            String tapWithUnusedNull = tap(100, 200).replace("visible", reason).replace("}", ",\"text\":null}");
            fixture.model("```json\n" + tapWithUnusedNull + "\n```",
                    " \r\n```\r\n" + DONE + "\r\n```\r\n ");
            JSONObject result = expect(fixture.run(args()), "done", "GOAL_VISIBLE", 1, "dispatched", true);
            check(fixture.delivered.equals(List.of("tap 100,200")) && !result.getJSONArray("trace").toString().contains(reason),
                    "one fenced action and a fenced verdict parse, while the model reason stays out of the trace");

            String privateText = "private caption\nsecond line";
            File root = TaskBroker.ROOT;
            try {
                TaskBroker.ROOT = new File(root, "fresh-runtime");
                check(!TaskBroker.ROOT.exists(), "diagnostic starts without a runtime directory");
                String nested = tap(100, 200).replace("100", new JSONObject().put("private", privateText).toString());
                assertModelReject(fixture, envelope(nested), "action_bad_field:keys=2");
            } finally {
                TaskBroker.ROOT = root;
            }
            assertModelReject(fixture, envelope(tap(100, 200).replace("}", ",\"unknown\":null}")), "action_extra_keys:unknown=1");
            assertModelReject(fixture, envelope(tap(100, 200).replace("100", "null")), "action_bad_field_type:x");
            assertModelReject(fixture, envelope(tap(100, 200).replace("}", ",\"text\":null,\"text\":null}")), "action_duplicate_key");
            assertModelReject(fixture, envelope(new JSONObject(DONE).put("y", 1).put("x", 2)
                    .put(privateText, privateText).toString()), "action_extra_keys:unknown=1,x,y");
            assertModelReject(fixture, envelope(tap(720, 200)), "action_bad_coords");
            assertModelReject(fixture, envelope(tap(720, 200).replace("720", "719.5")), "action_bad_coords");
            assertModelReject(fixture, envelope(tap(720, 200).replace("720", "1e309")), "action_bad_integer");
            assertModelReject(fixture, envelope(tap(720, 200).replace("720", "4294967296.0")), "action_bad_integer");
            assertModelReject(fixture, envelope(swipe(0, 100, 500, 1280)), "action_bad_coords");
            assertModelReject(fixture, envelope(DONE.replace("visible", "😀".repeat(241))), "action_reason_too_long:241");
            assertModelReject(fixture, envelope(DONE).put("status", "incomplete")
                    .put("incomplete_details", new JSONObject().put("reason", "max_output_tokens")),
                    "status_not_completed:incomplete:max_output_tokens");
            assertModelReject(fixture, envelope(DONE).put("status", privateText)
                    .put("incomplete_details", new JSONObject().put("reason", privateText)),
                    "status_not_completed:unknown:unknown");
            assertModelReject(fixture, envelope(DONE).put("output", new JSONArray()
                    .put(new JSONObject().put("type", privateText))), "output_item_unexpected:unknown");
            JSONObject refusal = envelope(DONE);
            refusal.getJSONArray("output").getJSONObject(1).getJSONArray("content").getJSONObject(0)
                    .put("type", "refusal").put("refusal", privateText);
            assertModelReject(fixture, refusal, "content_part_unexpected:refusal");
            check(fixture.inputCount() == 1, "rejected responses never dispatch input");
        }
        cases++;
    }

    private static void assertModelReject(Fixture fixture, JSONObject envelope, String code) throws Exception {
        fixture.reply(http -> send(http, 200, envelope));
        var bytes = new ByteArrayOutputStream();
        PrintStream previous = System.err;
        try (var captured = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
            System.setErr(captured);
            expect(fixture.run(args()), "needs_brain", "MODEL_INVALID", 0, "rejected_before_input", true);
        } finally {
            System.setErr(previous);
        }
        List<String> diagnostics = bytes.toString(StandardCharsets.UTF_8).lines()
                .filter(line -> line.startsWith("phone_subgoal model_invalid ")).toList();
        check(diagnostics.size() == 1 && diagnostics.get(0).matches("phone_subgoal model_invalid code="
                        + java.util.regex.Pattern.quote(code) + " timestampMs=[0-9]+"),
                "stderr contains one redacted diagnostic for " + code);
        check(Files.readString(TaskBroker.ROOT.toPath().resolve("phone-subgoal/last_model_reject.txt"))
                        .equals(diagnostics.get(0) + "\n"),
                "diagnostic file contains exactly the latest rejection");
    }

    private static void batchFormats() throws Exception {
        String edgeTap = tap(719, 1279);
        for (int size = 1; size <= 6; size++) {
            var actions = PhoneSubgoalModel.parsePlan(batch(Collections.nCopies(size, edgeTap).toArray(String[]::new))).actions();
            check(actions.size() == size && actions.stream().allMatch(action -> action.x() == 719 && action.y() == 1279),
                    "batch length and edge coordinates");
        }
        check(PhoneSubgoalModel.parsePlan(batch(edgeTap, SWIPE, TYPE, BACK)).actions().stream()
                .map(PhoneSubgoalModel.Action::kind).toList().equals(List.of(Kind.TAP, Kind.SWIPE, Kind.TYPE_TEXT, Kind.BACK)),
                "all four actionable kinds preserve order");
        check(PhoneSubgoalModel.parsePlan(DONE).actions().equals(List.of(singleAction(DONE)))
                && PhoneSubgoalModel.parsePlan(edgeTap).actions().equals(List.of(singleAction(edgeTap))), "legacy input is a singleton plan");
        String valid = batch(edgeTap);
        for (String invalid : List.of(batch(), batch(edgeTap, edgeTap, edgeTap, edgeTap, edgeTap, edgeTap, edgeTap),
                batch(edgeTap, DONE), batch(BLOCKED), batch(tap(720, 200)), batch(swipe(40, 50, 60, 1280)), batch(tap(-1, 200)),
                valid.replace("719", "719.1"), valid.replace("\"x\":719", "\"x\":719,\"x\":20"),
                valid.replace("\"x\":719", "\"x\":{\"nested\":719}"),
                valid.replace("\"x\":719", "\"x\":719,\"extra\":null"),
                valid.replace("\"x\":719", "\"x\":719,\"reason\":\"nested\""),
                "{\"action\":\"back\",\"actions\":[{\"action\":\"back\"}],\"reason\":\"mixed\"}",
                "{\"reason\":\"two arrays\",\"actions\":[{\"action\":\"back\"}],\"actions\":[{\"action\":\"back\"}]}",
                valid + " trailing")) {
            try {
                PhoneSubgoalModel.parsePlan(invalid);
                throw new AssertionError("invalid batch was accepted: " + invalid);
            } catch (IOException rejected) {
                check("MODEL_INVALID".equals(rejected.getMessage()), "malformed batch is rejected");
            }
        }
        cases++;
    }

    private static void settledObservation() throws Exception {
        for (int recoveredAt : new int[]{3, 4, -1}) {
            try (var fixture = new Fixture()) {
                fixture.beforeInput = () -> fixture.unsafe = true;
                fixture.beforeCapture = () -> {
                    if (fixture.frames.get() + 1 == recoveredAt) {
                        fixture.color = 6;
                        fixture.unsafe = false;
                    }
                };
                fixture.model(tap(100, 200));
                if (recoveredAt > 0) fixture.model(DONE);
                JSONObject reply = fixture.run(args());
                if (recoveredAt > 0) {
                    var result = expect(reply, "done", "GOAL_VISIBLE", 1, "dispatched", true);
                    String settledImage = "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(jpeg(152, false));
                    check(fixture.frames.get() == recoveredAt && result.getJSONObject("finalFrame").getInt("frameSequence") == recoveredAt
                            && fixture.bodies.get(1).getJSONArray("input").getJSONObject(1).getJSONArray("content")
                                    .getJSONObject(1).getString("image_url").equals(settledImage)
                            && reply.getJSONArray("contentItems").getJSONObject(1).getString("imageUrl").equals(settledImage),
                            "the newly captured settled frame is used by the model and caller");
                } else {
                    expect(reply, "needs_brain", "SURFACE_UNVERIFIED", 1, "dispatched", false);
                    check(fixture.frames.get() == 4 && fixture.bodies.size() == 1 && fixture.surfaceReads.get() == 6,
                            "two retries are bounded and unsafe images stay local");
                }
            }
        }
        try (var fixture = new Fixture()) {
            AtomicInteger captures = new AtomicInteger();
            fixture.beforeInput = () -> fixture.unsafe = true;
            fixture.beforeCapture = () -> {
                if (captures.incrementAndGet() == 3) {
                    fixture.frames.decrementAndGet();
                    fixture.unsafe = false;
                }
            };
            fixture.model(tap(100, 200), DONE);
            var result = expect(fixture.run(args()), "done", "GOAL_VISIBLE", 1, "dispatched", true);
            check(captures.get() == 4 && result.getJSONObject("finalFrame").getInt("frameSequence") == 3,
                    "a new capture request must not return the rejected animation frame again");
        }
        try (var fixture = new Fixture()) {
            fixture.beforeInput = () -> fixture.probeFailure = new IOException("AUTOMATION_CLEANUP_UNVERIFIED");
            fixture.model(tap(100, 200));
            expect(fixture.run(args()), "needs_brain", "INPUT_BUSY", 1, "dispatched", false);
            check(fixture.frames.get() == 2, "cleanup failures do not retry");
        }
        cases++;
    }

    private static void budget() throws Exception {
        for (int limit : List.of(1, 16)) {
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
                fixture.still = repeated[0].equals(SWIPE);
                fixture.model(repeated);
                int previous = repeated.length - 1;
                expect(fixture.run(args()), "blocked", "REPEATED_ACTION", previous, "dispatched", true);
                check(fixture.inputCount() == previous, "repeated candidate never sent");
            }
        }
        try (var fixture = new Fixture()) {
            fixture.model(SWIPE, swipe(125, 330, 545, 325), SWIPE, DONE);
            expect(fixture.run(args().put("timeoutMs", 60000)), "done", "GOAL_VISIBLE", 3, "dispatched", true);
            check(fixture.delivered.equals(List.of("swipe", "swipe", "swipe")), "visual progress permits consecutive same-direction swipes");
        }
        try (var fixture = new Fixture()) {
            fixture.still = true;
            fixture.model(SWIPE, swipe(120, 440, 550, 440));
            expect(fixture.run(args()), "blocked", "NO_VISUAL_PROGRESS", 2, "dispatched", true);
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
        try (var fixture = new Fixture()) {
            fixture.model(batch(SWIPE, SWIPE), DONE);
            expect(fixture.run(args()), "done", "GOAL_VISIBLE", 2, "dispatched", true);
            check(fixture.frames.get() == 2, "same-direction swipe batch progresses without intermediate frames");
        }
        for (String repeated : List.of(batch(tap(100, 200), tap(104, 207)), batch(SWIPE, swipe(550, 320, 120, 320)))) {
            try (var fixture = new Fixture()) {
                fixture.model(repeated);
                expect(fixture.run(args()), "blocked", "REPEATED_ACTION", 1, "dispatched", true);
                check(fixture.inputCount() == 1 && fixture.frames.get() == 2, "intra-batch repetition stops at the first action");
            }
        }
        PhoneSubgoalSurface.Luma plain = decode(jpeg(32, false)), local = decode(jpeg(32, true));
        check(!plain.unchanged(local), "the progress check detects local visual changes");
        cases++;
    }

    private static void handBack() throws Exception {
        String token = "Type TEXT_JSON=" + JSONObject.quote(CAPTION);
        for (String boundary : List.of("", " then confirm", ", then confirm", ". Confirm", "\nConfirm", ";", ":", "!", "?", ")", "]", "}")) {
            check(PhoneSubgoalModel.authorizedText(token + boundary, CAPTION), "common goal punctuation preserves exact text authorization");
        }
        check(!PhoneSubgoalModel.authorizedText(token + "continue", CAPTION)
                && !PhoneSubgoalModel.authorizedText(token + ", TEXT_JSON=\"second\"", CAPTION)
                && !PhoneSubgoalModel.authorizedText(token + ".", CAPTION + "!")
                && !PhoneSubgoalModel.authorizedText("TEXT_JSON=\"unterminated", "unterminated"),
                "the marker must be unique, delimited, well-formed and exact");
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

    static JSONArray rect(int left, int top, int right, int bottom) {
        return new JSONArray().put(left).put(top).put(right).put(bottom);
    }

    static JSONObject node(String id, String text, JSONArray bounds) {
        return new JSONObject().put("className", "android.view.View").put("resourceId", id)
                .put("text", text).put("hasText", true).put("contentDesc", "").put("hintText", "")
                .put("bounds", bounds).put("clickable", false).put("editable", false).put("password", false)
                .put("sensitive", false).put("labelsTruncated", false).put("enabled", true).put("focused", false)
                .put("scrollable", false).put("selected", false).put("checked", false);
    }

    private static JSONObject window(String pkg, JSONArray nodes) {
        return new JSONObject().put("windowId", 22).put("type", 1).put("layer", 0).put("packageName", pkg)
                .put("title", "Workspace").put("titleTruncated", false).put("active", true).put("focused", true)
                .put("childCount", 0).put("bounds", rect(0, 0, 720, 1280)).put("nodes", nodes);
    }

    static JSONObject scene(String pkg, boolean editable) {
        return new JSONObject().put("displayId", 7).put("windows", new JSONArray().put(window(pkg, new JSONArray()
                .put(node(pkg + ":id/workspace", "", rect(0, 0, 720, 100)).put("contentDesc", "Editor"))
                .put(node(pkg + ":id/details", "Details", rect(40, 160, 270, 250)).put("clickable", true))
                .put(node(pkg + ":id/caption", "", rect(40, 350, 300, 430)).put("editable", editable).put("focused", editable)))));
    }

    static JSONArray nodes(JSONObject scene) { return scene.getJSONArray("windows").getJSONObject(0).getJSONArray("nodes"); }

    static SurfaceProfile profile(String pkg, boolean auxiliary) {
        List<Target> targets = new ArrayList<>(List.of(
                new Target(Kind.TAP, new Selector(pkg + ":id/details", "Details", null, null), null),
                new Target(Kind.SWIPE, null, new Bounds(50, 550, 600, 850))));
        if (auxiliary) {
            targets.add(new Target(Kind.BACK, null, null));
            targets.add(new Target(Kind.TYPE_TEXT, new Selector(pkg + ":id/caption", null, null, null), null));
        }
        return new SurfaceProfile("fixture", pkg, 42, List.of(new PageRule("editor", "Workspace",
                List.of(new Selector(pkg + ":id/workspace", null, "Editor", new Bounds(0, 0, 720, 100))),
                targets, List.of(new Bounds(280, 600, 400, 700)))));
    }

    static JSONObject captionGoal() {
        return args().put("goal", "Set the caption\nTEXT_JSON=" + JSONObject.quote(CAPTION));
    }

    private static void deniesSurface(String reason, String json, String pkg, List<SurfaceProfile> profiles) throws Exception {
        try {
            match(json, 7, pkg, profiles);
            throw new AssertionError(reason + " accepted");
        } catch (IOException denied) {
            check(denied.getMessage().equals("SURFACE_UNVERIFIED"), reason + " fails closed");
        }
    }

    private static void configuredSurface() throws Exception {
        String pkg = "com.example.fixture";
        String anchor = pkg + ":id/title", button = pkg + ":id/details";
        var digest = MessageDigest.getInstance("SHA-256");
        for (var entry : List.of(
                new JSONArray().put(anchor).put(hash("List")).put(0).put(0).put(720).put(120).put(false).put(false),
                new JSONArray().put(button).put(hash("Details")).put(10).put(120).put(220).put(220).put(true).put(false))) {
            digest.update(entry.put(false).put(false).toString().getBytes(StandardCharsets.UTF_8));
        }
        String signature = Base64.getEncoder().encodeToString(digest.digest());
        JSONObject page = new JSONObject().put("name", "fixture").put("packageName", pkg)
                .put("versionCode", 42).put("anchorId", anchor).put("anchorLabel", "List")
                .put("windowSignature", signature).put("controls", new JSONArray()
                        .put(new JSONObject().put("id", button).put("label", "Details").put("action", "tap")));
        var profiles = PhoneSubgoalSurface.profiles(new JSONArray().put(page));
        JSONObject window = window(pkg, new JSONArray().put(node(anchor, "List", rect(0, 0, 720, 120)))
                .put(node(button, "Details", rect(10, 120, 220, 220)).put("clickable", true)));
        JSONObject scene = new JSONObject().put("displayId", 7).put("windows", new JSONArray().put(window));
        var safe = match(scene.toString(), 7, pkg, profiles);
        check(safe.region(singleAction(tap(100, 200))).identity().startsWith(button), "approved static window and control");
        for (String invalid : List.of("coordinate", "overlay", "disabled")) {
            try {
                if (invalid.equals("coordinate")) safe.region(singleAction(tap(350, 460)));
                if (invalid.equals("overlay")) {
                    window.put("layer", 1);
                    window.put("nodes", new JSONArray().put(node(anchor, "Different", rect(0, 0, 720, 120))));
                    match(scene.toString(), 7, pkg, profiles);
                }
                if (invalid.equals("disabled")) {
                    window.put("nodes", new JSONArray().put(node(anchor, "List", rect(0, 0, 720, 120)))
                            .put(node(button, "Details", rect(10, 120, 220, 220)).put("clickable", true).put("enabled", false)));
                    match(scene.toString(), 7, pkg, profiles);
                }
                throw new AssertionError("unsafe surface accepted: " + invalid);
            } catch (IOException denied) { check(denied.getMessage().equals("SURFACE_UNVERIFIED"), "unsafe profile proof rejected"); }
        }
        cases++;
    }

    private static void namedSurfaceRules() throws Exception {
        String pkg = "com.example.fixture";
        SurfaceProfile profile = profile(pkg, true);
        var registry = Map.of(profile.name(), profile);
        check(profiles(null, registry).isEmpty() && PhoneSubgoalModel.Config.read(null).profiles().isEmpty(),
                "profiles are disabled until explicitly selected");
        var enabled = profiles(new JSONArray().put(profile.name()), registry);
        for (JSONArray invalid : List.of(new JSONArray().put("unknown"), new JSONArray().put("fixture").put("fixture"))) {
            try {
                profiles(invalid, registry);
                throw new AssertionError("invalid names accepted");
            } catch (IOException denied) { check("SURFACE_UNVERIFIED".equals(denied.getMessage()), "named profile fails closed"); }
        }
        var safe = match(scene(pkg, true).toString(), 7, pkg, enabled);
        check(safe.page().equals("fixture/editor") && safe.window() == 22, "title, description, resource ID and bounds select a mode");
        check(safe.region(singleAction(TYPE)).nodeIndex() == 2
                && safe.region(singleAction(BACK)).kind() == Kind.BACK
                && safe.region(singleAction(swipe(60, 575, 500, 575))).kind() == Kind.SWIPE,
                "explicit actions resolve on a verified mode");
        try {
            safe.region(singleAction(swipe(60, 650, 500, 650)));
            throw new AssertionError("swipe crossed excluded area");
        } catch (IOException denied) { check("SURFACE_UNVERIFIED".equals(denied.getMessage()), "entire swipe stays outside exclusions"); }
        var moved = scene(pkg, true);
        nodes(moved).getJSONObject(1).put("bounds", rect(50, 160, 280, 250));
        try {
            verify(safe, match(moved.toString(), 7, pkg, enabled), singleAction(tap(100, 200)));
            throw new AssertionError("target movement accepted");
        } catch (IOException changed) { check("SCENE_CHANGED".equals(changed.getMessage()), "moving a target invalidates its proof"); }
        deniesSurface("malformed JSON", "{", pkg, enabled);
        deniesSurface("trailing text", scene(pkg, true) + "junk", pkg, enabled);
        deniesSurface("wrong display", scene(pkg, true).put("displayId", 0).toString(), pkg, enabled);
        deniesSurface("wrong package", scene("com.example.other", true).toString(), pkg, enabled);
        deniesSurface("unapproved profile", scene(pkg, true).toString(), pkg, List.of());
        var large = scene(pkg, true);
        for (int i = 0; i <= PhoneSubgoalSurfaceProbe.MAX_NODES; i++)
            nodes(large).put(node("", "", rect(0, 0, 10, 10)));
        deniesSurface("node or output cap", large.toString(), pkg, enabled);
        cases++;
    }

    private static void microbenchProtocol() throws Exception {
        // Non-streaming Terra response recorded by the 2026-12-03 microbench, with IDs and time scrubbed.
        String recorded = """
                {"created_at":0,"error":null,"id":"resp_fixture","incomplete_details":null,"model":"gpt-6.1-terra",
                "object":"response","output":[{"content":[{"annotations":[],"type":"output_text",
                "text":"{\\"action\\":\\"tap\\",\\"x\\":647,\\"y\\":34,\\"reason\\":\\"Tap the Export button in the top-right corner.\\"}"}],
                "id":"msg_fixture","phase":"final_answer","role":"assistant","status":"completed","type":"message"}],
                "parallel_tool_calls":true,"status":"completed","tool_choice":"auto","tools":[],
                "usage":{"input_tokens":1146,"input_tokens_details":{"cache_write_tokens":0,"cached_tokens":0},
                "output_tokens":30,"output_tokens_details":{"reasoning_tokens":0},"total_tokens":1176}}
                """;
        String delta = "event: response.output_text.delta\r\ndata: {\"type\":\"response.output_text.delta\",\"delta\":\"ignore\"}\r\n\r\n";
        String terminal = "event: response.completed\ndata: " + new JSONObject().put("type", "response.completed")
                .put("sequence_number", 34).put("safety_buffering", false).put("response", new JSONObject(recorded)) + "\n\n";
        try (var fixture = new Fixture()) {
            fixture.reply(exchange -> send(exchange, 200, new JSONObject(recorded)));
            fixture.model(DONE);
            expect(fixture.run(args()), "done", "GOAL_VISIBLE", 1, "dispatched", true);
            check(fixture.delivered.equals(List.of("tap 647,34")), "recorded Terra envelope produces the asserted tap");
            requestShape(fixture.bodies.get(0), PhoneSubgoalModel.DEFAULT_MODEL, "low", 0);

            String keepalive = ": " + "x".repeat(160 * 1024) + "\r\n";
            int eventEnd = terminal.indexOf('\n') + 1;
            fixture.reply(exchange -> sendSse(exchange, ": initial keepalive\n\n" + delta
                    + terminal.substring(0, eventEnd) + keepalive + terminal.substring(eventEnd)));
            fixture.model(DONE);
            expect(fixture.run(args()), "done", "GOAL_VISIBLE", 1, "dispatched", true);
            check(fixture.delivered.equals(List.of("tap 647,34", "tap 647,34")),
                    "SSE ignores keepalive comments inside an event and accepts a response above the old byte limit");
            fixture.reply(exchange -> sendSse(exchange, terminal.substring(eventEnd)));
            fixture.model(DONE);
            expect(fixture.run(args()), "done", "GOAL_VISIBLE", 1, "dispatched", true);

            JSONObject largeJson = envelope(DONE);
            largeJson.getJSONArray("output").getJSONObject(0).put("summary", "x".repeat(160 * 1024));
            fixture.reply(exchange -> send(exchange, 200, largeJson));
            expect(fixture.run(args()), "done", "GOAL_VISIBLE", 0, "rejected_before_input", true);

            for (String truncated : List.of(delta + "data: [DONE]\n\n",
                    delta + terminal.substring(0, terminal.length() - 1))) {
                fixture.reply(exchange -> sendSse(exchange, truncated));
                expect(fixture.run(args()), "needs_brain", "MODEL_INVALID", 0, "rejected_before_input", true);
                check(Files.readString(TaskBroker.ROOT.toPath().resolve("phone-subgoal/last_model_reject.txt"))
                        .contains("code=sse_no_completed "), "partial stream records the missing terminal event");
            }
            fixture.reply(exchange -> sendSse(exchange, ": " + "x".repeat(512 * 1024) + "\n\n"));
            expect(fixture.run(args()), "needs_brain", "MODEL_INVALID", 0, "rejected_before_input", true);
            check(Files.readString(TaskBroker.ROOT.toPath().resolve("phone-subgoal/last_model_reject.txt"))
                    .contains("code=sse_size_limit "), "oversized stream records the byte limit rejection");
            check(fixture.inputCount() == 3, "partial and oversized streams never inject input");
        }
        cases++;
    }

    private static void sendSse(HttpExchange exchange, String payload) throws IOException {
        byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private static Process probeChild() throws IOException {
        return new ProcessBuilder(System.getProperty("java.home") + "/bin/java", "-cp", System.getProperty("java.class.path"),
                PhoneSubgoalActorTest.class.getName(), "probe-loop").redirectError(ProcessBuilder.Redirect.INHERIT).start();
    }

    private static void hotProbeLifecycle() throws Exception {
        List<Process> children = new ArrayList<>();
        var probe = new PhoneSubgoalProbeSession(() -> {
            Process child = probeChild();
            children.add(child);
            return child;
        });
        try (var fixture = new Fixture(DiningBookingInput.PACKAGE, probe)) {
            fixture.allowAuxiliary = true;
            fixture.probeScene = scene(DiningBookingInput.PACKAGE, true);
            fixture.beforeInput = () -> {
                if (fixture.delivered.size() == 1)
                    check(children.size() == 1 && children.get(0).isAlive(), "initial capture and first tap reuse the warm probe");
                if (fixture.delivered.size() == 2)
                    check(children.size() == 1 && !children.get(0).isAlive()
                            && children.get(0).exitValue() == 0, "the warm probe disconnects before ACTION_SET_TEXT");
                if (fixture.delivered.size() == 3)
                    check(children.size() == 2 && children.get(1).isAlive(), "one replacement probe is reused after ACTION_SET_TEXT");
            };
            fixture.model(batch(tap(100, 200), TYPE, tap(205, 215)), DONE);
            expect(fixture.run(captionGoal().put("goal", "Type TEXT_JSON=" + JSONObject.quote(CAPTION) + ", then confirm")),
                    "done", "GOAL_VISIBLE", 3, "dispatched", true);
            check(fixture.surfaceReads.get() == 7 && children.size() == 2 && children.stream().noneMatch(Process::isAlive),
                    "the final frame and verdict reuse the replacement probe until cleanup");
            check(!PhoneTextInput.AUTOMATION_LOCK.isHeldByCurrentThread(), "actor cleanup releases probe ownership");
        }

        for (String invalid : List.of("0\n", "7", "2147483648\n", "10000000000\n")) {
            try {
                PhoneSubgoalSurfaceProbe.loop(new ByteArrayInputStream(invalid.getBytes(StandardCharsets.UTF_8)),
                        new ByteArrayOutputStream(), display -> { throw new AssertionError("invalid display reached the reader"); });
                throw new AssertionError("invalid request accepted by loop");
            } catch (IOException | NumberFormatException rejected) {
                checks++;
            }
        }

        var automation = PhoneTextInput.AUTOMATION_LOCK;
        automation.lock();
        try {
            Process hung = new ProcessBuilder("/bin/sleep", "10").start();
            try (var unresponsive = new PhoneSubgoalProbeSession(() -> hung)) {
                try {
                    unresponsive.read(7, new PhoneSubgoalDeadline(System.nanoTime(), 60));
                    throw new AssertionError("unresponsive probe returned a scene");
                } catch (TimeoutException | IOException | CancellationException rejected) {
                    check(!hung.isAlive() && automation.getHoldCount() == 1,
                            "request timeout kills the helper and drops its lock hold");
                    PhoneTextInput.requireAutomationQuiescent();
                }
            }
            Process broken = new ProcessBuilder("/usr/bin/true").start();
            try (var disconnected = new PhoneSubgoalProbeSession(() -> broken)) {
                try {
                    disconnected.read(7, new PhoneSubgoalDeadline(System.nanoTime(), 1000));
                    throw new AssertionError("a helper exiting without a complete response cannot verify a scene");
                } catch (IOException rejected) {
                    check(!broken.isAlive() && automation.getHoldCount() == 1, "unexpected EOF releases probe ownership");
                }
            }
            checkUnconfirmedProbeExit();
        } finally {
            automation.unlock();
        }
        cases++;
    }

    private static void checkUnconfirmedProbeExit() throws Exception {
        var alive = new AtomicBoolean(true);
        var killed = new AtomicBoolean();
        Process stuck = new Process() {
            @Override public OutputStream getOutputStream() { return OutputStream.nullOutputStream(); }
            @Override public InputStream getInputStream() {
                return new ByteArrayInputStream("{\"displayId\":7}\n".getBytes(StandardCharsets.UTF_8));
            }
            @Override public InputStream getErrorStream() { return InputStream.nullInputStream(); }
            @Override public int waitFor() { throw new AssertionError("wait must be bounded"); }
            @Override public boolean waitFor(long timeout, TimeUnit unit) { return !isAlive(); }
            @Override public int exitValue() { return 0; }
            @Override public boolean isAlive() { return alive.get(); }
            @Override public void destroy() { killed.set(true); }
        };
        try (var probe = new PhoneSubgoalProbeSession(() -> stuck)) {
            probe.read(7, new PhoneSubgoalDeadline(System.nanoTime(), 1000));
            Thread.currentThread().interrupt();
            try {
                probe.close();
                throw new AssertionError("unconfirmed exit released the automation gate");
            } catch (IOException cleanup) {
                check("AUTOMATION_CLEANUP_UNVERIFIED".equals(cleanup.getMessage()) && killed.get()
                        && Thread.currentThread().isInterrupted(), "cleanup tries a forced exit and preserves interruption");
            } finally {
                Thread.interrupted();
            }
            try {
                PhoneTextInput.requireAutomationQuiescent();
                throw new AssertionError("replacement helper started before previous exit");
            } catch (IOException unavailable) {
                check("AUTOMATION_CLEANUP_UNVERIFIED".equals(unavailable.getMessage()), "unconfirmed exit prevents another helper");
            }
        } finally {
            alive.set(false);
        }
        PhoneTextInput.requireAutomationQuiescent();
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 1 && args[0].equals("probe-loop")) {
            PhoneSubgoalSurfaceProbe.loop(System.in, System.out, display -> new JSONObject().put("displayId", display));
            return;
        }
        TaskBroker.ROOT = Files.createTempDirectory("subgoal-actor-").toFile();
        try {
            whiteList();
            argumentAndOutputValidation();
            actionFormatsAndDiagnostics();
            batchFormats();
            settledObservation();
            budget();
            repetitionAndProgress();
            hotProbeLifecycle();
            handBack();
            configuredSurface();
            namedSurfaceRules();
            microbenchProtocol();
        } finally { SkillUninstall.deleteTree(TaskBroker.ROOT.toPath()); }
        System.out.println("PhoneSubgoalActorTest: " + cases + " cases, " + checks + " host checks passed");
    }
}
