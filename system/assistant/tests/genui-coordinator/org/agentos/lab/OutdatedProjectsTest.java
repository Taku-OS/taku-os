package org.agentos.lab;

import android.content.ContentResolver;
import android.content.Context;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import kotlin.Unit;
import org.agentos.assistant.GenUiCoordinator;
import org.agentos.assistant.RetriedWork;
import org.agentos.genui.GenUiToolchain;
import org.json.JSONObject;

/** After an update of NSH or taku-ui, {@link GenUiCoordinator} compiles the projects it keeps again. */
public final class OutdatedProjectsTest {
    private static final String BEFORE = "0.9.0";
    private static final GenUiCoordinator.Caller OWNER = GenUiCoordinator.Caller.owner(0);

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    /** The render host: a compiler of one version, and the bundles it has, by key. */
    private static final class RenderHost extends ContentResolver {
        final List<JSONObject> requests = new ArrayList<>();
        final Map<String, String> bundles = new HashMap<>();
        /** What the compiler answers for a project instead of compiling it. */
        final Map<String, String> failures = new HashMap<>();
        String takuUi = GenUiToolchain.TAKU_UI_VERSION;
        int compiled;

        @Override public String answer(String authority, String method, String argument) {
            JSONObject request = new JSONObject(argument);
            if (method.equals("view/get")) return new JSONObject().put("ok", true).put("result", new JSONObject()).toString();
            check(authority.equals("org.agentos.nshgenui.compiler") && method.equals("bundle"), authority + " " + method);
            requests.add(request);
            String key = request.getString("artifactKey"), failure = failures.get(request.getString("projectId"));
            if (failure != null) return versioned(new JSONObject().put("ok", false).put("code", failure).put("message", failure)).toString();
            // A compiler gives out the bundle its own version made; an earlier one does not know there is another.
            boolean reused = takuUi.equals(bundles.get(key));
            if (!reused) compiled++;
            bundles.put(key, takuUi);
            return new JSONObject().put("ok", true).put("result", versioned(new JSONObject().put("artifactKey", key).put("reused", reused))).toString();
        }

        private JSONObject versioned(JSONObject answer) {
            return answer.put("nshVersion", GenUiToolchain.NSH_VERSION).put("takuUiVersion", takuUi);
        }

        Set<String> asked() {
            Set<String> projects = new HashSet<>();
            for (JSONObject request : requests) projects.add(request.getString("projectId"));
            requests.clear();
            return projects;
        }
    }

    /** The background thread, whose clock the test moves. */
    private static final class Background {
        final ArrayDeque<Runnable> due = new ArrayDeque<>();
        final List<Long> waits = new ArrayList<>();

        Unit later(long delayMs, Runnable work) {
            waits.add(delayMs);
            due.add(work);
            return Unit.INSTANCE;
        }

        void next() { due.remove().run(); }
        void all() { while (!due.isEmpty()) next(); }
    }

    /** An Assistant that has just started with the projects in its store. */
    private static final class Phone implements AutoCloseable {
        final Path root = Files.createTempDirectory("taku-outdated-projects");
        final Path stored = Files.createDirectories(root.resolve("nsh-genui")).resolve("projects.json");
        final RenderHost host = new RenderHost();
        final Background background = new Background();
        final GenUiCoordinator coordinator;
        private int submissions;

        Phone(JSONObject... projects) throws Exception {
            JSONObject store = new JSONObject();
            for (JSONObject project : projects) {
                store.put(project.getString("projectId") + "@2", project);
                host.bundles.put("art-" + project.getString("projectId"), project.getString("takuUiVersion"));
            }
            Files.writeString(stored, store.toString());
            coordinator = new GenUiCoordinator(new Context(root.toFile(), host), background::later);
        }

        JSONObject project(String id) throws Exception { return new JSONObject(Files.readString(stored)).getJSONObject(id + "@2"); }
        boolean current(String id) throws Exception { return GenUiToolchain.INSTANCE.compiled(project(id)); }

        JSONObject submit(String ref, JSONObject project) throws Exception {
            return coordinator.call("genui/builds/submit", new JSONObject().put("requestId", "req-" + ++submissions).put("presentationRef", ref)
                    .put("expectedProjectRevision", 0).put("project", project), OWNER);
        }

        JSONObject view(String ref) throws Exception { return coordinator.call("genui/views/get", new JSONObject().put("presentationRef", ref), OWNER); }

        /** What a surface asks after the render host told it that the bundle under {@code key} is outdated. */
        boolean ask(String id, String key, GenUiCoordinator.Caller owner) throws Exception {
            return coordinator.call("genui/projects/recompile", reference(id).put("artifactKey", key), owner).getBoolean("recompiling");
        }

        @Override public void close() throws Exception {
            try (Stream<Path> files = Files.walk(root)) {
                for (Path file : files.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(file);
            }
        }
    }

    private static JSONObject project(String id, String takuUi) {
        return new JSONObject().put("ownerKey", OWNER.getOwnerKey()).put("projectId", id).put("projectRevision", 2).put("purpose", id).put("entry", "App.tsx")
                .put("files", new JSONObject().put("App.tsx", "mount(App); // " + id)).put("assets", new JSONObject()).put("requiredCapabilities", new JSONObject().put("haptics", true))
                .put("reusable", true).put("mountVerified", true).put("nshVersion", GenUiToolchain.NSH_VERSION).put("takuUiVersion", takuUi).put("artifactKey", "art-" + id);
    }

    private static JSONObject reference(String id) { return new JSONObject().put("projectId", id).put("projectRevision", 2); }

    private static void storedSourceIsCompiledUnderItsOwnKey() throws Exception {
        JSONObject bare = project("bare", BEFORE), damaged = project("damaged", BEFORE);
        for (String optional : List.of("entry", "assets", "requiredCapabilities", "files")) bare.remove(optional);
        damaged.remove("artifactKey");
        try (Phone phone = new Phone(bare, damaged, project("old", BEFORE), project("current", GenUiToolchain.TAKU_UI_VERSION))) {
            phone.coordinator.recompileInBackground();
            phone.background.next();
            JSONObject old = phone.host.requests.stream().filter(request -> request.getString("projectId").equals("old")).findFirst().orElseThrow();
            check(old.getString("artifactKey").equals("art-old") && old.getJSONObject("files").getString("App.tsx").endsWith("old")
                    && old.getJSONObject("grantedCapabilities").getBoolean("haptics"), "the stored source, under the key its card names: " + old);
            check(old.getBoolean("published"), "nobody is there to correct it, so its props are not held against the new declarations");
            check(phone.host.asked().equals(Set.of("bare", "old")), "the current project is left alone, and a damaged record stops nothing");
            check(phone.current("old") && phone.current("bare") && phone.project("old").getBoolean("mountVerified"), "recorded");
            check(phone.background.due.isEmpty(), "nothing is left to retry");
        }
    }

    private static void reuseKeepsTheKeyAndCompilesNothing() throws Exception {
        try (Phone phone = new Phone(project("old", BEFORE))) {
            phone.coordinator.recompileInBackground();
            phone.background.all();
            check(phone.host.compiled == 1, "compiled once for this version");
            JSONObject build = phone.submit("chat:later:turn", reference("old"));
            check(build.getString("state").equals("compiled") && build.getBoolean("reused") && build.getString("artifactKey").equals("art-old"), "reused: " + build);
            check(phone.host.compiled == 1 && phone.host.bundles.keySet().equals(Set.of("art-old")), "one key, compiled once: " + phone.host.bundles);
            check(phone.view("chat:later:turn").getString("artifactKey").equals("art-old"), "the card names the same key");
        }
        // Reused before the background gets to it: that compilation is the one the project needed.
        try (Phone phone = new Phone(project("old", BEFORE))) {
            check(phone.submit("chat:soon:turn", reference("old")).getString("artifactKey").equals("art-old") && phone.current("old"), "compiled by its reuse");
            phone.coordinator.recompileInBackground();
            phone.background.all();
            check(phone.host.compiled == 1, "and not again");
        }
        try (Phone phone = new Phone()) {
            JSONObject source = new JSONObject().put("projectId", "new").put("files", new JSONObject().put("App.tsx", "mount(App);"));
            String key = phone.submit("chat:new:turn", source).getString("artifactKey");
            check(key.matches("art-[0-9a-f]{32}") && phone.host.bundles.containsKey(key), "new source gets a key of this toolchain: " + key);
        }
    }

    private static void anEarlierCompilerChangesNothing() throws Exception {
        try (Phone phone = new Phone(project("old", BEFORE))) {
            phone.host.takuUi = BEFORE;
            phone.coordinator.recompileInBackground();
            phone.background.next();
            check(!phone.current("old") && !phone.project("old").has("refusal"), "ok with the earlier bundle is not this version's: " + phone.project("old"));

            JSONObject reuse = phone.submit("chat:a:turn", reference("old"));
            JSONObject fresh = phone.submit("chat:b:turn", new JSONObject().put("files", new JSONObject().put("App.tsx", "mount(App);")));
            for (JSONObject build : List.of(reuse, fresh))
                check(build.getString("state").equals("failed") && build.getJSONObject("diagnostics").getString("code").equals(GenUiToolchain.COMPILER_OUTDATED), "said clearly: " + build);
            check(phone.view("chat:a:turn").getString("artifactKey").isEmpty() && phone.view("chat:b:turn").getString("artifactKey").isEmpty(), "nothing is bound");
            phone.host.failures.put("old", "COMPILE_FAILED");
            phone.background.next();
            check(!phone.project("old").has("refusal"), "what an earlier compiler refuses, this one may take");

            // The render host is updated in turn, which its package broadcast tells the Assistant.
            phone.host.failures.clear();
            phone.host.takuUi = GenUiToolchain.TAKU_UI_VERSION;
            phone.coordinator.recompileInBackground();
            phone.background.all();
            check(phone.current("old") && GenUiToolchain.TAKU_UI_VERSION.equals(phone.host.bundles.get("art-old")), "compiled once both are updated");
        }
    }

    private static void aPassingFailureIsRetriedAndALastingOneIsNot() throws Exception {
        try (Phone phone = new Phone(project("busy", BEFORE), project("slow", BEFORE), project("broken", BEFORE))) {
            phone.host.failures.putAll(Map.of("busy", "COMPILER_BUSY", "slow", "COMPILER_TIMEOUT", "broken", "COMPILE_FAILED"));
            phone.coordinator.recompileInBackground();
            phone.background.next();
            check(phone.host.asked().equals(Set.of("busy", "slow", "broken")), "all are tried");
            check(phone.project("broken").getJSONObject("refusal").getString("code").equals("COMPILE_FAILED"), "why it is not shown is kept: " + phone.project("broken"));
            phone.host.failures.remove("busy");
            phone.background.next();
            check(phone.host.asked().equals(Set.of("busy", "slow")) && phone.current("busy"), "only those that may pass are tried again");
            phone.background.all();
            check(phone.host.asked().equals(Set.of("slow")), "the last one");
            List<Long> waits = new ArrayList<>(List.of(0L));
            for (long wait : RetriedWork.WAITS_MS) waits.add(wait);
            check(phone.background.waits.equals(waits), "a growing wait each time, and an end: " + phone.background.waits);

            // Another start of this version does not repeat what cannot succeed; the next version tries again.
            phone.coordinator.recompileInBackground();
            phone.background.next();
            check(phone.host.asked().equals(Set.of("slow")), "a refusal lasts for its version");
            JSONObject store = new JSONObject(Files.readString(phone.stored));
            store.getJSONObject("broken@2").getJSONObject("refusal").put("takuUiVersion", BEFORE);
            Files.writeString(phone.stored, store.toString());
            phone.host.failures.clear();
            Background restarted = new Background();
            new GenUiCoordinator(new Context(phone.root.toFile(), phone.host), restarted::later).recompileInBackground();
            restarted.all();
            check(phone.current("broken") && !phone.project("broken").has("refusal"), "compiled by a version that can");
        }
    }

    private static void lookingAtACardGivesItAnotherRound() throws Exception {
        try (Phone phone = new Phone(project("late", GenUiToolchain.TAKU_UI_VERSION))) {
            phone.submit("chat:late:turn", reference("late"));
            Files.writeString(phone.stored, new JSONObject().put("late@2", project("late", BEFORE)).toString());
            Background background = new Background();
            GenUiCoordinator updated = new GenUiCoordinator(new Context(phone.root.toFile(), phone.host), background::later);
            JSONObject look = new JSONObject().put("presentationRef", "chat:late:turn");
            phone.host.failures.put("late", "RENDER_HOST_UNAVAILABLE");
            updated.recompileInBackground();
            background.next();
            updated.call("genui/views/get", look, OWNER);
            check(background.due.size() == 1, "a retry already to come is enough");
            background.all();
            phone.host.failures.clear();
            updated.call("genui/views/get", look, OWNER);
            background.all();
            check(phone.current("late"), "compiled after its retries had been spent");
            updated.call("genui/views/get", look, OWNER);
            check(background.due.isEmpty(), "and left alone since");
        }
    }

    /** Home Feed draws a card from the card itself, and an automatic reminders card is never bound. */
    private static void aSurfaceAsksForACardThatHasNoBinding() throws Exception {
        for (String ref : List.of("feed:recipe", "feed:rec.connector.gmail.x")) try (Phone phone = new Phone(project("late", BEFORE), project("broken", BEFORE))) {
            phone.host.failures.putAll(Map.of("late", "RENDER_HOST_UNAVAILABLE", "broken", "COMPILE_FAILED"));
            phone.coordinator.recompileInBackground();
            phone.background.next();
            check(phone.ask("late", "art-late", OWNER) && phone.background.due.size() == 1, "a retry already to come is enough");
            phone.background.all();
            int spent = 1 + RetriedWork.WAITS_MS.length;
            check(phone.background.waits.size() == spent, "the retries are spent: " + phone.background.waits);
            phone.host.failures.clear();
            phone.host.asked();

            // Opening the card reads its binding, of which there is none, so only its surface can ask.
            check(phone.view(ref).getString("artifactKey").isEmpty() && phone.background.due.isEmpty(), "not bound: " + ref);
            check(!phone.ask("unknown", "art-unknown", OWNER) && !phone.ask("late", "art-other", OWNER) && !phone.ask("late", "art-late", new GenUiCoordinator.Caller("u10", 1_000_000))
                    && !phone.ask("broken", "art-broken", OWNER) && phone.background.due.isEmpty(), "unknown, of another key or owner, or refused by this version");
            check(phone.ask("late", "art-late", OWNER) && phone.ask("late", "art-late", OWNER) && phone.background.due.size() == 1, "two surfaces, one round");
            phone.background.all();
            check(phone.current("late") && GenUiToolchain.TAKU_UI_VERSION.equals(phone.host.bundles.get("art-late")), "the card finds its bundle");
            check(phone.host.asked().equals(Set.of("late")) && phone.background.waits.size() == spent + 1, "compiled at once, and only what waits");
            check(!phone.ask("late", "art-late", OWNER) && phone.background.due.isEmpty(), "and left alone since");
            check(!Files.exists(phone.stored.resolveSibling("bindings.json")), "asking binds nothing");
        }
        try (Phone phone = new Phone(project("late", BEFORE))) {
            phone.host.failures.put("late", "COMPILER_BUSY");
            check(phone.ask("late", "art-late", OWNER), "asked for");
            phone.background.all();
            check(phone.background.waits.size() == 1 + RetriedWork.WAITS_MS.length && phone.background.due.isEmpty(), "a round ends: " + phone.background.waits);
            for (JSONObject incomplete : List.of(new JSONObject(), reference("late"), reference("late").put("artifactKey", "art-late").put("projectRevision", 0))) {
                String code = "";
                try {
                    phone.coordinator.call("genui/projects/recompile", incomplete, OWNER);
                } catch (IOException refused) {
                    code = refused.getMessage();
                }
                check(code.equals("INVALID_ARGUMENT"), "refused: " + incomplete);
            }
        }
    }

    private static void aFailureOfTheWorkStaysInside() {
        Background background = new Background();
        int[] runs = {0};
        RetriedWork work = new RetriedWork(background::later, () -> {
            if (++runs[0] == 1) throw new StackOverflowError("a store that cannot be read");
            return false;
        });
        work.start();
        background.all();
        check(runs[0] == 2 && background.waits.equals(List.of(0L, RetriedWork.WAITS_MS[0])), "tried again: " + background.waits);
        work.restart();
        work.restart();
        background.all();
        check(runs[0] == 3, "a round that was started over does not run twice");
    }

    public static void main(String[] args) throws Exception {
        storedSourceIsCompiledUnderItsOwnKey();
        reuseKeepsTheKeyAndCompilesNothing();
        anEarlierCompilerChangesNothing();
        aPassingFailureIsRetriedAndALastingOneIsNot();
        lookingAtACardGivesItAnotherRound();
        aSurfaceAsksForACardThatHasNoBinding();
        aFailureOfTheWorkStaysInside();
        System.out.println("OutdatedProjectsTest passed");
    }
}
