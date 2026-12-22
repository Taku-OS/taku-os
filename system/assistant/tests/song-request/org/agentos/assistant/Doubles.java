// SPDX-License-Identifier: Apache-2.0
package org.agentos.assistant;

import android.content.Context;
import android.net.Uri;
import java.io.File;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

class SongRecognitionActivity {}
class TaskRuntime {
    static final File ROOT;
    static {
        try {
            ROOT = new File(System.getProperty("java.io.tmpdir")).getCanonicalFile();
        } catch (java.io.IOException impossible) { throw new AssertionError(impossible); }
    }
}
class NativeClient {
    static final String TICKET = "a12462c5-ba82-4a1d-8785-2d9ae5438a94";
    static JSONObject approved;
    static JSONObject exchange(JSONObject request, int ms) throws Exception {
        assert request.getString("op").equals("songGrant") && ms <= 1_500;
        if (approved == null || !TICKET.equals(request.getString("ticket"))) throw new java.io.IOException();
        return approved;
    }
}
class ComposerState { static String userError(Context context, int uid) { return null; } }
class SongAudioDecoder {
    static short[] pcm;
    static short[] decode(Context context, Uri uri, int seconds) {
        assert uri != null && seconds == 10;
        return pcm = new short[]{13, -14};
    }
    interface VerifiedSource { void copyTo(java.io.RandomAccessFile copy) throws SongFailure; }
    static int attachments;
    static short[] decodeAttachment(Context context, VerifiedSource source, int seconds) throws SongFailure {
        try {
            File tmp = File.createTempFile("song-test", ".tmp", TaskRuntime.ROOT);
            try (java.io.RandomAccessFile copy = new java.io.RandomAccessFile(tmp, "rw")) {
                assert tmp.delete();
                source.copyTo(copy);
                copy.seek(0);
                assert copy.readInt() == 0x01020304 && copy.length() == 4;
                attachments++;
                return pcm = new short[]{13, -14};
            }
        } catch (java.io.IOException error) { throw new AssertionError(error); }
    }
}
class SongMicCaptureService {
    static int captures;
    static short[] pcm;
    static Runnable duringCapture;
    static short[] capture(Context context, int seconds) {
        assert seconds == 5;
        captures++;
        if (duringCapture != null) duringCapture.run();
        return pcm = new short[]{11, -12};
    }
}
class SongGateway {
    static String owner = "signed-in";
    static int probes, queries;
    static boolean expired, pause, switchOwner, serviceUnavailable;
    static CompletableFuture<Thread> worker;
    interface Guard { void check() throws SongFailure; }
    final Guard guard;
    static int cancellations;
    static Runnable beforeOwner, beforeUpload, afterUpload;
    SongGateway(Context context, String owner, Guard guard) { this.guard = guard; }
    void cancel() { cancellations++; }
    static String owner(Context context) {
        assert !Thread.holdsLock(SongRecognition.class) : "account check under request lock";
        if (beforeOwner != null) beforeOwner.run();
        return owner;
    }
    void preflight() throws SongFailure {
        probes++;
        worker.complete(Thread.currentThread());
        if (switchOwner) owner = "new-account";
        if (expired) throw new SongFailure("auth", "SONG_SIGN_IN_REQUIRED");
        if (pause) {
            try {
                if (!new CountDownLatch(1).await(3, TimeUnit.SECONDS)) throw new AssertionError("not interrupted");
            } catch (InterruptedException ignored) { /* A library consumed the interrupt before returning. */ }
        }
    }
    JSONObject identify(short[] pcm) throws SongFailure {
        if (beforeUpload != null) beforeUpload.run();
        guard.check();
        queries++;
        assert pcm == SongMicCaptureService.pcm && pcm[0] == 11 || pcm == SongAudioDecoder.pcm && pcm[0] == 13;
        if (afterUpload != null) afterUpload.run();
        if (serviceUnavailable) throw new SongFailure("gateway", "SONG_SERVICE_UNAVAILABLE");
        return new JSONObject().put("ok", true).put("state", "complete").put("matched", true);
    }
}
