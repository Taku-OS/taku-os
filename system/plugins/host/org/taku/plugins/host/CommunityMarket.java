package org.taku.plugins.host;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The community plugin repository (`Taku-OS/taku-os-plugins`) as a read-only listing: every
 * plugin its `index/NAME/VERSION.json` records publish, at its newest version, read at one commit
 * so records and package links agree. The Plugins page and `taku-plugin godmode market` both
 * read it through the God Mode `market` operation. Listing never installs anything.
 *
 * The last good listing is kept for {@link #FRESH_MS}; a failed refresh serves it as `stale`
 * with the error, and fails with `OFFLINE` only when nothing was read yet.
 *
 * Records are read [FETCHERS] at a time under one deadline that also covers the branch and tree
 * reads. One record that is missing, too large, unreadable or late only leaves its plugin out (they
 * are counted in `skipped`); the listing fails only when there were records and none could be read.
 */
final class CommunityMarket {
    static final String REPOSITORY = "Taku-OS/taku-os-plugins";
    static final String BRANCH = "main";
    static final long FRESH_MS = 10 * 60_000L;
    private static final int MAX_PLUGINS = 200;
    private static final int MAX_TREE = 4 * 1024 * 1024, MAX_RECORD = 64 * 1024;
    private static final Pattern INDEX = Pattern.compile("index/([a-z0-9][a-z0-9-]{0,63})/([0-9]+\\.[0-9]+\\.[0-9]+(?:[-.][A-Za-z0-9.-]+)?)\\.json");
    private static final Pattern SHA = Pattern.compile("[0-9a-f]{40}");
    /** Below the 45 s every caller waits for the host's answer. */
    private static final long DEADLINE_MS = 30_000;
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
    /** Record reads in flight at once. */
    static final int FETCHERS = 8;

    interface Fetcher { byte[] get(String url, int limit) throws IOException; }

    private static final CommunityMarket SHARED = new CommunityMarket(CommunityMarket::http, System::currentTimeMillis);
    static CommunityMarket shared() { return SHARED; }

    private final Fetcher fetcher;
    private final java.util.function.LongSupplier clock;
    private Map<String,Object> cached;
    private long cachedAt;

    CommunityMarket(Fetcher fetcher, java.util.function.LongSupplier clock) { this.fetcher = fetcher; this.clock = clock; }

    /** The listing, re-read when older than {@link #FRESH_MS} or when [refresh] is set. */
    synchronized Map<String,Object> list(boolean refresh) throws PluginException {
        long now = clock.getAsLong();
        if (!refresh && cached != null && now - cachedAt < FRESH_MS) return cached;
        try {
            cached = read(now);
            cachedAt = now;
            return cached;
        } catch (IOException | RuntimeException error) {
            String message = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
            if (cached == null) throw new PluginException("OFFLINE", "community repository unavailable: " + message, error);
            Map<String,Object> stale = new LinkedHashMap<>(cached);
            stale.put("stale", true);
            stale.put("error", message);
            return stale;
        }
    }

    private Map<String,Object> read(long now) throws IOException {
        long started = System.nanoTime();
        String api = "https://api.github.com/repos/" + REPOSITORY;
        Object branch = Json.parse(text(fetcher.get(api + "/branches/" + BRANCH, MAX_RECORD * 4)));
        Object commit = branch instanceof Map ? ((Map<?,?>)branch).get("commit") : null;
        String revision = commit instanceof Map && ((Map<?,?>)commit).get("sha") instanceof String ? (String)((Map<?,?>)commit).get("sha") : "";
        if (!SHA.matcher(revision).matches()) throw new IOException("repository revision unreadable");
        Object tree = Json.parse(text(fetcher.get(api + "/git/trees/" + revision + "?recursive=1", MAX_TREE)));
        if (!(tree instanceof Map) || !(((Map<?,?>)tree).get("tree") instanceof List)) throw new IOException("repository tree unreadable");
        if (Boolean.TRUE.equals(((Map<?,?>)tree).get("truncated"))) throw new IOException("repository tree truncated");
        Map<String,List<String>> versions = new TreeMap<>();
        for (Object entry : (List<?>)((Map<?,?>)tree).get("tree")) {
            if (!(entry instanceof Map) || !"blob".equals(((Map<?,?>)entry).get("type")) || !(((Map<?,?>)entry).get("path") instanceof String)) continue;
            Matcher match = INDEX.matcher((String)((Map<?,?>)entry).get("path"));
            if (match.matches()) versions.computeIfAbsent(match.group(1), name -> new ArrayList<>()).add(match.group(2));
        }
        String raw = "https://raw.githubusercontent.com/" + REPOSITORY + "/" + revision + "/";
        List<java.util.concurrent.Callable<Map<String,Object>>> reads = new ArrayList<>();
        for (Map.Entry<String,List<String>> entry : versions.entrySet()) {
            if (reads.size() >= MAX_PLUGINS) break;
            List<String> known = new ArrayList<>(entry.getValue());
            known.sort(CommunityMarket::compareVersions);
            Collections.reverse(known);
            reads.add(() -> plugin(entry.getKey(), known, raw));
        }
        long left = DEADLINE_MS - (System.nanoTime() - started) / 1_000_000L;
        if (left <= 0) throw new IOException("community repository too slow");
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(Math.max(1, Math.min(FETCHERS, reads.size())), task -> {
            Thread thread = new Thread(task, "community-market");
            thread.setDaemon(true);
            return thread;
        });
        List<Object> plugins = new ArrayList<>();
        int skipped = 0;
        try {
            // In name order; a read still running at the deadline is cancelled and counts as skipped.
            for (java.util.concurrent.Future<Map<String,Object>> read : pool.invokeAll(reads, left, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                try {
                    Map<String,Object> plugin = read.isCancelled() ? null : read.get();
                    if (plugin != null) plugins.add(plugin); else skipped++;
                } catch (java.util.concurrent.ExecutionException unreadable) {
                    skipped++;
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("community listing interrupted", interrupted);
        } finally {
            pool.shutdownNow();
        }
        if (plugins.isEmpty() && skipped > 0) throw new IOException("no community record could be read");
        Map<String,Object> result = new LinkedHashMap<>();
        result.put("source", Map.of("id", "community", "name", REPOSITORY, "url", "https://github.com/" + REPOSITORY));
        result.put("revision", revision);
        result.put("fetchedAt", Instant.ofEpochMilli(now).toString());
        result.put("stale", false);
        result.put("plugins", plugins);
        result.put("skipped", skipped);
        return result;
    }

    /** The newest version's record; a record that disagrees with its path is skipped, not trusted. */
    private Map<String,Object> plugin(String name, List<String> versions, String raw) throws IOException {
        String version = versions.get(0);
        String path = "index/" + name + "/" + version + ".json";
        Object parsed = Json.parse(text(fetcher.get(raw + path, MAX_RECORD)));
        if (!(parsed instanceof Map)) return null;
        Map<?,?> record = (Map<?,?>)parsed;
        if (!name.equals(record.get("name")) || !version.equals(record.get("version"))) return null;
        String pkg = "packages/" + name + "-" + version + ".zip";
        Object sha256 = record.get("sha256");
        Map<?,?> taku = record.get("taku") instanceof Map ? (Map<?,?>)record.get("taku") : Map.of();
        Map<String,Object> plugin = new LinkedHashMap<>();
        plugin.put("name", name);
        plugin.put("version", version);
        plugin.put("versions", versions);
        plugin.put("description", record.get("description") instanceof String ? ((String)record.get("description")).trim() : "");
        plugin.put("author", author(record.get("author")));
        plugin.put("capabilities", strings(taku.get("capabilities")));
        plugin.put("permissions", strings(taku.get("permissions")));
        plugin.put("index", path);
        plugin.put("package", pkg);
        plugin.put("packageUrl", pkg.equals(record.get("package")) ? raw + pkg : null);
        plugin.put("sha256", sha256 instanceof String && SHA256.matcher((String)sha256).matches() ? sha256 : null);
        return plugin;
    }

    private static Object author(Object value) {
        if (value instanceof String && !((String)value).isBlank()) return ((String)value).trim();
        if (value instanceof Map && ((Map<?,?>)value).get("name") instanceof String) return ((String)((Map<?,?>)value).get("name")).trim();
        return null;
    }

    private static List<String> strings(Object value) {
        List<String> result = new ArrayList<>();
        if (value instanceof List) for (Object item : (List<?>)value) if (item instanceof String && !((String)item).isBlank()) result.add(((String)item).trim());
        return result;
    }

    /** Release order: numeric MAJOR.MINOR.PATCH, then a pre-release before its release. */
    static int compareVersions(String left, String right) {
        String[] a = left.split("[-.]", 4), b = right.split("[-.]", 4);
        for (int i = 0; i < 3; i++) {
            int order = new java.math.BigInteger(a[i]).compareTo(new java.math.BigInteger(b[i]));
            if (order != 0) return order;
        }
        if (a.length == 3 || b.length == 3) return Integer.compare(b.length, a.length);
        return a[3].compareTo(b[3]);
    }

    private static String text(byte[] body) { return new String(body, StandardCharsets.UTF_8); }

    private static byte[] http(String url, int limit) throws IOException {
        HttpURLConnection connection = (HttpURLConnection)new URL(url).openConnection();
        try {
            connection.setConnectTimeout(8_000);
            connection.setReadTimeout(10_000);
            connection.setRequestProperty("User-Agent", "Taku-OS-plugin-host");
            if (url.startsWith("https://api.github.com/")) connection.setRequestProperty("Accept", "application/vnd.github+json");
            int status = connection.getResponseCode();
            if (status != 200) throw new IOException("HTTP " + status + " from " + new URL(url).getHost());
            try (InputStream input = connection.getInputStream()) {
                ByteArrayOutputStream output = new ByteArrayOutputStream();
                byte[] buffer = new byte[16384];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    if (output.size() + count > limit) throw new IOException("response too large from " + new URL(url).getHost());
                    output.write(buffer, 0, count);
                }
                return output.toByteArray();
            }
        } finally { connection.disconnect(); }
    }
}
