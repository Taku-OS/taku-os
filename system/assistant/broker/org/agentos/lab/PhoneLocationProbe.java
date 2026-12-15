package org.agentos.lab;

import android.content.Context;
import android.location.Location;
import android.location.LocationManager;
import android.os.CancellationSignal;
import android.os.Looper;
import android.os.SystemClock;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/** Short-lived read of Android's freshest cached fix, with one bounded live fix fallback. Does not enable location or retain a history. */
public final class PhoneLocationProbe {
    static final long MAX_CACHED_AGE_MS = 120_000L;
    static final long LIVE_FIX_TIMEOUT_MS = 5_000L;

    private static Location requestFreshFix(LocationManager manager, List<String> enabledProviders) {
        List<String> candidates = new ArrayList<>();
        for (String preferred : new String[]{"fused", LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER}) {
            if (enabledProviders.contains(preferred) && !candidates.contains(preferred)) candidates.add(preferred);
        }
        if (candidates.isEmpty()) return null;
        ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "taku-location-live-fix");
            t.setDaemon(true);
            return t;
        });
        long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(LIVE_FIX_TIMEOUT_MS);
        try {
            for (String provider : candidates) {
                long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime());
                if (remainingMs <= 100) break;
                CancellationSignal signal = new CancellationSignal();
                CompletableFuture<Location> pending = new CompletableFuture<>();
                try {
                    manager.getCurrentLocation(provider, signal, executor, pending::complete);
                    Location fresh = pending.get(Math.min(remainingMs, 3_000L), TimeUnit.MILLISECONDS);
                    if (fresh != null && fresh.hasAccuracy()) return fresh;
                } catch (Exception ignored) {
                    signal.cancel();
                } finally {
                    signal.cancel();
                }
            }
        } finally {
            executor.shutdownNow();
        }
        return null;
    }

    public static void main(String[] args) {
        try {
            Looper.prepareMainLooper();
            Object thread = Class.forName("android.app.ActivityThread").getMethod("systemMain").invoke(null);
            Context system = (Context) thread.getClass().getMethod("getSystemContext").invoke(thread);
            Context context = android.os.Process.myUid() == 2000 ? system.createPackageContext("com.android.shell", 0) : system;
            LocationManager manager = context.getSystemService(LocationManager.class);
            if (!manager.isLocationEnabled()) throw new IllegalStateException("LOCATION_DISABLED");
            List<String> providers = manager.getProviders(true);
            Location best = null;
            for (String provider : providers) {
                Location fix = manager.getLastKnownLocation(provider);
                if (fix != null && (best == null || fix.getElapsedRealtimeNanos() > best.getElapsedRealtimeNanos())) best = fix;
            }
            boolean cached = true;
            long age = best == null ? -1 : (SystemClock.elapsedRealtimeNanos() - best.getElapsedRealtimeNanos()) / 1_000_000;
            if (best == null || age < 0 || age > MAX_CACHED_AGE_MS || !best.hasAccuracy()) {
                Location fresh = requestFreshFix(manager, providers);
                if (fresh != null) {
                    best = fresh;
                    cached = false;
                    age = Math.max(0L, (SystemClock.elapsedRealtimeNanos() - best.getElapsedRealtimeNanos()) / 1_000_000);
                }
            }
            if (best == null) throw new IllegalStateException("LOCATION_FIX_UNAVAILABLE");
            if (age < 0 || age > MAX_CACHED_AGE_MS || !best.hasAccuracy()) throw new IllegalStateException("LOCATION_FIX_STALE");
            JSONObject result = new JSONObject().put("latitude", best.getLatitude()).put("longitude", best.getLongitude())
                    .put("accuracyMeters", best.getAccuracy()).put("observedAt", best.getTime()).put("ageMs", age)
                    .put("provider", best.getProvider()).put("mock", best.isMock()).put("cached", cached);
            System.out.println("TAKU_LOCATION:" + result);
        } catch (Exception error) {
            String code = error instanceof SecurityException ? "LOCATION_PERMISSION_REQUIRED" : error.getMessage();
            if (code == null || !code.matches("LOCATION_[A-Z_]+")) code = "LOCATION_UNAVAILABLE";
            System.out.println("TAKU_LOCATION_ERROR:" + code);
        }
        System.exit(0);
    }
}
