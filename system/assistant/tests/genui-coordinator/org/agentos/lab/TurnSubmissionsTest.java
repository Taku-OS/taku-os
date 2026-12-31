package org.agentos.lab;

import android.content.ContentResolver;
import android.content.Context;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.stream.Stream;
import kotlin.Unit;
import org.agentos.assistant.GenUiCoordinator;
import org.agentos.assistant.GenUiUnpublished;
import org.agentos.assistant.PanelRegistry;
import org.agentos.genui.GenUiToolchain;
import org.json.JSONObject;

/** The genui tool and the coordinator together: a request makes one build however often it is sent, and a stopped turn ends that very build. */
public final class TurnSubmissionsTest {
    private static final GenUiCoordinator.Caller OWNER = GenUiCoordinator.Caller.owner(0);

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private interface Step { void run() throws Exception; }

    private static final class Compiler extends ContentResolver {
        final List<String> compiled = new ArrayList<>(), cancelled = new ArrayList<>();
        volatile String failure = "";
        volatile Step meanwhile = () -> {};

        @Override public String answer(String authority, String method, String argument) {
            JSONObject request = new JSONObject(argument);
            if (method.equals("cancel")) cancelled.add(request.getString("buildId"));
            if (!method.equals("bundle")) return new JSONObject().put("ok", true).put("result", new JSONObject()).toString();
            synchronized (compiled) { compiled.add(request.getString("buildId")); }
            try {
                meanwhile.run();
            } catch (Exception failure) {
                throw new AssertionError(failure);
            }
            JSONObject manifest = GenUiToolchain.INSTANCE.stamp(new JSONObject().put("artifactKey", request.getString("artifactKey")));
            return (failure.isEmpty() ? new JSONObject().put("ok", true).put("result", manifest) : manifest.put("ok", false).put("code", failure)).toString();
        }
    }

    private static final class Phone implements AutoCloseable {
        final Path root = Files.createTempDirectory("taku-submissions");
        final Path builds = Files.createDirectories(root.resolve("nsh-genui")).resolve("builds.json");
        final Compiler compiler = new Compiler();
        /** Of its own: a turn that was stopped stays so for as long as the process lives. */
        final String thread = "t" + ++threads;
        GenUiCoordinator coordinator = start();
        private static int threads;

        Phone() throws IOException {}

        GenUiCoordinator start() { return new GenUiCoordinator(new Context(root.toFile(), compiler), (delay, work) -> Unit.INSTANCE); }

        /** Open access, as the broker reaches it. */
        JSONObject openAccess(String method, JSONObject payload) {
            try {
                return new JSONObject().put("ok", true).put("result", coordinator.call(method, new JSONObject(payload.toString()), OWNER));
            } catch (GenUiUnpublished unpublished) {
                return new JSONObject().put("ok", false).put("code", unpublished.getCode()).put("details", unpublished.getDetails());
            } catch (Exception refused) {
                return new JSONObject().put("ok", false).put("code", refused.getMessage());
            }
        }

        JSONObject submit(String turn, JSONObject arguments) throws Exception { return submit(turn, arguments, this::openAccess); }

        JSONObject submit(String turn, JSONObject arguments, PhoneGenUi.Transport transport) throws Exception {
            return new JSONObject(PhoneGenUi.execute(new JSONObject().put("threadId", thread).put("turnId", turn).put("arguments", arguments), transport).getString("text"));
        }

        void stop(String turn) { PhoneGenUi.cancelTurnBuilds(thread, turn, this::openAccess); }

        String state(String buildId) throws Exception { return coordinator.call("genui/builds/get", new JSONObject().put("buildId", buildId), OWNER).getString("state"); }

        String publish(String buildId) throws Exception { return coordinator.call("genui/builds/get", new JSONObject().put("buildId", buildId), OWNER).getJSONObject("publish").getString("status"); }

        JSONObject request(String requestId) throws IOException { return new JSONObject(Files.readString(builds)).getJSONObject("_requests").getJSONObject(requestId); }

        @Override public void close() throws Exception {
            try (Stream<Path> files = Files.walk(root)) {
                for (Path file : files.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(file);
            }
        }
    }

    private static JSONObject card(String requestId, String place, String source) {
        return new JSONObject().put("action", "submit_project").put("requestId", requestId).put("presentationRef", place).put("expectedProjectRevision", 0)
                .put("params", new JSONObject().put("n", 1)).put("project", new JSONObject().put("purpose", "plan").put("files", new JSONObject().put("App.tsx", source)));
    }

    private static String build(JSONObject answer) {
        check(answer.getBoolean("ok"), "taken: " + answer);
        return answer.getJSONObject("result").getString("buildId");
    }

    private static void sentAgainItIsTheSameBuild() throws Exception {
        try (Phone phone = new Phone()) {
            JSONObject card = card("r", "chat:t", "one");
            String built = build(phone.submit("1", card));
            JSONObject again = phone.submit("1", card);
            check(build(again).equals(built) && again.getJSONObject("result").getBoolean("replayed") && phone.compiler.compiled.equals(List.of(built)), "compiled once: " + again);
            for (JSONObject changed : List.of(card("r", "chat:t", "two"), card("r", "panel:trip", "one"), card("r", "chat:t", "one").put("params", new JSONObject().put("n", 2)),
                    card("r", "chat:t", "one").put("params", new JSONObject().put("n", "1"))))
                check(phone.submit("1", changed).getString("code").equals("IDEMPOTENCY_CONFLICT"), "another card under the same request: " + changed);
            check(phone.compiler.compiled.size() == 1, "is not compiled");
        }
    }

    private static void sentTwiceAtOnceItIsOneBuild() throws Exception {
        try (Phone phone = new Phone()) {
            CountDownLatch compiling = new CountDownLatch(1), done = new CountDownLatch(1);
            phone.compiler.meanwhile = () -> { compiling.countDown(); done.await(); };
            FutureTask<JSONObject> first = new FutureTask<>(() -> phone.submit("1", card("r", "chat:t", "one")));
            new Thread(first).start();
            compiling.await();
            JSONObject second = phone.submit("1", card("r", "chat:t", "one"));
            check(second.getJSONObject("result").getString("state").equals("compiling"), "the build under way: " + second);
            done.countDown();
            check(build(first.get()).equals(build(second)) && phone.compiler.compiled.size() == 1, "is the one both get");
        }
    }

    private static void aBuildIdThatIsTakenIsNoOtherRequest() throws Exception {
        try (Phone phone = new Phone()) {
            JSONObject submit = new JSONObject().put("presentationRef", "panel:trip").put("expectedProjectRevision", 0).put("buildId", "bld-12345678")
                    .put("project", new JSONObject().put("files", new JSONObject().put("App.tsx", "one")));
            check(build(phone.openAccess("genui/builds/submit", new JSONObject(submit.toString()).put("requestId", "a"))).equals("bld-12345678"), "the ID it asked for");
            submit.put("requestId", "b").put("presentationRef", "panel:other");
            String given = build(phone.openAccess("genui/builds/submit", submit));
            check(!given.equals("bld-12345678"), "is given to one build only");
            check(build(phone.openAccess("genui/builds/submit", submit)).equals(given) && build(phone.openAccess("genui/builds/submit", submit.put("buildId", "bld-87654321"))).equals(given),
                    "and the request finds its own, whichever ID it names");
            check(phone.compiler.compiled.size() == 2, "without another compilation");
        }
    }

    /** Hashed by an earlier version, with the build ID and with every value as text. */
    private static void anEarlierRecordIsRecognized() throws Exception {
        try (Phone phone = new Phone()) {
            JSONObject submit = new JSONObject().put("requestId", "a").put("presentationRef", "panel:trip").put("expectedProjectRevision", 0).put("buildId", "bld-12345678")
                    .put("project", new JSONObject().put("files", new JSONObject().put("App.tsx", "one")));
            phone.openAccess("genui/builds/submit", submit);
            String earlier = "{\"buildId\":\"bld-12345678\",\"expectedProjectRevision\":\"0\",\"presentationRef\":\"panel:trip\",\"project\":"
                    + JSONObject.quote("{\"files\":" + JSONObject.quote("{\"App.tsx\":\"one\"}") + "}") + ",\"requestId\":\"a\"}";
            StringBuilder hash = new StringBuilder();
            for (byte part : java.security.MessageDigest.getInstance("SHA-256").digest(earlier.getBytes())) hash.append(String.format("%02x", part));
            JSONObject stored = new JSONObject(Files.readString(phone.builds));
            stored.getJSONObject("_requests").put("a", new JSONObject().put("ownerKey", "u0").put("hash", hash.toString()).put("buildId", "bld-12345678"));
            Files.writeString(phone.builds, stored.toString());
            phone.coordinator = phone.start();
            submit.put("buildId", "bld-another1");
            check(phone.openAccess("genui/builds/submit", new JSONObject(submit.toString()).put("fallbackText", "x")).getString("code").equals("IDEMPOTENCY_CONFLICT"), "held to its content");
            check(build(phone.openAccess("genui/builds/submit", submit)).equals("bld-12345678") && phone.request("a").getString("hash").startsWith("v2:"), "found, and hashed anew");
        }
    }

    private static void aStoppedTurnEndsEveryBuildUnderWay() throws Exception {
        try (Phone phone = new Phone()) {
            CountDownLatch compiling = new CountDownLatch(3), stopped = new CountDownLatch(1);
            phone.compiler.meanwhile = () -> { compiling.countDown(); stopped.await(); };
            List<FutureTask<JSONObject>> submits = new ArrayList<>();
            for (String[] each : new String[][] {{"stopped", "a"}, {"stopped", "b"}, {"other", "c"}}) {
                FutureTask<JSONObject> submit = new FutureTask<>(() -> phone.submit(each[0], card(each[1], "panel:" + each[1], each[1])));
                submits.add(submit);
                new Thread(submit).start();
            }
            compiling.await();
            phone.stop("stopped");
            stopped.countDown();
            List<String> built = new ArrayList<>();
            for (FutureTask<JSONObject> submit : submits) built.add(build(submit.get()));
            check(phone.state(built.get(0)).equals("cancelled") && phone.state(built.get(1)).equals("cancelled") && phone.state(built.get(2)).equals("compiled"), "both of its builds, and no other turn's");
            check(phone.compiler.cancelled.size() == 2 && phone.compiler.cancelled.containsAll(built.subList(0, 2)), "the compiler is told the builds it has: " + phone.compiler.cancelled);
        }
    }

    private static void aTurnStoppedBeforeItsSubmitArrivesHasNoBuild() throws Exception {
        try (Phone phone = new Phone()) {
            JSONObject late = phone.submit("1", card("r", "chat:t", "one"), (method, payload) -> {
                phone.stop("1");
                phone.coordinator = phone.start();
                return phone.openAccess(method, payload);
            });
            check(late.getString("code").equals("BUILD_CANCELLED") && phone.compiler.compiled.isEmpty(), "refused when it does: " + late);
            check(build(phone.submit("2", card("r", "chat:t", "one"))).startsWith("bld-"), "another turn that names its request alike is not meant");
        }
    }

    /** The end of the turn is heard before the tool call that was still on its way. */
    private static void aStoppedTurnSubmitsNothingAnyMore() throws Exception {
        try (Phone phone = new Phone()) {
            phone.stop("1");
            List<String> sent = new ArrayList<>();
            JSONObject late = phone.submit("1", card("r", "chat:t", "one"), (method, payload) -> {
                sent.add(method);
                return phone.openAccess(method, payload);
            });
            check(late.getString("code").equals("BUILD_CANCELLED") && sent.isEmpty(), "not even sent: " + late);
            check(phone.submit("1", new JSONObject().put("action", "list_builds")).getBoolean("ok"), "it can still look");
            check(build(phone.submit("2", card("r", "chat:t", "one"))).startsWith("bld-"), "the next turn is another");
            for (int i = 0; i < 300; i++) phone.stop("other " + i);
            check(build(phone.submit("1", card("s", "chat:t", "two"))).startsWith("bld-"), "only the turns stopped last are remembered");
        }
    }

    private static void aStoppedTurnShowsNothingLater() throws Exception {
        try (Phone phone = new Phone()) {
            PanelRegistry.failBefore = "STORAGE_ERROR";
            JSONObject waiting = phone.submit("1", card("r", "panel:trip", "one"));
            PanelRegistry.failBefore = null;
            String built = waiting.getJSONObject("details").getString("buildId");
            check(waiting.getString("code").equals("STORAGE_ERROR") && phone.publish(built).equals("retry_wait"), "compiled, and shown later: " + waiting);
            phone.stop("1");
            check(phone.state(built).equals("compiled") && phone.publish(built).equals("cancelled"), "not any more");
        }
    }

    private static void aRetryThatIsStoppedEndsTheBuildItMade() throws Exception {
        try (Phone phone = new Phone()) {
            phone.compiler.failure = "COMPILER_BUSY";
            JSONObject card = card("r", "chat:t", "one");
            String failed = build(phone.submit("1", card));
            phone.compiler.failure = "";
            phone.compiler.meanwhile = () -> phone.stop("1");
            String retried = build(phone.submit("1", card));
            check(!retried.equals(failed) && phone.state(retried).equals("cancelled") && phone.compiler.cancelled.equals(List.of(retried)), "not the one that failed: " + phone.compiler.cancelled);

            phone.compiler.meanwhile = () -> {};
            phone.compiler.failure = "COMPILER_BUSY";
            JSONObject other = card("q", "panel:trip", "two");
            phone.submit("3", other);
            phone.compiler.failure = "";
            int compiled = phone.compiler.compiled.size();
            JSONObject late = phone.submit("3", other, (method, payload) -> {
                phone.stop("3");
                return phone.openAccess(method, payload);
            });
            check(late.getString("code").equals("BUILD_CANCELLED") && phone.compiler.compiled.size() == compiled, "nor is it made again after the turn was stopped: " + late);
        }
    }

    private static void aTurnThatEndedWellStopsNothing() throws Exception {
        try (Phone phone = new Phone()) {
            phone.compiler.meanwhile = () -> {
                PhoneGenUi.clearTurnBuilds(phone.thread, "1");
                phone.stop("1");
            };
            check(phone.state(build(phone.submit("1", card("r", "chat:t", "one")))).equals("compiled") && phone.compiler.cancelled.isEmpty(), "its build goes on");
        }
    }

    private static void onlyTheTurnThatSubmittedStopsABuild() throws Exception {
        try (Phone phone = new Phone()) {
            phone.compiler.meanwhile = () -> {
                JSONObject cancel = new JSONObject().put("submitRequestId", "r").put("threadId", phone.thread).put("turnId", "2").put("requestId", "cancel-2");
                check(phone.openAccess("genui/builds/cancel", cancel).getString("code").equals("BUILD_NOT_FOUND"), "another turn's request");
                check(phone.openAccess("genui/builds/cancel", cancel.put("buildId", "bld-any")).getString("code").equals("INVALID_ARGUMENT"), "named one way only");
            };
            String built = build(phone.submit("1", card("r", "chat:t", "one")));
            check(phone.state(built).equals("compiled"), "goes on");
            check(phone.openAccess("genui/builds/cancel", new JSONObject().put("buildId", built).put("requestId", "c")).getJSONObject("result").getString("state").equals("compiled"),
                    "a build is still named by its ID, and one that is done stays");
        }
    }

    public static void main(String[] args) throws Exception {
        sentAgainItIsTheSameBuild();
        sentTwiceAtOnceItIsOneBuild();
        aBuildIdThatIsTakenIsNoOtherRequest();
        anEarlierRecordIsRecognized();
        aStoppedTurnEndsEveryBuildUnderWay();
        aTurnStoppedBeforeItsSubmitArrivesHasNoBuild();
        aStoppedTurnSubmitsNothingAnyMore();
        aStoppedTurnShowsNothingLater();
        aRetryThatIsStoppedEndsTheBuildItMade();
        aTurnThatEndedWellStopsNothing();
        onlyTheTurnThatSubmittedStopsABuild();
        System.out.println("TurnSubmissionsTest passed");
    }
}
