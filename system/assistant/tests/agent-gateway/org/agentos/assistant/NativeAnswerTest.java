package org.agentos.assistant;

import java.io.IOException;
import java.io.InputStream;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import org.json.JSONObject;

/** NativeAnswer's time limits against a runtime that answers in timed pieces on a clock the test owns. */
public final class NativeAnswerTest {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    /**
     * The runtime's answer: each piece (null for EOF) arrives at its time in milliseconds after the
     * request, and reading it takes its own time on the clock.
     */
    private static final class Runtime extends InputStream implements NativeAnswer.Readiness, NativeAnswer.Clock {
        private final ArrayDeque<Object[]> pieces = new ArrayDeque<>();
        long nowMs;
        private boolean arrived;

        Runtime piece(long atMs, String text) {
            pieces.add(new Object[] {atMs, text, 0L});
            return this;
        }

        Runtime eof(long atMs) {
            return eof(atMs, 0);
        }

        Runtime eof(long atMs, long readMs) {
            pieces.add(new Object[] {atMs, null, readMs});
            return this;
        }

        @Override public long nanoTime() { return nowMs * 1_000_000L; }

        @Override public boolean await(int timeoutMs) {
            check(timeoutMs > 0, "a wait always has time left");
            long at = (Long) pieces.peek()[0];
            if (at > nowMs + timeoutMs) {
                nowMs += timeoutMs;
                return false;
            }
            nowMs = Math.max(nowMs, at);
            arrived = true;
            return true;
        }

        @Override public int read() { throw new UnsupportedOperationException(); }

        @Override public int read(byte[] buffer, int offset, int length) {
            check(arrived, "read only after the piece arrived");
            arrived = false;
            Object[] piece = pieces.poll();
            nowMs += (Long) piece[2];
            String text = (String) piece[1];
            if (text == null) return -1;
            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
            System.arraycopy(bytes, 0, buffer, offset, bytes.length);
            return bytes.length;
        }
    }

    private static void timesOut(Runtime runtime, int timeoutMs, long atMs, String message) throws IOException {
        try {
            NativeAnswer.read(runtime, timeoutMs, true, runtime, runtime);
            throw new AssertionError(message + ": the answer should have timed out");
        } catch (SocketTimeoutException expected) {
            check(runtime.nowMs == atMs, message + ": gives up at " + atMs + " ms, not " + runtime.nowMs);
        }
    }

    /** An answer split in two whose second half comes after the whole answer's deadline. */
    private static void piecesPastTheDeadline() throws IOException {
        timesOut(new Runtime().piece(400, "{\"ok\":tr").piece(800, "ue,\"result\":{}}").eof(800), 500, 500,
            "a split answer");
    }

    /** The answer is complete early, but its EOF comes after the deadline. */
    private static void endPastTheDeadline() throws IOException {
        timesOut(new Runtime().piece(100, "{\"ok\":true,\"result\":{}}").eof(700), 500, 500, "a late EOF");
    }

    /** The EOF arrives in time, but reading it crosses the deadline. */
    private static void endReadPastTheDeadline() throws IOException {
        timesOut(new Runtime().piece(100, "{\"ok\":true,\"result\":{}}").eof(450, 100), 500, 550, "an EOF read past the deadline");
    }

    /** An ordinary read waits up to its limit for each piece, however long the whole answer takes. */
    private static void ordinaryReadTakesEachPieceInTime() throws Exception {
        Runtime runtime = new Runtime().piece(400, "{\"ok\":tr").piece(800, "ue,\"result\":{\"id\":7}}").eof(1200);
        JSONObject answer = new JSONObject(new String(NativeAnswer.read(runtime, 500, false, runtime, runtime), StandardCharsets.UTF_8));
        check(answer.getBoolean("ok") && answer.getJSONObject("result").getInt("id") == 7, "the complete answer is read");
        check(runtime.nowMs == 1200, "read through EOF");
    }

    /** The whole answer within its limit is read in full. */
    private static void wholeAnswerInTime() throws Exception {
        Runtime runtime = new Runtime().piece(200, "{\"ok\":tr").piece(450, "ue}").eof(450);
        check(new JSONObject(new String(NativeAnswer.read(runtime, 500, true, runtime, runtime), StandardCharsets.UTF_8)).getBoolean("ok"),
            "an answer inside the deadline is read");
    }

    public static void main(String[] args) throws Exception {
        piecesPastTheDeadline();
        endPastTheDeadline();
        endReadPastTheDeadline();
        ordinaryReadTakesEachPieceInTime();
        wholeAnswerInTime();
        System.out.println("NativeAnswerTest passed");
    }
}
