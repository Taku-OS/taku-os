package ai.taku.lab.claw;

import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import java.io.*;
import java.util.*;
import org.json.*;
import static ai.taku.lab.claw.Works.*;

final class Library {
    private static volatile Notice currentProgress;
    private record Notice(String owner, String sha, String text) {}
    private static final Uri ACCOUNT = Uri.parse("content://org.agentos.assistant.claw.owner/owner");
    final String owner;
    final File root;
    final SharedPreferences prefs;
    final Context ctx;

    static boolean hasProvider(Context c) {
        return c.getPackageManager().resolveContentProvider(ACCOUNT.getAuthority(), 0) != null;
    }

    static String current(Context c) throws IOException {
        if (!hasProvider(c)) return c.getSharedPreferences("imports", 0).getString("active", "");
        // If the provider exists, a denied or missing session must never fall back to a previous subject.
        try (Cursor cursor = c.getContentResolver().query(ACCOUNT, null, null, null, null)) {
            check(cursor != null && cursor.moveToFirst(), "account_required");
            String owner = cursor.getString(cursor.getColumnIndexOrThrow("owner"));
            check(owner != null && owner.matches(HEX), "account_required");
            return owner;
        } catch (SecurityException e) { throw new IOException("owner_permission_required"); }
        catch (RuntimeException e) { throw new IOException("account_required"); }
    }

    Library(Context c, String owner) throws IOException {
        check(owner != null && owner.matches(HEX), "account_required");
        this.ctx = c.getApplicationContext();
        this.owner = owner;
        this.root = new File(c.getFilesDir(), "accounts/" + owner);
        check(root.isDirectory() || root.mkdirs(), "storage_unavailable");
        prefs = c.getSharedPreferences("works-" + owner, 0);
    }

    void verify() throws IOException { check(owner.equals(current(ctx)), "account_changed"); }

    // Read-only UI status for the trusted Agent. Transient by design, never persisted.
    void progress(String sha, String text) {
        currentProgress = new Notice(owner, sha, text);
    }

    String progress(String sha) {
        Notice n = currentProgress;
        return n != null && owner.equals(n.owner()) && sha.equals(n.sha()) ? n.text() : "";
    }

    File html(String sha) throws IOException {
        check(sha != null && sha.matches(HEX), "invalid_sha");
        File web = new File(root, sha + WebBundle.EXT);
        return web.isFile() ? web : new File(root, sha + ".html");
    }

    File folder(String name) throws IOException {
        check(name.matches("build-[0-9a-f]{64}"), "invalid_folder");
        return new File(root, name);
    }

    String selected() { return prefs.getString("selected", ""); }

    void select(String sha) throws IOException {
        verify();
        check(html(sha).isFile(), "work_missing");
        check(prefs.edit().putString("selected", sha).commit(), "save_failed");
    }

    void imported(String sha, WebBundle.Info info) throws IOException {
        if (hasProvider(ctx)) verify();
        check(html(sha).isFile(), "work_missing");
        SharedPreferences.Editor edit = prefs.edit().putString("selected", sha).putLong("import-" + sha, System.currentTimeMillis());
        if (info != null) edit.putString("web-project-" + sha, info.project())
                .putString("web-version-" + sha, info.version()).putInt("web-count-" + sha, info.count());
        check(edit.commit(), "save_failed");
        check(ctx.getSharedPreferences("imports", 0).edit().putString("active", owner).commit(), "save_failed");
    }

    WebBundle.Info webInfo(String sha) throws IOException {
        if (!html(sha).getName().endsWith(WebBundle.EXT)) return null;
        String project = prefs.getString("web-project-" + sha, "");
        String version = prefs.getString("web-version-" + sha, "");
        int count = prefs.getInt("web-count-" + sha, 0);
        check(hasProvider(ctx) && project.matches("[a-z][a-z0-9-]{0,47}") && version.matches(HEX)
                && count >= 1 && count <= 8, "invalid_web_header");
        return new WebBundle.Info(project, version, count);
    }

    List<String> all() throws IOException {
        verify();
        List<String> items = new ArrayList<>();
        for (String key : prefs.getAll().keySet()) {
            if (!key.startsWith("import-")) continue;
            String sha = key.substring(7);
            if (html(sha).isFile()) items.add(sha);
        }
        items.sort(Comparator.comparingLong((String sha) -> time(sha)).reversed());
        return items;
    }

    long time(String sha) { return prefs.getLong("import-" + sha, 0); }

    // Existing template sites keep their original keys. Each web project has
    // an independent confirmation, checkpoint and immutable release history.
    private String stateKey(String key, String sha) throws IOException {
        WebBundle.Info web = webInfo(sha);
        return web == null ? key : key + "-web-" + web.project();
    }

    JSONObject state(String key, String sha) throws Exception {
        String raw = prefs.getString(stateKey(key, sha), null);
        if (raw == null) return null;
        JSONObject data = new JSONObject(raw);
        check(owner.equals(data.getString("owner")), "account_changed");
        WebBundle.Info web = webInfo(sha);
        check(web == null ? !data.has("webProject") : web.project().equals(data.optString("webProject")),
                "target_changed");
        return data;
    }

    void save(String key, JSONObject data) throws Exception {
        check(owner.equals(data.getString("owner")), "account_changed");
        String sha = data.getString("sha");
        SharedPreferences.Editor edit = prefs.edit().putString(stateKey(key, sha), data.toString());
        if (key.equals("live")) edit.remove(stateKey("pending", sha));
        check(edit.commit(), "save_failed");
    }

    // Only for a newly confirmed target that the pinned CLI rejected before
    // reserving a site. Do not remove any saved CLI checkpoint.
    void forgetRejected(JSONObject approved) throws Exception {
        verify();
        String key = stateKey("pending", approved.getString("sha"));
        String current = prefs.getString(key, null);
        check(owner.equals(approved.getString("owner")) && approved.toString().equals(current)
                && !approved.has("project") && !approved.has("release"), "state_changed");
        check(prefs.edit().remove(key).commit(), "save_failed");
    }
}
