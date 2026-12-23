package ai.taku.lab.claw;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import javax.net.ssl.HttpsURLConnection;
import org.json.*;
import static ai.taku.lab.claw.Works.*;

/** Verify the exact public HTML, independently of the authenticated CLI's project status.
 * No cookies, credentials, query parameters, browser state or automatic redirects. */
final class GuestPage {
    private static final int MAX_HTML = 4 * 1024 * 1024;
    private static final String CF = "<script type=\"module\" src=\"https://static.cloudflareinsights.com/beacon.min.js/";

    private static byte[] fetch(String link, boolean page) throws IOException {
        check(CookieHandler.getDefault() == null, "guest_cookie_handler");
        HttpsURLConnection connection = (HttpsURLConnection) URI.create(link).toURL().openConnection();
        connection.setUseCaches(false);
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(10000);
        connection.setReadTimeout(15000);
        connection.setRequestProperty("Accept", page ? "text/html" : "application/octet-stream");
        connection.setRequestProperty("Cache-Control", "no-cache");
        try {
            int status = connection.getResponseCode();
            check(status == 200, "guest_http_" + status);
            String type = connection.getContentType();
            if (page) check(type != null && type.split(";")[0].trim().equalsIgnoreCase("text/html"), "guest_content_type");
            try (InputStream in = connection.getInputStream()) {
                byte[] body = in.readNBytes(MAX_HTML + 1);
                check(body.length <= MAX_HTML, "guest_document_too_large");
                return body;
            }
        } finally { connection.disconnect(); }
    }

    static boolean matches(byte[] local, byte[] received) {
        if (Arrays.equals(local, received)) return true;
        // Taku's edge may add a single external Cloudflare beacon before </body>.
        // Never waive a changed byte of the work itself or permit inline script.
        int delta = received.length - local.length;
        if (delta < CF.length() || delta > 2048) return false;
        int pos = new String(local, StandardCharsets.ISO_8859_1).lastIndexOf("</body>");
        if (pos < 0 || !Arrays.equals(local, 0, pos, received, 0, pos)
                || !Arrays.equals(local, pos, local.length, received, pos + delta, received.length)) return false;
        String tag = new String(received, pos, delta, StandardCharsets.ISO_8859_1);
        if (!tag.startsWith(CF)) return false;
        return tag.substring(CF.length()).matches("[a-zA-Z0-9._/-]+\"(?: (?:defer|async|integrity|crossorigin|data-cf-beacon)(?:=(?:\"[^<>\"]*\"|'[^<>']*'))?)*></script>\\r?\\n?");
    }

    static byte[] archived(File archive, JSONObject live, String sha) throws Exception {
        byte[] data = Files.readAllBytes(new File(archive, REPORT).toPath());
        check(live.getString("report").equals(hash(data)), "report_changed");
        JSONArray files = new JSONObject(new String(data, StandardCharsets.UTF_8)).getJSONArray("files");
        String logicalPath = publishedPath(live, sha) + "index.html";
        JSONObject expected = null;
        for (int i = 0; i < files.length(); i++) {
            JSONObject file = files.getJSONObject(i);
            if (logicalPath.equals(file.getString("logicalPath"))) expected = file;
        }
        check(expected != null && expected.getLong("size") <= MAX_HTML, "history_changed");
        byte[] local = Files.readAllBytes(new File(archive, "sites/dist/assets" + logicalPath).toPath());
        check(hash(local).equals(expected.getString("sha256")), "history_changed");
        return local;
    }

    interface Reader { byte[] read(String url, boolean page) throws IOException; }

    // HTML is the trusted launcher. A missing or changed code bundle must not
    // produce a ready-to-share link. Large model and sticker bytes are checked
    // by the guest itself, avoiding a second full 60 MiB transfer on the phone.
    static void verifyObjects(String url, byte[] local, Reader reader) throws Exception {
        String source = new String(local, StandardCharsets.UTF_8);
        String marker = "const resources=";
        int start = source.indexOf(marker), end = source.indexOf(";\n", start);
        check(start >= 0 && end > start && end-start <= 16384, "guest_document_changed");
        JSONObject objects = new JSONObject(source.substring(start + marker.length(), end));
        for (String key : List.of("modules", "project")) {
            JSONObject row = objects.getJSONObject(key);
            String digest = row.getString("hash");
            int count = row.getInt("size");
            check(digest.matches(HEX) && count > 0 && count <= MAX_HTML, "guest_document_changed");
            String target = URI.create(url).resolve("/bundles/" + digest + ".bin").toString();
            byte[] received = reader.read(target, false);
            check(received.length == count && hash(received).equals(digest), "guest_document_changed");
        }
    }

    static void verify(File archive, JSONObject live, String owner, String sha) throws Exception {
        String url = link(live, owner, sha);
        byte[] local = archived(archive, live, sha);
        try {
            check(matches(local, fetch(url, true)), "guest_document_changed");
            if (live.has("webProject")) verifyObjects(url, local, GuestPage::fetch);
        }
        catch (IOException e) {
            if (e.getMessage() != null && e.getMessage().startsWith("guest_")) throw e;
            throw new IOException("guest_network");
        }
    }
}
