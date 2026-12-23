package org.agentos.lab;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.LongSupplier;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Shadow-only policy for notification invitations. Inputs are full, authorized
 * projections, never event payloads. No model, task, event publisher or display
 * is reachable from the policy. The two read capabilities are injected.
 */
final class ProactiveDecisionCoordinator {
    interface Source { JSONObject read() throws Exception; }
    interface Routes { boolean sharedTarget(String notification, String reminder) throws Exception; }

    private static final int LIMIT = 32;
    private static final Set<String> COMPARISONS = Set.of("awaiting_receipt", "pending", "superseded",
            "conflict", "no_overlap", "cancelled", "other_person", "ambiguous", "unrelated", "expired",
            "withdrawn", "no_comparison", "unavailable");
    private final Source source;
    private final Routes routes;
    private final LongSupplier clock;
    private final Executor worker = Executors.newSingleThreadExecutor(work -> {
        Thread thread = new Thread(work, "proactive-shadow");
        thread.setDaemon(true);
        return thread;
    });

    // Only a single read and one coalesced follow-up can exist. Binder may stall.
    // A stale reply never updates the ledger or satisfies a later read.
    private CompletableFuture<JSONObject> pending;
    private long generation;
    private Map<String, Decision> current = Map.of();
    private long transitions, withdrawals, continuityEvictions;
    private record Projection(Map<String, Input> inputs, boolean truncated, long validUntil) {}
    private record Basis(long revision, long evidence, String comparison, int matches,
                         boolean ordinary, boolean sharedTarget) {}
    private record Input(Basis basis, long receiptMs, long queueMs, long setupMs, long resultMs) {
        void timings(JSONObject row) throws Exception {
            row.put("receiptMs",receiptMs);
            if (queueMs >= 0) row.put("queueMs",queueMs);
            if (setupMs >= 0) row.put("setupMs",setupMs);
            if (resultMs >= 0) row.put("resultMs",resultMs);
        }
    }
    private record Decision(String id, long revision, Basis basis) {}

    ProactiveDecisionCoordinator(Source source, Routes routes, LongSupplier clock) {
        this.source = source;
        this.routes = routes;
        this.clock = clock;
    }

    synchronized void changed() {
        generation++;
        request();
    }

    private synchronized CompletableFuture<JSONObject> request() {
        if (pending == null) {
            pending = new CompletableFuture<>();
            worker.execute(this::read);
        }
        return pending;
    }

    private void read() {
        CompletableFuture<JSONObject> answer;
        long version;
        synchronized (this) {
            version = generation;
            answer = pending;
            pending = null;
        }
        try {
            // validUntil is the first expiring match, not the end of the entire set.
            // Re-read the authority once within the same inspection, never commit a stale set.
            for (int attempt = 0; attempt < 2; attempt++) {
                Projection projection = readProjection();
                synchronized (this) {
                    if (version != generation) break;
                    if (projection.validUntil > clock.getAsLong()) {
                        answer.complete(evaluate(projection.inputs, projection.truncated));
                        return;
                    }
                }
            }
            answer.complete(null);
        } catch (Exception unavailable) {
            // No previous decisions can be served if the authority was unavailable.
            answer.complete(null);
        }
    }

    private Projection readProjection() throws Exception {
        // Keep both IPC and Event Bus reads outside the coordinator lock.
        JSONObject snapshot = source.read();
        JSONArray items = snapshot.getJSONArray("items");
        if (snapshot.getInt("version") != 1 || items.length() > LIMIT) throw new IllegalArgumentException();
        Map<String, Input> inputs = new LinkedHashMap<>();
        long validUntil = Long.MAX_VALUE;
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.getJSONObject(i);
            String occurrence = UUID.fromString(item.getString("occurrenceId")).toString();
            boolean ordinary = item.getBoolean("ordinary");
            String notification = item.optString("notificationEvent"), reminder = item.optString("reminderEvent");
            boolean both = ordinary && !notification.isEmpty() && !reminder.isEmpty()
                    && routes.sharedTarget(notification, reminder);
            String comparison = item.getString("comparison");
            int count = item.getInt("matchCount");
            long revision = item.getLong("sourceRevision"), evidence = item.getLong("evidenceRevision");
            if (!COMPARISONS.contains(comparison) || revision < 1 || evidence < 0 || count < 0
                    || (count > 0) != comparison.equals("conflict") || inputs.containsKey(occurrence))
                throw new IllegalArgumentException();
            if (count > 0) validUntil = Math.min(validUntil, item.getLong("validUntil"));
            Basis basis = new Basis(revision, evidence, comparison, count, ordinary, both);
            inputs.put(occurrence, new Input(basis, item.getLong("receiptMs"),
                    item.optLong("queueMs",-1), item.optLong("setupMs",-1), item.optLong("resultMs",-1)));
        }
        return new Projection(inputs, snapshot.optBoolean("truncated"), validUntil);
    }

    private JSONObject evaluate(Map<String, Input> inputs, boolean truncated) throws Exception {
        Map<String, Decision> next = new LinkedHashMap<>();
        JSONArray decisions = new JSONArray();
        int changed = 0, collisions = 0;
        for (var entry : inputs.entrySet()) {
            String occurrence = entry.getKey();
            Basis b = entry.getValue().basis;
            Decision old = current.get(occurrence);
            Decision decision = old;
            // A provisional replacement hides the previous result. It is not a
            // new decision until a receipt establishes a different basis.
            boolean provisional = b.comparison.equals("awaiting_receipt") && old != null
                    && old.basis.revision == b.revision;
            if (old == null || !provisional && !old.basis.equals(b)) {
                decision = old == null ? new Decision(UUID.randomUUID().toString(), 1, b)
                        : new Decision(old.id, old.revision + 1, b);
                changed++;
            }
            next.put(occurrence, decision);
            boolean waiting = switch (b.comparison) {
                case "awaiting_receipt", "pending", "superseded" -> true;
                default -> false;
            };
            String outcome = waiting ? "pending" : b.matches > 0 ? "would_suggest_conflict"
                    : b.ordinary ? "would_keep_reminder" : "silent";
            boolean merge = b.matches > 0 && b.ordinary;
            if (merge || b.sharedTarget) collisions++;
            // Only the allowlisted decision projection is returned to trusted diagnostics.
            JSONObject row = new JSONObject().put("occurrenceId", occurrence).put("sourceRevision", b.revision)
                    .put("decisionId", decision.id).put("decisionRevision", decision.revision)
                    .put("outcome", outcome).put("reason", b.comparison).put("matchCount", b.matches)
                    .put("ordinaryReminder", b.ordinary).put("wouldMerge", merge).put("sharedTarget", b.sharedTarget);
            entry.getValue().timings(row);
            decisions.put(row);
        }
        // Visible entries come first. Carry one extra window of the most recently
        // visible identities until a complete snapshot can confirm their absence.
        int retained = 0;
        for (var old : current.entrySet()) {
            if (next.containsKey(old.getKey())) continue;
            if (!truncated) withdrawals++;
            else if (retained < LIMIT) {
                next.put(old.getKey(), old.getValue());
                retained++;
            } else continuityEvictions++;
        }
        current = next;
        transitions += changed;
        return new JSONObject().put("mode", "shadow").put("state", "ready").put("truncated", truncated)
                .put("decisions", decisions).put("overlappingPaths", collisions)
                .put("transitions", transitions).put("withdrawals", withdrawals)
                .put("continuityEvictions", continuityEvictions);
    }

    /** Always refresh before inspection. The timeout affects only this diagnostic caller. */
    JSONObject inspect() throws Exception {
        try {
            JSONObject result = request().get(2, TimeUnit.SECONDS);
            if (result != null) return result;
        } catch (TimeoutException unavailable) {
            // The worker is isolated from the task service and from the model queue.
        }
        return new JSONObject().put("mode", "shadow").put("state", "unavailable");
    }
}
