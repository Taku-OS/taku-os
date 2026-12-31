// SPDX-License-Identifier: Apache-2.0
package org.agentos.assistant;

import android.content.Context;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/** Explicit-only sources. Re-read the owner for every query. No copy survives the request. */
final class HistoryRecords {
    record Snapshot(List<JSONObject> rows, boolean partial) {}

    static Snapshot read(Context context, String source, long from, long to) throws Exception {
        var rows = new ArrayList<JSONObject>();
        boolean partial = false;
        AppBudgetAccess access = AppBudgetAccess.read(context);
        if (access.revision() < 0) throw new IOException("SOURCE_UNAVAILABLE");
        Set<String> blocked = access.blocked();
        switch (source) {
            case "tasks" -> partial = tasks(context,from,to,rows);
            case "notebook", "visits" -> {
                boolean visits = source.equals("visits");
                String authority = visits ? "org.agentos.environment.arrival" : "org.agentos.notebook";
                String owner = visits ? authority : "org.agentos.memory";
                JSONObject input = new JSONObject().put("from",from).put("to",to).put("limit",20);
                if (!visits) input.put("sort","newest");
                for (int offset=0; offset<=ActivityHistoryStore.SCAN_LIMIT; offset+=20) {
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                    var result = call(context,blocked,authority,owner,visits ? "visits/list" : "queryEntries",
                            input.put("offset",offset));
                    if (visits && result.optBoolean("partial")) partial = true;
                    JSONArray items = result.getJSONArray("items");
                    for (int i=0;i<items.length();i++) {
                        var row = items.getJSONObject(i);
                        if (visits) {
                            if (row.optBoolean("approximate") || "incomplete".equals(row.optString("state"))) partial = true;
                            rows.add(row.put("timeMs",Math.max(from,row.getLong("startMs")))
                                    .put("revision",result.getString("revision")));
                        } else if (!blocked.contains(row.optString("sourcePackage"))) {
                            rows.add(base(row,row.getLong("savedAt")).put("kind",row.getString("kind")));
                        }
                    }
                    if (items.length() < 20 || visits && result.isNull("nextOffset")) break;
                    if (offset == ActivityHistoryStore.SCAN_LIMIT) throw new IOException("HISTORY_SCAN_LIMIT");
                }
            }
            case "surf", "bookmarks" -> {
                boolean visits = source.equals("surf");
                var result = call(context,blocked,"org.taku.surf.open-access","org.taku.surf",
                        visits ? "history/list" : "bookmarks/list",new JSONObject());
                var entries = result.getJSONArray(visits ? "entries" : "bookmarks");
                for (int i=0;i<entries.length();i++) {
                    var row = entries.getJSONObject(i);
                    long time = row.getLong(visits ? "visitedAt" : "createdAt");
                    if (time < from || time >= to) continue;
                    rows.add(browserEntry(row, visits, time));
                }
            }
            default -> throw new IllegalArgumentException("INVALID_SOURCE");
        }
        rows.sort(Comparator.<JSONObject>comparingLong(row -> row.optLong("timeMs")).reversed()
                .thenComparing(row -> row.optString("id")));
        return new Snapshot(rows, partial);
    }

    static JSONObject browserEntry(JSONObject row, boolean visit, long time) throws Exception {
        // Surf falls back to the URL for untitled bookmarks. Never return that fallback as a title.
        String title = row.optString("title").strip();
        String url = row.optString("url");
        if (title.equals(url) || title.matches("(?is).*https?://.*")) title = "";
        JSONObject entry = new JSONObject().put("id",row.getString(visit ? "historyId" : "bookmarkId"))
                .put("title",title);
        var item = base(entry,time);
        try { item.put("domain",new URI(url).getHost()); }
        catch (java.net.URISyntaxException ignored) { /* Never fall back to the raw URL. */ }
        return item;
    }

    static void checkVisits(Context context, String revision) throws Exception {
        JSONObject status = call(context,Set.of(),"org.agentos.environment.arrival",
                "org.agentos.environment.arrival","visits/status",new JSONObject());
        if (!status.optBoolean("enabled") || !status.optBoolean("available") || !revision.equals(status.opt("revision")))
            throw new SecurityException("ACTIVITY_PERMISSION_DENIED");
    }

    static boolean saveSong(Context context, JSONObject match) {
        try {
            if (!match.optBoolean("matched") || !context.getSystemService(android.os.UserManager.class).isUserForeground())
                return false;
            AppBudgetAccess access = AppBudgetAccess.read(context);
            if (access.revision() < 0) return false;
            String title = match.getString("title") + " — " + match.getJSONArray("artists").getString(0);
            if (title.length() > 300) return false;
            JSONObject note = new JSONObject().put("title", title).put("kind","knowledge");
            return call(context, access.blocked(), "org.agentos.notebook", "org.agentos.memory",
                    "saveNote", note).has("id");
        } catch (Exception unavailable) {
            return false;
        }
    }

    private static JSONObject base(JSONObject row, long time) throws Exception {
        String title = row.optString("title");
        return new JSONObject().put("id",row.getString("id")).put("timeMs",time)
                .put("title",title.substring(0,Math.min(160,title.length())));
    }

    private static JSONObject call(Context context, Set<String> blocked, String authority, String owner,
            String method, JSONObject request) throws Exception {
        var pm = context.getPackageManager();
        var info = pm.resolveContentProvider(authority,0);
        if (info == null || !owner.equals(info.packageName) || blocked.contains(owner)
                || pm.checkSignatures(owner,"android") != PackageManager.SIGNATURE_MATCH)
            throw new IOException("SOURCE_UNAVAILABLE");
        Bundle bundle = null;
        // A provider killed while frozen can return null on the first read. Never replay writes.
        int attempts = switch (method) {
            case "visits/list", "visits/status", "queryEntries", "history/list", "bookmarks/list" -> 2;
            default -> 1;
        };
        for (int attempt = 0; attempt < attempts && bundle == null; attempt++) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            if (attempt > 0) Thread.sleep(150);
            try {
                bundle = context.getContentResolver().call(Uri.parse("content://"+authority),
                        method, request.toString(), null);
            } catch (SecurityException denied) { throw new IOException("SOURCE_UNAVAILABLE"); }
            catch (IllegalArgumentException detached) {
                if (attempt + 1 == attempts) throw detached;
            }
        }
        if (bundle == null) throw new IOException("SOURCE_UNAVAILABLE");
        JSONObject reply = new JSONObject(bundle.getString("result","{}"));
        if (!reply.optBoolean("ok")) throw new IOException("SOURCE_UNAVAILABLE");
        return reply.getJSONObject("result");
    }

    private static boolean tasks(Context context, long from, long to, List<JSONObject> rows) throws Exception {
        // The system broker's on-disk queue belongs only to the primary Android profile.
        if (context.getApplicationInfo().uid != android.os.Process.SYSTEM_UID) throw new IOException("SOURCE_UNAVAILABLE");
        File local = new File(context.getFilesDir(),"runtime/tasks");
        File shared = new File("/data/local/agentos/runtime/tasks");
        var seen = new java.util.HashSet<String>();
        if (local.isDirectory()) taskMarkers(local, from, to, rows, seen);
        try {
            taskMarkers(shared, from, to, rows, seen);
            return false;
        } catch (IOException | java.nio.file.DirectoryIteratorException unavailable) {
            // Stock Android may permit only the private task directory. Return that evidence
            // without implying that the system broker's queue was fully scanned.
            if (rows.isEmpty() || "HISTORY_SCAN_LIMIT".equals(unavailable.getMessage())) throw unavailable;
            return true;
        }
    }

    // Mirror TaskDetails' preference for the private record when both copies exist.
    static void taskMarkers(File root, long from, long to, List<JSONObject> rows, Set<String> seen) throws Exception {
        int scanned = seen.size();
        try (var dirs = Files.newDirectoryStream(root.toPath())) {
            for (var dir : dirs) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                if (++scanned > ActivityHistoryStore.SCAN_LIMIT) throw new IOException("HISTORY_SCAN_LIMIT");
                String id = dir.getFileName().toString();
                if (!id.matches("[0-9]{1,20}") || Files.isSymbolicLink(dir) || !seen.add(id)) continue;
                var marker = dir.resolve("done");
                if (!Files.isRegularFile(marker,java.nio.file.LinkOption.NOFOLLOW_LINKS)) continue;
                long time = Files.getLastModifiedTime(marker).toMillis();
                if (time >= from && time < to && Files.size(marker) <= 32 &&
                        "completed".equals(new String(Files.readAllBytes(marker), java.nio.charset.StandardCharsets.UTF_8).trim()))
                    rows.add(new JSONObject().put("id",id).put("timeMs",time));
            }
        }
    }

    private HistoryRecords() {}
}
