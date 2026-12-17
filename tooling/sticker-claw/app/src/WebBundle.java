package ai.taku.lab.claw;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import java.util.zip.*;
import org.json.*;
import static ai.taku.lab.claw.Works.*;

/** A web handoff is data for the offline packer. No entry is extracted or opened by a WebView. */
final class WebBundle {
    private static final int MIB = 1024 * 1024;
    static final String EXT = ".claw-web";
    private static final String ASSET = "claw/[1-8]\\.(png|glb)";
    record Info(String project, String version, int count) {}

    // A fresh share gesture may initiate review. It never carries a listing decision or a URL.
    static boolean requestReview(boolean web, boolean requested, boolean recreated, boolean history) {
        return web && requested && !recreated && !history;
    }

    // Describe the visitor copy before consent. Do not imply the local source or past links changed.
    static String qualityNotice(JSONObject report) throws Exception {
        JSONArray rows = report.getJSONArray("models");
        int low = Integer.MAX_VALUE, high = 0, reduced = 0;
        for (int i=0; i<rows.length(); i++) {
            JSONObject model = rows.getJSONObject(i);
            int count = model.getInt("triangles");
            int input = model.getInt("originalTriangles");
            check(count > 0 && count <= input, "invalid_web_model");
            if (count < input) {
                reduced++;
                low = Math.min(low,count);
                high = Math.max(high,count);
            }
        }
        if (reduced == 0) return "";
        String range = low == high ? Integer.toString(low) : low + "–" + high;
        return (report.optInt("compactModels",0) > 0
                ? "To fit this site, new visitor models use a lower detail level. " : "")
                + "Simplified models for visitors: " + reduced + " (" + range + " triangles each)."
                + " Textures, local models and previous links stay intact.\n";
    }

    private static JSONObject json(byte[] data) throws Exception {
        return new JSONObject(new String(data, StandardCharsets.UTF_8));
    }

    private static boolean validPath(String path) {
        return path.matches(ASSET) || Set.of("index.html", "style.css", "game.js", "claw/manifest.json").contains(path);
    }

    static Info inspect(File file, String owner) throws Exception {
        try (ZipFile zip = new ZipFile(file)) {
            check(zip.size() >= 5 && zip.size() <= 21, "invalid_web_bundle");
            Enumeration<? extends ZipEntry> entries = zip.entries();
            ZipEntry first = entries.nextElement();
            check("web.json".equals(first.getName()) && first.getSize() > 0 && first.getSize() <= 65536,
                    "invalid_web_header");
            JSONObject header;
            try (InputStream in = zip.getInputStream(first)) {
                byte[] raw = in.readNBytes(65537);
                check(raw.length == first.getSize(), "invalid_web_header");
                header = json(raw);
            }
            String project = header.getString("project"), version = header.getString("version");
            check(header.length() == 4 && project.matches("[a-z][a-z0-9-]{0,47}") && version.matches(HEX),
                    "invalid_web_header");
            check(owner.equals(header.getString("owner")), "account_changed");
            JSONArray files = header.getJSONArray("files");
            check(files.length() == zip.size() - 1, "invalid_web_files");
            String last = "";
            int assets = 0, code = 0;
            Map<String,String> pairs = new HashMap<>();
            JSONObject manifest = null;
            boolean html = false;
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            DataOutputStream snapshot = new DataOutputStream(new DigestOutputStream(OutputStream.nullOutputStream(), digest));
            byte[] buffer = new byte[65536];
            for (int i=0; i<files.length(); i++) {
                JSONObject row = files.getJSONObject(i);
                String path = row.getString("path"), expected = row.getString("sha256");
                ZipEntry entry = entries.nextElement();
                long size = entry.getSize();
                check(row.length() == 3 && validPath(path) && last.compareTo(path) < 0 && path.equals(entry.getName())
                        && size >= 0 && size == row.getLong("size") && size <= 15*MIB && expected.matches(HEX),
                        "invalid_web_files");
                last = path;
                if (path.matches(ASSET)) {
                    check(size > 0 && (path.endsWith(".glb") || size <= 4*MIB)
                            && (assets += (int)size) <= 96*MIB, "web_asset_limit");
                    pairs.put(path, expected);
                } else {
                    check((code += (int)size) <= 2*MIB, "web_code_limit");
                    if ("index.html".equals(path)) html = size > 0;
                }
                ByteArrayOutputStream meta = "claw/manifest.json".equals(path) ? new ByteArrayOutputStream() : null;
                check(meta == null || size <= 65536, "invalid_web_manifest");
                snapshot.writeUTF(path);
                snapshot.writeInt((int)size);
                MessageDigest hash = MessageDigest.getInstance("SHA-256");
                try (InputStream in = zip.getInputStream(entry)) {
                    long left = size;
                    while (left > 0) {
                        int n = in.read(buffer, 0, (int)Math.min(left, buffer.length));
                        check(n > 0, "invalid_web_entry");
                        hash.update(buffer, 0, n);
                        snapshot.write(buffer, 0, n);
                        if (meta != null) meta.write(buffer, 0, n);
                        left -= n;
                    }
                    check(in.read() == -1 && expected.equals(hex(hash.digest())), "web_entry_changed");
                }
                if (meta != null) manifest = json(meta.toByteArray());
            }
            check(html && version.equals(hex(digest.digest())), "web_version_changed");
            check(manifest != null && manifest.length() == 2 && manifest.getInt("version") == 1, "invalid_web_manifest");
            JSONArray items = manifest.getJSONArray("items");
            check(items.length() >= 1 && items.length() <= 8 && pairs.size() == 2 * items.length(), "invalid_web_pairs");
            Set<String> seen = new HashSet<>();
            for (int i=0; i<items.length(); i++) {
                JSONObject item = items.getJSONObject(i);
                check(item.length() == 3 && item.getInt("id") == i+1, "invalid_web_pairs");
                for (String ext : List.of("png", "glb")) {
                    String value = item.getString(ext);
                    check(seen.add(value) && value.equals(pairs.get("claw/" + (i+1) + "." + ext)), "invalid_web_pairs");
                }
            }
            return new Info(project, version, items.length());
        }
    }
}
