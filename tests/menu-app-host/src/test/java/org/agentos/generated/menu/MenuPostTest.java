package org.agentos.generated.menu;

import static org.junit.Assert.*;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.zip.ZipFile;
import org.json.*;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36, manifest = Config.NONE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class MenuPostTest {
    private static final String WATCH = "https://www.youtube.com/watch?v=";
    private static final String FIRST = "00000000001";
    private static final String SECOND = "00000000002";
    private static final String TITLE = "Soup at Birch Cafe";
    private static final String ADDRESS = "12 Main St, York";
    private static final String LOCAL_IMAGE = "images/dish.jpg";
    private static final Map<String, byte[]> replies = new ConcurrentHashMap<>();
    private static final Queue<String> requests = new ConcurrentLinkedQueue<>();
    private static final Set<String> stalled = ConcurrentHashMap.newKeySet();
    private static CountDownLatch release;

    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private Path source;
    private Path assets;
    private JSONObject menu;
    private JSONObject dish;
    private String log;

    private static String cover(String id) {
        return "https://i.ytimg.com/vi/" + id + "/hqdefault.jpg";
    }

    @BeforeClass public static void interceptHttpsInTestJvm() {
        URL.setURLStreamHandlerFactory(protocol -> !"https".equals(protocol) ? null : new URLStreamHandler() {
            @Override protected URLConnection openConnection(URL url, Proxy proxy) {
                return openConnection(url);
            }

            @Override protected URLConnection openConnection(URL url) {
                String address = url.toString();
                requests.add(address);
                return new HttpURLConnection(url) {
                    @Override public int getResponseCode() { return replies.containsKey(address) ? 200 : 404; }
                    @Override public InputStream getInputStream() throws IOException {
                        if (stalled.contains(address)) {
                            try {
                                release.await(10, TimeUnit.SECONDS);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                throw new InterruptedIOException();
                            }
                        }
                        return new ByteArrayInputStream(replies.get(address));
                    }
                    @Override public long getContentLengthLong() { return -1; }
                    @Override public void connect() {}
                    @Override public void disconnect() {}
                    @Override public boolean usingProxy() { return false; }
                };
            }
        });
    }

    @Before public void prepareMenu() throws Exception {
        replies.clear();
        requests.clear();
        stalled.clear();
        release = new CountDownLatch(1);
        source = temp.newFolder().toPath();
        Files.createDirectories(source.resolve("images"));
        Files.write(source.resolve(LOCAL_IMAGE), jpeg(12, 8));
        dish = new JSONObject().put("id", "soup").put("name", "Soup").put("priceMinor", 900)
                .put("image", LOCAL_IMAGE).put("ingredients", new JSONArray()).put("recommendations", new JSONArray());
        menu = new JSONObject().put("currency", "USD").put("dishes", new JSONArray().put(dish))
                .put("venue", new JSONObject().put("name", "Birch Cafe").put("placeId", "birch").put("address", ADDRESS));
    }

    @After public void releaseWorkers() { release.countDown(); }

    private static byte[] jpeg(int width, int height) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Bitmap image = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        assertTrue(image.compress(Bitmap.CompressFormat.JPEG, 90, out));
        image.recycle();
        return out.toByteArray();
    }

    private JSONObject post(String platform, String url) throws JSONException {
        JSONObject post = new JSONObject().put("platform", platform).put("url", url).put("verified", true)
                .put("restaurantPlaceId", "birch").put("dishId", "soup").put("author", "Cook").put("title", TITLE);
        dish.getJSONArray("recommendations").put(post);
        return post;
    }

    private JSONObject candidate(String id) throws JSONException {
        return new JSONObject().put("dishId", "soup").put("platform", "YouTube").put("url", WATCH + id)
                .put("indexed", new JSONObject().put("url", WATCH + id).put("title", TITLE).put("excerpt", ADDRESS));
    }

    private static void writeText(Path file, String text) throws IOException {
        Files.write(file, text.getBytes(StandardCharsets.UTF_8));
    }

    private JSONArray prepareAssets() throws Exception {
        Path input = source.resolve("menu.json");
        writeText(input, menu.toString());
        Path project = temp.newFolder().toPath();
        assets = Files.createDirectory(project.resolve("assets"));
        ByteArrayOutputStream diagnostics = new ByteArrayOutputStream();
        PrintStream previous = System.err;
        try (PrintStream capture = new PrintStream(diagnostics, true, StandardCharsets.UTF_8)) {
            System.setErr(capture);
            MenuData.main(new String[]{input.toString(), project.toString()});
        } finally {
            System.setErr(previous);
        }
        log = diagnostics.toString(StandardCharsets.UTF_8);
        byte[] data = Files.readAllBytes(assets.resolve("menu-data.json"));
        return new JSONObject(new String(data, StandardCharsets.UTF_8)).getJSONArray("dishes");
    }

    private void logged(String line) {
        assertTrue(log, log.lines().anyMatch(line::equals));
    }

    @Test public void sharesOneJpegAcrossDishesAndKeepsSuppliedThumbnails() throws Exception {
        post("YouTube", WATCH + FIRST);
        post("YouTube", WATCH + SECOND).put("thumbnail", LOCAL_IMAGE);
        post("Instagram", "https://www.instagram.com/reel/abcde/");
        JSONObject other = new JSONObject(dish.toString()).put("id", "stew");
        JSONObject shorts = other.getJSONArray("recommendations").getJSONObject(0)
                .put("dishId", "stew").put("url", "https://www.youtube.com/shorts/" + FIRST);
        other.put("recommendations", new JSONArray().put(shorts));
        menu.getJSONArray("dishes").put(other);
        replies.put(cover(FIRST), jpeg(36, 24));

        JSONArray dishes = prepareAssets();
        JSONArray posts = dishes.getJSONObject(0).getJSONArray("recommendations");
        String local = posts.getJSONObject(0).getString("thumbnail");
        assertTrue(local, local.matches("images/post-.*\\.jpg"));
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(assets.resolve(local).toString(), bounds);
        assertEquals("image/jpeg", bounds.outMimeType);
        assertEquals(36, bounds.outWidth);
        assertEquals(24, bounds.outHeight);
        assertEquals(local, dishes.getJSONObject(1).getJSONArray("recommendations").getJSONObject(0).getString("thumbnail"));
        assertEquals(LOCAL_IMAGE, posts.getJSONObject(1).getString("thumbnail"));
        assertEquals("", posts.getJSONObject(2).getString("thumbnail"));
        assertEquals(List.of(cover(FIRST)), List.copyOf(requests));
        logged("Menu posts: 4 verified input recommendations");
        logged("Menu post covers: packaged 1 of 1 requested covers");
    }

    @Test public void failedOversizedAndInvalidImagesLeaveOriginalLinks() throws Exception {
        List<String> ids = List.of(FIRST, SECOND, "00000000003");
        for (String id : ids) post("YouTube", WATCH + id);
        replies.put(cover(SECOND), Arrays.copyOf(jpeg(16, 16), 512 * 1024 + 1));
        replies.put(cover(ids.get(2)), new byte[]{1, 2, 3});

        JSONArray posts = prepareAssets().getJSONObject(0).getJSONArray("recommendations");
        assertEquals(ids.size(), posts.length());
        for (int i = 0; i < ids.size(); i++) {
            assertEquals(WATCH + ids.get(i), posts.getJSONObject(i).getString("url"));
            assertEquals("", posts.getJSONObject(i).getString("thumbnail"));
        }
        try (var files = Files.list(assets.resolve("images"))) {
            assertEquals(List.of("dish.jpg"), files.map(p -> p.getFileName().toString()).toList());
        }
        logged("Menu post covers: packaged 0 of 3 requested covers");
    }

    @Test public void requestsAtMostEightDistinctVideos() throws Exception {
        for (int i = 0; i < 10; i++) post("YouTube", WATCH + "0000000000" + i);
        JSONArray posts = prepareAssets().getJSONObject(0).getJSONArray("recommendations");
        assertEquals(10, posts.length());
        Set<String> expected = new HashSet<>();
        for (int i = 0; i < 8; i++) expected.add(cover("0000000000" + i));
        assertEquals(expected, new HashSet<>(requests));
        assertEquals(8, requests.size());
        logged("Menu post covers: packaged 0 of 8 requested covers");
    }

    @Test public void slowCoversShareOneDeadlineAndFourWorkers() throws Exception {
        for (int i = 0; i < 8; i++) {
            String id = "0000000000" + i;
            post("YouTube", WATCH + id);
            stalled.add(cover(id));
            replies.put(cover(id), jpeg(16, 16));
        }
        long start = System.nanoTime();
        JSONArray posts = prepareAssets().getJSONObject(0).getJSONArray("recommendations");
        assertTrue("the 10-second fixture timeout expired", System.nanoTime() - start < TimeUnit.SECONDS.toNanos(8));
        assertEquals(4, requests.size());
        assertEquals(8, posts.length());
        logged("Menu post covers: packaged 0 of 8 requested covers");
    }

    @Test public void onlyFetchesCoversForVerifiedIndexedVideos() throws Exception {
        writeText(source.resolve("post-candidates.json"),
                new JSONArray().put(candidate(FIRST)).put(candidate(SECOND)).toString());
        JSONObject details = new JSONObject().put("videoId", FIRST).put("title", TITLE)
                .put("author", "Cook").put("shortDescription", ADDRESS);
        byte[] page = ("ytInitialPlayerResponse = " + new JSONObject().put("videoDetails", details))
                .getBytes(StandardCharsets.UTF_8);
        replies.put(WATCH + FIRST, page);
        replies.put(WATCH + SECOND, page);
        replies.put(cover(FIRST), jpeg(16, 16));
        JSONArray posts = prepareAssets().getJSONObject(0).getJSONArray("recommendations");
        assertEquals(1, posts.length());
        assertEquals(WATCH + FIRST, posts.getJSONObject(0).getString("url"));
        assertTrue(Files.isRegularFile(assets.resolve(posts.getJSONObject(0).getString("thumbnail"))));
        assertFalse(requests.contains(cover(SECOND)));
        logged("Menu posts: 0 verified input recommendations");
        logged("Menu post candidates: added 1 of 2");
        logged("Menu post covers: packaged 1 of 1 requested covers");
    }

    @Test public void oEmbedFallbackLinksItsJpegIntoTheResourceApk() throws Exception {
        writeText(source.resolve("post-candidates.json"), new JSONArray().put(candidate(FIRST)).toString());
        String embedUrl = "https://www.youtube.com/oembed?format=json&url="
                + URLEncoder.encode(WATCH + FIRST, "UTF-8");
        JSONObject embed = new JSONObject().put("provider_name", "YouTube")
                .put("provider_url", "https://www.youtube.com/").put("type", "video")
                .put("html", "<iframe src=\"https://www.youtube.com/embed/" + FIRST + "\"></iframe>")
                .put("author_name", "Cook").put("title", TITLE);
        replies.put(embedUrl, embed.toString().getBytes(StandardCharsets.UTF_8));
        replies.put(cover(FIRST), jpeg(36, 24));
        prepareAssets();
        logged("Menu post candidates: added 1 of 1");
        logged("Menu post covers: packaged 1 of 1 requested covers");

        Path kit = Path.of(System.getProperty("menu.template"));
        String aapt2 = System.getProperty("menu.aapt2");
        Path project = assets.getParent();
        run(project, aapt2, "compile", "--dir", "res", "-o", "resources.zip");
        run(project, aapt2, "link", "-I", System.getProperty("menu.androidJar"),
                "--manifest", kit.resolve("AndroidManifest.xml").toString(),
                "-A", kit.resolve("template").toString(), "-A", "assets", "resources.zip", "-o", "menu.apk");
        try (ZipFile apk = new ZipFile(project.resolve("menu.apk").toFile())) {
            assertNotNull(apk.getEntry("assets/index.html"));
            byte[] data = apk.getInputStream(apk.getEntry("assets/menu-data.json")).readAllBytes();
            JSONObject post = new JSONObject(new String(data, StandardCharsets.UTF_8)).getJSONArray("dishes")
                    .getJSONObject(0).getJSONArray("recommendations").getJSONObject(0);
            assertEquals(WATCH + FIRST, post.getString("url"));
            String thumbnail = post.getString("thumbnail");
            byte[] packaged = apk.getInputStream(apk.getEntry("assets/" + thumbnail)).readAllBytes();
            assertArrayEquals(Files.readAllBytes(assets.resolve(thumbnail)), packaged);
        }
    }

    private static void run(Path directory, String... command) throws Exception {
        Process process = new ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(output, 0, process.waitFor());
    }

    @Test public void explainsEmptyCandidateStagesWithoutFetching() throws Exception {
        assertEquals(0, prepareAssets().getJSONObject(0).getJSONArray("recommendations").length());
        logged("Menu post candidates: no indexed input");
        logged("Menu post covers: packaged 0 of 0 requested covers");
        Path index = source.resolve("post-candidates.json");
        writeText(index, "bad");
        prepareAssets();
        logged("Menu post candidates: invalid optional input");
        writeText(index, "[]");
        prepareAssets();
        logged("Menu post candidates: no eligible indexed input");
        menu.getJSONObject("venue").put("address", "");
        prepareAssets();
        logged("Menu post candidates: no verifiable branch address");
        assertTrue(requests.isEmpty());
    }
}
