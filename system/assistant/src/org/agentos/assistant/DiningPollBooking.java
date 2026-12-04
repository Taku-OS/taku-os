package org.agentos.assistant;

import static org.agentos.assistant.DiningPollBookingFlow.*;

import android.app.ActivityManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import org.agentos.assistant.DiningBookingRecoveryPolicy.Recovery;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

/** Single owner for the poll booking journal and its durable effects. */
final class DiningPollBooking {
    private static final ExecutorService IO = DiningPollExecutors.LEDGER;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final long WATCH_LIFETIME_MS = 12 * 60 * 60 * 1_000L;
    private static volatile Context owner;
    private static boolean recoveryScheduled;

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("dining-poll-booking", Context.MODE_PRIVATE);
    }

    static JSONObject ledger(Context context) throws Exception {
        return new JSONObject(prefs(context).getString("watches", "{}"));
    }

    static synchronized void save(Context context, JSONObject watch) throws Exception {
        JSONObject all = ledger(context);
        String id = watch.getString("id");
        JSONObject previous = all.optJSONObject(id);
        if (previous != null && previous.has("openTableSubmission")) {
            // The original checkout and recovery state can change on the broker callback thread.
            // An older watch snapshot cannot erase its claim or undo a verified receipt.
            if (state(previous).phase() == Phase.CONFIRMED && state(watch).phase() != Phase.CONFIRMED)
                throw new IOException("BOOKING_RECEIPT_TARGET_CHANGED");
            watch.put("openTableSubmission", previous.getJSONObject("openTableSubmission"));
            watch.put(DiningBookingRecovery.FIELD, previous.opt(DiningBookingRecovery.FIELD));
            watch.put(DiningBookingRecovery.NOTICE, previous.opt(DiningBookingRecovery.NOTICE));
        }
        normalizeRecovery(watch);
        all.put(id, watch);
        saveLedger(context, all);
        recoveryChanged(context, all, id, previous, watch);
        if (owner == null) owner = context.getApplicationContext();
        if (needsEffectRecovery(watch)) scheduleRecovery(2_000);
    }

    static synchronized void claimCheckout(
            Context context, String id, Booking expected, JSONObject attempt, int user)
            throws Exception {
        JSONObject all = ledger(context);
        JSONObject watch = DiningBookingClaim.reserve(all, id, expected, attempt, user);
        Recovery recovery = DiningBookingRecovery.status(watch);
        if (recovery == null) throw new IOException("BOOKING_RECOVERY_STATE_UNAVAILABLE");
        DiningBookingRecovery.store(watch, recovery);
        saveLedger(context, all);
        DiningBookingRecoveryJob.update(context, all, -1);
        Context app = context.getApplicationContext();
        String token = attempt.getString("operationToken");
        MAIN.postDelayed(() -> {
            if (DiningBookingRecoveryJob.validatedDefault(app) == null)
                execute(() -> noteUncertainCheckout(app, id, token));
        }, DiningBookingRecoveryPolicy.START_DELAY_MS);
    }

    private static void normalizeRecovery(JSONObject watch) throws Exception {
        Recovery recovery = DiningBookingRecovery.status(watch);
        if (recovery == null) {
            watch.remove(DiningBookingRecovery.FIELD);
            watch.remove(DiningBookingRecovery.NOTICE);
        } else {
            DiningBookingRecovery.store(watch, recovery);
            if (!recovery.pending()) watch.remove(DiningBookingRecovery.NOTICE);
            else if (watch.getJSONObject("state").optString("phase").equals(Phase.UNKNOWN.name()))
                watch.put(DiningBookingRecovery.NOTICE, true);
        }
    }

    private record RecoverySchedule(int attempts, long nextAttemptAt, long expiresAt) {
        static RecoverySchedule of(JSONObject watch) {
            JSONObject recovery = watch == null ? null : watch.optJSONObject(DiningBookingRecovery.FIELD);
            if (recovery == null || !watch.optBoolean("active", true)
                    || !"PENDING".equals(recovery.optString("status"))) return null;
            return new RecoverySchedule(recovery.optInt("attempts"),
                    recovery.optLong("nextAttemptAt"), recovery.optLong("expiresAt"));
        }
    }

    private static void recoveryChanged(
            Context context, JSONObject ledger, String id, JSONObject previous, JSONObject current) {
        if (!Objects.equals(RecoverySchedule.of(previous), RecoverySchedule.of(current)))
            DiningBookingRecoveryJob.update(context, ledger, -1);
        if (!Objects.equals(DiningBookingRecovery.noticeStatus(previous),
                    DiningBookingRecovery.noticeStatus(current))
                || previous != null && previous.has(DiningBookingRecovery.FIELD)
                        && !current.has(DiningBookingRecovery.FIELD))
            postRecoveryNotice(context, id);
    }

    private static void postRecoveryNotice(Context context, String id) {
        Context app = context.getApplicationContext();
        execute(() -> DiningBookingRecovery.show(app, id));
    }

    static synchronized void noteUncertainCheckout(Context context, String id, String operationToken) {
        if (operationToken.isEmpty()) return;
        try {
            JSONObject all = ledger(context);
            JSONObject watch = all.optJSONObject(id);
            if (!operationToken.equals(checkoutToken(watch))) return;
            Recovery recovery = DiningBookingRecovery.status(watch);
            if (recovery == null || !recovery.pending() || watch.optBoolean(DiningBookingRecovery.NOTICE))
                return;
            boolean legacy = !watch.has(DiningBookingRecovery.FIELD);
            if (legacy) DiningBookingRecovery.store(watch, recovery);
            watch.put(DiningBookingRecovery.NOTICE, true);
            saveLedger(context, all);
            if (legacy) DiningBookingRecoveryJob.update(context, all, -1);
            postRecoveryNotice(context, id);
        } catch (Exception unavailable) {
            android.util.Log.w("TakuDining", "Could not record uncertain booking notice");
        }
    }

    static String checkoutToken(JSONObject watch) {
        JSONObject claim = watch == null ? null : watch.optJSONObject("openTableSubmission");
        return claim == null ? "" : claim.optString("operationToken");
    }

    static synchronized JSONObject updateRecovery(
            Context context, JSONObject snapshot, Recovery expected, Recovery next) throws Exception {
        JSONObject all = ledger(context);
        JSONObject watch = all.optJSONObject(snapshot.getString("id"));
        if (watch == null) return null;
        JSONObject claim = watch.optJSONObject("openTableSubmission");
        if (claim == null
                || !claim.getString("operationToken")
                        .equals(snapshot.getJSONObject("openTableSubmission").optString("operationToken"))
                || !expected.equals(DiningBookingRecovery.status(watch))) return null;
        JSONObject previous = new JSONObject(watch.toString());
        DiningBookingRecovery.store(watch, next);
        if (!next.pending()) watch.remove(DiningBookingRecovery.NOTICE);
        else if (DiningBookingRecovery.shouldNotifyPending(next))
            watch.put(DiningBookingRecovery.NOTICE, true);
        saveLedger(context, all);
        recoveryChanged(context, all, watch.getString("id"), previous, watch);
        return watch;
    }

    static synchronized void refreshRecoveryJobs(Context context, int finished) {
        try {
            DiningBookingRecoveryJob.update(context, ledger(context), finished);
        } catch (Exception unavailable) {
            android.util.Log.w("TakuDining", "Booking recovery scheduling deferred");
        }
    }

    static synchronized void confirmCheckoutDispatch(
            Context context, String id, String operationToken) throws Exception {
        JSONObject all = ledger(context), watch = all.getJSONObject(id);
        JSONObject attempt = watch.getJSONObject("openTableSubmission");
        if (!operationToken.equals(attempt.optString("operationToken")))
            throw new IOException("BOOKING_SUBMISSION_UNKNOWN");
        attempt.put("outcome", "dispatched");
        saveLedger(context, all);
    }

    private static void saveLedger(Context context, JSONObject all) throws IOException {
        if (!prefs(context).edit().putString("watches", all.toString()).commit()) {
            throw new IOException("POLL_STATE_SAVE_FAILED");
        }
    }

    static JSONObject require(Context context, String id) throws Exception {
        JSONObject watch = ledger(context).optJSONObject(id);
        if (watch == null) throw new IOException("POLL_NOT_FOUND");
        return watch;
    }

    static State state(JSONObject watch) throws Exception {
        return DiningPollBookingCodec.state(watch.getJSONObject("state"));
    }

    static void execute(Runnable action) {
        IO.execute(action);
    }

    static <T> T serial(Callable<T> action) throws Exception {
        try {
            return IO.submit(action).get(35, TimeUnit.SECONDS);
        } catch (ExecutionException wrapped) {
            if (wrapped.getCause() instanceof Exception failure) throw failure;
            throw wrapped;
        }
    }

    static boolean needsEffectRecovery(JSONObject watch) {
        if (watch == null || !watch.optBoolean("active", true)) return false;
        try {
            State state = state(watch);
            return (watch.optBoolean("dispatching") && state.phase() == Phase.STARTING)
                    || (state.phase() == Phase.CONFIRMED && !watch.has("feedCardId"));
        } catch (Exception unreadable) {
            return false;
        }
    }

    static synchronized void activate(Context context) {
        if (owner == null) owner = context.getApplicationContext();
        scheduleRecovery(0);
    }

    private static synchronized void scheduleRecovery(long delayMs) {
        if (owner == null || recoveryScheduled) return;
        recoveryScheduled = true;
        if (delayMs <= 0) MAIN.post(DiningPollBooking::recoverEffects);
        else MAIN.postDelayed(DiningPollBooking::recoverEffects, delayMs);
    }

    private static void recoverEffects() {
        Context context = owner;
        if (context == null) {
            synchronized (DiningPollBooking.class) {
                recoveryScheduled = false;
            }
            return;
        }
        IO.execute(
                () -> {
                    boolean pending = false;
                    try {
                        JSONObject all = ledger(context);
                        for (Iterator<String> ids = all.keys(); ids.hasNext(); ) {
                            String id = ids.next();
                            JSONObject watch = null;
                            try {
                                watch = all.getJSONObject(id);
                                if (!watch.optBoolean("active", true)) continue;
                                State state = state(watch);
                                if (watch.optBoolean("dispatching")
                                        && state.phase() == Phase.STARTING) {
                                    watch.put(
                                            "state",
                                            DiningPollBookingCodec.state(
                                                    submissionUnknown(state, state.booking().key())
                                                            .state()));
                                    save(context, watch);
                                }
                                if (state.phase() == Phase.CONFIRMED) {
                                    if (!watch.has("feedCardId")) {
                                        DiningBookingContinuation.drain(context, watch);
                                        if (!watch.has("feedCardId")) pending = true;
                                    }
                                    DiningBookingCalendar.track(context, watch);
                                }
                            } catch (Exception failure) {
                                if (needsEffectRecovery(watch)) pending = true;
                                android.util.Log.w("TakuDining", "Poll recovery deferred", failure);
                            }
                        }
                    } catch (Exception failure) {
                        pending = true;
                        android.util.Log.w(
                                "TakuDining", "Booking effect recovery deferred", failure);
                    } finally {
                        synchronized (DiningPollBooking.class) {
                            if (pending && owner != null) {
                                MAIN.postDelayed(DiningPollBooking::recoverEffects, 2_000);
                            } else {
                                recoveryScheduled = false;
                            }
                        }
                    }
                });
    }

    static void submittedPoll(Context context, String intentId) {
        Context app = context.getApplicationContext();
        execute(
                () -> {
                    try {
                        watch(app, DiningPollSend.sentIntent(app, intentId));
                    } catch (Exception deferred) {
                        android.util.Log.w("TakuDining", "Poll watch deferred");
                    }
                });
    }

    static void restore(Context context) {
        Context app = context.getApplicationContext();
        activate(app);
        execute(
                () -> {
                    try {
                        discardInactiveRecovery(app);
                        DiningBookingRecovery.settle(app);
                        DiningBookingRecovery.restoreNotices(app);
                    } catch (Exception unavailable) {
                        android.util.Log.w("TakuDining", "Booking recovery restore deferred");
                    }
                    refreshRecoveryJobs(app, -1);
                    try {
                        for (JSONObject intent :
                                DiningPollSend.recentSentIntents(
                                        app, System.currentTimeMillis() - WATCH_LIFETIME_MS)) {
                            try {
                                watch(app, intent);
                            } catch (Exception skipped) {
                                android.util.Log.w("TakuDining", "Stored poll watch unavailable");
                            }
                        }
                    } catch (Exception deferred) {
                        android.util.Log.w("TakuDining", "Poll watch recovery deferred");
                    }
                });
    }

    private static synchronized void discardInactiveRecovery(Context context) throws Exception {
        JSONObject all = ledger(context);
        boolean changed = false;
        for (Iterator<String> ids = all.keys(); ids.hasNext();) {
            JSONObject watch = all.optJSONObject(ids.next());
            if (watch != null) changed |= discardInactiveRecovery(watch);
        }
        if (changed) saveLedger(context, all);
    }

    private static boolean discardInactiveRecovery(JSONObject watch) {
        if (!watch.has(DiningBookingRecovery.FIELD) && !watch.has(DiningBookingRecovery.NOTICE))
            return false;
        try {
            if (DiningBookingRecovery.status(watch) != null) return false;
        } catch (Exception invalid) {
            // Leave unreadable durable state intact so its retry limit cannot be reset.
            return false;
        }
        watch.remove(DiningBookingRecovery.FIELD);
        watch.remove(DiningBookingRecovery.NOTICE);
        return true;
    }

    static boolean current(JSONObject watch, long now) {
        long sentAt = watch.optLong("sentAt", watch.optLong("createdAt"));
        return sentAt > 0 && sentAt <= now && now - sentAt <= WATCH_LIFETIME_MS;
    }

    static JSONObject call(Context context, String method, JSONObject args) throws Exception {
        if (method.equals("dining/poll/state")) {
            PanelProtocol.exact(args, Set.of());
            return snapshot(context);
        }
        if (Looper.myLooper() == Looper.getMainLooper())
            throw new IOException("POLL_ASYNC_REQUIRED");
        return serial(() -> operate(context, method, args));
    }

    static JSONObject operate(Context context, String method, JSONObject args) throws Exception {
        if (method.equals("dining/poll/watch")) {
            PanelProtocol.exact(args, Set.of("intentId"));
            return watch(
                    context,
                    DiningPollSend.sentIntent(context, DiningPollSendState.uuid(args, "intentId")));
        }
        Set<String> fields =
                switch (method) {
                    case "dining/poll/respond" -> Set.of("id", "key", "accepted");
                    case "dining/poll/retry-confirmation", "dining/poll/dismiss-confirmation" ->
                            Set.of("id", "key");
                    case "dining/poll/booking-form" -> Set.of("id", "key", "revision");
                    case "dining/poll/submit-booking-form" ->
                            Set.of("id", "key", "revision", "values");
                    case "dining/poll/inspect",
                                    "dining/poll/verify-date",
                                    "dining/poll/begin-submit",
                                    "dining/poll/reconcile",
                                    "dining/poll/reconcile-date" ->
                            Set.of("id");
                    default -> throw new IOException("UNKNOWN_POLL_METHOD");
                };
        PanelProtocol.exact(args, fields);
        JSONObject watch = require(context, args.getString("id"));
        if (!watch.optBoolean("active", true) || !DiningPollSendObserver.handles(watch))
            throw new IOException("REQUEST_EXPIRED");
        DiningPollSendObserver.activate(context, watch.getString("id"));
        return switch (method) {
            case "dining/poll/respond" ->
                    DiningPollSendObserver.respond(context, watch, args, false);
            case "dining/poll/retry-confirmation" ->
                    DiningPollSendObserver.respond(context, watch, args, true);
            case "dining/poll/dismiss-confirmation" ->
                    DiningPollBookingConfirmation.dismiss(context, watch, args.getString("key"));
            case "dining/poll/inspect" -> DiningBookingRead.inspect(context, watch);
            case "dining/poll/reconcile" -> DiningBookingRead.reconcile(context, watch, false);
            case "dining/poll/reconcile-date" -> DiningBookingRead.reconcile(context, watch, true);
            case "dining/poll/verify-date" ->
                    DiningBookingRead.forward(watch, "booking-verify-date");
            case "dining/poll/begin-submit" ->
                    DiningBookingRead.forward(watch, "booking-begin-submit");
            case "dining/poll/booking-form" -> {
                BookingDetails details =
                        bookingDetailsTarget(
                                context,
                                watch.getString("id"),
                                args.getString("key"),
                                args.getString("revision"));
                yield DiningPollBookingForm.schema(details.restaurant(), details.schedule())
                        .put("address", details.address());
            }
            case "dining/poll/submit-booking-form" ->
                    submitBookingForm(
                            context,
                            watch.getString("id"),
                            args.getString("key"),
                            args.getString("revision"),
                            args.getJSONObject("values"));
            default -> throw new IOException("UNKNOWN_POLL_METHOD");
        };
    }

    record BookingDetails(String restaurant, String address, DiningPollSchedule schedule) {}

    static BookingDetails bookingDetailsTarget(
            Context context, String id, String key, String revision) throws Exception {
        JSONObject watch = require(context, id);
        DiningPollIslandModel.validateAction(watch, key, "details", revision);
        State state = state(watch);
        return new BookingDetails(
                state.offer().restaurant().name(),
                DiningPollSendObserver.candidateAddress(watch, state),
                DiningPollSchedule.read(watch.optJSONObject("bookingSchedule"))
                        .availableAt(Instant.now()));
    }

    static JSONObject submitBookingForm(
            Context context, String id, String key, String revision, JSONObject values)
            throws Exception {
        JSONObject watch = require(context, id);
        DiningPollIslandModel.validateAction(watch, key, "details", revision);
        var known =
                DiningPollSchedule.read(watch.optJSONObject("bookingSchedule"))
                        .availableAt(Instant.now());
        DiningPollSchedule schedule = DiningPollBookingForm.complete(known, values, Instant.now());
        DiningPollSendObserver.bookWithDetails(
                context, watch, key, !revision.isEmpty(), schedule.when(), schedule.people());
        return require(context, id);
    }

    private static JSONObject watch(Context context, JSONObject intent) throws Exception {
        String intentId = intent.getString("intentId");
        JSONObject all = ledger(context);
        JSONObject existing = null;
        for (Iterator<String> ids = all.keys(); ids.hasNext(); ) {
            JSONObject candidate = all.getJSONObject(ids.next());
            if (!intentId.equals(candidate.optString("sendIntentId"))) continue;
            if (existing != null) throw new IOException("POLL_WATCH_AMBIGUOUS");
            existing = candidate;
        }
        if (existing != null) {
            if (current(existing, System.currentTimeMillis())
                    && existing.optBoolean("active", true))
                DiningPollSendObserver.activate(context, existing.getString("id"));
            return existing;
        }
        String thread = intent.getString("sourceThreadId"), group = intent.getString("groupName");
        String id = watchId(intentId);
        List<Restaurant> options = new ArrayList<>();
        for (String name : DiningPollBookingCodec.strings(intent.getJSONArray("options")))
            options.add(new Restaurant(key("restaurant", name), name));
        Meal meal =
                new Meal(
                        id,
                        thread,
                        key("group", thread, group),
                        group,
                        key("poll", intentId),
                        intent.getString("question"),
                        null,
                        0,
                        options);
        JSONObject watch =
                new JSONObject()
                        .put("id", id)
                        .put("active", true)
                        .put("state", DiningPollBookingCodec.state(State.start(meal)))
                        .put("outbox", new JSONArray())
                        .put("createdAt", System.currentTimeMillis())
                        .put("sentAt", intent.getLong("sentAt"))
                        .put("sourceReply", intent.getJSONObject("sourceReply"))
                        .put("sendIntentId", intentId)
                        .put("pollExecutionScreen", intent.getJSONObject("binding"))
                        .put("anchor", intent.getString("anchor"))
                        .put("sendConfirmed", true);
        if (!current(watch, System.currentTimeMillis()))
            throw new IOException("POLL_WATCH_EXPIRED");
        prefill(watch, intent);
        save(context, watch);
        DiningPollSendObserver.activate(context, id);
        return watch;
    }

    private static void prefill(JSONObject watch, JSONObject intent) {
        try {
            JSONObject result = NativeClient.exchange(DiningPollSendSource.readRequest(intent));
            DiningPollSendSource.verify(intent, result);
            JSONObject reply = result.getJSONObject("reply"), addresses = new JSONObject();
            State state = state(watch);
            for (Restaurant option : state.meal().restaurants()) {
                try {
                    addresses.put(
                            option.id(),
                            DiningPollReceiptTarget.candidateAddress(
                                    state.meal().sourceThreadId(),
                                    option.name(),
                                    intent.getJSONObject("sourceReply"),
                                    reply));
                } catch (Exception missing) {
                    // A missing branch address cannot authorize an automatic checkout for that
                    // candidate.
                }
            }
            watch.put("bookingAddresses", addresses);
            JSONObject card = reply.getJSONObject("card").getJSONObject("request");
            Instant now = Instant.now();
            DiningPollSchedule schedule =
                    DiningPollSchedule.prefill(card.optString("summary"), now);
            if (schedule.complete() && addresses.length() == state.meal().restaurants().size()) {
                watch.put("bookingSchedule", schedule.fields());
                watch.put(
                        "state",
                        DiningPollBookingCodec.state(
                                withSchedule(state, schedule.when(), schedule.people(), now)));
            }
        } catch (Exception unavailable) {
            android.util.Log.w("TakuDining", "Optional booking details unavailable");
        }
    }

    static void apply(Context context, JSONObject watch, Change change) throws Exception {
        saveChange(context, watch, change);
        DiningBookingContinuation.drain(context, watch);
    }

    private static void saveChange(Context context, JSONObject watch, Change change) throws Exception {
        JSONArray outbox = watch.getJSONArray("outbox");
        for (Effect effect : change.effects()) {
            outbox.put(
                    new JSONObject()
                            .put("key", effect.key())
                            .put("kind", effect.kind().name())
                            .put("decisionKey", effect.decisionKey())
                            .put("done", false));
        }
        watch.put("state", DiningPollBookingCodec.state(change.state()));
        save(context, watch);
    }

    static synchronized JSONObject recordReceipt(
            Context context, JSONObject original, State expected, DiningPollUi.VerifiedReceipt read,
            JSONObject binding) throws Exception {
        JSONObject current = require(context, original.getString("id"));
        State state = state(current);
        if (!current.optBoolean("active", true)
                || !Objects.equals(state.booking(), expected.booking())
                || !checkoutToken(current).equals(checkoutToken(original))
                || !current.optString("sendIntentId").equals(original.optString("sendIntentId"))
                || !current.optString("bookingAddress").equals(original.optString("bookingAddress"))
                || !Set.of(Phase.WORKING, Phase.UNKNOWN, Phase.CONFIRMED).contains(state.phase()))
            throw new IOException("BOOKING_RECEIPT_TARGET_CHANGED");
        Change change = confirmed(state, read.receipt(), Instant.now());
        if (state.phase() == Phase.CONFIRMED) return current;
        current.put("restaurantAddress", read.address())
                .put("existingCardId", read.existingCardId())
                .put("openTableReceiptBinding", binding);
        saveChange(context, current, change);
        return current;
    }

    static void revoke(Context context, JSONObject watch) throws Exception {
        State state = state(watch);
        if (state.phase() != Phase.OFFERED) return;
        State next =
                new State(
                        state.meal(),
                        Phase.WATCHING,
                        state.votes(),
                        null,
                        null,
                        null,
                        state.offerSequence(),
                        state.declined(),
                        null,
                        false,
                        null,
                        false,
                        false);
        watch.put("state", DiningPollBookingCodec.state(next));
        save(context, watch);
    }

    private static JSONObject snapshot(Context context) throws Exception {
        JSONObject watches = ledger(context);
        for (Iterator<String> ids = watches.keys(); ids.hasNext();) {
            JSONObject watch = watches.optJSONObject(ids.next());
            if (watch != null) {
                discardInactiveRecovery(watch);
                watch.remove(DiningBookingRecovery.NOTICE);
            }
        }
        JSONObject result =
                new JSONObject()
                        .put("capabilities", DiningCapabilities.snapshot())
                        .put("schema", "taku.dining-poll-booking/1")
                        .put("watches", watches)
                        .put("observing", owner != null)
                        .put("visibleKey", DiningPollIsland.visibleKey(context))
                        .put("error", prefs(context).getString("error", ""))
                        .put("presentationHost", "systemui-island")
                        .put("separateWindow", false);
        ActivityManager.RunningTaskInfo visible = DiningPollUi.visible(context);
        if (visible != null && visible.topActivity != null) {
            result.put(
                    "visibleSource",
                    new JSONObject()
                            .put("package", visible.topActivity.getPackageName())
                            .put("activity", visible.topActivity.getClassName())
                            .put("displayId", DiningPollUi.display(visible))
                            .put("taskId", visible.taskId));
        }
        return result;
    }
}
