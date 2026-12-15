package org.agentos.lab;

import java.io.IOException;
import java.net.InetAddress;
import org.json.JSONArray;

/** The card image rules: crop geometry, public HTTPS sources and the entity's own cover image. */
public final class CardMediaPolicyTest {
    private static int assertions;
    private static void check(boolean value, String message) { assertions++; if (!value) throw new AssertionError(message); }
    private static boolean refused(ThrowingRunnable run, String code) {
        try { run.run(); return false; } catch (IOException expected) { return code == null || code.equals(expected.getMessage()); } catch (Exception other) { return false; }
    }
    private interface ThrowingRunnable { void run() throws Exception; }

    public static void main(String[] args) throws Exception {
        int[] rect = CardMediaPolicy.cropRect(new JSONArray("[36,200,180,180]"), 1080, 1920);
        check(rect[0] == 54 && rect[1] == 300 && rect[2] == 270 && rect[3] == 270, "Model coordinates scale to the frame's pixels");
        int[] same = CardMediaPolicy.cropRect(new JSONArray("[0,0,720,1280]"), 720, 1280);
        check(same[2] == 720 && same[3] == 1280, "A full-frame box stays inside the frame");
        check(refused(() -> CardMediaPolicy.cropRect(new JSONArray("[600,100,200,200]"), 720, 1280), "IMAGE_NOT_WHOLE_ON_SCREEN"), "A picture cut off at the edge is not cropped");
        check(refused(() -> CardMediaPolicy.cropRect(new JSONArray("[10,10,12,12]"), 720, 1280), "IMAGE_BOX_TOO_SMALL"), "Glyph-sized boxes are refused");
        check(refused(() -> CardMediaPolicy.cropRect(new JSONArray("[10,10,\"a\",100]"), 720, 1280), "INVALID_IMAGE_BOX"), "Boxes are four numbers");
        check(refused(() -> CardMediaPolicy.cropRect(new JSONArray("[10,10,100]"), 720, 1280), "INVALID_IMAGE_BOX"), "Boxes have four values");
        int[] fit = CardMediaPolicy.fit(2000, 1000, 1024);
        check(fit[0] == 1024 && fit[1] == 512, "The longer side is bounded");
        check(CardMediaPolicy.fit(300, 200, 512)[0] == 300, "Small pictures are never upscaled");

        CardMediaPolicy.publicHttps("https://www.example.com/hotel/cozy-cabin");
        for (String url : new String[] {"http://example.com/a.jpg", "https://localhost/a.jpg", "https://printer.local/a.jpg", "https://user:pw@example.com/a.jpg",
                "https://example.com:8443/a.jpg", "file:///sdcard/a.jpg", "content://media/external/images/1", "https:///a.jpg", "not a url"})
            check(refused(() -> CardMediaPolicy.publicHttps(url), null), "Only public HTTPS sources: " + url);
        for (String address : new String[] {"127.0.0.1", "10.0.0.8", "192.168.1.4", "172.16.0.1", "169.254.1.1",
                "100.64.0.1", "0.0.0.0", "192.0.0.1", "198.18.0.1", "240.0.0.1", "255.255.255.255",
                "::1", "::a00:1", "fd00::1", "64:ff9b::a00:1", "2002:a00:1::"})
            check(!CardMediaPolicy.publicAddress(InetAddress.getByName(address)), "Private address refused: " + address);
        check(CardMediaPolicy.publicAddress(InetAddress.getByName("93.184.216.34")), "Public IPv4 addresses are allowed");
        check(CardMediaPolicy.publicAddress(InetAddress.getByName("2606:4700:4700::1111")), "Public IPv6 addresses are allowed");

        String page = "<html><head><meta name=\"twitter:image\" content=\"https://cdn.example.com/t.jpg\">"
            + "<META content='/images/cover.jpg?w=1200&amp;h=630' property='og:image'></head>"
            + "<body><img src=\"https://cdn.example.com/rooms/1.jpg\"></body></html>";
        check("https://www.example.com/images/cover.jpg?w=1200&h=630".equals(CardMediaPolicy.coverImage(page, "https://www.example.com/hotel/cozy")), "og:image wins and resolves against the page");
        check("https://cdn.example.com/t.jpg".equals(CardMediaPolicy.coverImage("<meta name=\"twitter:image\" content=\"https://cdn.example.com/t.jpg\">", "https://example.com/")), "twitter:image is the fallback");
        check(CardMediaPolicy.coverImage("<html><body>No cover</body></html>", "https://example.com/") == null, "A page without a cover has no image");
        check("https://cdn.example.com/rooms/1.jpg".equals(CardMediaPolicy.entityImage(page, "https://www.example.com/hotel/cozy", "https://cdn.example.com/rooms/1.jpg")), "A requested image the page shows is used");
        check("https://www.example.com/images/cover.jpg?w=1200&h=630".equals(CardMediaPolicy.entityImage(page, "https://www.example.com/hotel/cozy", "https://elsewhere.example.org/stock.jpg")), "An image the page does not carry is replaced by its cover");

        String hash = "a".repeat(64);
        check(CardMediaPolicy.handle("crop", hash).equals("taku-media://crop/" + hash), "Handles name the kind and content hash");
        boolean invalid = false;
        try { CardMediaPolicy.handle("map", hash); } catch (IllegalArgumentException expected) { invalid = true; }
        check(invalid, "Only crop and cache handles exist");
        System.out.println("CardMediaPolicyTest: " + assertions + " assertions passed");
    }
}
