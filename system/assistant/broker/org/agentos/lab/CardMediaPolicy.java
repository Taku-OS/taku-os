package org.agentos.lab;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;

/**
 * The rules for card images the agent supplies, kept free
 * of Android so the host test runs them: which part of a screen frame a crop takes, which public
 * page an image may come from, and the handles cards carry. CardMedia does the pixels and storage.
 */
final class CardMediaPolicy {
    private CardMediaPolicy() {}

    /** Model coordinates of an execution screen frame, as `tap` and `observe_background` use them. */
    static final int FRAME_WIDTH = 720, FRAME_HEIGHT = 1280;
    /** Smallest picture worth a crop; anything smaller is an icon or a glyph. */
    static final int MIN_BOX = 24;
    static final Pattern HANDLE = Pattern.compile("taku-media://(crop|cache)/([a-f0-9]{64})");

    static String handle(String kind, String hash) {
        if (!HANDLE.matcher("taku-media://" + kind + "/" + hash).matches()) throw new IllegalArgumentException("INVALID_MEDIA_HANDLE");
        return "taku-media://" + kind + "/" + hash;
    }

    /**
     * The crop in the frame's own pixels for a box [x, y, width, height] in model coordinates. The
     * box must lie whole on screen: a picture cut off at an edge is not cropped (Poki's rule).
     */
    static int[] cropRect(JSONArray box, int frameWidth, int frameHeight) throws IOException {
        if (box == null || box.length() != 4 || frameWidth <= 0 || frameHeight <= 0) throw new IOException("INVALID_IMAGE_BOX");
        double[] v = new double[4];
        for (int i = 0; i < 4; i++) {
            Object value = box.opt(i);
            if (!(value instanceof Number number) || !Double.isFinite(number.doubleValue())) throw new IOException("INVALID_IMAGE_BOX");
            v[i] = number.doubleValue();
        }
        if (v[2] < MIN_BOX || v[3] < MIN_BOX) throw new IOException("IMAGE_BOX_TOO_SMALL");
        if (v[0] < 0 || v[1] < 0 || v[0] + v[2] > FRAME_WIDTH || v[1] + v[3] > FRAME_HEIGHT) throw new IOException("IMAGE_NOT_WHOLE_ON_SCREEN");
        double sx = frameWidth / (double) FRAME_WIDTH, sy = frameHeight / (double) FRAME_HEIGHT;
        int left = (int) Math.round(v[0] * sx), top = (int) Math.round(v[1] * sy);
        int width = Math.min(frameWidth - left, (int) Math.round(v[2] * sx)), height = Math.min(frameHeight - top, (int) Math.round(v[3] * sy));
        return new int[] {left, top, width, height};
    }

    /** Normalized edges on the original image, independent of the execution screen's aspect ratio. */
    static int[] subjectRect(JSONArray box, int width, int height) throws IOException {
        if (box == null || box.length() != 4 || width < 1 || height < 1) throw new IOException("INVALID_IMAGE_BOX");
        int[] edges = new int[4];
        for (int i = 0; i < edges.length; i++) {
            if (!(box.opt(i) instanceof Number number)) throw new IOException("INVALID_IMAGE_BOX");
            double value = number.doubleValue();
            if (!Double.isFinite(value) || value < 0 || value > 1) throw new IOException("INVALID_IMAGE_BOX");
            edges[i] = (int) Math.round(value * (i % 2 == 0 ? width : height));
        }
        if (edges[2] - edges[0] < MIN_BOX || edges[3] - edges[1] < MIN_BOX)
            throw new IOException("IMAGE_BOX_TOO_SMALL");
        return edges;
    }

    /** Scale so the longer side is at most [longest] pixels; never upscales. */
    static int[] fit(int width, int height, int longest) {
        double scale = Math.min(1.0, longest / (double) Math.max(width, height));
        return new int[] {Math.max(1, (int) Math.round(width * scale)), Math.max(1, (int) Math.round(height * scale))};
    }

    /**
     * A public HTTPS URL on a host that resolves only to public addresses. Card images are fetched
     * by the system, so a page may not point it at the phone itself or the local network.
     */
    static URI publicHttps(String raw) throws IOException {
        URI uri;
        try { uri = new URI(raw); } catch (Exception invalid) { throw new IOException("INVALID_IMAGE_URL"); }
        if (raw.length() > 2048 || !"https".equals(uri.getScheme()) || uri.getHost() == null || uri.getHost().isEmpty() || uri.getRawUserInfo() != null
                || uri.getPort() != -1 && uri.getPort() != 443) throw new IOException("INVALID_IMAGE_URL");
        String host = uri.getHost().toLowerCase(java.util.Locale.ROOT);
        if (host.equals("localhost") || host.endsWith(".localhost") || host.endsWith(".local") || host.endsWith(".internal")) throw new IOException("PRIVATE_IMAGE_HOST");
        return uri;
    }

    /** Resolve [host] and refuse loopback, private, link-local and wildcard addresses. */
    static void requirePublicHost(String host) throws IOException {
        InetAddress[] addresses;
        try { addresses = InetAddress.getAllByName(host); } catch (Exception unknown) { throw new IOException("IMAGE_HOST_UNAVAILABLE"); }
        for (InetAddress address : addresses) if (!publicAddress(address)) throw new IOException("PRIVATE_IMAGE_HOST");
    }

    static boolean publicAddress(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()) return false;
        byte[] b = address.getAddress();
        int first = b[0] & 255, second = b[1] & 255, third = b[2] & 255;
        if (b.length == 4) {
            // Reject remaining special-use ranges alongside InetAddress's local-address checks.
            return first != 0 && first < 224
                    && !(first == 100 && (second & 0xc0) == 64)
                    && !(first == 192 && ((second == 0 && (third == 0 || third == 2))
                            || (second == 88 && third == 99)))
                    && !(first == 198 && (second == 18 || second == 19 || (second == 51 && third == 100)))
                    && !(first == 203 && second == 0 && third == 113);
        }
        // Global unicast, excluding dedicated protocol, tunnel and documentation prefixes.
        // This also excludes embedded IPv4, NAT64, and unique-local addresses.
        return b.length == 16 && (first & 0xe0) == 0x20
                && !(first == 0x20 && second == 1 && (third < 2 || (third == 0x0d && b[3] == (byte) 0xb8)))
                && !(first == 0x20 && second == 2)
                && !(first == 0x3f && second == 0xff && (third & 0xf0) == 0);
    }

    private static final Pattern META = Pattern.compile("<meta\\b[^>]*>", Pattern.CASE_INSENSITIVE);
    private static final Pattern ATTRIBUTE = Pattern.compile("([a-zA-Z:_-]+)\\s*=\\s*(\"([^\"]*)\"|'([^']*)')");

    /** The page's own cover image (og:image, then twitter:image), resolved against the page URL. */
    static String coverImage(String html, String pageUrl) {
        String og = null, twitter = null;
        Matcher meta = META.matcher(html);
        while (meta.find()) {
            String key = null, content = null;
            Matcher attribute = ATTRIBUTE.matcher(meta.group());
            while (attribute.find()) {
                String name = attribute.group(1).toLowerCase(java.util.Locale.ROOT), value = attribute.group(3) != null ? attribute.group(3) : attribute.group(4);
                if (name.equals("property") || name.equals("name")) key = value.toLowerCase(java.util.Locale.ROOT);
                else if (name.equals("content")) content = value;
            }
            if (key == null || content == null || content.isBlank()) continue;
            if (og == null && (key.equals("og:image") || key.equals("og:image:secure_url") || key.equals("og:image:url"))) og = content;
            if (twitter == null && (key.equals("twitter:image") || key.equals("twitter:image:src"))) twitter = content;
        }
        String found = og != null ? og : twitter;
        if (found == null) return null;
        try { return URI.create(pageUrl).resolve(unescape(found.trim())).toString(); } catch (Exception invalid) { return null; }
    }

    /**
     * The image to fetch for an entity: the one the agent named when the entity's page shows it,
     * otherwise the page's own cover. An image the page does not carry is never fetched for it.
     */
    static String entityImage(String html, String pageUrl, String requested) {
        if (requested != null && !requested.isBlank() && (html.contains(requested) || html.contains(requested.replace("&", "&amp;")))) return requested;
        return coverImage(html, pageUrl);
    }

    private static String unescape(String value) {
        return value.replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'").replace("&lt;", "<").replace("&gt;", ">");
    }
}
