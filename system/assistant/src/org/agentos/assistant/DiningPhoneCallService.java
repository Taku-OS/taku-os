package org.agentos.assistant;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.telecom.Call;
import android.telecom.CallAudioState;
import android.telecom.DisconnectCause;
import android.telecom.InCallService;
import android.telecom.PhoneAccount;
import android.telecom.PhoneAccountHandle;
import android.telecom.TelecomManager;
import android.telephony.PhoneNumberUtils;
import android.telephony.TelephonyManager;
import java.io.IOException;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.json.JSONObject;

/** Owns the single outgoing Telecom call placed for a dining attempt. */
public final class DiningPhoneCallService extends InCallService {
    private static final String CONTROL = "android.permission.CONTROL_INCALL_EXPERIENCE";
    private static final String MARKER = "org.agentos.assistant.extra.DINING_CALL_NONCE";
    private static final long RING_TIMEOUT_MS = 40_000;
    private static final long CONVERSATION_TIMEOUT_MS = 150_000;
    private static final long MUTE_TIMEOUT_MS = 3000;
    private static final long REPORT_SETTLE_MS = 1500;
    private static final long DISCONNECT_TIMEOUT_MS = 5000;
    private static final long RECOVERY_LEASE_MS = 10 * 60_000;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final AtomicReference<Attempt> CURRENT = new AtomicReference<>();

    record Result(String status, String code, JSONObject report, String remoteTranscript) {}
    private record DialTarget(TelecomManager telecom, PhoneAccountHandle account, String region) {}

    static void checkAvailable(Context context, String number) throws IOException, InterruptedException {
        if (CURRENT.get() != null) throw new IOException("DINING_PHONE_CALL_BUSY");
        dialTarget(context, number);
        DiningPhoneAudio.checkAvailable(context);
    }

    static boolean active(String attempt) {
        Attempt current = CURRENT.get();
        return current != null && current.id.equals(attempt);
    }

    static boolean audioAllowed(String attempt) {
        Attempt current = CURRENT.get();
        if (current == null || !current.id.equals(attempt) || !current.audioAuthorized) return false;
        if (Looper.myLooper() == Looper.getMainLooper()) return current.canCapture();
        FutureTask<Boolean> check = new FutureTask<>(current::canCapture);
        MAIN.post(check);
        try {
            return check.get(800, TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception unavailable) {
            return false;
        } finally {
            check.cancel(false);
        }
    }

    static void place(Context context, String attempt, String number, String instructions,
            BooleanSupplier authorized, Consumer<Result> completion) {
        Attempt next = new Attempt(context.getApplicationContext(), attempt, number, instructions, authorized, completion);
        if (!CURRENT.compareAndSet(null, next)) {
            MAIN.post(() -> completion.accept(new Result("failed", "DINING_PHONE_CALL_BUSY", null, "")));
            return;
        }
        MAIN.post(() -> DiningPhoneAudio.probe(next.context, reason -> {
            if (CURRENT.get() != next) return;
            if (reason.isEmpty()) next.dial();
            else next.complete(new Result("failed", reason, null, ""));
        }));
    }

    private static DialTarget dialTarget(Context context, String number) throws IOException {
        if (number == null || !number.matches("\\+[1-9][0-9]{7,14}")) {
            throw new IOException("DINING_PHONE_NUMBER_INVALID");
        }
        if (context.checkSelfPermission(android.Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED
                || context.checkSelfPermission(android.Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED
                || context.checkSelfPermission(CONTROL) != PackageManager.PERMISSION_GRANTED) {
            throw new IOException("DINING_PHONE_TELECOM_PERMISSION_REQUIRED");
        }
        try {
            TelecomManager telecom = context.getSystemService(TelecomManager.class);
            TelephonyManager telephony = context.getSystemService(TelephonyManager.class);
            if (telecom == null || telephony == null) throw new IOException("DINING_PHONE_TELECOM_UNAVAILABLE");
            if (telephony.isEmergencyNumber(number)) throw new IOException("DINING_PHONE_EMERGENCY_NUMBER");
            if (telecom.isInCall()) throw new IOException("DINING_PHONE_CALL_BUSY");
            PhoneAccountHandle account = telecom.getDefaultOutgoingPhoneAccount(PhoneAccount.SCHEME_TEL);
            if (account == null || !telecom.getCallCapablePhoneAccounts().contains(account)) {
                throw new IOException("DINING_PHONE_ACCOUNT_UNAVAILABLE");
            }
            TelephonyManager selected = telephony.createForPhoneAccountHandle(account);
            if (selected == null) throw new IOException("DINING_PHONE_CELLULAR_ACCOUNT_REQUIRED");
            String region = selected.getNetworkCountryIso();
            if (region == null || region.isBlank()) region = selected.getSimCountryIso();
            return new DialTarget(telecom, account, region == null ? "" : region.toUpperCase(Locale.ROOT));
        } catch (SecurityException denied) {
            throw new IOException("DINING_PHONE_TELECOM_PERMISSION_REQUIRED");
        } catch (RuntimeException unavailable) {
            throw new IOException("DINING_PHONE_TELECOM_UNAVAILABLE");
        }
    }

    @Override public void onCallAdded(Call call) {
        Attempt attempt = CURRENT.get();
        if (attempt != null && attempt.dialed && attempt.marked(call) && attempt.call == null) {
            attempt.service = this;
            attempt.call = call;
            call.registerCallback(attempt.observer, MAIN);
            attempt.observe();
            return;
        }
        if (attempt != null && attempt.dialed && attempt.call != call && live(call)) {
            attempt.conflict = true;
            if (attempt.call != null) attempt.observe();
        }
        if ((attempt == null || !attempt.marked(call)) && live(call) && recoverable(this, call)) {
            try {
                call.disconnect();
            } catch (RuntimeException ignored) {
                // Telecom remains the source of truth for a call ended by another process.
            }
        }
    }

    @Override public void onCallRemoved(Call call) {
        Attempt attempt = CURRENT.get();
        if (attempt != null && attempt.call == call) attempt.ended();
        else if (recoverable(this, call)) forget(this, marker(call));
    }

    @Override public void onCallAudioStateChanged(CallAudioState state) {
        if (state != null) onMuteStateChanged(state.isMuted());
    }

    @Override public void onMuteStateChanged(boolean muted) {
        Attempt attempt = CURRENT.get();
        if (attempt != null && attempt.service == this) attempt.observeMute(muted);
    }

    @Override public void onDestroy() {
        Attempt attempt = CURRENT.get();
        if (attempt != null && attempt.service == this) {
            attempt.stop("unknown", "DINING_PHONE_TELECOM_SERVICE_ENDED");
        }
        super.onDestroy();
    }

    private static boolean live(Call call) {
        return call.getDetails().getState() != Call.STATE_DISCONNECTED;
    }

    private static String marker(Call call) {
        Call.Details details = call.getDetails();
        Bundle extras = details.getIntentExtras();
        if (extras == null || details.getCallDirection() != Call.Details.DIRECTION_OUTGOING) return "";
        return extras.getString(MARKER, "");
    }

    private static boolean matchesTarget(Call call, String number, String region) {
        Call.Details details = call.getDetails();
        Uri handle = details.getHandle();
        if (details.getGatewayInfo() != null || handle == null || !PhoneAccount.SCHEME_TEL.equals(handle.getScheme())
                || call.getParent() != null || !call.getChildren().isEmpty()) return false;
        String raw = handle.getSchemeSpecificPart();
        if (raw == null || !raw.matches("[+0-9(). -]{7,40}")) return false;
        String normalized = PhoneNumberUtils.normalizeNumber(raw);
        return number.equals(normalized) || !region.isEmpty()
                && number.equals(PhoneNumberUtils.formatNumberToE164(normalized, region));
    }

    private static SharedPreferences leases(Context context) {
        return context.getSharedPreferences("dining-call-cleanup", Context.MODE_PRIVATE);
    }

    private static String accountKey(PhoneAccountHandle account) {
        return DiningPollBookingFlow.key("call-account", account.getComponentName().flattenToString(),
                account.getId(), account.getUserHandle().toString());
    }

    private static boolean freshLease(JSONObject lease, long now) {
        long since = lease.optLong("started", -1);
        return since >= 0 && now >= since && now - since <= RECOVERY_LEASE_MS;
    }

    private static void forget(Context context, String nonce) {
        leases(context).edit().remove(nonce).apply();
    }

    /** A process restart can end the old marked call, without reconnecting its audio. */
    private static boolean recoverable(Context context, Call call) {
        String nonce = marker(call);
        PhoneAccountHandle account = call.getDetails().getAccountHandle();
        if (account == null || !nonce.matches("[a-f0-9-]{36}")) return false;
        try {
            String stored = leases(context).getString(nonce, null);
            if (stored == null) return false;
            JSONObject lease = new JSONObject(stored);
            return freshLease(lease, SystemClock.elapsedRealtime())
                    && accountKey(account).equals(lease.getString("account"))
                    && matchesTarget(call, lease.getString("number"), lease.getString("region"));
        } catch (Exception unavailable) {
            return false;
        }
    }

    private static final class Attempt {
        final Context context;
        final String id;
        final String number;
        final String instructions;
        final BooleanSupplier authorized;
        final Consumer<Result> completion;
        final String nonce = UUID.randomUUID().toString();
        volatile boolean audioAuthorized;
        DialTarget target;
        DiningPhoneCallService service;
        Call call;
        DiningPhoneAudio audio;
        boolean dialed;
        boolean matched;
        boolean connected;
        boolean conflict;
        boolean muteRequested;
        boolean stopping;
        String remoteTranscript = "";
        JSONObject report;
        Result result;

        final Runnable ringDeadline = () -> {
            if (matched) stop("no_answer", "DINING_PHONE_RING_TIMEOUT");
            else stop("unknown", "DINING_PHONE_TELECOM_RECEIPT_MISSING");
        };
        final Runnable conversationDeadline = () -> stop("unknown", "DINING_PHONE_CONVERSATION_TIMEOUT");
        final Runnable muteDeadline = () -> stop("unknown", "DINING_PHONE_MIC_MUTE_UNCONFIRMED");
        final Runnable reportDeadline = this::reported;
        final Runnable disconnectDeadline = () -> complete(
                new Result("unknown", "DINING_PHONE_DISCONNECT_UNCONFIRMED", null, remoteTranscript));
        final Call.Callback observer = new Call.Callback() {
            @Override public void onDetailsChanged(Call changed, Call.Details details) { observe(); }
            @Override public void onStateChanged(Call changed, int state) { observe(); }
            @Override public void onParentChanged(Call changed, Call parent) { observe(); }
            @Override public void onChildrenChanged(Call changed, java.util.List<Call> children) { observe(); }
            @Override public void onCallDestroyed(Call changed) { ended(); }
        };

        Attempt(Context context, String id, String number, String instructions, BooleanSupplier authorized,
                Consumer<Result> completion) {
            this.context = context;
            this.id = id;
            this.number = number;
            this.instructions = instructions;
            this.authorized = authorized;
            this.completion = completion;
        }

        void dial() {
            try {
                target = dialTarget(context, number);
            } catch (IOException unavailable) {
                complete(new Result("failed", unavailable.getMessage(), null, ""));
                return;
            }
            Bundle marker = new Bundle();
            marker.putString(MARKER, nonce);
            Bundle extras = new Bundle();
            extras.putBundle(TelecomManager.EXTRA_OUTGOING_CALL_EXTRAS, marker);
            extras.putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, target.account());
            if (!persistLease()) {
                complete(new Result("failed", "DINING_PHONE_CLEANUP_LEASE_SAVE_FAILED", null, ""));
                return;
            }
            if (!permitted()) {
                complete(new Result("failed", "DINING_PHONE_CANCELLED", null, ""));
                return;
            }
            dialed = true;
            try {
                target.telecom().placeCall(Uri.fromParts(PhoneAccount.SCHEME_TEL, number, null), extras);
                MAIN.postDelayed(ringDeadline, RING_TIMEOUT_MS);
            } catch (SecurityException denied) {
                stop("failed", "DINING_PHONE_TELECOM_PERMISSION_REQUIRED");
            } catch (RuntimeException uncertain) {
                // Telecom may have received the operation. Observe before releasing the lease.
                conflict = true;
                MAIN.postDelayed(ringDeadline, RING_TIMEOUT_MS);
            }
        }

        boolean permitted() {
            try {
                return authorized.getAsBoolean();
            } catch (RuntimeException denied) {
                return false;
            }
        }

        boolean persistLease() {
            SharedPreferences stored = leases(context);
            SharedPreferences.Editor edit = stored.edit();
            try {
                long now = SystemClock.elapsedRealtime();
                for (Map.Entry<String, ?> entry : stored.getAll().entrySet()) {
                    if (!(entry.getValue() instanceof String value) || !freshLease(new JSONObject(value), now)) {
                        edit.remove(entry.getKey());
                    }
                }
                JSONObject lease = new JSONObject().put("started", now).put("account", accountKey(target.account()))
                        .put("number", number).put("region", target.region());
                return edit.putString(nonce, lease.toString()).commit();
            } catch (Exception unavailable) {
                return false;
            }
        }

        boolean marked(Call candidate) { return nonce.equals(marker(candidate)); }

        boolean exact(Call candidate) {
            return marked(candidate) && target.account().equals(candidate.getDetails().getAccountHandle())
                    && matchesTarget(candidate, number, target.region());
        }

        void observe() {
            if (CURRENT.get() != this || call == null) return;
            int state = call.getDetails().getState();
            if (state == Call.STATE_DISCONNECTED) {
                ended();
                return;
            }
            if (stopping) return;
            if (!permitted()) {
                stop("unknown", "DINING_PHONE_CANCELLED");
                return;
            }
            if (!exact(call)) {
                if (matched || state == Call.STATE_ACTIVE) stop("unknown", "DINING_PHONE_CALL_TARGET_CHANGED");
                return;
            }
            matched = true;
            if (conflict || service.getCalls().stream().anyMatch(other -> other != call && live(other))) {
                stop("unknown", "DINING_PHONE_CALL_CONFLICT");
                return;
            }
            if (connected && state != Call.STATE_ACTIVE) {
                stop("unknown", "DINING_PHONE_CALL_NO_LONGER_ACTIVE");
                return;
            }
            if (!muteRequested) {
                muteRequested = true;
                try {
                    service.setMuted(true);
                } catch (RuntimeException unavailable) {
                    stop("unknown", "DINING_PHONE_MIC_MUTE_UNCONFIRMED");
                    return;
                }
            }
            if (state == Call.STATE_ACTIVE && !connected) {
                connected = true;
                MAIN.removeCallbacks(ringDeadline);
                MAIN.postDelayed(conversationDeadline, CONVERSATION_TIMEOUT_MS);
                MAIN.postDelayed(muteDeadline, MUTE_TIMEOUT_MS);
                CallAudioState audioState = service.getCallAudioState();
                if (audioState != null) observeMute(audioState.isMuted());
            }
        }

        void observeMute(boolean muted) {
            if (!connected || stopping || call.getDetails().getState() != Call.STATE_ACTIVE || !exact(call)) return;
            if (muted && audio == null) startAudio();
            else if (!muted && audio != null) stop("unknown", "DINING_PHONE_MIC_UNMUTED");
        }

        boolean canCapture() {
            if (CURRENT.get() != this || !audioAuthorized || conflict || call == null
                    || call.getDetails().getState() != Call.STATE_ACTIVE || !exact(call)) return false;
            if (permitted()) return true;
            stop("unknown", "DINING_PHONE_CANCELLED");
            return false;
        }

        void startAudio() {
            MAIN.removeCallbacks(muteDeadline);
            audioAuthorized = true;
            audio = new DiningPhoneAudio(context, id, instructions, new DiningPhoneAudio.Listener() {
                @Override public void transcript(String words) { remoteTranscript = words; }
                @Override public void report(JSONObject evidence) {
                    if (report != null || stopping) return;
                    report = evidence;
                    MAIN.postDelayed(reportDeadline, REPORT_SETTLE_MS);
                }
                @Override public void failed(String code) {
                    if (report == null) stop("unknown", code);
                    else if (audioAuthorized) reported();
                }
            });
            audio.start();
        }

        void reported() {
            stop(reportedResult());
        }

        Result reportedResult() {
            if (report == null || call == null || !exact(call) || conflict) {
                return new Result("unknown", "DINING_PHONE_CALL_TARGET_CHANGED", null, remoteTranscript);
            }
            String status = report.optString("status");
            if (Set.of("confirmed", "unavailable", "unknown").contains(status)) {
                return new Result(status, "", report, remoteTranscript);
            }
            return new Result("unknown", "DINING_PHONE_AUDIO_REPORT_INVALID", null, remoteTranscript);
        }

        void ended() {
            if (CURRENT.get() != this) return;
            if (result != null) complete(result);
            else if (report != null && connected) complete(reportedResult());
            else if (connected || !matched) complete(new Result("unknown", "DINING_PHONE_CALL_ENDED_UNVERIFIED", null, remoteTranscript));
            else {
                DisconnectCause cause = call.getDetails().getDisconnectCause();
                int reason = cause == null ? DisconnectCause.UNKNOWN : cause.getCode();
                if (reason == DisconnectCause.BUSY) complete(new Result("failed", "DINING_PHONE_LINE_BUSY", null, ""));
                else if (reason == DisconnectCause.ERROR || reason == DisconnectCause.RESTRICTED)
                    complete(new Result("failed", "DINING_PHONE_NETWORK_ERROR", null, ""));
                else complete(new Result("no_answer", "DINING_PHONE_CALL_NOT_ANSWERED", null, ""));
            }
        }

        void stop(String status, String code) { stop(new Result(status, code, null, remoteTranscript)); }

        void stop(Result terminal) {
            if (CURRENT.get() != this || stopping) return;
            stopping = true;
            result = terminal;
            closeAudio();
            // Only this instance's marked outgoing Call may be disconnected.
            if (call == null || !live(call) || !marked(call)) {
                complete(terminal);
                return;
            }
            MAIN.postDelayed(disconnectDeadline, DISCONNECT_TIMEOUT_MS);
            try {
                call.disconnect();
            } catch (RuntimeException uncertain) {
                // The timeout reports inability to verify the disconnect.
            }
        }

        void closeAudio() {
            audioAuthorized = false;
            if (audio != null) {
                audio.close();
                audio = null;
            }
        }

        void complete(Result terminal) {
            if (CURRENT.get() != this) return;
            closeAudio();
            MAIN.removeCallbacks(ringDeadline);
            MAIN.removeCallbacks(conversationDeadline);
            MAIN.removeCallbacks(muteDeadline);
            MAIN.removeCallbacks(reportDeadline);
            MAIN.removeCallbacks(disconnectDeadline);
            if (call != null) call.unregisterCallback(observer);
            if (!dialed || "failed".equals(terminal.status()) || call != null && !live(call)) {
                forget(context, nonce);
            }
            try {
                completion.accept(terminal);
            } finally {
                CURRENT.compareAndSet(this, null);
            }
        }
    }
}
