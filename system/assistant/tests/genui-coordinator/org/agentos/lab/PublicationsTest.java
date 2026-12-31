package org.agentos.lab;

import android.content.ContentResolver;
import android.content.Context;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.stream.Stream;
import kotlin.Unit;
import org.agentos.assistant.GenUiCoordinator;
import org.agentos.assistant.GenUiUnpublished;
import org.agentos.assistant.PanelRegistry;
import org.agentos.genui.GenUiToolchain;
import org.json.JSONObject;

/** A build that compiled reaches the Home Feed or its Panel once, however often that takes, or gives way to what was there. */
public final class PublicationsTest {
    private static final GenUiCoordinator.Caller OWNER = GenUiCoordinator.Caller.owner(0);
    private static final String CARD = "gate", REF = "feed:" + CARD, PANEL = "panel:trip";

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    /** The compiler, and a Home that takes cards as FeedRepository.publishCard does. */
    private static final class Providers extends ContentResolver {
        int compiled, events = 4;
        /** The card Home shows, as {@code feed/get} answers it; null when it has none. */
        JSONObject card;
        /** Home refuses with this code. */
        String refusal = "";
        /** Home cannot be reached, its answer gets lost, or it does not name the publication. */
        boolean away, silent, nameless;
        /** The user took the card down. */
        boolean removed;
        Runnable publishing = () -> {}, compiling = () -> {};
        final List<JSONObject> sent = new ArrayList<>();

        @Override public String answer(String authority, String method, String argument) {
            JSONObject request = new JSONObject(argument);
            if (method.equals("bundle")) {
                compiled++;
                compiling.run();
                return ok(GenUiToolchain.INSTANCE.stamp(new JSONObject().put("artifactKey", request.getString("artifactKey"))));
            }
            if (!authority.equals("org.agentos.agent.home-feed")) return ok(new JSONObject());
            if (away) return failure("HOME_FEED_UNAVAILABLE");
            if (method.equals("feed/get")) return card == null ? failure("NOT_FOUND") : ok(new JSONObject().put("card", card).put("removed", removed));
            check(method.equals("feed/publish"), method);
            sent.add(request);
            publishing.run();
            if (!refusal.isEmpty()) return failure(refusal);
            String publication = card == null ? "" : card.getString("publication");
            String replaces = request.getString("replaces");
            if (!build(card).equals(build(request.getJSONObject("card"))) || !replaces.equals(card.opt("inPlaceOf"))) {
                if (!publication.equals(replaces)) return failure("VERSION_CONFLICT");
                if (removed && !request.getBoolean("restores")) return failure("CARD_REMOVED");
                take(request);
            }
            return silent ? null : ok(nameless ? new JSONObject() : new JSONObject().put("publication", card.getString("publication")));
        }

        /** Also what a publisher does that is not the coordinator. */
        void publish(JSONObject next) {
            card = new JSONObject(next.toString()).put("publication", "e:" + ++events);
            card.remove("inPlaceOf");
            removed = false;
        }

        void take(JSONObject request) {
            publish(request.getJSONObject("card"));
            card.put("inPlaceOf", request.getString("replaces"));
        }

        /** Another publisher shows the build that is there with other data. */
        void publishAgain(String summary) { publish(new JSONObject(card.toString()).put("summary", summary)); }

        /** Another publisher withdraws the card and makes it anew with the build that was {@link #sent} as {@code index}, and other data. */
        void makeAnew(int index, String summary) {
            JSONObject request = new JSONObject(sent.get(index).toString()).put("replaces", "");
            request.getJSONObject("card").put("summary", summary);
            card = null;
            take(request);
        }

        static String build(JSONObject card) { return card == null ? "" : card.getJSONObject("ui").getJSONObject("project").getString("buildId"); }

        private static String ok(JSONObject result) { return new JSONObject().put("ok", true).put("result", result).toString(); }
        private static String failure(String code) { return new JSONObject().put("ok", false).put("code", code).toString(); }
    }

    private static final class Phone implements AutoCloseable {
        final Path root = Files.createTempDirectory("taku-publications");
        final Path stored = Files.createDirectories(root.resolve("nsh-genui"));
        final Providers providers = new Providers();
        long now = 1_800_000_000_000L;
        List<Runnable> due = new ArrayList<>();
        List<Long> waits = new ArrayList<>();
        GenUiCoordinator coordinator = start();

        Phone() throws IOException {
            PanelRegistry.failBefore = null;
            PanelRegistry.failAfter = null;
        }

        /** A new process: what the last one was still to do is gone. */
        GenUiCoordinator start() {
            due = new ArrayList<>();
            waits = new ArrayList<>();
            List<Runnable> due = this.due;
            return new GenUiCoordinator(new Context(root.toFile(), providers), (delay, work) -> {
                waits.add(delay);
                due.add(work);
                return Unit.INSTANCE;
            }, (request, deadline) -> { throw new AssertionError("no model"); }, () -> "", () -> now);
        }

        /** Lets the wait for the next attempt pass, and has it made. */
        void next() {
            now += waits.remove(0);
            due.remove(0).run();
        }

        JSONObject call(String method, JSONObject input) throws Exception { return coordinator.call(method, input, OWNER); }

        JSONObject request(String id, String ref, String source, long expected) {
            return new JSONObject().put("requestId", id).put("presentationRef", ref).put("expectedProjectRevision", expected)
                    .put("params", new JSONObject().put("said", source)).put("fallbackText", "text of " + source)
                    .put("project", new JSONObject().put("projectId", "plan").put("purpose", source).put("files", new JSONObject().put("App.tsx", "mount(" + source + ");")));
        }

        JSONObject submit(String id, String ref, String source, long expected) throws Exception { return call("genui/builds/submit", request(id, ref, source, expected)); }

        GenUiUnpublished unpublished(String id, String ref, String source, long expected) throws Exception {
            try {
                throw new AssertionError("published: " + submit(id, ref, source, expected));
            } catch (GenUiUnpublished failure) {
                return failure;
            }
        }

        JSONObject view(String ref) throws Exception { return call("genui/views/get", new JSONObject().put("presentationRef", ref)); }
        JSONObject build(String buildId) throws Exception { return call("genui/builds/get", new JSONObject().put("buildId", buildId)); }
        String status(String buildId) throws Exception { return build(buildId).getJSONObject("publish").getString("status"); }
        PanelRegistry panels() { return PanelRegistry.Companion.get(new Context(root.toFile(), providers)); }
        JSONObject panel() { return panels().nshPanel("trip"); }
        JSONObject publish(String buildId) throws Exception { return build(buildId).getJSONObject("publish"); }
        JSONObject cancel(String buildId) throws Exception { return call("genui/builds/cancel", new JSONObject().put("buildId", buildId).put("requestId", "stop")); }

        String settle(JSONObject build, String publication, String outcome) throws Exception {
            return call("genui/views/settle", new JSONObject(build, new String[] {"projectId", "projectRevision", "artifactKey", "buildId", "presentationRef"})
                    .put("receiptId", build.getString("buildId") + publication + outcome).put("publication", publication).put("outcome", outcome)).getString("state");
        }

        @Override public void close() throws Exception {
            try (Stream<Path> files = Files.walk(root)) {
                for (Path file : files.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(file);
            }
        }
    }

    private static String id(JSONObject build) { return build.getString("buildId"); }

    private static void aCardWaitsForAHomeThatIsAway() throws Exception {
        try (Phone phone = new Phone()) {
            phone.providers.away = true;
            GenUiUnpublished failure = phone.unpublished("r", REF, "one", 0);
            JSONObject build = failure.getDetails(), publish = build.getJSONObject("publish");
            check(failure.getCode().equals("HOME_FEED_UNAVAILABLE") && build.getString("state").equals("compiled") && publish.getString("status").equals("retry_wait")
                    && publish.getInt("attempt") == 1 && publish.getLong("nextRetryAt") == phone.now + 2_000, "compiled and not shown is a failure that says both: " + build);
            check(!publish.has("work") && phone.call("genui/builds/list", new JSONObject().put("presentationRef", REF)).getJSONArray("builds").getJSONObject(0).similar(build)
                    && phone.build(id(build)).similar(build), "and so it is read back, without the card");
            check(phone.unpublished("r", REF, "one", 0).getDetails().getJSONObject("publish").getInt("attempt") == 1, "asking early does not use up an attempt");
            check(phone.view(REF).getString("buildId").equals(id(build)), "the candidate is bound meanwhile");

            phone.providers.away = false;
            phone.next();
            JSONObject shown = phone.build(id(build));
            check(phone.status(id(build)).equals("published") && phone.providers.compiled == 1 && phone.providers.events == 5, "shown without anybody asking, once, and compiled once: " + shown);
            check(shown.getString("feedCardId").equals(CARD) && shown.getString("surface").equals("feed") && shown.getString("publication").equals("e:5")
                    && shown.getJSONObject("publish").getJSONObject("destinationReceipt").getString("publication").equals("e:5"), "with where it is: " + shown);
            check(phone.view(REF).getString("publication").equals("e:5"), "and bound as that publication");
            JSONObject again = phone.submit("r", REF, "one", 0);
            check(again.getBoolean("replayed") && again.similar(new JSONObject(shown.toString()).put("replayed", true)) && phone.providers.sent.size() == 1, "the same request is told the same: " + again);
            check(!Files.readString(phone.stored.resolve("builds.json")).contains("text of one"), "the card's text is not kept once it is there");
        }
        try (Phone phone = new Phone()) {
            phone.providers.away = true;
            String build = id(phone.unpublished("r", REF, "one", 0).getDetails());
            phone.providers.away = false;
            JSONObject shown = phone.submit("r", REF, "one", 0);
            check(id(shown).equals(build) && phone.providers.compiled == 1, "the same request shows the build it has: " + shown);
            phone.next();
            check(phone.providers.events == 5 && phone.due.isEmpty(), "and what was still to come does nothing");
        }
    }

    private static void anAnswerThatGotLostAddsNothing() throws Exception {
        try (Phone phone = new Phone()) {
            phone.submit("a", REF, "one", 0);
            phone.providers.silent = true;
            String build = id(phone.unpublished("b", REF, "two", 1).getDetails());
            check(phone.providers.events == 6 && phone.status(build).equals("retry_wait"), "Home took it and nobody heard");
            phone.providers.silent = false;
            phone.next();
            check(phone.status(build).equals("published") && phone.providers.events == 6 && phone.view(REF).getString("publication").equals("e:6"), "the same build is the same publication");
            JSONObject first = phone.providers.sent.get(1), second = phone.providers.sent.get(2);
            check(first.similar(second) && first.getString("replaces").equals("e:5"), "every attempt sends the same card in place of the same one");
        }
        try (Phone phone = new Phone()) {
            phone.submit("a", PANEL, "one", 0);
            PanelRegistry.failAfter = "STORAGE_ERROR";
            String build = id(phone.unpublished("b", PANEL, "two", 1).getDetails());
            PanelRegistry.failAfter = null;
            check(phone.panel().getLong("sourceVersion") == 2, "the Panel took it");
            phone.next();
            check(phone.status(build).equals("published") && phone.panel().getLong("sourceVersion") == 2, "and stays at that version");
        }
    }

    private static void anEarlierBuildDoesNotReplaceALaterOne() throws Exception {
        try (Phone phone = new Phone()) {
            phone.submit("a", REF, "one", 0);
            phone.providers.away = true;
            String late = id(phone.unpublished("b", REF, "two", 1).getDetails());
            phone.providers.away = false;
            JSONObject newer = phone.submit("c", REF, "three", 2);
            check(phone.status(late).equals("superseded"), "the earlier one is over: " + phone.build(late));
            int sent = phone.providers.sent.size();
            phone.next();
            check(phone.providers.sent.size() == sent && Providers.build(phone.providers.card).equals(id(newer)) && phone.view(REF).getString("buildId").equals(id(newer)), "its retry sends nothing");
            check(phone.unpublished("b", REF, "two", 1).getCode().equals("SUPERSEDED") && phone.providers.compiled == 3, "nor does its request");
        }
        try (Phone phone = new Phone()) {
            JSONObject first = phone.submit("a", REF, "one", 0);
            phone.providers.away = true;
            String late = id(phone.unpublished("b", REF, "two", 1).getDetails());
            phone.providers.away = false;
            JSONObject other = new JSONObject(phone.providers.card.toString());
            other.getJSONObject("ui").getJSONObject("project").put("buildId", "bld-of-another");
            phone.providers.publish(other);
            phone.next();
            check(phone.status(late).equals("superseded") && phone.build(late).getJSONObject("publish").getString("code").equals("VERSION_CONFLICT")
                    && Providers.build(phone.providers.card).equals("bld-of-another"), "Home keeps what another publisher put there since");
            check(phone.view(REF).getString("buildId").equals(id(first)), "and the binding goes back");
            check(phone.submit("c", REF, "three", 1).getString("publication").equals("e:7"), "whoever looks again can publish");
        }
        try (Phone phone = new Phone()) {
            // The earlier one arrived without a word, and Home is away again when the later one asks what it shows.
            phone.submit("a", REF, "one", 0);
            phone.providers.silent = true;
            phone.unpublished("b", REF, "two", 1);
            phone.providers.silent = false;
            phone.providers.away = true;
            String newer = id(phone.unpublished("c", REF, "three", 2).getDetails());
            phone.providers.away = false;
            phone.next();
            phone.next();
            check(phone.status(newer).equals("published") && phone.providers.events == 7 && Providers.build(phone.providers.card).equals(newer), "it replaces the build it came after: " + phone.build(newer));
        }
        try (Phone phone = new Phone()) {
            phone.submit("a", PANEL, "one", 0);
            PanelRegistry.failBefore = "STORAGE_ERROR";
            String late = id(phone.unpublished("b", PANEL, "two", 1).getDetails());
            PanelRegistry.failBefore = null;
            JSONObject newer = phone.submit("c", PANEL, "three", 2);
            phone.next();
            check(phone.status(late).equals("superseded") && phone.panel().getJSONObject("nshGenUi").getString("buildId").equals(id(newer)) && phone.panel().getLong("sourceVersion") == 2, "nor on a Panel");
        }
    }

    /** That a build of ours is shown does not make it what we sent: others publish it again with other data. */
    private static void aBuildPublishedAgainBySomebodyElseIsNotReplaced() throws Exception {
        try (Phone phone = new Phone()) {
            JSONObject first = phone.submit("a", REF, "one", 0);
            phone.providers.away = true;
            String late = id(phone.unpublished("b", REF, "two", 1).getDetails());
            phone.providers.away = false;
            phone.providers.publishAgain("newer");
            phone.next();
            check(phone.status(late).equals("superseded") && phone.publish(late).getString("code").equals("VERSION_CONFLICT") && phone.due.isEmpty(), "over for good: " + phone.build(late));
            check(phone.providers.card.getString("summary").equals("newer") && phone.providers.card.getString("publication").equals("e:6"), "the card stays as it was made since");
            check(phone.view(REF).getString("buildId").equals(id(first)), "and the binding goes back");
            check(phone.unpublished("b", REF, "two", 1).getCode().equals("VERSION_CONFLICT") && phone.providers.events == 6, "its request is told the same");
            check(phone.submit("c", REF, "three", 1).getString("publication").equals("e:7"), "whoever looks again can publish");
        }
        try (Phone phone = new Phone()) {
            // The build that arrived without a word is the one that was published again.
            phone.submit("a", REF, "one", 0);
            phone.providers.silent = true;
            String lost = id(phone.unpublished("b", REF, "two", 1).getDetails());
            phone.providers.silent = false;
            phone.providers.publishAgain("newer");
            phone.providers.away = true;
            String late = id(phone.unpublished("c", REF, "three", 2).getDetails());
            phone.providers.away = false;
            while (!phone.due.isEmpty()) phone.next();
            check(phone.status(lost).equals("superseded") && phone.status(late).equals("superseded") && phone.providers.card.getString("summary").equals("newer"), "nor then: " + phone.build(late));
        }
        try (Phone phone = new Phone()) {
            phone.submit("a", REF, "one", 0);
            phone.providers.silent = true;
            String lost = id(phone.unpublished("b", REF, "two", 1).getDetails());
            phone.providers.silent = false;
            phone.providers.publishAgain("newer");
            phone.next();
            check(phone.status(lost).equals("superseded") && phone.providers.events == 7, "nor is it taken for its own: " + phone.build(lost));
        }
    }

    /** A first card is in place of nothing, and so is every one that is made anew: only an answer that got lost says it is ours. */
    private static void aBuildThatWasHeardOfIsNotTakenForALostOne() throws Exception {
        try (Phone phone = new Phone()) {
            phone.submit("a", REF, "one", 0);
            JSONObject second = phone.submit("b", REF, "two", 1);
            phone.providers.compiling = () -> phone.providers.makeAnew(0, "newer");
            staysAsMadeAnew(phone, phone.unpublished("c", REF, "three", 2), "an older build");
            check(phone.view(REF).getString("buildId").equals(id(second)), "and the binding goes back");
        }
        try (Phone phone = new Phone()) {
            phone.submit("a", REF, "one", 0);
            phone.providers.compiling = () -> phone.providers.makeAnew(0, "newer");
            staysAsMadeAnew(phone, phone.unpublished("b", REF, "two", 1), "the build right before");
        }
        for (boolean madeAnew : new boolean[] {false, true}) {
            try (Phone phone = new Phone()) {
                phone.providers.away = true;
                String first = id(phone.unpublished("a", REF, "one", 0).getDetails());
                phone.providers.away = false;
                phone.providers.compiling = () -> {
                    phone.next();
                    if (madeAnew) phone.providers.makeAnew(phone.providers.sent.size() - 1, "newer");
                };
                if (madeAnew) staysAsMadeAnew(phone, phone.unpublished("b", REF, "two", 1), "one that arrived meanwhile");
                else check(phone.submit("b", REF, "two", 1).getString("publication").equals("e:6"), "a first card that arrived meanwhile is replaced");
                check(phone.status(first).equals("published"), "the first was heard of");
            }
        }
        try (Phone phone = new Phone()) {
            phone.providers.silent = true;
            phone.unpublished("a", REF, "one", 0);
            phone.providers.silent = false;
            phone.providers.away = true;
            String next = id(phone.unpublished("b", REF, "two", 1).getDetails());
            phone.providers.away = false;
            while (!phone.due.isEmpty()) phone.next();
            check(phone.status(next).equals("published") && phone.providers.events == 6 && Providers.build(phone.providers.card).equals(next), "a first card nobody heard of is replaced: " + phone.build(next));
        }
    }

    private static void staysAsMadeAnew(Phone phone, GenUiUnpublished late, String what) {
        check(late.getCode().equals("VERSION_CONFLICT") && late.getDetails().getJSONObject("publish").getString("status").equals("superseded") && phone.due.isEmpty()
                && phone.providers.card.getString("summary").equals("newer") && phone.providers.card.getString("inPlaceOf").isEmpty(), what + ": " + late.getDetails() + " " + phone.providers.card);
    }

    /** What a build replaces is settled before it is compiled: whatever happens there meanwhile is news to whoever submitted it. */
    private static void whatChangesDuringACompilationStays() throws Exception {
        try (Phone phone = new Phone()) {
            phone.submit("a", REF, "one", 0);
            phone.providers.compiling = () -> phone.providers.publishAgain("newer");
            GenUiUnpublished late = phone.unpublished("b", REF, "two", 1);
            check(late.getCode().equals("VERSION_CONFLICT") && late.getDetails().getJSONObject("publish").getString("status").equals("superseded")
                    && phone.providers.card.getString("summary").equals("newer"), "published by another: " + late.getDetails());
        }
        try (Phone phone = new Phone()) {
            phone.providers.compiling = () -> phone.providers.publish(new JSONObject("{\"summary\":\"first\",\"ui\":{\"project\":{\"buildId\":\"bld-of-another\"}}}"));
            check(phone.unpublished("a", REF, "one", 0).getCode().equals("VERSION_CONFLICT") && phone.providers.card.getString("summary").equals("first"), "a first card is none by then");
        }
        try (Phone phone = new Phone()) {
            // An earlier build of ours arrives meanwhile: that is what the later one was submitted after.
            phone.submit("a", REF, "one", 0);
            phone.providers.away = true;
            String earlier = id(phone.unpublished("b", REF, "two", 1).getDetails());
            phone.providers.away = false;
            phone.providers.compiling = phone::next;
            JSONObject newer = phone.submit("c", REF, "three", 2);
            check(phone.status(earlier).equals("published") && newer.getString("publication").equals("e:7"), "one after the other: " + newer);
        }
        try (Phone phone = new Phone()) {
            phone.submit("a", PANEL, "one", 0);
            PanelRegistry.failBefore = "STORAGE_ERROR";
            String earlier = id(phone.unpublished("b", PANEL, "two", 1).getDetails());
            PanelRegistry.failBefore = null;
            phone.providers.compiling = phone::next;
            phone.submit("c", PANEL, "three", 2);
            check(phone.status(earlier).equals("published") && phone.panel().getLong("sourceVersion") == 3, "also on a Panel");
        }
    }

    private static void whatTheUserRemovedStaysRemoved() throws Exception {
        try (Phone phone = new Phone()) {
            phone.submit("a", PANEL, "one", 0);
            phone.providers.compiling = () -> phone.panels().unpin("trip");
            GenUiUnpublished late = phone.unpublished("b", PANEL, "two", 1);
            check(late.getCode().equals("VERSION_CONFLICT") && late.getDetails().getJSONObject("publish").getString("status").equals("superseded")
                    && phone.panel() == null && phone.due.isEmpty(), "unpinned while it compiled: " + late.getDetails());
            phone.providers.compiling = () -> {};
            phone.submit("c", PANEL, "three", 1);
            check(phone.panel().getLong("sourceVersion") == 2, "whoever knows that can make it anew");
        }
        try (Phone phone = new Phone()) {
            PanelRegistry.failAfter = "STORAGE_ERROR";
            String made = id(phone.unpublished("a", PANEL, "one", 0).getDetails());
            PanelRegistry.failAfter = null;
            phone.panels().unpin("trip");
            phone.next();
            check(phone.status(made).equals("superseded") && phone.panel() == null, "a retry does not make it a second time: " + phone.build(made));
        }
        try (Phone phone = new Phone()) {
            phone.submit("a", REF, "one", 0);
            phone.providers.compiling = () -> phone.providers.removed = true;
            GenUiUnpublished late = phone.unpublished("b", REF, "two", 1);
            check(late.getCode().equals("CARD_REMOVED") && late.getDetails().getJSONObject("publish").getString("status").equals("superseded")
                    && phone.providers.removed && phone.providers.events == 5 && phone.due.isEmpty(), "removed while it compiled: " + late.getDetails());
            phone.providers.compiling = () -> {};
            check(phone.submit("c", REF, "three", 1).getString("publication").equals("e:6") && !phone.providers.removed, "whoever knows that can bring it back");
        }
        try (Phone phone = new Phone()) {
            phone.submit("a", REF, "one", 0);
            phone.providers.away = true;
            String late = id(phone.unpublished("b", REF, "two", 1).getDetails());
            phone.providers.away = false;
            phone.providers.removed = true;
            phone.next();
            check(phone.status(late).equals("superseded") && phone.providers.removed && phone.providers.events == 5, "nor does a retry: " + phone.build(late));
        }
        try (Phone phone = new Phone()) {
            // The card that arrived without a word was removed before the next build finds it there.
            phone.submit("a", REF, "one", 0);
            phone.providers.silent = true;
            phone.unpublished("b", REF, "two", 1);
            phone.providers.silent = false;
            phone.providers.away = true;
            String late = id(phone.unpublished("c", REF, "three", 2).getDetails());
            phone.providers.away = false;
            phone.providers.removed = true;
            while (!phone.due.isEmpty()) phone.next();
            check(phone.status(late).equals("superseded") && phone.providers.removed && phone.providers.events == 6, "nor another build: " + phone.build(late));
        }
    }

    private static void aCancelledBuildIsNotShownLater() throws Exception {
        for (boolean restart : new boolean[] {false, true}) {
            try (Phone phone = new Phone()) {
                JSONObject first = phone.submit("a", REF, "one", 0);
                phone.providers.away = true;
                String build = id(phone.unpublished("b", REF, "two", 1).getDetails());
                JSONObject cancelled = phone.cancel(build);
                check(cancelled.getString("state").equals("compiled") && cancelled.getJSONObject("publish").getString("status").equals("cancelled")
                        && cancelled.getJSONObject("publish").getString("code").equals("BUILD_CANCELLED"), "at once: " + cancelled);
                check(phone.view(REF).getString("buildId").equals(id(first)), "and the binding goes back");
                phone.providers.away = false;
                int sent = phone.providers.sent.size();
                if (restart) phone.coordinator = phone.start();
                while (!phone.due.isEmpty()) phone.next();
                check(phone.providers.sent.size() == sent && phone.unpublished("b", REF, "two", 1).getCode().equals("BUILD_CANCELLED"), "nothing is sent any more");
            }
        }
        for (boolean arrives : new boolean[] {false, true}) {
            try (Phone phone = new Phone()) {
                JSONObject first = phone.submit("a", REF, "one", 0);
                phone.providers.publishing = () -> {
                    try {
                        phone.cancel(phone.view(REF).getString("buildId"));
                    } catch (Exception e) {
                        throw new AssertionError(e);
                    }
                };
                if (arrives) {
                    check(phone.submit("b", REF, "two", 1).getString("publication").equals("e:6"), "one that arrives is shown");
                } else {
                    phone.providers.refusal = "STATE_WRITE_FAILED";
                    GenUiUnpublished failure = phone.unpublished("b", REF, "two", 1);
                    check(failure.getCode().equals("BUILD_CANCELLED") && phone.due.isEmpty() && phone.view(REF).getString("buildId").equals(id(first)), "one that does not is not sent again: " + failure.getDetails());
                }
            }
        }
    }

    private static void aRestartGoesOnWithWhatWasLeft() throws Exception {
        try (Phone phone = new Phone()) {
            phone.providers.away = true;
            String build = id(phone.unpublished("r", REF, "one", 0).getDetails());
            phone.providers.away = false;
            phone.coordinator = phone.start();
            check(phone.waits.equals(List.of(2_000L)), "the wait goes on: " + phone.waits);
            phone.next();
            check(phone.status(build).equals("published") && phone.providers.compiled == 1 && phone.providers.events == 5, "shown, and not compiled again");
        }
        for (boolean arrived : new boolean[] {false, true}) {
            try (Phone phone = new Phone()) {
                JSONObject first = phone.submit("a", REF, "one", 0);
                // The process ends while Home has the card.
                phone.providers.publishing = () -> {
                    if (arrived) phone.providers.take(phone.providers.sent.get(1));
                    throw new AssertionError("the process ends");
                };
                Path builds = phone.stored.resolve("builds.json"), bindings = phone.stored.resolve("bindings.json");
                String[] left = new String[2];
                Runnable ends = phone.providers.publishing;
                phone.providers.publishing = () -> {
                    try {
                        left[0] = Files.readString(builds);
                        left[1] = Files.readString(bindings);
                    } catch (IOException e) {
                        throw new AssertionError(e);
                    }
                    ends.run();
                };
                try {
                    phone.submit("b", REF, "two", 1);
                    throw new IllegalStateException("submitted");
                } catch (AssertionError ended) {
                    check(ended.getMessage().equals("the process ends"), ended.toString());
                }
                phone.providers.publishing = () -> {};
                Files.writeString(builds, left[0]);
                Files.writeString(bindings, left[1]);
                phone.coordinator = phone.start();
                String build = phone.view(REF).getString("buildId");
                check(!build.equals(id(first)) && phone.status(build).equals("retry_wait") && phone.waits.equals(List.of(0L)), "asked again at once: " + phone.build(build));
                phone.next();
                check(phone.status(build).equals("published") && phone.providers.events == 6 && phone.providers.compiled == 2, "once, whether or not it had arrived");
            }
        }
        try (Phone phone = new Phone()) {
            // The process ended after the build was to be shown and before the presentation was bound to it.
            JSONObject first = phone.submit("a", REF, "one", 0);
            Path builds = phone.stored.resolve("builds.json"), bindings = phone.stored.resolve("bindings.json"), blocked = phone.stored.resolve("bindings.json.tmp");
            String bound = Files.readString(bindings);
            Files.createDirectories(blocked);
            GenUiUnpublished failure = phone.unpublished("b", REF, "two", 1);
            String build = id(failure.getDetails());
            check(failure.getCode().equals("STORAGE_UNAVAILABLE") && phone.providers.sent.size() == 1, "nothing is sent for a binding that is not stored: " + failure.getDetails());
            Files.delete(blocked);
            check(Files.readString(bindings).equals(bound) && Files.readString(builds).contains(build), "the intent is stored, the binding is not");
            phone.coordinator = phone.start();
            check(phone.view(REF).getString("buildId").equals(id(first)), "still the earlier version");
            while (!phone.due.isEmpty()) phone.next();
            check(phone.status(build).equals("published") && phone.view(REF).getString("buildId").equals(build) && phone.providers.compiled == 2, "bound and shown by the next process");
        }
    }

    private static void whatCannotBeShownGivesWayToWhatWas() throws Exception {
        try (Phone phone = new Phone()) {
            JSONObject good = phone.submit("a", REF, "one", 0);
            phone.settle(good, "e:5", "drawn");
            JSONObject before = phone.view(REF);
            check(before.getBoolean("confirmed"), "drawn: " + before);
            phone.providers.refusal = "INVALID_CARD";
            GenUiUnpublished failure = phone.unpublished("b", REF, "two", 1);
            check(failure.getCode().equals("INVALID_CARD") && failure.getDetails().getJSONObject("publish").getString("status").equals("failed"), "at once: " + failure.getDetails());
            check(phone.view(REF).similar(before) && phone.due.isEmpty(), "the whole version before it: " + phone.view(REF));
            check(phone.unpublished("b", REF, "two", 1).getCode().equals("INVALID_CARD") && phone.providers.sent.size() == 2 && phone.providers.compiled == 2, "the same request is told again and does nothing");
        }
        try (Phone phone = new Phone()) {
            phone.providers.refusal = "INVALID_CARD";
            phone.unpublished("a", REF, "one", 0);
            check(phone.view(REF).getString("artifactKey").isEmpty() && phone.view(REF).getLong("projectRevision") == 0 && new JSONObject(Files.readString(phone.stored.resolve("bindings.json"))).isEmpty(), "a first one leaves nothing");
            phone.providers.refusal = "";
            check(phone.submit("b", REF, "two", 0).getString("surface").equals("feed"), "and the next starts from nothing");
        }
        try (Phone phone = new Phone()) {
            JSONObject good = phone.submit("a", REF, "one", 0);
            phone.providers.away = true;
            String first = id(phone.unpublished("b", REF, "two", 1).getDetails()), second = id(phone.unpublished("c", REF, "three", 2).getDetails());
            List<Long> waited = new ArrayList<>();
            while (!phone.due.isEmpty()) {
                waited.add(phone.waits.get(0));
                phone.next();
            }
            check(phone.status(first).equals("superseded") && phone.status(second).equals("failed") && phone.build(second).getJSONObject("publish").getInt("attempt") == 6, "after its retries: " + waited);
            check(phone.view(REF).getString("buildId").equals(id(good)), "back to the last that was shown, not to the one between");
        }
        try (Phone phone = new Phone()) {
            phone.providers.nameless = true;
            check(phone.unpublished("a", REF, "one", 0).getCode().equals("HOME_FEED_INVALID_ANSWER") && phone.view(REF).getString("artifactKey").isEmpty(), "an answer that names no publication is none");
        }
    }

    private static void aPanelIsMadeAndUpdated() throws Exception {
        try (Phone phone = new Phone()) {
            JSONObject made = phone.submit("a", PANEL, "one", 0);
            check(made.getString("panelId").equals("trip") && made.getString("surface").equals("panels") && phone.panel().getLong("sourceVersion") == 1 && phone.panel().getString("title").equals("one"), "made: " + made);
            JSONObject next = phone.submit("b", PANEL, "two", 1);
            check(phone.panel().getLong("sourceVersion") == 2 && phone.panel().getJSONObject("nshGenUi").getString("buildId").equals(id(next)), "updated");
            check(phone.submit("b", PANEL, "two", 1).similar(new JSONObject(phone.build(id(next)).toString()).put("replayed", true)) && phone.panel().getLong("sourceVersion") == 2, "told again");
            // The panel knows the turn whose answer made this version: Chat shows the way to it there.
            phone.call("genui/builds/submit", phone.request("c", PANEL, "three", 2).put("threadId", "thread-1").put("turnId", "turn-9"));
            check(phone.panel().getString("originThreadId").equals("thread-1") && phone.panel().getString("updatedTurnId").equals("turn-9"), "the turn of a submit: " + phone.panel());
            // A submit that names no turn is the answer of the one under way, as for a card of the conversation.
            phone.call("genui/turns/active", new JSONObject().put("threadId", "thread-1").put("turnId", "turn-10"));
            phone.call("genui/builds/submit", phone.request("d", PANEL, "four", 3).put("threadId", "thread-1"));
            check(phone.panel().getString("updatedTurnId").equals("turn-10"), "the turn under way: " + phone.panel());
            phone.call("genui/turns/ended", new JSONObject().put("threadId", "thread-1").put("turnId", "turn-10"));
            phone.call("genui/builds/submit", phone.request("e", PANEL, "five", 4).put("threadId", "thread-1"));
            check(phone.panel().getString("updatedTurnId").isEmpty() && phone.panel().getLong("sourceVersion") == 5, "no turn: " + phone.panel());
        }
        try (Phone phone = new Phone()) {
            PanelRegistry.failBefore = "STORAGE_ERROR";
            GenUiUnpublished failure = phone.unpublished("a", PANEL, "one", 0);
            check(failure.getCode().equals("STORAGE_ERROR") && phone.panel() == null, "not made: " + failure.getDetails());
            PanelRegistry.failBefore = null;
            phone.next();
            check(phone.status(id(failure.getDetails())).equals("published") && phone.panel().getLong("sourceVersion") == 1 && phone.providers.compiled == 1, "made later");
        }
        try (Phone phone = new Phone()) {
            PanelRegistry.failBefore = "STORAGE_ERROR";
            phone.unpublished("a", PANEL, "one", 0);
            while (!phone.due.isEmpty()) phone.next();
            check(phone.panel() == null && phone.view(PANEL).getString("artifactKey").isEmpty(), "or never, and then nothing is bound");
        }
    }

    private static void whoeverPublishesItselfIsLeftToIt() throws Exception {
        try (Phone phone = new Phone()) {
            for (String ref : List.of(REF, "feed:rec.connector.mail")) {
                JSONObject build = phone.call("genui/builds/submit", phone.request("r " + ref, ref, "one", 0).put("skipAutoPublish", true));
                check(build.getString("state").equals("compiled") && !build.has("publish") && !build.has("feedCardId"), "compiled and nothing else: " + build);
            }
            check(!phone.submit("chat", "chat:t:1", "one", 0).has("publish"), "Chat shows its own");
            check(phone.providers.sent.isEmpty() && phone.due.isEmpty(), "Home hears nothing");
        }
    }

    private static void receiptsWaitUntilItIsKnownWhatIsShown() throws Exception {
        try (Phone phone = new Phone()) {
            JSONObject first = phone.submit("a", REF, "one", 0);
            String[] meanwhile = new String[1];
            phone.providers.publishing = () -> {
                try {
                    meanwhile[0] = phone.settle(first, "e:5", "drawn");
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
            };
            phone.providers.refusal = "STATE_WRITE_FAILED";
            phone.unpublished("b", REF, "two", 1);
            check(meanwhile[0].equals("retry") && phone.settle(first, "e:5", "drawn").equals("retry"), "nobody can say yet whether it is still the card");
            phone.providers.refusal = "INVALID_CARD";
            phone.next();
            check(phone.settle(first, "e:5", "drawn").equals("applied") && phone.view(REF).getBoolean("confirmed"), "it is");
        }
    }

    private static void requestsAtOnceShareOneAttempt() throws Exception {
        try (Phone phone = new Phone()) {
            phone.providers.away = true;
            String build = id(phone.unpublished("r", REF, "one", 0).getDetails());
            phone.providers.away = false;
            CountDownLatch begun = new CountDownLatch(1), goOn = new CountDownLatch(1);
            phone.providers.publishing = () -> {
                begun.countDown();
                try {
                    goOn.await();
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
            };
            Callable<JSONObject> submit = () -> phone.submit("r", REF, "one", 0);
            FutureTask<JSONObject> first = new FutureTask<>(submit), second = new FutureTask<>(submit);
            new Thread(first).start();
            begun.await();
            Thread waiting = new Thread(second);
            waiting.start();
            while (waiting.getState() != Thread.State.WAITING) Thread.sleep(1);
            goOn.countDown();
            check(first.get().similar(second.get()) && id(first.get()).equals(build) && phone.providers.sent.size() == 1, "one card sent, one answer: " + second.get());
        }
    }

    public static void main(String[] args) throws Exception {
        aCardWaitsForAHomeThatIsAway();
        anAnswerThatGotLostAddsNothing();
        anEarlierBuildDoesNotReplaceALaterOne();
        aBuildPublishedAgainBySomebodyElseIsNotReplaced();
        aBuildThatWasHeardOfIsNotTakenForALostOne();
        whatChangesDuringACompilationStays();
        whatTheUserRemovedStaysRemoved();
        aCancelledBuildIsNotShownLater();
        aRestartGoesOnWithWhatWasLeft();
        whatCannotBeShownGivesWayToWhatWas();
        aPanelIsMadeAndUpdated();
        whoeverPublishesItselfIsLeftToIt();
        receiptsWaitUntilItIsKnownWhatIsShown();
        requestsAtOnceShareOneAttempt();
        System.out.println("PublicationsTest passed");
    }
}
