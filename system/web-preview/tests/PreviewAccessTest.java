package org.agentos.webpreview;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Map;
import org.json.JSONObject;

/** Real store and foreground gate. Android's receipt and native handoff calls are test doubles. */
public final class PreviewAccessTest implements PreviewAccess.Host {
    private static final String PROJECT = "preview-toy";
    private final ArrayDeque<Runnable> work = new ArrayDeque<>(), ui = new ArrayDeque<>();
    private final String revision;
    private final PreviewAccess access;
    private final JSONObject answer;
    private String rejection, result, lastKey, denied, reported;
    private int visible, bound, checks, requests;

    private static void check(boolean ok) { if (!ok) throw new AssertionError(); }

    private PreviewAccessTest(ProjectStore store, String target, boolean claw) throws Exception {
        revision = target;
        answer = new JSONObject().put("project", PROJECT).put("revision", target).put("claw", claw);
        access = new PreviewAccess(PROJECT, target, store, this, work::add, ui::add);
        result = "OK";
    }

    @Override public String receipt(String id, String version) throws IOException {
        check(PROJECT.equals(id) && revision.equals(version));
        checks++;
        if (rejection != null) throw new IOException(rejection);
        return answer.toString();
    }

    @Override public String shareWeb(String key) {
        requests++;
        lastKey = key;
        return result;
    }

    @Override public void show(ProjectStore.Snapshot files) {
        visible++;
        if (!files.blobs().isEmpty()) bound++;
    }

    @Override public void deny(String reason) { denied = reason; }

    @Override public void reviewed(String reply) { reported = reply; }

    private void drain() {
        while (!work.isEmpty()) work.remove().run();
        while (!ui.isEmpty()) ui.remove().run();
    }

    private void open() {
        access.resume();
        check(!access.share());
        drain();
    }

    public static void main(String[] args) throws Exception {
        Path dir = Files.createDirectory(Path.of(args[0]));
        ProjectStore store = new ProjectStore(dir.resolve("projects").toFile());
        String toy = ClawAssetsTest.saveToy(dir, store, PROJECT);
        // The latest version is now an ordinary page, deliberately different from the message target.
        String page = store.save(PROJECT, toy, Map.of("index.html", new byte[]{42}));
        PreviewAccessTest t = new PreviewAccessTest(store, toy, true);
        t.open();
        check(t.visible == 1 && t.bound == 1 && t.requests == 0);
        check(t.access.share() && !t.access.share() && t.requests == 0);
        t.drain();
        check("OK".equals(t.reported) && t.requests == 1 && t.checks == 2 && !t.access.share());
        check((PROJECT + "@" + toy).equals(t.lastKey));
        // Cancel review externally, then return to the still-open game.
        t.access.pause();
        check(!t.access.share());
        t.open();
        check(t.checks == 3 && t.requests == 1 && t.visible == 2);
        check(t.access.share());
        t.drain();
        check(t.requests == 2 && t.checks == 4 && (PROJECT + "@" + toy).equals(t.lastKey));
        System.out.println("PASS original delivered revision, double tap suppressed, return from review, same target");

        t = new PreviewAccessTest(store, page, false);
        t.open();
        check(t.visible == 1 && t.bound == 0 && !t.access.share() && t.requests == 0);
        t = new PreviewAccessTest(store, page, true);
        t.open();
        check(t.visible == 0 && !t.access.share());
        for (String field : new String[]{"project", "revision", "claw"}) {
            t = new PreviewAccessTest(store, toy, true);
            t.answer.put(field, field.equals("claw") ? "true" : page);
            t.open();
            check(t.visible == 0 && "WRONG_RECEIPT".equals(t.denied) && !t.access.share());
        }
        t = new PreviewAccessTest(store, "f".repeat(64), true);
        t.open();
        check(t.visible == 0 && t.checks == 0 && !t.access.share());
        t = new PreviewAccessTest(store, toy, true);
        t.rejection = "NOT_DELIVERED";
        t.open();
        check(t.visible == 0 && t.requests == 0 && !t.access.share());
        System.out.println("PASS ordinary page has no share, malformed, mismatched, unknown and undelivered versions denied");

        t = new PreviewAccessTest(store, toy, true);
        t.open();
        t.access.pause();
        t.rejection = "ACCOUNT_CHANGED";
        t.open();
        check("ACCOUNT_CHANGED".equals(t.denied) && t.visible == 1 && !t.access.share());
        t = new PreviewAccessTest(store, toy, true);
        t.open();
        check(t.access.share());
        t.rejection = "ACCOUNT_CHANGED";
        t.drain();
        check("ACCOUNT_CHANGED".equals(t.denied) && t.requests == 0 && !t.access.share());
        t = new PreviewAccessTest(store, toy, true);
        t.open();
        t.result = "ACCOUNT_CHANGED";
        check(t.access.share());
        t.drain();
        check("ACCOUNT_CHANGED".equals(t.denied) && t.requests == 1 && !t.access.share());
        System.out.println("PASS account lost at resume, before native handoff and during native handoff");

        t = new PreviewAccessTest(store, toy, true);
        t.access.resume();
        t.work.remove().run();
        t.access.pause();
        t.drain();
        check(t.visible == 0 && !t.access.share());
        t.open();
        check(t.access.share());
        t.access.pause();
        t.drain();
        check(t.requests == 0);
        t.open();
        check(t.access.share());
        t.work.remove().run();
        t.access.pause();
        t.drain();
        check(t.requests == 1 && t.reported == null && !t.access.share());
        System.out.println("PASS stale foreground result, cancelled queued share and stale handoff callback discarded");

        t = new PreviewAccessTest(store, toy, true);
        t.open();
        for (String failure : new String[]{"BUSY", "PERMISSION_REQUIRED", "UNTRUSTED", "UNAVAILABLE", null}) {
            t.result = failure;
            check(t.access.share() && !t.access.share());
            t.drain();
            check((failure == null ? "UNAVAILABLE" : failure).equals(t.reported));
        }
        check(t.requests == 5 && t.checks == 6 && t.denied == null);
        System.out.println("PASS busy, permission, signature and unavailability recover only through fresh checks");
    }
}
