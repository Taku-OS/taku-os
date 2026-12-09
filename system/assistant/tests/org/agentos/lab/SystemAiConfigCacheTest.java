package org.agentos.lab;

import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONObject;

/** Cached System AI configuration: hits, local-write invalidation, external changes, snapshot reads. */
public final class SystemAiConfigCacheTest {
    static int checks;
    static void check(boolean ok, String reason) { checks++; if (!ok) throw new AssertionError(reason); }

    public static void main(String[] args) throws Exception {
        long[] now = {1000};
        AtomicInteger loads = new AtomicInteger();
        String[] settings = {"taku_ai_enabled=1\ntaku_ai_audio_enabled=1\n"};
        SystemAiConfigCache cache = new SystemAiConfigCache(2000, () -> now[0]);
        SystemAiConfigCache.Loader loader = () -> {
            loads.incrementAndGet();
            return SystemAiSettings.read(SystemAiSettings.snapshot(settings[0]));
        };

        JSONObject first = cache.get(loader);
        check(first.getBoolean("audioEnabled"), "first load reads settings");
        first.put("models", "caller data");
        JSONObject second = cache.get(loader);
        check(loads.get() == 1, "a read within the TTL is served from memory");
        check(!second.has("models"), "callers get a copy they may change");

        // A local write drops the cache at once.
        settings[0] = "taku_ai_enabled=1\ntaku_ai_audio_enabled=0\n";
        cache.invalidate();
        check(!cache.get(loader).getBoolean("audioEnabled"), "a local write is visible on the next read");
        check(loads.get() == 2, "invalidation forces one reload");

        // An unreported external `settings put` is visible once the TTL has passed.
        settings[0] = "taku_ai_enabled=0\ntaku_ai_audio_enabled=0\n";
        now[0] += 1999;
        check(cache.get(loader).getBoolean("enabled"), "still cached inside the TTL");
        now[0] += 1;
        check(!cache.get(loader).getBoolean("enabled"), "an external change is read after the TTL");

        // A write during a load is not hidden behind a value read before it.
        SystemAiConfigCache racing = new SystemAiConfigCache(2000, () -> now[0]);
        settings[0] = "taku_ai_enabled=1\n";
        JSONObject stale = racing.get(() -> {
            JSONObject read = SystemAiSettings.read(SystemAiSettings.snapshot(settings[0]));
            settings[0] = "taku_ai_enabled=0\n";
            racing.invalidate();
            return read;
        });
        check(stale.getBoolean("enabled"), "the racing caller sees what it read");
        int before = loads.get();
        check(!racing.get(loader).getBoolean("enabled"), "the next caller reads again instead of the stale value");
        check(loads.get() == before + 1, "the value read during the write was not cached");

        // Failures are not cached.
        SystemAiConfigCache failing = new SystemAiConfigCache(2000, () -> now[0]);
        boolean failed = false;
        try { failing.get(() -> { throw new java.io.IOException("settings unavailable"); }); }
        catch (java.io.IOException expected) { failed = true; }
        check(failed, "a failed load propagates");
        check(failing.get(loader) != null, "and the next read tries again");

        // One `settings list global` provides both the taku_ai_* switches and the Magpie config.
        SystemAiSettings.Store snapshot = SystemAiSettings.snapshot(
                "airplane_mode_on=0\ntaku_ai_app_memory=0\ntaku_system_ai_config={\"scenes\":{\"a\":\"group/x\"},\"groups\":[]}\n");
        check(snapshot.list().keySet().equals(java.util.Set.of("taku_ai_app_memory")), "list() keeps only System AI switches");
        check(!SystemAiSettings.read(snapshot).getJSONObject("apps").getBoolean("memory"), "app switch read from the snapshot");
        check(new JSONObject(SystemAiSettings.unified(snapshot).get(SystemAiSettings.SCENES)).getString("a").equals("group/x"),
                "scene bindings come from the same snapshot");
        check(snapshot.get("taku_ai_enabled") == null, "a missing key is null, not the string null");
        boolean readOnly = false;
        try { snapshot.put("taku_ai_enabled", "0"); } catch (UnsupportedOperationException expected) { readOnly = true; }
        check(readOnly, "the snapshot cannot be written");
        System.out.println("SystemAiConfigCacheTest passed " + checks + " checks");
    }
}
