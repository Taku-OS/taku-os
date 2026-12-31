// SPDX-License-Identifier: Apache-2.0
package org.agentos.assistant;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.SystemClock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Base64;
import org.json.JSONArray;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.FutureTask;
import java.util.concurrent.CyclicBarrier;
import static java.util.concurrent.TimeUnit.SECONDS;
import org.json.JSONObject;

/** Exercise production request ownership, expiry and handoff, with synthetic samples and no network or device. */
public class SongRequestTest {
    private static final Context HOST = new Context();
    private static final String INPUT = new JSONObject().put("source", "ambient").put("duration_seconds", 5).toString();
    private static final int UID = 2000;
    private static String request;
    private static int closed;
    private static final Runnable CLOSE_UI = () -> closed++;

    private static JSONObject call(int uid, String op, String arg) {
        return SongRecognition.call(HOST, uid, "song/" + op, arg);
    }

    private static void error(JSONObject answer, String code) {
        assert !answer.getBoolean("ok") && code.equals(answer.getString("code")) : answer;
    }

    private static SongRecognition start() { return start(INPUT); }

    private static SongRecognition start(String input) {
        SongGateway.worker = new CompletableFuture<>();
        JSONObject pending = call(UID, "start", input);
        String id = pending.getString("requestId");
        assert pending.getString("state").equals("prepared");
        request = new JSONObject().put("requestId", id).toString();
        assert call(UID, "present", request).getString("state").equals("pending") && id.equals(HOST.request);
        SongRecognition job = SongRecognition.attach(HOST, id, CLOSE_UI, () -> {});
        assert job != null && SongRecognition.attach(HOST, id, () -> {}, () -> {}) == null;
        return job;
    }

    private static void begin(SongRecognition job) {
        job.approve(null);
        job.begin(HOST);
    }

    private static void joinWorker() throws Exception {
        Thread worker = SongGateway.worker.get(2, SECONDS);
        worker.join(2_000);
        assert !worker.isAlive();
    }

    private static void invalid() {
        for (String key : new String[]{"audio_path", "path", "uri", "url", "attachmentId"}) {
            String arg = new JSONObject().put("source", "audio_file").put(key, "/private/audio.wav").toString();
            error(call(UID, "start", arg), "SONG_INVALID_ARGUMENT");
        }
        for (Object duration : new Object[]{4, 11, 5.5, "5", true}) {
            error(call(UID, "start", new JSONObject(INPUT).put("duration_seconds", duration).toString()),
                    "SONG_INVALID_DURATION");
        }
        error(call(UID, "start", INPUT + "{}"), "SONG_INVALID_ARGUMENT");
        JSONObject caps = call(UID, "capabilities", "{}");
        assert caps.getInt("version") == 2;
        assert "shazam_core".equals(caps.getString("provider")) && caps.getBoolean("signedIn");
        SongGateway.owner = null;
        error(call(UID, "start", INPUT), "SONG_SIGN_IN_REQUIRED");
        SongGateway.owner = "signed-in";
        assert HOST.starts == 0 && SongGateway.probes == 0;
    }

    private static void handshake() {
        String lost = call(UID, "start", INPUT).getString("requestId");
        String receipt = new JSONObject().put("requestId", lost).toString();
        assert SongRecognition.attach(HOST, lost, () -> {}, () -> {}) == null && HOST.starts == 0 && Handler.pending == null;
        error(call(UID + 1, "present", receipt), "SONG_REQUEST_NOT_FOUND");
        // A lost response is inert. No UI or busy lock, even if a late start races another request.
        String other = call(UID, "start", INPUT).getString("requestId");
        String otherId = new JSONObject().put("requestId", other).toString();
        assert call(UID, "cancel", otherId).getString("state").equals("cancelled");
        error(call(UID, "present", otherId), "SONG_REQUEST_NOT_FOUND");
        SystemClock.now += 15_001;
        error(call(UID, "present", receipt), "SONG_REQUEST_NOT_FOUND");
        assert HOST.starts == 0 && SongGateway.probes == 0;
    }

    private static void beforeCapture() throws Exception {
        SongRecognition job = start();
        Runnable stale = Handler.pending;
        assert call(UID, "cancel", request).getString("state").equals("cancelled");
        begin(job);
        error(call(UID, "result", request), "SONG_REQUEST_NOT_FOUND");
        assert closed == 1 && Handler.pending == null && SongGateway.probes == 0;

        start();
        stale.run();
        assert "pending".equals(call(UID, "result", request).getString("state"));
        Handler.fire(85_000);
        error(call(UID, "result", request), "SONG_REQUEST_TIMEOUT");
        assert Handler.pending == null;
        start();
        Handler.fire(85_000);
        Handler.fire(15_000);
        error(call(UID, "result", request), "SONG_REQUEST_NOT_FOUND");

        SongGateway.expired = true;
        job = start();
        begin(job);
        joinWorker();
        error(call(UID, "result", request), "SONG_SIGN_IN_REQUIRED");
        SongGateway.expired = false;

        job = start();
        SongGateway.switchOwner = true;
        begin(job);
        joinWorker();
        error(call(UID, "result", request), "SONG_SIGN_IN_REQUIRED");
        SongGateway.switchOwner = false;
        SongGateway.owner = "signed-in";

        job = start();
        SongGateway.pause = true;
        begin(job);
        SongGateway.worker.get(2, SECONDS);
        begin(job);
        error(call(UID, "start", INPUT), "SONG_BUSY");
        error(call(UID + 1, "cancel", request), "SONG_REQUEST_NOT_FOUND");
        assert call(UID, "cancel", request).getString("state").equals("cancelled");
        joinWorker();
        SongGateway.pause = false;
        assert SongGateway.probes == 3 && SongGateway.queries == 0 && SongMicCaptureService.captures == 0;
    }

    private static void complete() throws Exception {
        SongRecognition job = start();
        assert job.saveMatch == null;
        var saved = new java.util.concurrent.atomic.AtomicInteger();
        job.saveMatch = (context, result) -> saved.incrementAndGet() == 1;
        begin(job);
        joinWorker();
        assert SongMicCaptureService.captures == 1 && SongGateway.queries == 1;
        assert Arrays.equals(SongMicCaptureService.pcm, new short[2]);
        error(call(UID + 1, "result", request), "SONG_REQUEST_NOT_FOUND");
        error(call(UID, "result", new JSONObject().put("requestId", "unrelated").toString()), "SONG_REQUEST_NOT_FOUND");

        CyclicBarrier read = new CyclicBarrier(2);
        var first = new FutureTask<>(() -> { read.await(2, SECONDS); return call(UID, "result", request); });
        new Thread(first).start();
        read.await(2, SECONDS);
        JSONObject a = call(UID, "result", request), b = first.get(2, SECONDS);
        assert a.optBoolean("matched") ^ b.optBoolean("matched");
        assert saved.get() == 1 && (a.optBoolean("savedToNotebook") ^ b.optBoolean("savedToNotebook"));
        error(a.has("matched") ? b : a, "SONG_REQUEST_NOT_FOUND");
        error(call(UID, "result", request), "SONG_REQUEST_NOT_FOUND");
        assert SongRecognition.attach(HOST, HOST.request, () -> {}, () -> {}) == null && Handler.pending == null;
    }

    private static void file() throws Exception {
        String input = new JSONObject().put("source", "audio_file").put("duration_seconds", 10).toString();
        for (boolean unavailable : new boolean[]{true, false}) {
            int queries = SongGateway.queries;
            SongGateway.serviceUnavailable = unavailable;
            SongAudioDecoder.pcm = null;
            SongRecognition job = start(input);
            assert SongGateway.queries == queries && SongAudioDecoder.pcm == null;
            assert "pending".equals(call(UID, "result", request).getString("state"));
            Uri selection = new Uri();
            assert job.waitForInput();
            job.approve(selection);
            job.begin(HOST);
            job.begin(HOST);
            joinWorker();
            assert SongGateway.queries == queries + 1 && SongMicCaptureService.captures == 1;
            assert Arrays.equals(SongAudioDecoder.pcm, new short[2]);
            JSONObject result = call(UID, "result", request);
            if (unavailable) error(result, "SONG_SERVICE_UNAVAILABLE");
            else assert result.getBoolean("matched");
        }
    }

    private static void waitOrInterrupt(CountDownLatch release) {
        try { assert release.await(2, SECONDS); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
    }

    private static void lifecycle() throws Exception {
        int uploads = SongGateway.queries, captures = SongMicCaptureService.captures;
        CountDownLatch recording = new CountDownLatch(1), waiting = new CountDownLatch(1);
        SongMicCaptureService.duringCapture = () -> { recording.countDown(); waitOrInterrupt(waiting); };
        SongRecognition job = start();
        begin(job);
        assert recording.await(2, SECONDS) && job.phase() == SongRecognition.Phase.ACQUIRING_AUDIO;
        job.uiStopped(CLOSE_UI);
        job.detach(CLOSE_UI, false);
        joinWorker();
        error(call(UID, "result", request), "SONG_CANCELLED");
        captures++;
        assert SongGateway.queries == uploads && SongMicCaptureService.captures == captures;

        CountDownLatch rotating = new CountDownLatch(1), resume = new CountDownLatch(1);
        CountDownLatch submitted = new CountDownLatch(1), reply = new CountDownLatch(1);
        SongMicCaptureService.duringCapture = () -> { rotating.countDown(); waitOrInterrupt(resume); };
        SongGateway.afterUpload = () -> { submitted.countDown(); waitOrInterrupt(reply); };
        job = start();
        begin(job);
        assert rotating.await(2, SECONDS);
        job.detach(CLOSE_UI, true);
        Runnable rotatedClose = () -> {};
        assert SongRecognition.attach(HOST, HOST.request, rotatedClose, () -> {}) == job;
        job.begin(HOST);
        resume.countDown();
        assert submitted.await(2, SECONDS) && job.phase() == SongRecognition.Phase.LOOKUP;
        job.uiStopped(rotatedClose);
        job.detach(rotatedClose, false);
        assert call(UID, "result", request).getString("state").equals("pending");
        reply.countDown();
        joinWorker();
        assert call(UID, "result", request).getBoolean("matched");
        uploads++;
        assert SongGateway.queries == uploads && SongMicCaptureService.captures == captures + 1;
        SongMicCaptureService.duringCapture = null;
        SongGateway.afterUpload = null;

        job = start(new JSONObject().put("source", "audio_file").put("duration_seconds", 10).toString());
        assert job.waitForInput();
        job.uiStopped(CLOSE_UI);
        job.detach(CLOSE_UI, true);
        assert SongRecognition.attach(HOST, HOST.request, rotatedClose, () -> {}) == job;
        assert job.phase() == SongRecognition.Phase.WAITING_FOR_INPUT;
        job.approve(new Uri());
        job.detach(rotatedClose, true); // The picker returned before the window regained focus.
        assert SongRecognition.attach(HOST, HOST.request, CLOSE_UI, () -> {}) == job;
        assert job.phase() == SongRecognition.Phase.READY;
        job.begin(HOST);
        joinWorker();
        assert call(UID, "result", request).getBoolean("matched");
        assert SongGateway.queries == uploads + 1;
    }

    private static void resultExpiry() throws Exception {
        begin(start());
        joinWorker();
        SystemClock.now += 14_999;
        assert call(UID, "result", request).getBoolean("matched");

        begin(start());
        joinWorker();
        assert Handler.pending != null;
        SystemClock.now += 15_000;
        error(call(UID, "result", request), "SONG_REQUEST_NOT_FOUND");
        assert Handler.pending == null;

        begin(start());
        joinWorker();
        SystemClock.now += 15_000;
        String expired = request;
        start();
        error(call(UID, "result", expired), "SONG_REQUEST_NOT_FOUND");
        assert call(UID, "cancel", request).getString("state").equals("cancelled");

        begin(start());
        joinWorker();
        SongGateway.beforeOwner = () -> SystemClock.now += 15_000;
        error(call(UID, "result", request), "SONG_REQUEST_NOT_FOUND");
        SongGateway.beforeOwner = null;
        assert Handler.pending == null;
    }

    private static void pickerDeadlines() throws Exception {
        String input = new JSONObject().put("source", "audio_file").put("duration_seconds", 10).toString();
        int before = SongGateway.queries, probes = SongGateway.probes;
        SongRecognition job = start(input);
        Handler.fire(85_000);
        assert !job.waitForInput();
        JSONObject timeout = call(UID, "result", request);
        error(timeout, "SONG_PICKER_TIMEOUT");
        assert timeout.getString("stage").equals("picker");

        // A late result cannot beat a delayed main-looper timeout, even after sleep.
        job = start(input);
        SystemClock.now += 85_000;
        assert !job.waitForInput();
        job.begin(HOST);
        error(call(UID, "result", request), "SONG_PICKER_TIMEOUT");
        assert SongGateway.probes == probes && SongGateway.queries == before;

        // The callback removed on selection might already have been dequeued.
        job = start(input);
        Runnable stale = Handler.pending;
        SystemClock.now += 84_999;
        assert job.waitForInput();
        job.approve(new Uri());
        SystemClock.now += 10_000;
        stale.run();
        assert !job.waitForInput();
        assert "pending".equals(call(UID, "result", request).getString("state"));
        job.begin(HOST);
        joinWorker();
        assert call(UID, "result", request).getBoolean("matched");
        assert SongGateway.queries == before + 1;

        job = start(input);
        assert job.waitForInput();
        job.approve(new Uri());
        Handler.fire(60_000);
        job.begin(HOST);
        error(call(UID, "result", request), "SONG_REQUEST_TIMEOUT");
        assert SongGateway.probes == probes + 1;

        job = start(input);
        assert job.waitForInput();
        job.approve(new Uri());
        SongGateway.beforeUpload = () -> Handler.fire(60_000);
        job.begin(HOST);
        joinWorker();
        SongGateway.beforeUpload = null;
        timeout = call(UID, "result", request);
        error(timeout, "SONG_LOOKUP_TIMEOUT");
        assert timeout.getString("stage").equals("gateway");
        assert SongGateway.queries == before + 1 && Handler.pending == null;
    }

    private static void accountBoundary() throws Exception {
        for (String replacement : new String[] {null, "other-account"}) {
            String saved = SongGateway.owner;
            String inert = call(UID, "start", INPUT).getString("requestId");
            String receipt = new JSONObject().put("requestId", inert).toString();
            SongGateway.owner = replacement;
            error(call(UID, "present", receipt), "SONG_SIGN_IN_REQUIRED");
            SongGateway.owner = saved;
            error(call(UID, "present", receipt), "SONG_REQUEST_NOT_FOUND");

            String between = call(UID, "start", INPUT).getString("requestId");
            String betweenReceipt = new JSONObject().put("requestId", between).toString();
            assert call(UID, "present", betweenReceipt).getString("state").equals("pending");
            SongGateway.owner = replacement;
            assert SongRecognition.attach(HOST, between, () -> {}, () -> {}) == null;
            SongGateway.owner = saved;
            error(call(UID, "result", betweenReceipt), "SONG_REQUEST_NOT_FOUND");

            SongRecognition job = start();
            begin(job);
            joinWorker();
            SongGateway.owner = replacement;
            error(call(UID, "result", request), "SONG_SIGN_IN_REQUIRED");
            SongGateway.owner = saved;
            error(call(UID, "result", request), "SONG_REQUEST_NOT_FOUND");

            start();
            SongGateway.owner = replacement;
            assert call(UID, "cancel", request).getString("state").equals("cancelled");
            SongGateway.owner = saved;

            start();
            SongGateway.owner = replacement;
            error(call(UID, "result", request), "SONG_SIGN_IN_REQUIRED");
            assert Handler.pending == null;
            SongGateway.owner = saved;
        }
    }

    private static void privateStorage() throws Exception {
        assert SongAttachment.root(HOST).equals(HOST.getFilesDir());
        String id = "2ed1c22d-ab78-4dcb-97e2-bb1f3118122b";
        byte[] bytes = {1, 2, 3, 4};
        Path privateDir = Files.createDirectories(HOST.getFilesDir().toPath().resolve("composer-attachments"));
        Path file = Files.write(privateDir.resolve(id), bytes);
        JSONObject item = new JSONObject().put("path", file.toString()).put("name", "private.wav")
                .put("size", bytes.length)
                .put("songDigest", Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes)));
        NativeClient.approved = new JSONObject().put("file", id).put("message", "private")
                .put("threadId", "chat").put("turnId", "fallback");
        SongAttachment.remember(HOST, "chat", "private", new JSONArray().put(item));
        SongAttachment selected = SongAttachment.resolve(NativeClient.TICKET, "receipt");
        try (java.io.RandomAccessFile copy = new java.io.RandomAccessFile(privateDir.resolve("test-copy").toFile(), "rw")) {
            selected.copyVerified(copy);
            copy.seek(0);
            assert copy.readInt() == 0x01020304;
        }
        Files.createDirectories(TaskRuntime.ROOT.toPath().resolve("composer-attachments"));
        assert SongAttachment.root(HOST).equals(TaskRuntime.ROOT);
        NativeClient.approved.put("message", "wrong-root");
        SongAttachment.remember(HOST, "chat", "wrong-root", new JSONArray().put(item));
        try {
            SongAttachment.resolve(NativeClient.TICKET, "other");
            throw new AssertionError("mismatched storage accepted");
        } catch (SongFailure denied) {
            assert denied.code.equals("SONG_ATTACHMENT_UNAVAILABLE");
        }
        NativeClient.approved = null;
    }

    private static void attachment() throws Exception {
        Path dir = Files.createDirectories(TaskRuntime.ROOT.toPath().resolve("composer-attachments"));
        String id = "40596f5a-eca8-4fc3-92b6-4912a1f0cfb9";
        byte[] bytes = {1, 2, 3, 4};
        Path file = Files.write(dir.resolve(id), bytes);
        JSONObject arg = new JSONObject().put("source", "audio_file");
        error(call(UID, "start", arg.put("attachmentId", id).toString()), "SONG_INVALID_ARGUMENT");
        arg.remove("attachmentId");
        String ticket = arg.put("attachmentTicket", NativeClient.TICKET).toString();
        error(call(UID, "start", ticket), "SONG_ATTACHMENT_UNAVAILABLE");
        JSONObject grant = new JSONObject().put("file", id).put("message", "signed")
                .put("threadId", "chat").put("turnId", "turn");
        NativeClient.approved = grant;
        error(call(UID, "start", ticket), "SONG_ATTACHMENT_UNAVAILABLE");
        JSONObject item = new JSONObject().put("path", file.toString()).put("name", "trusted_demo.wav")
                .put("size", bytes.length);
        SongAttachment.remember(HOST, "chat", "signed", new JSONArray().put(item));
        error(call(UID, "start", ticket), "SONG_ATTACHMENT_UNAVAILABLE"); // no import digest
        item.put("songDigest", Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes)));
        SongAttachment.remember(HOST, "chat", "signed", new JSONArray().put(item));
        item.put("name", "mutated.wav");
        grant.put("threadId", "other");
        error(call(UID, "start", ticket), "SONG_ATTACHMENT_UNAVAILABLE");
        grant.put("threadId", "chat");
        int uploads = SongGateway.queries;
        SongRecognition job = start(ticket);
        assert job.attachment.name().equals("trusted_demo.wav") && job.attachment.size() == 4;
        Files.write(file, new byte[]{9, 8, 7, 6}); // same length, different bytes after confirmation
        begin(job);
        joinWorker();
        error(call(UID, "result", request), "SONG_ATTACHMENT_UNAVAILABLE");
        assert SongAudioDecoder.attachments == 0 && SongGateway.queries == uploads;
        Path target = Files.write(dir.resolve("other"), bytes);
        Files.delete(file);
        Files.createSymbolicLink(file, target);
        job = start(ticket);
        begin(job);
        joinWorker();
        error(call(UID, "result", request), "SONG_ATTACHMENT_UNAVAILABLE");
        Files.delete(file);
        Files.write(file, bytes);
        job = start(ticket);
        SongGateway.beforeUpload = () -> NativeClient.approved = null; // replaced by a steer
        begin(job);
        joinWorker();
        error(call(UID, "result", request), "SONG_ATTACHMENT_UNAVAILABLE");
        assert SongGateway.queries == uploads;
        SongGateway.beforeUpload = null;
        NativeClient.approved = grant;
        job = start(ticket);
        begin(job);
        joinWorker();
        assert call(UID, "result", request).getBoolean("matched");
        assert SongAudioDecoder.attachments == 2 && SongGateway.queries == uploads + 1;
        grant.put("turnId", "later");
        error(call(UID, "start", ticket), "SONG_ATTACHMENT_UNAVAILABLE");
        grant.put("turnId", "turn");
        SystemClock.now += 15 * 60_000L;
        error(call(UID, "start", ticket), "SONG_ATTACHMENT_UNAVAILABLE");
        assert SongGateway.cancellations > 0;
    }

    public static void main(String[] args) throws Exception {
        invalid();
        handshake();
        beforeCapture();
        complete();
        file();
        lifecycle();
        resultExpiry();
        pickerDeadlines();
        privateStorage();
        attachment();
        accountBoundary();
        System.out.println("SongRequestTest PASS (two-phase start, attachment proof, content verification, ownership, one-shot result, cancellation, expiry, preflight, wiping)");
    }
}
