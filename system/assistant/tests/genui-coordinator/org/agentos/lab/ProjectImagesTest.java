package org.agentos.lab;

import android.content.ContentResolver;
import android.content.Context;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;
import java.util.function.Supplier;
import java.util.stream.Stream;
import kotlin.Unit;
import org.agentos.assistant.GenUiCoordinator;
import org.agentos.genui.GenUiToolchain;
import org.json.JSONArray;
import org.json.JSONObject;

/** The pictures a project names by reference: whose they are, how they reach the compiler, and how long they stay. */
public final class ProjectImagesTest {
    private static final String ADA = "account-ada", BOB = "account-bob";
    private static final GenUiCoordinator.Caller OWNER = GenUiCoordinator.Caller.owner(0);
    private static final long DAY = 86_400_000L;

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private interface Action { Object run() throws Exception; }

    private static void refused(Action action, String code) throws Exception {
        try {
            action.run();
        } catch (IOException expected) {
            check(code.equals(expected.getMessage()), code + " instead of " + expected.getMessage());
            return;
        }
        throw new AssertionError("accepted instead of " + code);
    }

    private static String sha256(byte[] bytes) throws Exception { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }

    private static byte[] picture(int seed, int size) {
        byte[] bytes = new byte[size];
        new Random(seed).nextBytes(bytes);
        return bytes;
    }

    /** Takes the compiler's request the way CompilerProvider does: the argument, and files beside it. */
    private static final class RenderHost extends ContentResolver {
        JSONObject request;
        int requests;
        final Map<String, byte[]> files = new LinkedHashMap<>();

        @Override public String answer(String authority, String method, String argument) {
            return switch (method) {
                case "feed/projects" -> new JSONObject().put("ok", true).put("result", new JSONObject().put("cardIds", new JSONArray()).put("projects", new JSONArray()).put("eventCursor", "e:1")).toString();
                case "view/list" -> new JSONObject().put("ok", true).put("result", new JSONObject().put("views", new JSONArray())).toString();
                default -> new JSONObject().put("ok", true).put("result", new JSONObject()).toString();
            };
        }

        @Override public String answer(String authority, String method, String argument, Bundle extras) {
            if (!method.equals("bundle")) return answer(authority, method, argument);
            check(argument.length() < 16_384, "no picture travels in the argument");
            request = new JSONObject(argument);
            requests++;
            files.clear();
            Bundle given = extras == null ? new Bundle() : extras.getBundle("assetFiles");
            for (String path : given.keySet()) files.put(path, given.getFile(path).readAll());
            return new JSONObject().put("ok", true).put("result", GenUiToolchain.INSTANCE.stamp(new JSONObject().put("artifactKey", request.getString("artifactKey")))).toString();
        }
    }

    private static final class Phone implements AutoCloseable {
        final Path root = Files.createTempDirectory("taku-project-images"), cache = Files.createDirectories(root.resolve("cache"));
        final Path projects = root.resolve("nsh-genui/projects.json"), snapshots = root.resolve("nsh-genui/images");
        final RenderHost host = new RenderHost();
        final ArrayDeque<Runnable> background = new ArrayDeque<>();
        String account = ADA;
        /** Asked each time the Assistant reads who is signed in; a test replaces it to change the account in the middle of a submit. */
        Supplier<String> signedIn = () -> account;
        long now = System.currentTimeMillis();
        private int submissions;
        GenUiCoordinator coordinator = start();

        Phone() throws IOException {}

        GenUiCoordinator start() {
            return new GenUiCoordinator(new Context(root.toFile(), host), (delay, work) -> { background.add(work); return Unit.INSTANCE; },
                    (request, deadline) -> { throw new UnsupportedOperationException(); }, () -> signedIn.get(), () -> now, cache.toFile());
        }

        /** What the broker's CardMedia leaves behind for a picture {@code account} fetched. */
        String fetched(String account, byte[] bytes, String format) throws Exception {
            String owner = sha256(account.getBytes(StandardCharsets.UTF_8)), id = sha256((owner + "\n" + sha256(bytes)).getBytes(StandardCharsets.UTF_8));
            Files.write(cache.resolve(id + "." + format), bytes);
            Files.writeString(cache.resolve(id + ".json"), new JSONObject().put("id", id).put("owner", owner).put("sha256", sha256(bytes))
                    .put("format", format).put("expiresAt", now + DAY).toString());
            return "taku-media://cache/" + id;
        }

        void forget() throws Exception {
            try (Stream<Path> files = Files.list(cache)) { for (Path file : files.toList()) Files.delete(file); }
        }

        JSONObject request(JSONObject assets) {
            JSONObject project = new JSONObject().put("purpose", "Hotel").put("files", new JSONObject().put("App.tsx", "mount(App);")).put("assets", assets);
            return new JSONObject().put("requestId", "req-" + ++submissions).put("presentationRef", "panel:p" + submissions).put("expectedProjectRevision", 0).put("project", project);
        }

        JSONObject submit(JSONObject request) throws Exception { return coordinator.call("genui/builds/submit", request, OWNER); }
        JSONObject submit(String path, String ref) throws Exception { return submit(request(named(path, ref))); }

        /** Leaves the picture {@code ref} names in the cache with {@code owner} in its record, or none for null. */
        void disown(String ref, Object owner) throws Exception {
            Path record = cache.resolve(ref.substring(19) + ".json");
            Files.writeString(record, new JSONObject(Files.readString(record)).put("owner", owner).toString());
        }

        long kept() throws Exception {
            if (!Files.isDirectory(snapshots)) return 0;
            try (Stream<Path> files = Files.list(snapshots)) { return files.count(); }
        }

        @Override public void close() throws Exception {
            check(ParcelFileDescriptor.open == 0, "every file given to the compiler is closed again");
            try (Stream<Path> files = Files.walk(root)) {
                for (Path file : files.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(file);
            }
        }
    }

    private static JSONObject named(String path, String ref) { return new JSONObject().put(path, new JSONObject().put("imageRef", ref)); }

    private static boolean warned(JSONObject build, String path) {
        JSONArray warnings = build.optJSONArray("warnings");
        return warnings != null && warnings.length() == 1 && warnings.getJSONObject(0).similar(new JSONObject().put("asset", path).put("code", "IMAGE_UNAVAILABLE"));
    }

    private static void aLargePictureReachesTheCompilerAsAFile() throws Exception {
        try (Phone phone = new Phone()) {
            byte[] cover = picture(1, 1_600_000);
            JSONObject assets = named("assets/cover.jpg", phone.fetched(ADA, cover, "jpg")).put("assets/logo.png", "aWNvbg==");
            JSONObject build = phone.submit(phone.request(assets));
            check(build.getString("state").equals("compiled") && !build.has("warnings"), "it compiles");
            check(phone.host.files.size() == 1 && Arrays.equals(phone.host.files.get("assets/cover.jpg"), cover), "with the whole picture");
            check(phone.host.request.getJSONObject("assets").similar(new JSONObject().put("assets/logo.png", "aWNvbg==")), "and base64 assets stay as they were");
            check(Files.size(phone.projects) < 16_384, "the project is stored without its bytes");
            JSONObject source = phone.coordinator.call("genui/projects/get", new JSONObject().put("projectId", build.getString("projectId")).put("projectRevision", 1), OWNER);
            check(source.getJSONObject("assets").similar(assets), "and is given out the way it was written");
        }
    }

    private static void theSamePictureIsTheSameBundle() throws Exception {
        try (Phone phone = new Phone()) {
            byte[] cover = picture(1, 1000);
            String key = phone.submit("assets/cover.jpg", phone.fetched(ADA, cover, "jpg")).getString("artifactKey");
            phone.account = BOB;
            check(key.equals(phone.submit("assets/cover.jpg", phone.fetched(BOB, cover, "jpg")).getString("artifactKey")), "whatever reference it came by");
            check(phone.kept() == 1, "and it is kept once");
            check(!key.equals(phone.submit("assets/cover.jpg", phone.fetched(BOB, picture(2, 1000), "jpg")).getString("artifactKey")), "another picture is another bundle");
        }
    }

    private static void aProjectOutlivesTheCache() throws Exception {
        try (Phone phone = new Phone()) {
            byte[] cover = picture(3, 5000);
            String ref = phone.fetched(ADA, cover, "png");
            JSONObject request = phone.request(named("assets/cover.png", ref)), build = phone.submit(request);
            phone.now += 2 * DAY;
            phone.forget();
            check(phone.submit(request).getBoolean("replayed"), "a repeated request is answered without its picture");

            JSONObject stored = new JSONObject(Files.readString(phone.projects));
            stored.getJSONObject(build.getString("projectId") + "@1").put("takuUiVersion", "0.9.0");
            Files.writeString(phone.projects, stored.toString());
            phone.host.files.clear();
            phone.coordinator = phone.start();
            phone.coordinator.recompileInBackground();
            while (!phone.background.isEmpty()) phone.background.remove().run();
            check(Arrays.equals(phone.host.files.get("assets/cover.png"), cover), "after an update it compiles with the same picture");
            check(phone.host.request.getString("artifactKey").equals(build.getString("artifactKey")), "under its own key");

            JSONObject origin = new JSONObject().put("projectId", build.getString("projectId")).put("projectRevision", 1);
            JSONObject derived = phone.submit(phone.request(named("assets/other.png", ref)).put("derivedFrom", origin));
            check(!derived.has("warnings") && Arrays.equals(phone.host.files.get("assets/other.png"), cover), "a project made from it goes on using the reference");
            phone.account = BOB;
            check(warned(phone.submit(phone.request(named("assets/cover.png", ref)).put("derivedFrom", origin)), "assets/cover.png"), "but not for another account");
        }
    }

    private static void aPictureBelongsToItsAccount() throws Exception {
        try (Phone phone = new Phone()) {
            String ref = phone.fetched(BOB, picture(4, 100), "jpg");
            for (String account : new String[] {ADA, ""}) {
                phone.account = account;
                refused(() -> phone.submit("assets/cover.jpg", ref), "PERMISSION_DENIED");
            }
            phone.now += 2 * DAY;
            refused(() -> phone.submit("assets/cover.jpg", ref), "PERMISSION_DENIED");
            refused(() -> phone.submit(phone.request(named("assets/cover.jpg", ref)).put("expectedProjectRevision", 7)), "VERSION_CONFLICT");
            check(phone.host.requests == 0 && phone.kept() == 0 && !Files.exists(phone.projects), "nothing of it is read or compiled");
        }
    }

    private static void aPictureThatNamesNoAccountIsRefused() throws Exception {
        try (Phone phone = new Phone()) {
            String ref = phone.fetched(ADA, picture(8, 100), "jpg");
            for (Object owner : new Object[] {null, "", JSONObject.NULL}) {
                phone.disown(ref, owner);
                for (String account : new String[] {ADA, ""}) {
                    phone.account = account;
                    refused(() -> phone.submit("assets/cover.jpg", ref), "PERMISSION_DENIED");
                }
            }
            check(phone.host.requests == 0 && phone.kept() == 0 && !Files.exists(phone.projects), "nothing of it is read or compiled");
        }
    }

    private static void aStoredProjectIsReusedByItsAccountOnly() throws Exception {
        try (Phone phone = new Phone()) {
            byte[] cover = picture(14, 100);
            JSONObject build = phone.submit("assets/cover.jpg", phone.fetched(ADA, cover, "jpg"));
            JSONObject reused = new JSONObject().put("projectId", build.getString("projectId")).put("projectRevision", 1);
            for (String account : new String[] {BOB, ""}) {
                phone.account = account;
                JSONObject request = phone.request(new JSONObject()).put("project", reused);
                refused(() -> phone.submit(request), "PERMISSION_DENIED");
                check(phone.host.requests == 1 && !Files.readString(phone.root.resolve("nsh-genui/builds.json")).contains(request.getString("requestId")), "no build is made of it");
            }
            phone.account = ADA;
            check(phone.submit(phone.request(new JSONObject()).put("project", reused)).getString("state").equals("compiled"), "its own account uses it again");
            check(phone.host.requests == 2 && Arrays.equals(phone.host.files.get("assets/cover.jpg"), cover), "with its picture");

            phone.account = BOB;
            JSONObject plain = phone.submit(phone.request(new JSONObject().put("assets/logo.png", "aWNvbg==")));
            phone.account = ADA;
            JSONObject shared = new JSONObject().put("projectId", plain.getString("projectId")).put("projectRevision", 1);
            check(phone.submit(phone.request(new JSONObject()).put("project", shared)).getString("state").equals("compiled"), "a project without fetched pictures is anyone's on this phone");
        }
    }

    private static void aStoredProjectWaitsForItsAccountToBeCompiledAgain() throws Exception {
        try (Phone phone = new Phone()) {
            byte[] cover = picture(15, 100);
            JSONObject build = phone.submit("assets/cover.jpg", phone.fetched(ADA, cover, "jpg"));
            JSONObject lost = new JSONObject().put("projectId", build.getString("projectId")).put("projectRevision", 1)
                    .put("artifactKey", build.getString("artifactKey")).put("missing", true);
            phone.account = BOB;
            phone.coordinator.call("genui/projects/recompile", lost, OWNER);
            while (!phone.background.isEmpty()) phone.background.remove().run();
            check(phone.host.requests == 1, "the picture is not given out while another account is signed in");
            phone.account = ADA;
            JSONObject answer = phone.coordinator.call("genui/projects/recompile", lost, OWNER);
            check(answer.getBoolean("recompiling"), "the project was not given up");
            while (!phone.background.isEmpty()) phone.background.remove().run();
            check(phone.host.requests == 2 && Arrays.equals(phone.host.files.get("assets/cover.jpg"), cover), "and compiles once its own is back");
        }
    }

    private static void anAccountThatChangesDuringASubmitGetsNothing() throws Exception {
        try (Phone phone = new Phone()) {
            JSONObject request = phone.request(named("assets/cover.jpg", phone.fetched(ADA, picture(16, 100), "jpg")));
            phone.signedIn = () -> Files.exists(phone.root.resolve("nsh-genui/builds.json")) ? BOB : ADA;
            JSONObject build = phone.submit(request);
            check(build.getString("state").equals("failed") && build.getJSONObject("diagnostics").getString("code").equals("PERMISSION_DENIED"), "the build says why: " + build);
            check(phone.host.requests == 0, "the compiler is not asked");
            phone.signedIn = () -> ADA;
            check(phone.submit(request).getString("state").equals("compiled"), "the same request works for its own account");
        }
    }

    private static void aPictureIsCheckedAndRecordedForOneAccount() throws Exception {
        try (Phone phone = new Phone()) {
            byte[] cover = picture(17, 100);
            JSONObject request = phone.request(named("assets/cover.jpg", phone.fetched(ADA, cover, "jpg")));
            ArrayDeque<String> readings = new ArrayDeque<>(Arrays.asList(BOB, ADA));
            phone.signedIn = () -> readings.isEmpty() ? BOB : readings.remove();
            refused(() -> phone.submit(request), "PERMISSION_DENIED");
            check(phone.host.requests == 0 && phone.kept() == 0 && !Files.exists(phone.projects), "Ada's picture does not become Bob's when Ada signs in after the first reading");

            readings.clear();
            readings.add(ADA);
            JSONObject build = phone.submit(request);
            check(build.getJSONObject("diagnostics").getString("code").equals("PERMISSION_DENIED") && phone.host.requests == 0, "Bob, who signs in after it, gets nothing: " + build);
            phone.signedIn = () -> ADA;
            check(phone.submit(request).getString("state").equals("compiled") && Arrays.equals(phone.host.files.get("assets/cover.jpg"), cover), "and it is still Ada's");
        }
    }

    private static void anAccountThatChangesWhileFilesAreOpenedGetsNoFile() throws Exception {
        try (Phone phone = new Phone()) {
            JSONObject request = phone.request(named("assets/cover.jpg", phone.fetched(ADA, picture(18, 100), "jpg"))
                    .put("assets/logo.png", new JSONObject().put("imageRef", phone.fetched(ADA, picture(19, 100), "png"))));
            int[] mostOpen = {0};
            phone.signedIn = () -> {
                mostOpen[0] = Math.max(mostOpen[0], ParcelFileDescriptor.open);
                return ParcelFileDescriptor.open > 0 ? BOB : ADA;
            };
            JSONObject build = phone.submit(request);
            check(mostOpen[0] == 2, "the account is asked for once more when all files are open");
            check(build.getJSONObject("diagnostics").getString("code").equals("PERMISSION_DENIED") && phone.host.requests == 0, "the compiler is not asked: " + build);
            check(ParcelFileDescriptor.open == 0, "and every file is closed again");
        }
    }

    private static void aPictureThatIsGoneLeavesAGrayOne() throws Exception {
        try (Phone phone = new Phone()) {
            String expired = phone.fetched(ADA, picture(5, 100), "jpg"), damaged, evicted;
            phone.now += DAY;
            damaged = phone.fetched(ADA, picture(6, 100), "jpg");
            Files.write(phone.cache.resolve(damaged.substring(19) + ".jpg"), picture(7, 100));
            evicted = phone.fetched(ADA, picture(9, 100), "jpg");
            Files.delete(phone.cache.resolve(evicted.substring(19) + ".jpg"));
            byte[] good = picture(10, 100);
            String present = phone.fetched(ADA, good, "png");
            for (String ref : new String[] {expired, damaged, evicted, "taku-media://cache/" + "0".repeat(64)}) {
                JSONObject build = phone.submit(phone.request(named("assets/cover.jpeg", ref).put("assets/logo.png", new JSONObject().put("imageRef", present))));
                check(build.getString("state").equals("compiled") && warned(build, "assets/cover.jpeg"), "the rest is compiled: " + build);
                byte[] gray = phone.host.files.get("assets/cover.jpeg");
                check(gray[0] == (byte) 0xff && gray[1] == (byte) 0xd8 && javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(gray)).getWidth() == 16, "a JPEG stands in for a JPEG");
                check(Arrays.equals(phone.host.files.get("assets/logo.png"), good), "the other picture is there");
            }
            phone.submit("assets/cover.png", expired);
            check(new String(phone.host.files.get("assets/cover.png"), 1, 3, StandardCharsets.US_ASCII).equals("PNG"), "and a PNG for a PNG");
        }
    }

    private static void onlyAReferenceIsTaken() throws Exception {
        try (Phone phone = new Phone()) {
            String jpg = phone.fetched(ADA, picture(11, 100), "jpg"), png = phone.fetched(ADA, picture(12, 100), "png");
            for (String ref : new String[] {"https://example.com/a.jpg", "file:///data/a.jpg", "content://a/b", "taku-media://crop/" + "0".repeat(64), "taku-media://cache/../" + "0".repeat(64), ""})
                refused(() -> phone.submit("assets/cover.jpg", ref), "INVALID_IMAGE_REF");
            for (Object asset : new Object[] {new JSONObject(), new JSONObject().put("imageRef", jpg).put("sha256", "0"), new JSONObject().put("path", "/data/a.jpg"), 7, new JSONArray()})
                refused(() -> phone.submit(phone.request(new JSONObject().put("assets/cover.jpg", asset))), "INVALID_ASSET");
            refused(() -> phone.submit("assets/cover.jpg", png), "IMAGE_FORMAT_MISMATCH");
            refused(() -> phone.submit("assets/cover.png", jpg), "IMAGE_FORMAT_MISMATCH");
            for (String path : new String[] {"assets/cover.svg", "assets/cover", "assets.png/cover"}) refused(() -> phone.submit(path, png), "IMAGE_FORMAT_MISMATCH");
            JSONObject many = new JSONObject();
            for (int i = 0; i < 6; i++) many.put("assets/" + i + ".jpg", new JSONObject().put("imageRef", jpg));
            check(phone.submit(phone.request(many)).getString("state").equals("compiled") && phone.host.files.size() == 6, "six are taken");
            refused(() -> phone.submit(phone.request(new JSONObject(many.toString()).put("assets/6.jpg", new JSONObject().put("imageRef", jpg)))), "TOO_MANY_IMAGES");
        }
    }

    private static void aPictureGoesWithItsLastProject() throws Exception {
        try (Phone phone = new Phone()) {
            phone.submit("assets/cover.jpg", phone.fetched(ADA, picture(13, 100), "jpg"));
            Files.delete(phone.root.resolve("nsh-genui/bindings.json"));
            phone.coordinator = phone.start();
            phone.now += 3 * DAY;
            phone.coordinator.tidy(phone.now);
            check(phone.kept() == 1, "a project that may still be shown keeps it");
            phone.now += 6 * DAY;
            phone.coordinator.tidy(phone.now);
            check(phone.kept() == 1, "also while it is only marked");
            phone.now += DAY;
            phone.coordinator.tidy(phone.now);
            check(new JSONObject(Files.readString(phone.projects)).isEmpty() && phone.kept() == 0, "with the project it goes");
        }
    }

    public static void main(String[] args) throws Exception {
        aLargePictureReachesTheCompilerAsAFile();
        theSamePictureIsTheSameBundle();
        aProjectOutlivesTheCache();
        aPictureBelongsToItsAccount();
        aPictureThatNamesNoAccountIsRefused();
        aStoredProjectIsReusedByItsAccountOnly();
        aStoredProjectWaitsForItsAccountToBeCompiledAgain();
        anAccountThatChangesDuringASubmitGetsNothing();
        aPictureIsCheckedAndRecordedForOneAccount();
        anAccountThatChangesWhileFilesAreOpenedGetsNoFile();
        aPictureThatIsGoneLeavesAGrayOne();
        onlyAReferenceIsTaken();
        aPictureGoesWithItsLastProject();
        System.out.println("ProjectImagesTest passed");
    }
}
