package org.agentos.lab;

import static org.agentos.lab.GeneratedMediaTest.check;
import static org.agentos.lab.GeneratedMediaTest.refused;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;
import javax.imageio.ImageIO;
import org.json.JSONObject;

/** What {@link CardMedia#fetch} accepts from outside, and what it keeps. The way out itself is TakuServicesTest's. */
public final class FetchedPicturesTest {
    private static final String ADA = "a".repeat(64), BOB = "b".repeat(64), HOST = "https://pictures.example.com/";
    private static final byte[] WEBP = Base64.getDecoder().decode("UklGRhoAAABXRUJQVlA4TA0AAAAvAAAAEAcQERGIiP4HAA==");

    /** Public addresses and what each answers. */
    private static final class Web implements CardMediaPolicy.Download {
        final Map<String, CardMediaPolicy.Fetched> files = new HashMap<>();
        final List<String> asked = new ArrayList<>();

        String serve(String name, String type, byte[] bytes) {
            files.put(HOST + name, new CardMediaPolicy.Fetched(type, bytes));
            return HOST + name;
        }

        @Override public CardMediaPolicy.Fetched get(String url, Set<String> types, int maxBytes, long deadlineNanos, BooleanSupplier cancelled) throws IOException {
            asked.add(url);
            check(deadlineNanos - System.nanoTime() <= TimeUnit.SECONDS.toNanos(6), "one call has six seconds");
            check(types.equals(Set.of("text/html")) ? maxBytes == 2_000_000 : types.equals(Set.of("image/png", "image/jpeg", "image/webp")) && maxBytes == 2 << 20, "limits");
            CardMediaPolicy.Fetched file = files.get(url);
            if (file == null || !types.contains(file.type())) throw new IOException("IMAGE_SOURCE_TYPE");
            return file;
        }
    }

    private static final Web WEB = new Web();

    private static JSONObject fetch(String owner, String imageUrl) throws Exception { return fetch(owner, new JSONObject().put("imageUrl", imageUrl).put("entity", "Hotel")); }
    private static JSONObject fetch(String owner, JSONObject args) throws Exception { return CardMedia.fetch(args, true, owner, WEB, () -> false); }

    private static File stored(JSONObject fetched, String extension) {
        return new File(CardMedia.ROOT, "cache/" + fetched.getString("image").substring("taku-media://cache/".length()) + "." + extension);
    }

    private static byte[] encoded(int width, int height, int kind, String format) throws IOException {
        BufferedImage image = new BufferedImage(width, height, kind);
        for (int x = 0; x < width; x++) image.setRGB(x, height / 2, 0xff336699);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, format, out);
        return out.toByteArray();
    }

    private static byte[] png(int width, int height) throws IOException { return encoded(width, height, BufferedImage.TYPE_INT_ARGB, "png"); }
    private static byte[] jpeg(int width, int height) throws IOException { return encoded(width, height, BufferedImage.TYPE_INT_RGB, "jpg"); }

    private static byte[] inserted(byte[] file, int at, byte[] more) {
        byte[] out = Arrays.copyOf(file, file.length + more.length);
        System.arraycopy(more, 0, out, at, more.length);
        System.arraycopy(file, at, out, at + more.length, file.length - at);
        return out;
    }

    private static void picturesAreMadeAnew() throws Exception {
        byte[] secret = "Exif\0\0 GPS 48.8584 N".getBytes(StandardCharsets.ISO_8859_1);
        byte[] segment = inserted(new byte[] {(byte) 0xff, (byte) 0xe1, 0, (byte) (secret.length + 2)}, 4, secret);
        JSONObject photo = fetch(ADA, WEB.serve("photo.jpg", "image/jpeg", inserted(jpeg(3000, 2000), 2, segment)));
        byte[] kept = Files.readAllBytes(stored(photo, "jpg").toPath());
        check(photo.getString("format").equals("jpg") && photo.getInt("width") == 1024 && photo.getInt("height") == 683, "a photo fits a card: " + photo);
        check(ImageIO.read(new ByteArrayInputStream(kept)).getWidth() == 1024 && !new String(kept, StandardCharsets.ISO_8859_1).contains("GPS"), "and loses its metadata");
        check(photo.getString("source").equals("pictures.example.com") && !photo.has("pageUrl"), "its host is named for credit");

        JSONObject logo = fetch(ADA, WEB.serve("logo.png", "image/png", png(300, 100)));
        BufferedImage drawn = ImageIO.read(stored(logo, "png"));
        check(logo.getString("format").equals("png") && drawn.getRGB(0, 0) >>> 24 == 0 && drawn.getRGB(0, 50) == 0xff336699, "a clear logo stays clear");
        check(fetch(ADA, WEB.serve("plain.png", "image/png", encoded(40, 40, BufferedImage.TYPE_INT_RGB, "png"))).getString("format").equals("jpg"), "an opaque PNG needs no PNG");
        check(fetch(ADA, WEB.serve("small.webp", "image/webp", WEBP)).getInt("width") == 1, "WebP is taken");
    }

    private static void onlyStillPicturesAreTaken() throws Exception {
        byte[] png = png(20, 20), chunk = new byte[20];
        System.arraycopy(new byte[] {0, 0, 0, 8, 'a', 'c', 'T', 'L'}, 0, chunk, 0, 8);
        byte[] moving = new byte[40];
        System.arraycopy("RIFF\0\0\0\0WEBPVP8X\n\0\0\0\2".getBytes(StandardCharsets.ISO_8859_1), 0, moving, 0, 21);
        byte[] svg = "<svg xmlns=\"http://www.w3.org/2000/svg\"/>".getBytes(StandardCharsets.UTF_8);
        Object[][] files = {
            {"svg", "image/svg+xml", svg, "IMAGE_SOURCE_TYPE"}, {"svg.png", "image/png", svg, "IMAGE_SOURCE_TYPE"},
            {"gif.gif", "image/gif", encoded(5, 5, BufferedImage.TYPE_INT_RGB, "gif"), "IMAGE_SOURCE_TYPE"},
            {"gif.png", "image/png", encoded(5, 5, BufferedImage.TYPE_INT_RGB, "gif"), "IMAGE_SOURCE_TYPE"},
            {"jpeg.png", "image/png", jpeg(5, 5), "IMAGE_SOURCE_TYPE"}, {"page.png", "text/html", png, "IMAGE_SOURCE_TYPE"},
            {"apng.png", "image/png", inserted(png, 33, chunk), "IMAGE_SOURCE_TYPE"}, {"moving.webp", "image/webp", moving, "IMAGE_SOURCE_TYPE"},
            {"empty.png", "image/png", new byte[0], "IMAGE_SOURCE_TYPE"}, {"cut.png", "image/png", Arrays.copyOf(png, 60), "IMAGE_UNREADABLE"},
            {"wide.png", "image/png", png(4097, 1), "INVALID_IMAGE_SIZE"}, {"large.png", "image/png", png(4096, 4096), "INVALID_IMAGE_SIZE"},
        };
        for (Object[] file : files) {
            String url = WEB.serve((String) file[0], (String) file[1], (byte[]) file[2]);
            refused(() -> fetch(ADA, url), (String) file[3]);
        }
        check(CardMediaPolicy.mediaType("Image/JPG; charset=binary").equals("image/jpeg") && CardMediaPolicy.mediaType(null).isEmpty(), "types are read without parameters");
    }

    private static void aPictureBelongsToWhoFetchedIt() throws Exception {
        String url = WEB.serve("shared.jpg?token=private", "image/jpeg", jpeg(50, 50));
        JSONObject ada = fetch(ADA, url);
        int asked = WEB.asked.size();
        check(fetch(ADA, url).similar(ada) && WEB.asked.size() == asked, "the same request is answered from the cache");
        check(!fetch(BOB, url).getString("image").equals(ada.getString("image")) && WEB.asked.size() == asked + 1, "but not for another account");
        JSONObject saved = new JSONObject(Files.readString(stored(ada, "json").toPath()));
        check(saved.getString("owner").equals(ADA) && saved.getString("sha256").equals(CardMedia.sha256(Files.readAllBytes(stored(ada, "jpg").toPath()))), "whose it is and what it is");
        try (Stream<Path> files = Files.walk(CardMedia.ROOT.toPath())) {
            for (Path file : files.filter(Files::isRegularFile).toList())
                check(!Files.readString(file, StandardCharsets.ISO_8859_1).contains("token=private"), "no address is written down");
        }

        for (File index : new File(CardMedia.ROOT, "index").listFiles()) {
            JSONObject entry = new JSONObject(Files.readString(index.toPath()));
            Files.writeString(index.toPath(), entry.put("expiresAt", entry.getLong("expiresAt") - CardMedia.FETCH_TTL_MS).toString());
        }
        asked = WEB.asked.size();
        check(fetch(ADA, url).getString("image").equals(ada.getString("image")) && WEB.asked.size() == asked + 1, "after a day the address is asked again");
        WEB.serve("shared.jpg?token=private", "image/jpeg", jpeg(60, 60));
        check(fetch(ADA, url).getString("image").equals(ada.getString("image")), "until then its answer stands");
        check(!fetch(ADA, WEB.serve("new.jpg", "image/jpeg", jpeg(60, 60))).getString("image").equals(ada.getString("image")), "another picture is another reference");
    }

    private static void aPageNamesItsPicture() throws Exception {
        WEB.serve("cover.jpg", "image/jpeg", jpeg(80, 40));
        String page = WEB.serve("hotel", "text/html", "<meta property=\"og:image\" content=\"/cover.jpg\">".getBytes(StandardCharsets.UTF_8));
        JSONObject cover = fetch(ADA, new JSONObject().put("pageUrl", page).put("entity", "Hotel"));
        check(cover.getInt("width") == 80 && cover.getString("pageUrl").equals(page), "the page's cover");
        String inside = WEB.serve("inside", "text/html", "<meta property=\"og:image\" content=\"http://127.0.0.1/cover.jpg\">".getBytes(StandardCharsets.UTF_8));
        int asked = WEB.asked.size();
        refused(() -> fetch(ADA, new JSONObject().put("pageUrl", inside)), "IMAGE_SOURCE_TYPE");
        check(WEB.asked.size() == asked + 2, "an address on a page takes the same checked way out");
        String bare = WEB.serve("bare", "text/html", "<p>".getBytes(StandardCharsets.UTF_8));
        refused(() -> fetch(ADA, new JSONObject().put("pageUrl", bare)), "PAGE_HAS_NO_IMAGE");

        int before = WEB.asked.size();
        refused(() -> CardMedia.fetch(new JSONObject().put("imageUrl", HOST + "photo.jpg"), false, ADA, WEB, () -> false), "IMAGE_FETCH_DISABLED");
        refused(() -> fetch(ADA, new JSONObject().put("entity", "Hotel")), "INVALID_ARGUMENT");
        for (String url : List.of("http://example.com/a.png", "https://user@example.com/a.png", "https://example.com:8443/a.png", "file:///a.png", HOST + "x".repeat(2048)))
            refused(() -> fetch(ADA, url), "INVALID_IMAGE_URL");
        refused(() -> fetch(ADA, "https://localhost/a.png"), "PRIVATE_IMAGE_HOST");
        check(WEB.asked.size() == before, "none of these leaves the phone");
    }

    private static void thePicturesUsedLastStay() throws Exception {
        File cache = new File(CardMedia.ROOT, "cache");
        String url = WEB.serve("used.jpg", "image/jpeg", jpeg(90, 90));
        JSONObject used = fetch(ADA, url);
        check(stored(used, "jpg").setLastModified(1_000), "long ago");
        for (int i = 0; i < 33; i++) {
            File large = new File(cache, String.format("%064d.jpg", i));
            try (RandomAccessFile file = new RandomAccessFile(large, "rw")) { file.setLength(2 << 20); }
            Files.writeString(new File(cache, String.format("%064d.json", i)).toPath(), "{}");
            check(large.setLastModified(10_000 + i * 1_000), "one after the other");
        }
        fetch(ADA, url);
        fetch(ADA, WEB.serve("latest.jpg", "image/jpeg", jpeg(91, 91)));
        long bytes = 0;
        for (File file : cache.listFiles((directory, name) -> !name.endsWith(".json"))) bytes += file.length();
        check(bytes <= 64L << 20 && !new File(cache, String.format("%064d.jpg", 0)).exists() && !new File(cache, String.format("%064d.json", 0)).exists(), "the cache holds 64 MiB");
        check(stored(used, "jpg").isFile() && new File(cache, String.format("%064d.jpg", 32)).isFile(), "what was used since stays");
    }

    private static void twoAreFetchedAtATime() throws Exception {
        AtomicInteger running = new AtomicInteger(), most = new AtomicInteger(), done = new AtomicInteger();
        CountDownLatch two = new CountDownLatch(2);
        byte[] picture = jpeg(10, 10);
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            JSONObject args = new JSONObject().put("imageUrl", HOST + "parallel-" + i);
            Thread thread = new Thread(() -> {
                try {
                    CardMedia.fetch(args, true, ADA, (url, types, limit, deadline, cancelled) -> {
                        most.accumulateAndGet(running.incrementAndGet(), Math::max);
                        two.countDown();
                        two.await(2, TimeUnit.SECONDS);
                        Thread.sleep(20);
                        running.decrementAndGet();
                        return new CardMediaPolicy.Fetched("image/jpeg", picture);
                    }, () -> false);
                    done.incrementAndGet();
                } catch (Exception failure) { failure.printStackTrace(); }
            });
            thread.start();
            threads.add(thread);
        }
        for (Thread thread : threads) thread.join();
        check(most.get() == 2 && done.get() == 5, "two at a time: " + most + ", " + done);
    }

    public static void main(String[] args) throws Exception {
        picturesAreMadeAnew();
        onlyStillPicturesAreTaken();
        aPictureBelongsToWhoFetchedIt();
        aPageNamesItsPicture();
        thePicturesUsedLastStay();
        twoAreFetchedAtATime();
        System.out.println("FetchedPicturesTest passed (host pixel fixtures)");
    }
}
