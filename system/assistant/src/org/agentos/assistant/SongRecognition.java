// SPDX-License-Identifier: Apache-2.0
package org.agentos.assistant;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Arrays;
import java.util.Set;
import java.util.UUID;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

/** One owner-bound, expiring request. Binder never waits for a user, microphone or network. */
final class SongRecognition {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final long REQUEST_MS = 85_000;
    private static final long SELECTED_FILE_MS = 60_000;
    private static final long RESULT_MS = 15_000;
    private static SongRecognition active;
    // An unacknowledged start is inert: no Activity, recorder or exclusive slot.
    private static final Map<String, SongRecognition> prepared = new LinkedHashMap<>();
    private final String id = UUID.randomUUID().toString();
    private long expires = SystemClock.elapsedRealtime() + 15_000;
    private SongGateway gateway;
    private final int caller;
    private final String owner;
    final boolean ambient;
    final int seconds;
    final SongAttachment attachment;
    // All state transitions, including cancellation and publication, hold the class lock.
    enum Phase { CONSENT, WAITING_FOR_INPUT, READY, CHECKING, ACQUIRING_AUDIO, LOOKUP }
    private Phase phase = Phase.CONSENT;
    private Uri document;
    private long resultExpires;
    private final Runnable timeout = this::expireIfDue;
    private Runnable closeUi, updateUi;
    private Thread worker;
    private JSONObject result;
    // Only the visible consent card can opt this request in. The caller cannot request persistence.
    volatile java.util.function.BiPredicate<Context, JSONObject> saveMatch;

    private SongRecognition(int caller, String owner, JSONObject input) throws SongFailure {
        this.caller = caller;
        this.owner = owner;
        for (java.util.Iterator<String> keys = input.keys(); keys.hasNext(); )
            if (!Set.of("source", "duration_seconds", "attachmentTicket").contains(keys.next())) throw invalid();
        Object source = input.opt("source");
        ambient = "ambient".equals(source);
        if (!ambient && !"audio_file".equals(source)) throw invalid();
        Object duration = input.has("duration_seconds") ? input.opt("duration_seconds") : 8;
        if (!(duration instanceof Integer) || (Integer)duration < 5 || (Integer)duration > 10)
            throw new SongFailure("validate", "SONG_INVALID_DURATION");
        seconds = (Integer)duration;
        if (ambient && input.has("attachmentTicket")) throw invalid();
        attachment = input.has("attachmentTicket")
                ? SongAttachment.resolve(input.optString("attachmentTicket"), id) : null;
    }

    static JSONObject call(Context context, int uid, String method, String arg) {
        try {
            if (arg != null && (arg.length() > 1024 || arg.indexOf(0) >= 0)) throw invalid();
            JSONTokener parser = new JSONTokener(arg == null || arg.isEmpty() ? "{}" : arg);
            JSONObject input = new JSONObject(parser);
            if (parser.nextClean() != 0) throw invalid();
            if ("song/capabilities".equals(method) && input.length() == 0) {
                return ok().put("version", 2).put("provider", "shazam_core")
                        .put("signedIn", SongGateway.owner(context) != null)
                        .put("microphonePermission", context.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                                == PackageManager.PERMISSION_GRANTED);
            }
            if ("song/start".equals(method)) {
                SongRecognition job = new SongRecognition(uid, SongGateway.owner(context), input);
                if (job.owner == null) throw new SongFailure("auth", "SONG_SIGN_IN_REQUIRED");
                return job.prepare();
            }
            if (input.length() != 1 || !(input.opt("requestId") instanceof String)) throw invalid();
            String request = input.getString("requestId");
            if ("song/present".equals(method)) return present(context, uid, request);
            return poll(context, uid, method, request);
        } catch (SongFailure failure) {
            return error(failure.stage, failure.code);
        } catch (JSONException invalid) {
            return error("validate", "SONG_INVALID_ARGUMENT");
        }
    }

    private JSONObject prepare() throws SongFailure, JSONException {
        synchronized (SongRecognition.class) {
            if (active != null) active.expireIfDue();
            if (active != null) throw new SongFailure("start", "SONG_BUSY");
            prepared.values().removeIf(job -> SystemClock.elapsedRealtime() >= job.expires);
            if (prepared.size() >= 16) prepared.remove(prepared.keySet().iterator().next());
            prepared.put(id, this);
            return ok().put("requestId", id).put("state", "prepared");
        }
    }

    private static JSONObject present(Context context, int uid, String request) throws SongFailure, JSONException {
        SongRecognition job;
        synchronized (SongRecognition.class) {
            job = prepared.get(request);
            if (job == null || uid != job.caller) throw new SongFailure("request", "SONG_REQUEST_NOT_FOUND");
        }
        // Check the live message outside the lock. Cancellation can win even during this IPC.
        try {
            if (job.attachment != null) job.attachment.check();
            if (!job.owner.equals(SongGateway.owner(context))) throw new SongFailure("auth", "SONG_SIGN_IN_REQUIRED");
        } catch (SongFailure rejected) {
            synchronized (SongRecognition.class) { prepared.remove(request, job); }
            throw rejected;
        }
        synchronized (SongRecognition.class) {
            if (!prepared.remove(request, job) || SystemClock.elapsedRealtime() >= job.expires)
                throw new SongFailure("request", "SONG_REQUEST_NOT_FOUND");
            if (active != null) active.expireIfDue();
            if (active != null) throw new SongFailure("start", "SONG_BUSY");
            active = job;
            job.arm(REQUEST_MS);
        }
        try {
            context.startActivity(new Intent(context, SongRecognitionActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK).putExtra("requestId", request));
            return ok().put("state", "pending");
        } catch (RuntimeException failed) {
            job.discard();
            throw new SongFailure("start", "SONG_UI_UNAVAILABLE");
        }
    }

    private static JSONObject poll(Context context, int uid, String method, String id) throws SongFailure, JSONException {
        SongRecognition job;
        JSONObject observed;
        synchronized (SongRecognition.class) {
            SongRecognition staged = prepared.get(id);
            if (staged != null && uid == staged.caller && "song/cancel".equals(method)) {
                prepared.remove(id);
                return ok().put("state", "cancelled");
            }
            job = active;
            if (job == null || uid != job.caller || !job.id.equals(id))
                throw new SongFailure("request", "SONG_REQUEST_NOT_FOUND");
            if ("song/cancel".equals(method)) {
                job.discard();
                return ok().put("state", "cancelled");
            }
            if (!"song/result".equals(method)) throw invalid();
            job.expireIfDue();
            if (active != job) throw new SongFailure("request", "SONG_REQUEST_NOT_FOUND");
            observed = job.result;
        }

        // Check ownership after observing the result, without blocking cancellation or a competing
        // reader on account storage. A later publication needs its own fresh owner check.
        String signedIn = SongGateway.owner(context);
        synchronized (SongRecognition.class) {
            job.expireIfDue();
            if (active != job) throw new SongFailure("request", "SONG_REQUEST_NOT_FOUND");
            if (!job.owner.equals(signedIn)) {
                job.discard();
                throw new SongFailure("auth", "SONG_SIGN_IN_REQUIRED");
            }
            if (observed == null) return ok().put("state", "pending");
            job.discard();
        }
        // Only the winning owner-checked reader may save. Never hold the request lock across providers.
        var save = job.saveMatch;
        if (save != null && observed.optBoolean("matched")) {
            boolean saved = false;
            try { saved = save.test(context, observed); }
            catch (RuntimeException unavailable) { /* Keep the original identification result. */ }
            observed.put("savedToNotebook",saved);
        }
        return observed;
    }

    static SongRecognition attach(Context context, String id, Runnable close, Runnable update) {
        String signedIn = SongGateway.owner(context);
        synchronized (SongRecognition.class) {
            if (active != null) active.expireIfDue();
            if (active == null || !active.id.equals(id) || active.closeUi != null || active.result != null) return null;
            if (!active.owner.equals(signedIn)) {
                active.discard();
                return null;
            }
            active.closeUi = close;
            active.updateUi = update;
            return active;
        }
    }

    void uiStopped(Runnable close) {
        synchronized (SongRecognition.class) {
            if (closeUi == close && ambient && (phase == Phase.CHECKING || phase == Phase.ACQUIRING_AUDIO))
                fail("request", "SONG_CANCELLED");
        }
    }

    void detach(Runnable close, boolean changingConfigurations) {
        synchronized (SongRecognition.class) {
            if (closeUi != close) return;
            closeUi = null;
            updateUi = null;
            if (!changingConfigurations && phase != Phase.LOOKUP) fail("request", "SONG_CANCELLED");
        }
    }

    Phase phase() {
        synchronized (SongRecognition.class) { return phase; }
    }

    private void postUiUpdate() {
        MAIN.post(() -> {
            Runnable update;
            synchronized (SongRecognition.class) { update = updateUi; }
            if (update != null) update.run();
        });
    }

    private boolean usesPicker() { return !ambient && attachment == null; }

    // Only present() and a single successful picker result may start a clock.
    private void arm(long ms) {
        MAIN.removeCallbacks(timeout);
        expires = SystemClock.elapsedRealtime() + ms;
        MAIN.postDelayed(timeout, ms);
    }

    private JSONObject timeoutError() {
        if (usesPicker() && document == null) return error("picker", "SONG_PICKER_TIMEOUT");
        if (phase == Phase.LOOKUP) return error("gateway", "SONG_LOOKUP_TIMEOUT");
        return error("request", "SONG_REQUEST_TIMEOUT");
    }

    private void expireIfDue() {
        synchronized (SongRecognition.class) {
            if (this != active) return;
            long now = SystemClock.elapsedRealtime();
            // A callback from the selection phase may already be queued when the file arrives.
            if (result != null) {
                if (now >= resultExpires) discard();
            } else if (now >= expires) {
                finish(timeoutError());
            }
        }
    }

    boolean waitForInput() {
        synchronized (SongRecognition.class) {
            expireIfDue();
            if (this != active || result != null || phase != Phase.CONSENT) return false;
            phase = Phase.WAITING_FOR_INPUT;
            return true;
        }
    }

    void approve(Uri selected) {
        synchronized (SongRecognition.class) {
            expireIfDue();
            if (this != active || result != null
                    || (phase != Phase.CONSENT && phase != Phase.WAITING_FOR_INPUT)) return;
            if (usesPicker()) {
                if (phase != Phase.WAITING_FOR_INPUT || selected == null) return;
                document = selected;
                arm(SELECTED_FILE_MS);
            }
            phase = Phase.READY;
        }
    }

    void begin(Context context) {
        synchronized (SongRecognition.class) {
            expireIfDue();
            if (this != active || result != null || phase != Phase.READY) return;
            phase = Phase.CHECKING;
            postUiUpdate();
            worker = new Thread(() -> run(context), "song-identification");
            worker.start();
        }
    }

    private void checkActive(Context context) throws SongFailure {
        if (attachment != null) attachment.check();
        if (ComposerState.userError(context, caller) != null || !owner.equals(SongGateway.owner(context)))
            throw new SongFailure("auth", "SONG_SIGN_IN_REQUIRED");
        // Framework and SDK calls may consume an interrupt. A cancelled job cannot resume.
        synchronized (SongRecognition.class) {
            if (this != active || result != null || Thread.currentThread().isInterrupted()
                    || SystemClock.elapsedRealtime() >= expires)
                throw new SongFailure("request", "SONG_CANCELLED");
        }
    }

    private void run(Context context) {
        try {
            checkActive(context);
            synchronized (SongRecognition.class) {
                if (this != active || result != null) return;
                gateway = new SongGateway(context, owner, () -> checkActive(context));
            }
            gateway.preflight();
            checkActive(context);
            synchronized (SongRecognition.class) {
                if (this != active || result != null) return;
                phase = Phase.ACQUIRING_AUDIO;
                postUiUpdate();
            }
            short[] pcm = ambient ? SongMicCaptureService.capture(context, seconds)
                    : attachment == null ? SongAudioDecoder.decode(context, document, seconds)
                    : SongAudioDecoder.decodeAttachment(context, attachment::copyVerified, seconds);
            JSONObject answer;
            try {
                checkActive(context);
                synchronized (SongRecognition.class) {
                    expireIfDue();
                    if (this != active || result != null) return;
                    phase = Phase.LOOKUP;
                    postUiUpdate();
                }
                answer = gateway.identify(pcm);
            } finally {
                Arrays.fill(pcm, (short) 0);
            }
            checkActive(context);
            finish(answer);
        } catch (SongFailure failure) {
            fail(failure.stage, failure.code);
        } catch (RuntimeException failed) {
            fail("request", "SONG_INTERNAL_ERROR");
        }
    }

    void fail(String stage, String code) { finish(error(stage, code)); }

    private void finish(JSONObject answer) {
        synchronized (SongRecognition.class) {
            if (this != active || result != null) return;
            // A blocked looper or a consumed interrupt must not publish a late success.
            long now = SystemClock.elapsedRealtime();
            result = now >= expires ? timeoutError() : answer;
            resultExpires = now + RESULT_MS;
            stop();
            MAIN.removeCallbacks(timeout);
            MAIN.postDelayed(timeout, RESULT_MS);
        }
    }

    private void discard() {
        synchronized (SongRecognition.class) {
            if (this != active) return;
            active = null;
            result = null;
            MAIN.removeCallbacks(timeout);
            stop();
        }
    }

    private void stop() {
        if (gateway != null) gateway.cancel();
        if (worker != null && worker != Thread.currentThread()) worker.interrupt();
        if (closeUi != null) MAIN.post(closeUi);
        closeUi = null;
        updateUi = null;
        worker = null;
    }

    private static SongFailure invalid() { return new SongFailure("validate", "SONG_INVALID_ARGUMENT"); }

    private static JSONObject ok() throws JSONException { return new JSONObject().put("ok", true); }

    private static JSONObject error(String stage, String code) {
        try { return new JSONObject().put("ok", false).put("stage", stage).put("code", code); }
        catch (JSONException impossible) { throw new AssertionError(impossible); }
    }
}
