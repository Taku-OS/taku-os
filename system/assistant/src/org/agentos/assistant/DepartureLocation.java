package org.agentos.assistant;

import android.content.Context;
import android.location.*;
import android.os.CancellationSignal;
import android.os.SystemClock;
import java.util.*;
import java.util.concurrent.*;

/** Bounded live Android location acquisition. Neither enables location nor installs a test provider. */
final class DepartureLocation {
    static RouteEstimateProvider.Fix current(Context context) throws Exception {
        LocationManager manager = context.getSystemService(LocationManager.class);
        if (manager == null || !manager.isLocationEnabled()) throw new IllegalStateException("LOCATION_DISABLED");
        Location best = null;
        for (String provider : manager.getProviders(true)) {
            Location candidate = manager.getLastKnownLocation(provider);
            if (valid(candidate) && (best == null || candidate.getElapsedRealtimeNanos() > best.getElapsedRealtimeNanos())) best = candidate;
        }
        if (best != null) return convert(best);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        List<CancellationSignal> signals = new ArrayList<>();
        CompletableFuture<Location> result = new CompletableFuture<>();
        try {
            for (String provider : manager.getProviders(true)) {
                CancellationSignal signal = new CancellationSignal(); signals.add(signal);
                manager.getCurrentLocation(provider, signal, executor, value -> { if (valid(value)) result.complete(value); });
            }
            try { best = result.get(8, TimeUnit.SECONDS); }
            catch (TimeoutException unavailable) { throw new IllegalStateException("LOCATION_FIX_UNAVAILABLE"); }
            return convert(best);
        } finally {
            for (CancellationSignal signal : signals) signal.cancel();
            executor.shutdownNow();
        }
    }
    private static boolean valid(Location value) {
        if (value == null || !value.hasAccuracy()) return false;
        try { DepartureRouteEstimator.fix(convert(value)); return true; } catch (IllegalArgumentException invalid) { return false; }
    }
    private static RouteEstimateProvider.Fix convert(Location value) {
        return new RouteEstimateProvider.Fix(value.getLatitude(), value.getLongitude(), value.getAccuracy(), value.getTime(),
                (SystemClock.elapsedRealtimeNanos() - value.getElapsedRealtimeNanos()) / 1_000_000, value.isMock(), value.getProvider());
    }
}
