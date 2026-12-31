package org.agentos.nshgenui;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import kotlin.Unit;
import org.agentos.genui.RenderTarget;
import org.json.JSONObject;

/** Nothing reaches a view that shows another version than the one it was meant for. */
public final class MountedProjectsTest {
    private static final RenderTarget CHAT = new RenderTarget("chat:t:1", "plan", 2, "art-2", "bld-2", null);
    private static final RenderTarget FEED = new RenderTarget("feed:gate", "gate", 1, "art-1", "bld-1", "e:4");

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static final class View implements MountedProject {
        final RenderTarget target;
        final List<String> received = new ArrayList<>();
        volatile boolean mounted = true, takes = true;

        View(RenderTarget target) { this.target = target; }

        @Override public RenderTarget getTarget() { return target; }
        @Override public boolean isMounted() { return mounted; }
        @Override public void destroy() { mounted = false; }

        boolean send(String message) {
            if (takes) received.add(message);
            return takes;
        }
    }

    /** The registry on a render thread of its own, as in the host. */
    private static final class Host implements AutoCloseable {
        final AtomicReference<Thread> thread = new AtomicReference<>();
        final ExecutorService looper = Executors.newSingleThreadExecutor(work -> {
            Thread made = new Thread(work, "render");
            thread.set(made);
            return made;
        });
        final MountedProjects<View> projects;

        Host(long patienceMs) {
            projects = new MountedProjects<>(new RenderThread(() -> Thread.currentThread() == thread.get(), work -> {
                looper.execute(work);
                return Unit.INSTANCE;
            }, patienceMs));
        }

        View show(RenderTarget target) {
            View view = new View(target);
            projects.register(view);
            return view;
        }

        Delivery send(RenderTarget target) { return projects.sendIfCurrent(target, view -> view.send("message")); }

        @Override public void close() { looper.shutdownNow(); }
    }

    private static void theVersionThatIsShownIsSentTo() {
        try (Host host = new Host(5_000)) {
            // An inline Feed card, a card in Chat, and the dedicated screen, whose ref is any other.
            for (RenderTarget target : List.of(FEED, CHAT, new RenderTarget("dedicated:editor", "editor", 1, "art-e", "bld-e", null))) {
                View view = host.show(target);
                check(host.send(target) == Delivery.SENT && view.received.equals(List.of("message")), "sent to " + target);
            }
            View feed = host.show(FEED);
            feed.takes = false;
            check(host.send(FEED) == Delivery.REFUSED, "a view that does not take it is no delivery");
        }
    }

    private static void anotherVersionUnderTheSameReferenceGetsNothing() {
        String ref = FEED.getPresentationRef();
        for (RenderTarget shown : List.of(
                new RenderTarget(ref, "other", 1, "art-1", "bld-1", "e:4"),
                new RenderTarget(ref, "gate", 2, "art-1", "bld-1", "e:4"),
                new RenderTarget(ref, "gate", 1, "art-9", "bld-1", "e:4"),
                new RenderTarget(ref, "gate", 1, "art-1", "bld-9", "e:4"),
                new RenderTarget(ref, "gate", 1, "art-1", "", "e:4"),
                new RenderTarget(ref, "gate", 1, "art-1", "bld-1", "e:5"),
                new RenderTarget(ref, "gate", 1, "art-1", "bld-1", null))) {
            try (Host host = new Host(5_000)) {
                View before = host.show(FEED), now = host.show(shown);
                check(host.send(FEED) == Delivery.OTHER_VERSION && before.received.isEmpty() && now.received.isEmpty(), "nothing is sent to " + shown);
            }
        }
    }

    /** The same build is published again with other data: what was meant for the card before does not reach it. */
    private static void aTargetWithoutItsPublicationIsNoWildcard() {
        RenderTarget unnamed = new RenderTarget(FEED.getPresentationRef(), "gate", 1, "art-1", "bld-1", null);
        for (RenderTarget shown : List.of(FEED, unnamed)) {
            try (Host host = new Host(5_000)) {
                View view = host.show(shown);
                check(host.send(unnamed) == Delivery.OTHER_VERSION && view.received.isEmpty(), "a Feed card is not sent what does not name its publication: " + shown);
            }
        }
        try (Host host = new Host(5_000)) {
            RenderTarget again = new RenderTarget(FEED.getPresentationRef(), "gate", 1, "art-1", "bld-1", "e:5");
            View before = host.show(FEED);
            check(host.send(FEED) == Delivery.SENT, "sent while it is shown");
            View now = host.show(again);
            check(host.send(FEED) == Delivery.OTHER_VERSION && before.received.size() == 1 && now.received.isEmpty() && host.send(again) == Delivery.SENT, "and not once the build is published again");
        }
        try (Host host = new Host(5_000)) {
            View view = host.show(new RenderTarget(CHAT.getPresentationRef(), "plan", 2, "art-2", "bld-2", "e:4"));
            check(host.send(CHAT) == Delivery.OTHER_VERSION && view.received.isEmpty(), "nor any other view that names a publication");
        }
    }

    private static void aViewThatIsNotMountedGetsNothing() {
        try (Host host = new Host(5_000)) {
            check(host.send(CHAT) == Delivery.NOT_MOUNTED, "nothing was ever shown");
            View loading = host.show(CHAT);
            loading.mounted = false;
            check(host.send(CHAT) == Delivery.NOT_MOUNTED && loading.received.isEmpty(), "it has not drawn yet");
            View closed = host.show(CHAT);
            check(host.projects.close(CHAT.getPresentationRef()) && !closed.mounted, "closed");
            check(host.send(CHAT) == Delivery.NOT_MOUNTED && closed.received.isEmpty(), "and gone");
            View first = host.show(CHAT), second = host.show(CHAT);
            host.projects.unregister(first);
            check(host.send(CHAT) == Delivery.SENT && second.received.size() == 1, "the end of the view before does not take the next one away");
        }
    }

    /** What was sent waits for the render thread while the card is replaced there: it is held to what is shown then. */
    private static void aCardReplacedJustBeforeSendingGetsNothing() throws Exception {
        for (RenderTarget next : new RenderTarget[] {new RenderTarget(CHAT.getPresentationRef(), "plan", 3, "art-3", "bld-3", null), null}) {
            try (Host host = new Host(5_000)) {
                View before = host.show(CHAT);
                CountDownLatch held = new CountDownLatch(1), busy = new CountDownLatch(1);
                List<View> shown = new ArrayList<>();
                host.looper.execute(() -> {
                    busy.countDown();
                    try { held.await(); } catch (InterruptedException stopped) { return; }
                    if (next == null) host.projects.close(CHAT.getPresentationRef()); else shown.add(host.show(next));
                });
                busy.await();
                AtomicReference<Delivery> delivery = new AtomicReference<>();
                Thread sender = new Thread(() -> delivery.set(host.send(CHAT)));
                sender.start();
                while (sender.getState() != Thread.State.TIMED_WAITING) Thread.sleep(1);
                held.countDown();
                sender.join();
                check(delivery.get() == (next == null ? Delivery.NOT_MOUNTED : Delivery.OTHER_VERSION), "refused: " + delivery.get());
                check(before.received.isEmpty() && shown.stream().allMatch(view -> view.received.isEmpty()), "neither view got it");
            }
        }
    }

    private static void whatIsReportedAsNotSentIsNeverSentLater() throws Exception {
        try (Host host = new Host(20)) {
            CountDownLatch held = new CountDownLatch(1);
            View view = new View(CHAT);
            host.looper.submit(() -> host.projects.register(view)).get();
            host.looper.execute(() -> { try { held.await(); } catch (InterruptedException stopped) { } });
            check(host.send(CHAT) == Delivery.BUSY, "the render thread hangs");
            held.countDown();
            host.looper.submit(() -> { }).get(5, TimeUnit.SECONDS);
            check(view.received.isEmpty(), "and does not catch up on it");
        }
    }

    private static void aTargetNamesItsVersionCompletely() {
        check(FEED.equals(RenderTarget.Companion.from(FEED.toJson())) && CHAT.equals(RenderTarget.Companion.from(CHAT.toJson())), "read back as it was written");
        for (String field : List.of("presentationRef", "projectId", "projectRevision", "artifactKey", "buildId")) {
            JSONObject raw = FEED.toJson();
            raw.remove(field);
            check(RenderTarget.Companion.from(raw) == null, "no target without " + field);
        }
    }

    public static void main(String[] args) throws Exception {
        theVersionThatIsShownIsSentTo();
        anotherVersionUnderTheSameReferenceGetsNothing();
        aTargetWithoutItsPublicationIsNoWildcard();
        aViewThatIsNotMountedGetsNothing();
        aCardReplacedJustBeforeSendingGetsNothing();
        whatIsReportedAsNotSentIsNeverSentLater();
        aTargetNamesItsVersionCompletely();
        System.out.println("MountedProjectsTest passed");
    }
}
