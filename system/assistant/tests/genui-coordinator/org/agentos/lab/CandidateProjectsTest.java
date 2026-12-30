package org.agentos.lab;

import android.content.ContentResolver;
import android.content.Context;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import kotlin.Unit;
import org.agentos.assistant.GenUiCoordinator;
import org.agentos.assistant.PanelRegistry;
import org.agentos.genui.GenUiToolchain;
import org.json.JSONObject;

/** A compiled project replaces what a presentation shows only once a surface has drawn it. */
public final class CandidateProjectsTest {
    private static final String REF = "chat:t:turn";
    private static final GenUiCoordinator.Caller OWNER = GenUiCoordinator.Caller.owner(0);

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    /** A compiler that takes everything unless told otherwise, and the view the dedicated screen has. */
    private static final class RenderHost extends ContentResolver {
        String failure = "";
        JSONObject live = new JSONObject();
        int compiled;

        @Override public String answer(String authority, String method, String argument) {
            if (method.equals("view/get")) return new JSONObject().put("ok", true).put("result", live).toString();
            if (!failure.isEmpty())
                return GenUiToolchain.INSTANCE.stamp(new JSONObject().put("ok", false).put("code", failure).put("message", failure)).toString();
            if (!method.equals("bundle")) return new JSONObject().put("ok", true).put("result", new JSONObject()).toString();
            compiled++;
            return new JSONObject().put("ok", true).put("result", GenUiToolchain.INSTANCE.stamp(
                    new JSONObject().put("artifactKey", new JSONObject(argument).getString("artifactKey")))).toString();
        }
    }

    private static final class Phone implements AutoCloseable {
        final Path root = Files.createTempDirectory("taku-candidates");
        final Path bindings = Files.createDirectories(root.resolve("nsh-genui")).resolve("bindings.json");
        final RenderHost host = new RenderHost();
        GenUiCoordinator coordinator = start();
        private int requests, receipts;

        Phone() throws IOException {}

        GenUiCoordinator start() { return new GenUiCoordinator(new Context(root.toFile(), host), (delay, work) -> Unit.INSTANCE); }

        JSONObject submit(String ref, String source) throws Exception { return submit("r" + ++requests, ref, source, view(ref).getLong("projectRevision")); }

        JSONObject submit(String request, String ref, String source, long expected) throws Exception {
            return coordinator.call("genui/builds/submit", new JSONObject().put("requestId", request).put("presentationRef", ref).put("expectedProjectRevision", expected)
                    .put("params", new JSONObject().put("said", source)).put("fallbackText", "text of " + source).put("skipAutoPublish", true)
                    .put("project", new JSONObject().put("projectId", "plan").put("files", new JSONObject().put("App.tsx", "mount(" + source + ");"))), OWNER);
        }

        JSONObject view(String ref) throws Exception { return coordinator.call("genui/views/get", new JSONObject().put("presentationRef", ref), OWNER); }

        JSONObject settle(String ref, JSONObject build, String outcome) throws Exception { return settle(ref, build, outcome, OWNER); }

        JSONObject settle(String ref, JSONObject build, String outcome, GenUiCoordinator.Caller owner) throws Exception { return settle("receipt-" + ++receipts, ref, build, outcome, owner); }

        JSONObject settle(String receipt, String ref, JSONObject build, String outcome, GenUiCoordinator.Caller owner) throws Exception {
            return coordinator.call("genui/views/settle", new JSONObject().put("receiptId", receipt).put("presentationRef", ref).put("projectId", build.getString("projectId"))
                    .put("projectRevision", build.getLong("projectRevision")).put("artifactKey", build.getString("artifactKey")).put("buildId", build.optString("buildId"))
                    .put("outcome", outcome).put("code", "RUNTIME_ERROR").put("message", "boom"), owner);
        }

        @Override public void close() throws Exception {
            try (Stream<Path> files = Files.walk(root)) {
                for (Path file : files.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(file);
            }
        }
    }

    private static boolean shows(JSONObject view, JSONObject build) {
        return view.getString("artifactKey").equals(build.getString("artifactKey")) && view.getLong("projectRevision") == build.getLong("projectRevision");
    }

    private static void aVersionThatNeverDrawsGivesTheOneBeforeItBack() throws Exception {
        try (Phone phone = new Phone()) {
            JSONObject good = phone.submit(REF, "good");
            check(shows(phone.view(REF), good) && !phone.view(REF).getBoolean("confirmed"), "shown so that it can draw, but not yet relied on");
            check(phone.settle(REF, good, "drawn").getBoolean("confirmed") && phone.view(REF).getBoolean("confirmed"), "its first frame confirms it");

            JSONObject bad = phone.submit(REF, "bad");
            check(shows(phone.view(REF), bad), "the candidate is what a surface mounts next");
            phone.coordinator = phone.start();
            JSONObject answer = phone.settle(REF, bad, "refused");
            JSONObject instead = answer.getJSONObject("project"), view = phone.view(REF);
            check(instead.getString("artifactKey").equals(good.getString("artifactKey")) && instead.getString("presentationRef").equals(REF)
                    && instead.getJSONObject("params").getString("said").equals("good") && instead.getString("fallbackText").equals("text of good"),
                    "the surface is given the earlier version with its own data: " + answer);
            check(shows(view, good) && view.getBoolean("confirmed") && view.getJSONObject("params").getString("said").equals("good")
                    && view.getJSONObject("refused").getString("message").equals("boom"), "also after a restart, and why is kept: " + view);
            check(phone.settle(REF, bad, "refused").getJSONObject("project").getString("artifactKey").equals(good.getString("artifactKey")),
                    "a card that still names the refused project is told again");

            JSONObject better = phone.submit(REF, "better");
            phone.settle(REF, better, "drawn");
            check(shows(phone.view(REF), better) && phone.view(REF).isNull("refused") && !Files.readString(phone.bindings).contains("text of good"), "the next good version ends it");
            phone.settle(REF, better, "refused");
            check(shows(phone.view(REF), better), "a version that has drawn is not taken away by a later error");
        }
    }

    private static void twoCandidatesInARowDoNotLoseTheGoodOne() throws Exception {
        try (Phone phone = new Phone()) {
            JSONObject good = phone.submit(REF, "good");
            phone.settle(REF, good, "drawn");
            JSONObject first = phone.submit(REF, "first"), second = phone.submit(REF, "second");
            check(phone.settle(REF, first, "refused").isNull("project") && shows(phone.view(REF), second), "a late answer of a replaced candidate changes nothing");
            phone.settle(REF, second, "refused");
            check(shows(phone.view(REF), good), "back to the last one that drew, not to the one between");
        }
    }

    private static void aFirstVersionThatFailsLeavesOnlyItsText() throws Exception {
        try (Phone phone = new Phone()) {
            JSONObject bad = phone.submit(REF, "bad");
            check(phone.settle(REF, bad, "refused").isNull("project"), "there is nothing to go back to");
            JSONObject view = phone.view(REF);
            check(view.getString("artifactKey").isEmpty() && view.getLong("projectRevision") == 0 && view.getString("fallbackText").equals("text of bad"), "no empty shell: " + view);
            JSONObject retried = phone.submit("retry", REF, "good", 0);
            check(retried.getString("state").equals("compiled") && phone.settle(REF, retried, "drawn").getBoolean("confirmed"), "and it can be made again from nothing");
        }
    }

    private static void aFailedCompilationBindsNothingAndCanBeRetried() throws Exception {
        try (Phone phone = new Phone()) {
            phone.host.failure = "COMPILER_BUSY";
            check(phone.submit("same", REF, "card", 0).getString("state").equals("failed") && phone.view(REF).getString("artifactKey").isEmpty()
                    && !Files.exists(phone.bindings), "a first failure leaves no binding");
            phone.host.failure = "";
            check(phone.submit("same", REF, "card", 0).getString("state").equals("compiled") && phone.host.compiled == 1, "the same request goes through once the compiler is free");
            check(phone.submit("same", REF, "card", 0).getBoolean("replayed") && phone.host.compiled == 1, "and is not repeated after that");
            phone.settle(REF, phone.view(REF), "drawn");
            phone.host.failure = "COMPILE_FAILED";
            JSONObject broken = phone.submit("broken", REF, "broken", 1);
            check(broken.getString("state").equals("failed") && phone.submit("broken", REF, "broken", 1).getBoolean("replayed")
                    && phone.view(REF).getJSONObject("params").getString("said").equals("card"), "a source at fault is not compiled twice, and replaces nothing");
        }
    }

    private static void everyPresentationOfABuildFollows() throws Exception {
        try (Phone phone = new Phone()) {
            phone.coordinator.call("genui/turns/active", new JSONObject().put("threadId", "t").put("turnId", "turn"), OWNER);
            JSONObject good = phone.submit("chat:t:slug", "good");
            check(good.getString("presentationRef").equals(REF) && shows(phone.view(REF), good), "bound for its turn too");
            phone.settle(REF, good, "drawn");
            check(phone.view("chat:t:slug").getBoolean("confirmed"), "drawn once, confirmed for both");

            JSONObject panel = phone.submit("panel:trip", "good");
            phone.settle("panel:trip", panel, "drawn");
            JSONObject bad = phone.submit("panel:trip", "bad");
            PanelRegistry.restored.clear();
            phone.settle("panel:trip", bad, "refused");
            check(PanelRegistry.restored.equals(List.of("trip plan@" + panel.getLong("projectRevision") + " " + panel.getString("artifactKey") + " " + panel.getString("buildId"))), "the panel's record follows: " + PanelRegistry.restored);
        }
    }

    private static void theDedicatedScreenAndEarlierBindingsCount() throws Exception {
        try (Phone phone = new Phone()) {
            JSONObject old = phone.submit(REF, "old");
            JSONObject stored = new JSONObject(Files.readString(phone.bindings));
            stored.getJSONObject(REF).remove("confirmed");
            Files.writeString(phone.bindings, stored.toString());
            phone.coordinator = phone.start();
            check(phone.view(REF).getBoolean("confirmed"), "what an earlier build bound stays what the card returns to");
            JSONObject bad = phone.submit(REF, "bad");
            phone.host.live = new JSONObject().put("mountOutcome", "failed").put("error", "boom").put("projectId", bad.getString("projectId"))
                    .put("projectRevision", bad.getLong("projectRevision")).put("artifactKey", bad.getString("artifactKey")).put("buildId", bad.getString("buildId"));
            check(shows(phone.view(REF), old), "a failure the render host reports itself");
        }
    }

    private static void aReceiptCountsOnceAndOnlyForItsBuild() throws Exception {
        try (Phone phone = new Phone()) {
            JSONObject good = phone.submit(REF, "good");
            phone.settle("good-drawn", REF, good, "drawn", OWNER);
            JSONObject bad = phone.submit(REF, "bad");
            JSONObject unnamed = new JSONObject(bad.toString());
            unnamed.remove("buildId");
            check(phone.settle(REF, unnamed, "refused").getString("state").equals("superseded") && shows(phone.view(REF), bad), "a reference that names no build changes no binding");
            JSONObject first = phone.settle("bad-refused", REF, bad, "refused", OWNER);
            check(first.getString("state").equals("applied") && !first.isNull("project"), "applied: " + first);
            JSONObject again = phone.settle("bad-refused", REF, bad, "refused", OWNER);
            check(again.similar(first), "the answer that was lost is given again: " + again);
            JSONObject third = phone.submit(REF, "third");
            check(phone.settle("bad-refused", REF, bad, "refused", OWNER).isNull("project") && shows(phone.view(REF), third), "and takes nothing from what was built since");
            check(phone.settle("good-drawn", REF, good, "drawn", OWNER).getString("state").equals("applied") && !phone.view(REF).getBoolean("confirmed"), "an old first frame does not confirm the next build");
        }
    }

    private static void aRequestIsHeldToItsContent() throws Exception {
        try (Phone phone = new Phone()) {
            phone.host.failure = "COMPILER_BUSY";
            phone.submit("same", REF, "card", 0);
            String code = "";
            try {
                phone.submit("same", REF, "another", 0);
            } catch (IOException refused) {
                code = refused.getMessage();
            }
            check(code.equals("IDEMPOTENCY_CONFLICT"), "also when the first may be tried again: " + code);
        }
    }

    private static void aBuildCutShortByARestartCanBeMadeAgain() throws Exception {
        try (Phone phone = new Phone()) {
            JSONObject build = phone.submit("same", REF, "card", 0);
            Path builds = phone.bindings.resolveSibling("builds.json");
            JSONObject stored = new JSONObject(Files.readString(builds));
            stored.getJSONObject(build.getString("buildId")).put("state", "compiling");
            Files.writeString(builds, stored.toString());
            Files.delete(phone.bindings);
            phone.coordinator = phone.start();
            JSONObject left = phone.coordinator.call("genui/builds/get", new JSONObject().put("buildId", build.getString("buildId")), OWNER);
            check(left.getString("state").equals("failed") && left.getJSONObject("diagnostics").getString("code").equals("INTERRUPTED"), "nothing still compiles it: " + left);
            check(phone.submit("same", REF, "card", 0).getString("state").equals("compiled") && phone.host.compiled == 2, "the same request makes it again");
        }
    }

    private static void aSurfaceIsToldWhetherWaitingHelps() throws Exception {
        try (Phone phone = new Phone()) {
            JSONObject build = phone.submit(REF, "card"), named = new JSONObject();
            for (String field : List.of("projectId", "projectRevision", "artifactKey")) named.put(field, build.get(field));
            check(phone.coordinator.call("genui/projects/recompile", named, OWNER).similar(new JSONObject().put("recompiling", false).put("compiled", true)), "compiled since it was mounted: it can be mounted again");
            check(phone.coordinator.call("genui/projects/recompile", new JSONObject(named.toString()).put("missing", true), OWNER).getBoolean("recompiling"), "a bundle that was lost is made again");
            check(phone.coordinator.call("genui/projects/recompile", named.put("artifactKey", "art-gone").put("missing", true), OWNER)
                    .similar(new JSONObject().put("recompiling", false).put("compiled", false)), "one nobody has the source of never will be");
        }
    }

    private static void onlyTheOwnerSettles() throws Exception {
        try (Phone phone = new Phone()) {
            JSONObject build = phone.submit(REF, "card");
            for (String refusal : List.of("PERMISSION_DENIED", "INVALID_ARGUMENT")) {
                String code = "";
                try {
                    phone.settle(REF, build, refusal.startsWith("INVALID") ? "mounted" : "drawn", refusal.startsWith("INVALID") ? OWNER : new GenUiCoordinator.Caller("u10", 1_000_000));
                } catch (IOException refused) {
                    code = refused.getMessage();
                }
                check(code.equals(refusal), refusal + ": " + code);
            }
            check(!phone.view(REF).getBoolean("confirmed"), "nothing was settled");
        }
    }

    public static void main(String[] args) throws Exception {
        aVersionThatNeverDrawsGivesTheOneBeforeItBack();
        twoCandidatesInARowDoNotLoseTheGoodOne();
        aFirstVersionThatFailsLeavesOnlyItsText();
        aFailedCompilationBindsNothingAndCanBeRetried();
        everyPresentationOfABuildFollows();
        theDedicatedScreenAndEarlierBindingsCount();
        aReceiptCountsOnceAndOnlyForItsBuild();
        aRequestIsHeldToItsContent();
        aBuildCutShortByARestartCanBeMadeAgain();
        aSurfaceIsToldWhetherWaitingHelps();
        onlyTheOwnerSettles();
        System.out.println("CandidateProjectsTest passed");
    }
}
