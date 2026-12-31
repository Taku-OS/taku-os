package org.agentos.lab;

import android.content.ContentResolver;
import android.content.Context;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import kotlin.Unit;
import kotlin.jvm.functions.Function2;
import org.agentos.assistant.Deadline;
import org.agentos.assistant.GenUiCardComposer;
import org.agentos.assistant.GenUiCoordinator;
import org.agentos.assistant.NativeClient;
import org.agentos.assistant.NativeProviderJobs;
import org.agentos.genui.GenUiToolchain;
import org.json.JSONArray;
import org.json.JSONObject;

/** The Agent designs the body of a system service's card, within what the ledger allows it to cost. */
public final class ComposedCardsTest {
    private static final String CARD = "memory.nudge.8", REF = "feed:" + CARD, GOOD = "mount(App);";
    private static final GenUiCoordinator.Caller OWNER = GenUiCoordinator.Caller.owner(0);
    private static final JSONObject BUSY = new JSONObject().put("outcome", "waiting").put("code", "BUSY").put("retryAfterMs", 5_000);
    private static final long START = 1_800_000_000_000L, DAY = 86_400_000L, SECOND = 1_000L;

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    /** The compiler refuses a source that says so. */
    private static final class Compiler extends ContentResolver {
        String busy = "";
        final List<String> cancelled = java.util.Collections.synchronizedList(new ArrayList<>());
        String home = "{}", views = "{\"ok\":true,\"result\":{\"views\":[]}}";
        JSONObject pruned;
        int asked;
        /** When set, a compilation says it has begun and waits to go on. */
        CountDownLatch begun, goOn;
        /** Runs while a source is compiled, and while Home stores a card that is published. */
        Runnable compiling = () -> {}, publishing = () -> {};
        /** Runs while the compiler is told to cancel a build. */
        volatile Runnable cancelling = () -> {};
        int published = 4;

        @Override public String answer(String authority, String method, String argument) {
            if (method.equals("feed/projects")) return home;
            if (method.equals("view/list")) return views;
            if (method.equals("cancel")) {
                cancelling.run();
                cancelled.add(new JSONObject(argument).getString("buildId"));
            }
            if (method.equals("pruneArtifacts")) pruned = new JSONObject(argument);
            if (method.equals("feed/publish")) {
                publishing.run();
                return new JSONObject().put("ok", true).put("result", new JSONObject().put("publication", "e:" + ++published)).toString();
            }
            if (!method.equals("bundle")) return new JSONObject().put("ok", true).put("result", new JSONObject()).toString();
            asked++;
            compiling.run();
            if (begun != null) {
                begun.countDown();
                try {
                    goOn.await();
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
            }
            String code = busy.isEmpty() ? argument.contains("BROKEN") ? "COMPILE_FAILED" : "" : busy;
            if (!code.isEmpty()) return GenUiToolchain.INSTANCE.stamp(new JSONObject().put("ok", false).put("code", code).put("message", "line 3: BROKEN")).toString();
            return new JSONObject().put("ok", true).put("result", GenUiToolchain.INSTANCE.stamp(
                    new JSONObject().put("artifactKey", new JSONObject(argument).getString("artifactKey")))).toString();
        }
    }

    /** The one build the compiler was told to cancel, which nobody waits for. */
    private static String cancelled(Compiler compiler) throws InterruptedException {
        for (int tries = 0; compiler.cancelled.isEmpty() && tries < 5_000; tries++) Thread.sleep(1);
        check(compiler.cancelled.size() == 1, "one is cancelled: " + compiler.cancelled);
        return compiler.cancelled.get(0);
    }

    private static final class Phone implements AutoCloseable {
        final Path root = Files.createTempDirectory("taku-composed-cards");
        final Compiler compiler = new Compiler();
        final ArrayDeque<String> answers = new ArrayDeque<>();
        final List<JSONObject> prompts = new ArrayList<>();
        String account = "one";
        long now = START;
        /** Milliseconds of the clock that designs are timed with. */
        long elapsed;
        /** What the designers of this process have yet to do; a test says when they do it. */
        ArrayDeque<Runnable> designs;
        /** Works at once, on threads of its own. */
        boolean working;
        Function2<JSONObject, Deadline, JSONObject> model = (request, deadline) -> new JSONObject().put("text", answers.isEmpty() ? answer(GOOD + "// " + prompts.size()) : answers.remove()).put("model", "test");
        GenUiCoordinator coordinator = start();
        private int receipts;

        Phone(String... answers) throws IOException { this.answers.addAll(List.of(answers)); }

        GenUiCoordinator start() {
            ArrayDeque<Runnable> designs = this.designs = new ArrayDeque<>();
            return new GenUiCoordinator(new Context(root.toFile(), compiler), (delay, work) -> Unit.INSTANCE, (request, deadline) -> {
                prompts.add(request);
                return model.invoke(request, deadline);
            }, () -> account, () -> now, root.toFile(), working ? new NativeProviderJobs("test-designer", 2, 1) : new NativeProviderJobs(designs::add, 2, 1), () -> elapsed * 1_000_000L);
        }

        JSONObject poll(JSONObject request) throws Exception { return poll(request, OWNER); }

        JSONObject poll(JSONObject request, GenUiCoordinator.Caller caller) throws Exception { return coordinator.call("genui/cards/compose", request, caller); }

        void work() { while (!designs.isEmpty()) designs.remove().run(); }

        /** Asks, lets the designer work, and asks again. */
        JSONObject compose(JSONObject request) throws Exception {
            JSONObject answer = poll(request);
            if (designs.isEmpty()) return answer;
            check(answer.similar(BUSY), "nobody waits for a designer: " + answer);
            work();
            return poll(request);
        }

        /** Asks once, lets the designer work, and says how the design stands then. */
        String step(JSONObject request) throws Exception {
            check(poll(request).similar(BUSY) && designs.size() == 1, "handed over");
            work();
            JSONObject design = design();
            return design.getString("state") + " " + design.optString("lastCode");
        }

        JSONObject ledger() throws IOException { return new JSONObject(Files.readString(root.resolve("nsh-genui/designs.json"))); }

        /** The only design there is. */
        JSONObject design() throws IOException {
            JSONObject designs = ledger().getJSONObject("designs");
            check(designs.length() == 1, "one design: " + designs);
            return designs.getJSONObject(designs.keys().next());
        }

        String outcome(JSONObject request) throws Exception {
            JSONObject answer = compose(request);
            return answer.getString("outcome") + " " + answer.optString("code");
        }

        String refusal(JSONObject request) throws Exception {
            try {
                return "composed " + compose(request);
            } catch (IOException refused) {
                return refused.getMessage();
            }
        }

        /** A project of the caller's own, published on the card right away; answered like a composed one. */
        JSONObject publish(String source) throws Exception {
            JSONObject built = coordinator.call("genui/builds/submit", new JSONObject().put("requestId", "r-" + source).put("presentationRef", REF)
                    .put("expectedProjectRevision", view().getLong("projectRevision")).put("project", new JSONObject().put("projectId", "own").put("files", new JSONObject().put("App.tsx", source))), OWNER);
            check(built.getString("state").equals("compiled") && built.getString("feedCardId").equals(CARD), "published: " + built);
            return new JSONObject().put("project", built).put("publication", "e:" + compiler.published).put("accountGeneration", 0);
        }

        JSONObject view() throws Exception { return coordinator.call("genui/views/get", new JSONObject().put("presentationRef", REF), OWNER); }

        JSONObject settle(JSONObject composed, String outcome) throws Exception { return settle(composed, composed.getString("publication"), outcome); }

        JSONObject settle(JSONObject composed, String publication, String outcome) throws Exception {
            return coordinator.call("genui/views/settle", new JSONObject(composed.getJSONObject("project").toString()).put("receiptId", "r" + ++receipts)
                    .put("publication", publication).put("accountGeneration", composed.getLong("accountGeneration")).put("outcome", outcome).put("code", "RUNTIME_ERROR").put("message", "PRIVATE"), OWNER);
        }

        @Override public void close() throws Exception {
            try (Stream<Path> files = Files.walk(root)) {
                for (Path file : files.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(file);
            }
        }
    }

    private static JSONObject request() { return request(CARD, "e:1"); }

    private static JSONObject request(String card, String publication) {
        return new JSONObject().put("cardId", card).put("publication", publication).put("design", "fp-1").put("brief", "A reminder about a new message.")
                .put("data", new JSONObject().put("sender", "text").put("say", "text"));
    }

    private static String answer(String source) {
        return new JSONObject().put("project", new JSONObject().put("purpose", "Message").put("files", new JSONObject().put("App.tsx", source))).toString();
    }

    private static String key(JSONObject composed) { return composed.getJSONObject("project").getString("artifactKey"); }

    private static void aDesignIsMadeOnceForACard() throws Exception {
        try (Phone phone = new Phone(answer(GOOD))) {
            JSONObject made = phone.compose(request()), asked = phone.prompts.get(0), project = made.getJSONObject("project");
            check(asked.getString("op").equals("ui") && asked.getString("catalogVersion").equals("taku-nsh-1"), "the Broker adds the authoring rules for this catalog");
            check(asked.getString("prompt").contains("A reminder about a new message.") && asked.getString("prompt").contains("sender"), "the purpose and the shape: " + asked);
            check(asked.getString("instructions").contains("draw no button"), "the buttons are Home's");
            check(made.getString("outcome").equals("compiled") && project.getString("presentationRef").equals(REF) && project.getString("buildId").startsWith("bld-"), "compiled and named: " + made);
            check(phone.view().getString("artifactKey").isEmpty(), "nothing is bound before Home shows it");

            phone.coordinator = phone.start();
            check(phone.compose(request(CARD, "e:2")).getJSONObject("project").similar(project) && phone.prompts.size() == 1 && phone.compiler.asked == 1,
                    "asked again after a restart and for new data, the same build and no work");
            phone.compose(request().put("brief", "Another purpose.").put("design", "fp-2"));
            check(phone.prompts.size() == 2, "another design is another project");
        }
    }

    private static void aBusyCompilerCostsOneModelCall() throws Exception {
        try (Phone phone = new Phone(answer(GOOD))) {
            phone.compiler.busy = "COMPILER_BUSY";
            JSONObject waiting = phone.compose(request());
            check(waiting.getString("outcome").equals("waiting") && waiting.getLong("retryAfterMs") == 2 * SECOND && phone.prompts.size() == 1, "compiled again later: " + waiting);
            check(phone.compose(request()).getString("outcome").equals("waiting") && phone.compiler.asked == 1, "not before it is due");
            for (int i = 0; i < 9; i++) {
                phone.now += 300 * SECOND;
                phone.compose(request());
            }
            check(phone.compiler.asked == 6 && phone.prompts.size() == 1, "five retries, then it rests: " + phone.compiler.asked);
            phone.compose(request(CARD, "e:2"));
            check(phone.compiler.asked == 7, "a new publication starts another round");
            phone.compiler.busy = "";
            phone.coordinator = phone.start();
            check(phone.compose(request(CARD, "e:2")).getString("outcome").equals("compiled") && phone.prompts.size() == 1, "and so does a restart, from the source that was kept");
        }
    }

    private static void aBadDesignEndsAfterThreeCalls() throws Exception {
        try (Phone phone = new Phone(answer("BROKEN"), "no JSON at all", answer("BROKEN 3"), answer(GOOD))) {
            check(phone.step(request()).equals("ASKABLE COMPILE_FAILED") && phone.prompts.size() == 1, "one call for one request");
            check(phone.step(request()).equals("ASKABLE INVALID_MODEL_OUTPUT") && phone.prompts.get(1).getString("instructions").contains("line 3: BROKEN"), "the compiler's words go back to the model");
            check(phone.outcome(request()).equals("exhausted COMPILE_FAILED"), "the third was the last");
            phone.now += 8 * DAY;
            phone.coordinator = phone.start();
            check(phone.outcome(request(CARD, "e:9")).equals("exhausted COMPILE_FAILED") && phone.prompts.size() == 3, "also after a restart, days later and for new data");
        }
        try (Phone phone = new Phone()) {
            for (int i = 1; i <= 3; i++) {
                JSONObject made = phone.compose(request());
                check(phone.settle(made, "adopted").getString("state").equals("applied") && phone.view().getString("artifactKey").equals(key(made)), "bound once Home shows it");
                check(phone.settle(made, "refused").isNull("project"), "nothing to go back to");
                check(phone.view().getString("artifactKey").isEmpty() && !phone.view().getJSONObject("refused").has("message"), "nothing is bound, and the script's words are not kept");
            }
            check(phone.outcome(request()).startsWith("exhausted") && phone.prompts.size() == 3, "a design that never draws ends too");
        }
    }

    private static void callsAreBoundedForACardAndForThePhone() throws Exception {
        try (Phone phone = new Phone()) {
            for (int i = 0; i < 6; i++) check(phone.outcome(request().put("brief", "Design " + i)).startsWith("compiled"), "call " + i);
            JSONObject seventh = phone.compose(request().put("brief", "Design 6"));
            check(seventh.getString("code").equals("DESIGN_BUDGET_SPENT") && seventh.getLong("retryAfterMs") > 0 && phone.prompts.size() == 6, "six a day for one card: " + seventh);
            for (int i = 0; i < 24; i++) check(phone.outcome(request("other." + i, "e:1")).startsWith("compiled"), "other card " + i);
            phone.coordinator = phone.start();
            check(phone.outcome(request("other.24", "e:1")).equals("waiting DESIGN_BUDGET_SPENT") && phone.prompts.size() == 30, "thirty a day for the phone, also across a restart");
            phone.now += DAY + 1;
            check(phone.outcome(request("other.24", "e:1")).startsWith("compiled"), "and again the next day");
        }
    }

    private static void onlyAnUnsentRequestIsFree() throws Exception {
        try (Phone phone = new Phone()) {
            Function2<JSONObject, Deadline, JSONObject> working = phone.model;
            phone.model = GenUiCardComposer.Companion::askBroker;
            NativeClient.broker = (request, deadline, beforeWrite) -> sneak(new IOException("connect refused"));
            for (int i = 0; i < 5; i++) {
                check(phone.outcome(request()).equals("waiting RUNTIME_UNAVAILABLE"), "no Broker");
                phone.now += 1_800 * SECOND;
            }
            NativeClient.broker = (request, deadline, beforeWrite) -> {
                beforeWrite.check();
                return sneak(new NativeClient.Failure("UI_RATE_LIMITED", "busy", false));
            };
            check(phone.outcome(request()).equals("waiting UI_RATE_LIMITED"), "the Broker says it was not sent");
            phone.now += 1_800 * SECOND;
            NativeClient.broker = (request, deadline, beforeWrite) -> {
                beforeWrite.check();
                return sneak(new java.net.SocketTimeoutException());
            };
            for (int i = 0; i < 2; i++) {
                check(phone.outcome(request()).equals("waiting MODEL_UNAVAILABLE"), "an answer that never came is paid for");
                phone.now += 1_800 * SECOND;
            }
            phone.model = working;
            check(phone.outcome(request()).startsWith("compiled"), "the third call is still there");
        }
        try (Phone phone = new Phone()) {
            phone.model = (request, deadline) -> {
                phone.coordinator = phone.start();
                return sneak(new AssertionError("the process ends"));
            };
            for (int i = 0; i < 3; i++) {
                try {
                    phone.compose(request());
                } catch (AssertionError ended) {
                    check(ended.getMessage().equals("the process ends"), ended.toString());
                }
            }
            check(phone.outcome(request()).equals("exhausted INTERRUPTED"), "a call cut short by a restart is counted");
        }
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> JSONObject sneak(Throwable failure) throws T { throw (T) failure; }

    private static void aLateDesignChangesNothing() throws Exception {
        try (Phone phone = new Phone()) {
            Function2<JSONObject, Deadline, JSONObject> working = phone.model;
            phone.model = (request, deadline) -> {
                phone.account = "two";
                return working.invoke(request, deadline);
            };
            check(phone.step(request()).equals("ASKABLE ACCOUNT_CHANGED") && phone.compiler.asked == 0, "an answer for another account is dropped, unused");
            phone.model = working;
            JSONObject old = phone.compose(request());
            check(phone.settle(old, "drawn").getString("state").equals("retry"), "a first frame that overtakes the adoption is asked for again");
            JSONObject other = phone.compose(request(CARD, "e:2").put("brief", "Another purpose.").put("design", "fp-2"));
            check(phone.settle(other, "adopted").getString("state").equals("applied") && phone.view().getString("publication").equals("e:2"), "the one Home shows");
            check(phone.settle(other, "e:1", "drawn").getString("state").equals("superseded") && !phone.view().getBoolean("confirmed"), "the frame of an earlier publication is not this one's");
            check(phone.settle(other, "drawn").getBoolean("confirmed"), "its own is");
            check(phone.settle(other, "e:3", "adopted").getBoolean("confirmed") && phone.view().getString("publication").equals("e:3"), "new data for a body that has drawn");
            phone.account = "one";
            check(phone.settle(old, "adopted").getString("state").equals("superseded") && phone.view().getString("artifactKey").equals(key(other)), "nothing of another account is adopted");
        }
    }

    private static void aLateAdoptionDoesNotReplaceWhatWasPublishedSince() throws Exception {
        try (Phone phone = new Phone()) {
            JSONObject designed = phone.compose(request(CARD, "e:4"));
            String[] meanwhile = new String[1];
            phone.compiler.publishing = () -> {
                try {
                    meanwhile[0] = phone.settle(designed, "adopted").getString("state");
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
            };
            JSONObject own = phone.publish("mount(Own);");
            check(meanwhile[0].equals("retry"), "nothing is decided before Home has named the publication: " + meanwhile[0]);
            check(phone.settle(designed, "adopted").getString("state").equals("superseded") && phone.view().getString("artifactKey").equals(key(own)), "the card that was published later stays bound");
            check(phone.settle(designed, "drawn").getString("state").equals("superseded"), "and the frame of the one before it holds nothing up");
            JSONObject drawn = phone.settle(own, "drawn");
            check(drawn.getString("state").equals("applied") && drawn.getBoolean("confirmed") && phone.view().getBoolean("confirmed"), "its own first frame counts: " + drawn);
            check(phone.settle(designed, "e:10", "adopted").getString("state").equals("applied") && phone.view().getString("artifactKey").equals(key(designed)), "ten comes after five");
        }
        try (Phone phone = new Phone()) {
            JSONObject designed = phone.compose(request(CARD, "e:4")), own = phone.publish("mount(Own);");
            phone.settle(own, "refused");
            phone.coordinator = phone.start();
            check(phone.settle(designed, "adopted").getString("state").equals("superseded") && phone.view().getString("artifactKey").isEmpty(), "also when the later one has been refused by then");
        }
    }

    private static void newDataThatEndsADesignHasItMadeAgain() throws Exception {
        try (Phone phone = new Phone()) {
            JSONObject made = phone.compose(request());
            phone.settle(made, "adopted");
            phone.settle(made, "drawn");
            JSONObject again = phone.compose(request(CARD, "e:2"));
            check(key(again).equals(key(made)) && phone.settle(again, "adopted").getBoolean("confirmed"), "the design is used for the new data");
            JSONObject refused = phone.settle(again, "refused");
            check(refused.getString("state").equals("applied") && refused.isNull("project") && phone.view().getString("artifactKey").isEmpty(), "that it drew with other data does not help: " + refused);
            JSONObject corrected = phone.compose(request(CARD, "e:2"));
            check(!key(corrected).equals(key(made)) && phone.prompts.size() == 2 && phone.prompts.get(1).getString("instructions").contains("ended before it drew"), "it is designed again, knowing why");
            for (int i = 0; i < 2; i++) {
                corrected = phone.compose(request(CARD, "e:2"));
                phone.settle(corrected, "adopted");
                phone.settle(corrected, "refused");
            }
            check(phone.outcome(request(CARD, "e:2")).startsWith("exhausted") && phone.prompts.size() == 3, "and that ends");
        }
        try (Phone phone = new Phone()) {
            JSONObject made = phone.compose(request());
            phone.settle(made, "adopted");
            phone.settle(made, "drawn");
            check(phone.settle(made, "refused").getBoolean("confirmed"), "an error after the first frame of the same publication takes nothing away");
        }
    }

    private static void aDesignIsAnsweredUnderTheNameItWasAskedBy() throws Exception {
        try (Phone phone = new Phone()) {
            phone.compose(request());
            JSONObject again = phone.compose(request().put("brief", "\n A reminder about a new message. \n").put("design", "fp-2"));
            check(phone.prompts.size() == 1 && again.getJSONObject("project").getString("design").equals("fp-2"), "white space makes no other design: " + again);
        }
    }

    private static void anAccountSwitchedDuringACompilationLeavesNothingRunning() throws Exception {
        for (String next : List.of("two", "one")) {
            try (Phone phone = new Phone()) {
                phone.compiler.compiling = () -> phone.account = "two";
                check(phone.step(request()).equals("SOURCE_READY ACCOUNT_CHANGED"), "said plainly");
                phone.compiler.compiling = () -> {};
                phone.account = next;
                JSONObject made = phone.compose(request());
                check(made.getString("outcome").equals("compiled") && phone.prompts.size() == 1, "nothing is left busy for " + next + ": " + made);
                check(phone.settle(made, "adopted").getString("state").equals("applied"), "and it can be adopted");
            }
        }
    }

    private static void aStepThatEndsWithoutAWordIsOver() throws Exception {
        try (Phone phone = new Phone()) {
            Function2<JSONObject, Deadline, JSONObject> working = phone.model;
            phone.model = (request, deadline) -> sneak(new AssertionError("lost"));
            try {
                phone.compose(request());
                throw new IllegalStateException("composed");
            } catch (AssertionError lost) {
                check(lost.getMessage().equals("lost"), lost.toString());
            }
            phone.model = working;
            phone.now += 10 * SECOND;
            phone.compiler.compiling = () -> { throw new AssertionError("lost"); };
            try {
                phone.compose(request());
                throw new IllegalStateException("composed");
            } catch (AssertionError lost) {
                check(lost.getMessage().equals("lost"), lost.toString());
            }
            phone.compiler.compiling = () -> {};
            check(phone.outcome(request()).startsWith("compiled") && phone.prompts.size() == 2, "neither call stays busy");
        }
        try (Phone phone = new Phone()) {
            // The ledger cannot be written: where its next version goes there is a directory.
            Path blocked = phone.root.resolve("nsh-genui/designs.json.tmp");
            phone.compose(request("other", "e:1"));
            Files.createDirectories(blocked);
            check(phone.refusal(request()).contains("designs.json.tmp") && phone.prompts.size() == 1, "a call that was not written down is not made");
            Files.delete(blocked);
            phone.now += 10 * SECOND;
            for (int i = 0; i < 3; i++) {
                JSONObject made = phone.compose(request());
                check(made.getString("outcome").equals("compiled"), "nor counted: " + made);
                phone.settle(made, "adopted");
                phone.settle(made, "refused");
            }
        }
    }

    private static void buildsOfOneProjectAtOnceKeepTheirOwnSources() throws Exception {
        try (Phone phone = new Phone()) {
            phone.compiler.begun = new CountDownLatch(2);
            phone.compiler.goOn = new CountDownLatch(1);
            JSONObject[] built = new JSONObject[2];
            Thread[] submits = new Thread[2];
            for (int i = 0; i < 2; i++) {
                int n = i;
                submits[n] = new Thread(() -> {
                    try {
                        built[n] = phone.coordinator.call("genui/builds/submit", new JSONObject().put("requestId", "r" + n).put("presentationRef", "chat:t:" + n).put("expectedProjectRevision", 0)
                                .put("project", new JSONObject().put("projectId", "plan").put("files", new JSONObject().put("App.tsx", "mount(Plan" + n + ");"))), OWNER);
                    } catch (Exception e) {
                        throw new AssertionError(e);
                    }
                });
                submits[n].start();
            }
            phone.compiler.begun.await();
            String refused = "";
            try {
                phone.compiler.begun = null;
                JSONObject taken = phone.coordinator.call("genui/builds/submit", new JSONObject().put("requestId", "r9").put("presentationRef", "chat:u:9").put("expectedProjectRevision", 0).put("skipAutoPublish", true)
                        .put("project", new JSONObject().put("projectId", "plan").put("files", new JSONObject().put("App.tsx", "mount(Other);"))), new GenUiCoordinator.Caller("u10", 1_000_000));
                refused = taken.getString("projectId");
            } finally {
                phone.compiler.goOn.countDown();
            }
            check(refused.startsWith("proj-"), "another owner does not join a project that is still being made: " + refused);
            for (Thread submit : submits) submit.join();
            check(java.util.Set.of(built[0].getLong("projectRevision"), built[1].getLong("projectRevision")).equals(java.util.Set.of(1L, 2L)), "a revision each: " + built[0] + built[1]);
            JSONObject stored = new JSONObject(Files.readString(phone.root.resolve("nsh-genui/projects.json")));
            for (int n = 0; n < 2; n++) {
                JSONObject project = stored.getJSONObject("plan@" + built[n].getLong("projectRevision"));
                check(project.getJSONObject("files").getString("App.tsx").equals("mount(Plan" + n + ");") && project.getString("artifactKey").equals(built[n].getString("artifactKey")), "and its own source and bundle: " + project);
            }
        }
    }

    /** While a design waits for a busy compiler, another source of its project takes the revision it was to have. */
    private static void aDesignCompiledAgainLeavesARevisionTakenMeanwhile() throws Exception {
        for (boolean stillCompiling : new boolean[] {false, true}) {
            try (Phone phone = new Phone(answer(GOOD))) {
                phone.compiler.busy = "COMPILER_BUSY";
                check(phone.outcome(request()).equals("waiting COMPILER_BUSY"), "the design is written but not compiled");
                String projectId = phone.coordinator.call("genui/builds/list", new JSONObject().put("presentationRef", REF), OWNER).getJSONArray("builds").getJSONObject(0).getString("projectId");
                phone.compiler.busy = "";
                phone.now += 300 * SECOND;
                JSONObject[] designed = new JSONObject[1];
                Runnable again = () -> {
                    phone.compiler.compiling = () -> {};
                    try {
                        designed[0] = phone.compose(request());
                    } catch (Exception e) {
                        throw new AssertionError(e);
                    }
                };
                if (stillCompiling) phone.compiler.compiling = again;
                JSONObject other = phone.coordinator.call("genui/builds/submit", new JSONObject().put("requestId", "r1").put("presentationRef", "chat:t:a").put("expectedProjectRevision", 0)
                        .put("project", new JSONObject().put("projectId", projectId).put("files", new JSONObject().put("App.tsx", "mount(Other);"))), OWNER);
                if (!stillCompiling) again.run();
                check(designed[0].getString("outcome").equals("compiled") && phone.prompts.size() == 1, "compiled from the source that was kept: " + designed[0]);
                JSONObject design = designed[0].getJSONObject("project");
                check(other.getLong("projectRevision") == 1 && design.getString("projectId").equals(projectId) && design.getLong("projectRevision") == 2, "a revision each: " + other + design);
                JSONObject stored = new JSONObject(Files.readString(phone.root.resolve("nsh-genui/projects.json")));
                check(stored.getJSONObject(projectId + "@1").getJSONObject("files").getString("App.tsx").equals("mount(Other);")
                        && stored.getJSONObject(projectId + "@2").getJSONObject("files").getString("App.tsx").equals(GOOD), "and both sources are kept: " + stored);
            }
        }
    }

    private static void aStableVersionServesOnlyItsOwnDesign() throws Exception {
        try (Phone phone = new Phone()) {
            JSONObject good = phone.compose(request());
            phone.settle(good, "adopted");
            phone.settle(good, "drawn");
            JSONObject other = phone.compose(request(CARD, "e:2").put("brief", "Another purpose.").put("design", "fp-2"));
            phone.settle(other, "adopted");
            JSONObject answer = phone.settle(other, "refused");
            check(answer.isNull("project") && phone.view().getString("artifactKey").isEmpty(), "the body of another design does not fit this card's data: " + answer);
            check(phone.compose(request(CARD, "e:2").put("brief", "Another purpose.").put("design", "fp-2")).getString("outcome").equals("compiled") && phone.prompts.size() == 3, "it is designed again");
        }
    }

    private static void tidyingSparesABuildUnderWay() throws Exception {
        try (Phone phone = new Phone()) {
            JSONObject project = new JSONObject().put("projectId", "plan").put("files", new JSONObject().put("App.tsx", GOOD)).put("purpose", "Plan");
            JSONObject submit = new JSONObject().put("requestId", "r1").put("presentationRef", "chat:t:a").put("expectedProjectRevision", 0).put("project", project);
            JSONObject built = phone.coordinator.call("genui/builds/submit", submit, OWNER);
            Files.writeString(phone.root.resolve("nsh-genui/bindings.json"), "{}");
            phone.now += 30 * DAY;
            phone.coordinator = phone.start();
            phone.compiler.home = "{\"ok\":true,\"result\":{\"cardIds\":[],\"projects\":[],\"eventCursor\":\"e:1\"}}";
            phone.compiler.begun = new CountDownLatch(1);
            phone.compiler.goOn = new CountDownLatch(1);
            JSONObject[] out = new JSONObject[1];
            Thread reuse = new Thread(() -> {
                try {
                    out[0] = phone.coordinator.call("genui/builds/submit", new JSONObject().put("requestId", "r2").put("presentationRef", "chat:t:b").put("expectedProjectRevision", 0)
                            .put("project", new JSONObject().put("projectId", "plan").put("projectRevision", 1)), OWNER);
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
            });
            reuse.start();
            phone.compiler.begun.await();
            // Only the lease names it by now: the build's own record is as old as the clock makes it.
            for (int days = 30; days <= 31; days++) phone.coordinator.tidy(phone.now + days * DAY);
            check(phone.compiler.pruned.getJSONArray("keepKeys").toList().contains(built.getString("artifactKey")), "the bundle being compiled stays: " + phone.compiler.pruned);
            check(new JSONObject(Files.readString(phone.root.resolve("nsh-genui/projects.json"))).has("plan@1"), "and so does its source");
            phone.compiler.goOn.countDown();
            reuse.join();
            check(out[0].getString("state").equals("compiled"), "" + out[0]);
            phone.compiler.begun = null;
            JSONObject stored = new JSONObject(Files.readString(phone.root.resolve("nsh-genui/projects.json"))).getJSONObject("plan@1");
            check(stored.getLong("lastUsedAt") == phone.now && stored.getJSONObject("files").has("App.tsx"), "used today: " + stored);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, java.util.concurrent.TimeUnit.SECONDS)) throw new AssertionError("nobody came");
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    private static void aSlowModelHoldsNobodyUp() throws Exception {
        try (Phone phone = new Phone()) {
            phone.working = true;
            phone.coordinator = phone.start();
            CountDownLatch asked = new CountDownLatch(1), answers = new CountDownLatch(1);
            Function2<JSONObject, Deadline, JSONObject> working = phone.model;
            phone.model = (request, deadline) -> {
                asked.countDown();
                await(answers);
                return working.invoke(request, deadline);
            };
            check(phone.poll(request()).similar(BUSY), "answered while the model has not");
            await(asked);
            check(phone.coordinator.call("genui/builds/list", new JSONObject(), OWNER).getInt("totalCount") == 0, "another call is answered before the model is");
            for (int i = 0; i < 5; i++) check(phone.poll(request()).similar(BUSY), "and so is every question for the same design");
            check(phone.poll(request("other", "e:1")).similar(BUSY) && phone.ledger().getJSONArray("calls").length() == 1, "one design at a time for one caller, and the next is not charged");
            answers.countDown();
            JSONObject made = phone.poll(request());
            for (long end = System.nanoTime() + 10_000_000_000L; made.similar(BUSY) && System.nanoTime() < end; made = phone.poll(request())) Thread.sleep(2);
            check(made.getString("outcome").equals("compiled") && phone.prompts.size() == 1 && phone.compiler.asked == 1, "one call and one compilation for all of them: " + made);
        }
    }

    private static void designersThatAreTakenCostNothing() throws Exception {
        try (Phone phone = new Phone()) {
            GenUiCoordinator.Caller second = GenUiCoordinator.Caller.owner(2), third = GenUiCoordinator.Caller.owner(3);
            check(phone.poll(request("a", "e:1")).similar(BUSY) && phone.designs.size() == 1, "taken");
            check(phone.poll(request("b", "e:1")).similar(BUSY) && phone.designs.size() == 1, "one for each caller");
            check(phone.poll(request("a", "e:1"), second).similar(BUSY) && phone.designs.size() == 1, "one for each design, whoever asks");
            check(phone.poll(request("b", "e:1"), second).similar(BUSY) && phone.designs.size() == 2, "another caller has its own");
            check(phone.poll(request("c", "e:1"), third).similar(BUSY) && phone.designs.size() == 2, "two for the phone");
            check(phone.ledger().getJSONArray("calls").length() == 2, "only what was handed over is counted: " + phone.ledger());
            phone.work();
            check(phone.prompts.size() == 2 && phone.poll(request("c", "e:1"), third).similar(BUSY) && phone.designs.size() == 1, "and free again at once, without a wait");
            phone.work();
            for (String card : List.of("a", "b", "c")) check(phone.poll(request(card, "e:1")).getString("outcome").equals("compiled"), card);
            check(phone.prompts.size() == 3, "three designs, three calls");
        }
        try (Phone phone = new Phone(answer(GOOD))) {
            phone.compiler.busy = "COMPILER_BUSY";
            phone.compose(request());
            phone.now += 300 * SECOND;
            check(phone.poll(request("other", "e:1")).similar(BUSY) && phone.poll(request()).similar(BUSY) && phone.designs.size() == 1, "a source waits for a designer too");
            phone.compiler.busy = "";
            phone.work();
            check(phone.compose(request()).getString("outcome").equals("compiled") && phone.compiler.asked == 3 && phone.prompts.size() == 2, "and loses nothing by it");
        }
    }

    private static void aDesignIsOverInTime() throws Exception {
        try (Phone phone = new Phone()) {
            int[] left = new int[2];
            Function2<JSONObject, Deadline, JSONObject> working = phone.model;
            phone.model = (request, deadline) -> {
                left[left[0] == 0 ? 0 : 1] = deadline.remainingMs();
                phone.elapsed += 44_000;
                return working.invoke(request, deadline);
            };
            phone.compiler.compiling = () -> phone.elapsed += 30_001;
            check(phone.step(request()).equals("SOURCE_READY COMPILER_TIMEOUT") && left[0] == 45_000, "the model has 45 seconds and the compiler 30");
            JSONObject build = phone.coordinator.call("genui/builds/list", new JSONObject().put("presentationRef", REF), OWNER).getJSONArray("builds").getJSONObject(0);
            check(cancelled(phone.compiler).equals(build.getString("buildId")) && build.getString("state").equals("failed")
                    && build.getJSONObject("diagnostics").getString("code").equals("COMPILER_TIMEOUT"), "the build is cancelled by its name, and what came too late is not used: " + build);
            check(phone.poll(request()).getLong("retryAfterMs") == 2 * SECOND, "tried again after a while");
            phone.now += 2 * SECOND;
            phone.compiler.compiling = () -> {};
            check(phone.compose(request()).getString("outcome").equals("compiled") && phone.prompts.size() == 1, "from the source there is");

            phone.poll(request().put("brief", "Another purpose."));
            phone.elapsed += 74_000;
            phone.work();
            check(left[1] == 1_000 && phone.compiler.asked == 2, "time spent waiting for a designer counts, and nothing is begun after it: " + left[1]);
        }
        try (Phone phone = new Phone(answer(GOOD))) {
            phone.compiler.busy = "COMPILER_BUSY";
            phone.compose(request());
            phone.compiler.busy = "";
            phone.now += 2 * SECOND;
            CountDownLatch goOn = new CountDownLatch(1), ended = new CountDownLatch(1);
            phone.compiler.compiling = () -> {
                await(goOn);
                ended.countDown();
            };
            check(phone.poll(request()).similar(BUSY), "handed over");
            phone.elapsed += 74_900;
            phone.work();
            check(phone.design().getString("lastCode").equals("COMPILER_TIMEOUT") && !cancelled(phone.compiler).isEmpty(), "a compiler that does not answer is left behind");
            goOn.countDown();
            await(ended);
            phone.compiler.compiling = () -> {};
            check(phone.poll(request()).getString("outcome").equals("waiting"), "and changes nothing when it does");
            phone.now += 300 * SECOND;
            check(phone.compose(request()).getString("outcome").equals("compiled") && phone.prompts.size() == 1, "the next one does");
        }
    }

    /** A compiler that hangs does not hear that it is to stop either; the designer and its caller do not wait for that. */
    private static void aCancellationThatHangsHoldsNobodyUp() throws Exception {
        try (Phone phone = new Phone()) {
            CountDownLatch goOn = new CountDownLatch(1), cancelling = new CountDownLatch(1);
            phone.compiler.cancelling = () -> {
                cancelling.countDown();
                await(goOn);
            };
            phone.compiler.compiling = () -> phone.elapsed += 30_001;
            phone.poll(request());
            FutureTask<Void> designer = new FutureTask<>(phone::work, null);
            Thread worker = new Thread(designer);
            worker.setDaemon(true);
            worker.start();
            designer.get(10, TimeUnit.SECONDS);
            await(cancelling);
            check(phone.compiler.cancelled.isEmpty() && phone.design().getString("lastCode").equals("COMPILER_TIMEOUT"), "over, while the compiler still has not heard");
            phone.compiler.compiling = () -> {};
            phone.poll(request("other", "e:1"));
            check(phone.designs.size() == 1, "the same caller is given a designer again");
            phone.work();
            check(phone.poll(request("other", "e:1")).getString("outcome").equals("compiled"), "who does the work");
            goOn.countDown();
            cancelled(phone.compiler);
        }
    }

    private static void newDataMeanwhileIsWhatTheDesignIsFor() throws Exception {
        try (Phone phone = new Phone()) {
            Function2<JSONObject, Deadline, JSONObject> working = phone.model;
            phone.model = (request, deadline) -> {
                try {
                    check(phone.poll(request(CARD, "e:2").put("design", "fp-2")).similar(BUSY), "already being made");
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
                return working.invoke(request, deadline);
            };
            check(phone.step(request()).equals("COMPILED ") && phone.prompts.size() == 1, "one design");
            check(phone.design().getString("publication").equals("e:2") && phone.design().getString("design").equals("fp-2"), "for the card as it is now: " + phone.design());
        }
    }

    private static void whatIsNotAskedFor() throws Exception {
        try (Phone phone = new Phone()) {
            check(phone.refusal(request().put("cardId", "rec.connector.gmail.x")).equals("RESERVED_PRESENTATION"), "reminders cards have their own designer");
            for (String missing : List.of("cardId", "publication", "design", "brief", "data")) {
                JSONObject incomplete = request();
                incomplete.remove(missing);
                check(phone.refusal(incomplete).equals("INVALID_ARGUMENT"), "without " + missing);
            }
            check(phone.prompts.isEmpty(), "no model call");
        }
    }

    public static void main(String[] args) throws Exception {
        aDesignIsMadeOnceForACard();
        aBusyCompilerCostsOneModelCall();
        aBadDesignEndsAfterThreeCalls();
        callsAreBoundedForACardAndForThePhone();
        onlyAnUnsentRequestIsFree();
        aLateDesignChangesNothing();
        aLateAdoptionDoesNotReplaceWhatWasPublishedSince();
        newDataThatEndsADesignHasItMadeAgain();
        aDesignIsAnsweredUnderTheNameItWasAskedBy();
        anAccountSwitchedDuringACompilationLeavesNothingRunning();
        aStepThatEndsWithoutAWordIsOver();
        buildsOfOneProjectAtOnceKeepTheirOwnSources();
        aDesignCompiledAgainLeavesARevisionTakenMeanwhile();
        aStableVersionServesOnlyItsOwnDesign();
        tidyingSparesABuildUnderWay();
        aSlowModelHoldsNobodyUp();
        designersThatAreTakenCostNothing();
        aDesignIsOverInTime();
        aCancellationThatHangsHoldsNobodyUp();
        newDataMeanwhileIsWhatTheDesignIsFor();
        whatIsNotAskedFor();
        System.out.println("ComposedCardsTest passed");
    }
}
