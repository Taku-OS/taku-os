package org.agentos.webpreview;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

public final class ProjectStoreTest {
    interface Action { void run() throws Exception; }

    private static void check(boolean condition) {
        if (!condition) throw new AssertionError("Unexpected project state");
    }

    private static void rejects(String code, Action action) throws Exception {
        try {
            action.run();
            throw new AssertionError("Expected " + code);
        } catch (IOException expected) {
            if (!code.equals(expected.getMessage())) throw expected;
        }
    }

    private static Map<String, byte[]> page(String text) {
        return Map.of("index.html", text.getBytes(UTF_8));
    }

    private static void namesAndLimits(ProjectStore store) throws Exception {
        check(!ProjectStore.validProject(null) && !ProjectStore.validPath(null) && !ProjectStore.validRevision(null));
        check(ProjectStore.validProject("a" + "-".repeat(47)));
        for (String name : List.of("", "/", "../a", ".", "A", "a_b", "-app", "app\n", "0app", "a".repeat(49))) {
            check(!ProjectStore.validProject(name));
            rejects("INVALID_PROJECT", () -> store.save(name, "", page("x")));
        }
        for (String path : List.of("index.html", "main.js", "mod.mjs", "a/game-v2.1.css", "font_1.json",
                "A.png", "pic.jpg", "pic.jpeg", "photo.webp")) check(ProjectStore.validPath(path));
        for (String path : List.of("", "/index.html", "foo.html", "../main.js", "img/./main.js", "x//main.js",
                ".private.js", "x\\y.js", "%2e%2e/a.js", "x?y.js", "x.js#q", "a.js\n", "a\0.js", "vendor/local.js",
                "Vendor/shadow.js", "data.svg", "x.apk", "a.XML", "a".repeat(62) + ".js", "a/".repeat(95) + "a.js")) {
            check(!ProjectStore.validPath(path));
            rejects("INVALID_FILE", () -> store.save("app", "", Map.of("index.html", new byte[1], path, new byte[1])));
        }
        check(!ProjectStore.validRevision("a".repeat(63)) && !ProjectStore.validRevision("A".repeat(64)));
        rejects("MISSING_ENTRY", () -> store.save("app", "", Map.of("src.js", new byte[1])));
        rejects("MISSING_ENTRY", () -> store.save("app", "", page("")));
        rejects("SNAPSHOT_TOO_LARGE", () -> store.save("app", "", Map.of("index.html", new byte[2 << 20], "b.js", new byte[1])));
        Map<String, byte[]> many = new LinkedHashMap<>(page("x"));
        for (int i = 0; i < 64; i++) many.put(i + ".js", new byte[0]);
        rejects("FILE_LIMIT", () -> store.save("app", "", many));
        check(store.projects().isEmpty() && store.current("app").isEmpty());
        many.remove("0.js");
        many.put("blob.png", new byte[(2 << 20) - 1]);
        many.remove("1.js");
        String v = store.save("limit", "", many);
        check(store.read("limit", v).size() == 64);
    }

    private static void versions(Path root, ProjectStore store) throws Exception {
        Map<String, byte[]> first = new LinkedHashMap<>(page("first"));
        first.put("nested/image.png", new byte[]{0, 1, -1});
        String a = store.save("demo", "", first);
        check(ProjectStore.validRevision(a));
        Map<String, byte[]> reversed = new LinkedHashMap<>();
        reversed.put("nested/image.png", first.get("nested/image.png"));
        reversed.putAll(page("first"));
        check(a.equals(store.save("demo", a, reversed)));
        first.get("nested/image.png")[0] = 7;
        store.read("demo", a).get("nested/image.png")[1] = 8;
        check(Arrays.equals(new byte[]{0, 1, -1}, store.read("demo", a).get("nested/image.png")));
        rejects("REVISION_CONFLICT", () -> store.save("demo", "", page("clobber")));
        String b = store.save("demo", a, page("second"));
        check(!b.equals(a) && store.read("demo", b).size() == 1);
        rejects("REVISION_CONFLICT", () -> store.save("demo", a, page("stale edit")));
        rejects("REVISION_CONFLICT", () -> store.restore("demo", a, a));
        String other = store.save("other", "", page("private"));
        rejects("UNKNOWN_REVISION", () -> store.read("other", a));
        rejects("UNKNOWN_REVISION", () -> store.read("demo", "../other/" + other));
        rejects("UNKNOWN_REVISION", () -> store.restore("demo", b, other));
        check(store.current("demo").equals(b));
        store.restore("demo", b, a);
        check(new ProjectStore(root.toFile()).current("demo").equals(a));
        check(store.history("demo").equals(List.of(a, b)));
        String c = store.save("demo", a, page("third"));
        check(store.history("demo").equals(List.of(a, b, c)));
        check(Arrays.equals("second".getBytes(UTF_8), store.read("demo", b).get("index.html")));
        check(store.projects().equals(List.of("demo", "limit", "other")));
    }

    private static void interruptedAndCorrupted(Path root, ProjectStore store) throws Exception {
        String a = store.save("crash", "", page("stable"));
        String b = store.save("crash", a, page("update"));
        Path dir = root.resolve("crash");
        Files.writeString(dir.resolve("catalog"), a + "\n" + a + "\n"); // Kill before the catalog rename.
        Files.writeString(dir.resolve(".pending"), "partial");
        check(store.current("crash").equals(a));
        rejects("UNKNOWN_REVISION", () -> store.read("crash", b));
        check(b.equals(store.save("crash", a, page("update"))));
        check(!Files.exists(dir.resolve(".pending")));
        Files.writeString(dir.resolve(a), "corrupted");
        rejects("SNAPSHOT_CORRUPTED", () -> store.read("crash", a));
        rejects("SNAPSHOT_CORRUPTED", () -> store.restore("crash", b, a));
        rejects("SNAPSHOT_CORRUPTED", () -> store.save("crash", b, page("stable")));
        check(store.current("crash").equals(b));
        Path linked = root.resolve("link");
        Files.createSymbolicLink(linked, dir);
        rejects("INVALID_PROJECT_DIRECTORY", () -> store.read("link", b));
        rejects("INVALID_PROJECT_DIRECTORY", () -> store.save("link", b, page("x")));
        Files.delete(dir.resolve(a));
        Files.createSymbolicLink(dir.resolve(a), dir.resolve(b));
        rejects("INVALID_STORE_FILE", () -> store.read("crash", a));
        Files.writeString(dir.resolve("catalog"), "broken metadata");
        rejects("INVALID_CATALOG", () -> store.save("crash", "", page("x")));
        String fresh = store.save("fresh", "", page("independent"));
        check(store.current("fresh").equals(fresh) && store.projects().contains("fresh"));
    }

    private static void contention(Path root) throws Exception {
        var executor = Executors.newFixedThreadPool(2);
        try {
            ProjectStore store = new ProjectStore(root.toFile());
            String base = store.save("shared", "", page("base"));
            CountDownLatch start = new CountDownLatch(1);
            var left = executor.submit(() -> race(root, base, "left", start));
            var right = executor.submit(() -> race(root, base, "right", start));
            start.countDown();
            check(left.get() != right.get());
            check(store.history("shared").size() == 2);
        } finally {
            executor.shutdownNow();
        }
    }

    private static boolean race(Path root, String base, String text, CountDownLatch start) throws Exception {
        start.await();
        try {
            new ProjectStore(root.toFile()).save("shared", base, page(text));
            return true;
        } catch (IOException failure) {
            if (!"REVISION_CONFLICT".equals(failure.getMessage())) throw failure;
            return false;
        }
    }

    private static void quotas(Path root) throws Exception {
        ProjectStore store = new ProjectStore(root.toFile());
        for (int i = 0; i < 32; i++) store.save("p" + i, "", page("first"));
        rejects("PROJECT_LIMIT", () -> store.save("extra", "", page("first")));
        String initial = store.current("p0");
        for (int i = 1; i < 128; i++) store.save("p0", store.current("p0"), page("v" + i));
        String last = store.current("p0");
        rejects("REVISION_LIMIT", () -> store.save("p0", last, page("extra")));
        store.restore("p0", last, initial);
        check(store.current("p0").equals(initial) && store.history("p0").size() == 128);
        try (RandomAccessFile file = new RandomAccessFile(root.resolve("p1").resolve("0".repeat(64)).toFile(), "rw")) {
            file.setLength(32 * 1024 * 1024);
        }
        rejects("PROJECT_TOO_LARGE", () -> store.save("p1", store.current("p1"), page("extra")));
    }

    public static void main(String[] args) throws Exception {
        Path root = Path.of(args[0]);
        ProjectStore store = new ProjectStore(root.toFile());
        namesAndLimits(store);
        versions(root, store);
        contention(root);
        interruptedAndCorrupted(root, store);
        quotas(root.resolveSibling("quotas"));
        System.out.println("Project paths, quotas, snapshot integrity, publication, restore, isolation and write conflicts passed.");
    }
}
