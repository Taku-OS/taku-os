package ai.taku.lab.stickermedia;

import android.database.Cursor;
import java.io.*;
import java.lang.reflect.Proxy;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Exercise real listing, source reads and job lifetime with deliberately unresponsive documents. */
public final class MediaJobsTest {
    private static final MediaScope SCOPE = new MediaScope(Map.of("kind","stickers","recent","1"));
    private static final int UID = 1000;
    private static int checks;
    private static final Thread CALLER = Thread.currentThread();
    private enum Stall { QUERY, CURSOR, OPEN, READ, EOF, IGNORE_CANCEL, NONE }
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("media worker check " + checks);
        checks++;
    }
    private static void await(CountDownLatch event) throws InterruptedException {
        check(event.await(4, TimeUnit.SECONDS));
    }
    private interface Request { void run() throws Exception; }
    private static void denied(String code, Request request) throws Exception {
        try { request.run(); throw new AssertionError("Expected " + code); }
        catch (IOException expected) { check(code.equals(expected.getMessage())); }
    }

    private static final class Provider implements StickerTree.Documents {
        final Stall stall;
        final CountDownLatch entered = new CountDownLatch(1), cancelled = new CountDownLatch(1),
                cursorClosed = new CountDownLatch(1), streamClosed = new CountDownLatch(1),
                release = new CountDownLatch(1), exited = new CountDownLatch(1);
        final byte[] data = new byte[65_537];
        volatile Thread worker;
        int position;
        Provider(Stall stall) { this.stall = stall; }

        private void block(Stall phase, CountDownLatch event) throws IOException {
            if (stall != phase) return;
            entered.countDown();
            // Neither a remote Binder transaction nor a pipe read need respond to interrupt.
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
            while (event.getCount() != 0) {
                try { event.await(100, TimeUnit.MILLISECONDS); }
                catch (InterruptedException ignored) {}
                if (System.nanoTime() >= until) throw new IOException("PROVIDER_STILL_BLOCKED");
            }
        }
        public void require(String kind) { worker = Thread.currentThread(); }
        public void cancel() { cancelled.countDown(); }
        public Cursor children(String kind, String parent) throws IOException {
            block(Stall.QUERY, cancelled);
            block(Stall.IGNORE_CANCEL, release);
            return (Cursor)Proxy.newProxyInstance(Cursor.class.getClassLoader(), new Class<?>[]{Cursor.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "moveToNext" -> {
                            block(Stall.CURSOR, cursorClosed);
                            yield position++ == 0;
                        }
                        case "getString" -> (Integer)args[0] == 0 ? parent + "/a.png" : "image/png";
                        case "getLong" -> (Integer)args[0] == 1 ? (long)data.length : 1_750_000_000_000L;
                        case "close" -> { cursorClosed.countDown(); yield null; }
                        default -> throw new AssertionError(method.getName());
                    });
        }
        public InputStream open(String kind, String docId) throws IOException {
            block(Stall.OPEN, cancelled);
            return new FilterInputStream(new ByteArrayInputStream(data)) {
                @Override public int read(byte[] b, int off, int len) throws IOException {
                    block(Stall.READ, streamClosed);
                    if (len > 32_768) throw new IOException("READ_TOO_LARGE");
                    return super.read(b, off, len);
                }
                @Override public int read() throws IOException {
                    block(Stall.EOF, streamClosed);
                    return super.read();
                }
                @Override public void close() throws IOException { streamClosed.countDown(); super.close(); }
            };
        }
    }

    private static String start(MediaJobs<List<StickerTree.Ref>> jobs, Provider provider) throws IOException {
        return jobs.start(UID, SCOPE.kind, null, provider::cancel, deadline -> {
            try { return StickerTree.list(provider, SCOPE, deadline); }
            finally { provider.exited.countDown(); }
        });
    }
    private static <T> T waitResult(MediaJobs<T> jobs, String id, String key) throws Exception {
        for (int i=0; i<400; i++) {
            T result = jobs.poll(UID, id, key);
            if (result != null) return result;
            Thread.sleep(10);
        }
        throw new AssertionError("job never completed");
    }

    private static void exercise(Stall stall, boolean timeout) throws Exception {
        MediaJobs<List<StickerTree.Ref>> jobs = new MediaJobs<>("QUERY_BUSY", timeout ? 500 : 10_000);
        Provider blocked = new Provider(stall);
        String id = start(jobs, blocked);
        await(blocked.entered);
        check(blocked.worker != CALLER && jobs.poll(UID, id, null) == null);
        check(!jobs.cancel(2000, id));
        denied("MEDIA_JOB_EXPIRED", () -> jobs.poll(2000, id, null));
        denied("QUERY_BUSY", () -> start(jobs, new Provider(Stall.NONE)));
        if (timeout) denied("MEDIA_TIMEOUT", () -> waitResult(jobs, id, null));
        else if (stall == Stall.CURSOR) jobs.forget(SCOPE.kind);
        else check(jobs.cancel(UID, id));
        await(blocked.cancelled);
        if (stall == Stall.CURSOR) await(blocked.cursorClosed);
        if (stall == Stall.READ || stall == Stall.EOF) await(blocked.streamClosed);
        Provider next = new Provider(Stall.NONE);
        try {
            List<StickerTree.Ref> refs = waitResult(jobs, start(jobs, next), null);
            check(refs.size() == 1 && MediaScope.sha(next.data).equals(refs.get(0).hash));
            await(next.cursorClosed);
            await(next.streamClosed);
            if (stall == Stall.IGNORE_CANCEL) check(blocked.exited.getCount() == 1);
        } finally { blocked.release.countDown(); }
        await(blocked.exited);
        denied("MEDIA_JOB_EXPIRED", () -> jobs.poll(UID, id, null));
    }

    private static String startWhenFree(MediaJobs<List<StickerTree.Ref>> jobs, Provider provider)
            throws Exception {
        for (int attempt=0; attempt<100; attempt++) {
            try { return start(jobs, provider); }
            catch (FileNotFoundException full) {
                if (!"QUERY_BUSY".equals(full.getMessage())) throw full;
                Thread.sleep(10);
            }
        }
        throw new AssertionError("no worker recovered");
    }

    private static void bounded() throws Exception {
        MediaJobs<List<StickerTree.Ref>> jobs = new MediaJobs<>("QUERY_BUSY", 10_000);
        List<Provider> stuck = new ArrayList<>();
        try {
            for (int i=0; i<3; i++) {
                Provider provider = new Provider(Stall.IGNORE_CANCEL);
                stuck.add(provider);
                String id = startWhenFree(jobs, provider);
                await(provider.entered);
                check(jobs.cancel(UID, id));
                await(provider.cancelled);
            }
            denied("QUERY_BUSY", () -> start(jobs, new Provider(Stall.NONE)));
        } finally {
            for (Provider provider : stuck) provider.release.countDown();
        }
        for (Provider provider : stuck) await(provider.exited);
        Provider recovered = new Provider(Stall.NONE);
        var ref = waitResult(jobs, startWhenFree(jobs, recovered), null).get(0);
        check(MediaScope.sha(recovered.data).equals(ref.hash));
        recovered.data[0]++;
        denied("SOURCE_CHANGED", () -> ref.data(recovered, new MediaJobs.Deadline(1_000)));
    }

    public static void main(String[] args) throws Exception {
        for (Stall stall : List.of(Stall.QUERY, Stall.CURSOR, Stall.OPEN, Stall.READ, Stall.EOF, Stall.IGNORE_CANCEL))
            exercise(stall, false);
        exercise(Stall.QUERY, true);
        exercise(Stall.READ, true);
        bounded();

        MediaJobs<byte[]> renders = new MediaJobs<>("RENDER_BUSY", 10_000);
        CountDownLatch entered = new CountDownLatch(1), interrupted = new CountDownLatch(1);
        String id = renders.start(UID, "stickers", "handle", () -> {}, deadline -> {
            entered.countDown();
            try { Thread.sleep(8_000); }
            catch (InterruptedException expected) { interrupted.countDown(); }
            return new byte[57];
        });
        await(entered);
        denied("MEDIA_JOB_EXPIRED", () -> renders.poll(UID, id, "wrong-handle"));
        check(renders.cancel(UID, id));
        await(interrupted);
        denied("MEDIA_JOB_EXPIRED", () -> renders.poll(UID, id, "handle"));
        String good = renders.start(UID, "stickers", "next", () -> {}, deadline -> new byte[57]);
        check(waitResult(renders, good, "next").length == 57);
        renders.forget("stickers");
        denied("MEDIA_JOB_EXPIRED", () -> renders.poll(UID, good, "next"));
        for (int actual : new int[]{13, 15}) {
            String bad = renders.start(UID, "stickers", "bad", () -> {}, deadline ->
                    MediaScope.read(new ByteArrayInputStream(new byte[actual]), 14, deadline));
            denied("CHANGED_SIZE", () -> waitResult(renders, bad, "bad"));
        }
        String bad = renders.start(UID, "stickers", "bad", () -> {}, deadline -> {
            throw new IOException("/private/provider/path");
        });
        denied("MEDIA_READ_FAILED", () -> waitResult(renders, bad, "bad"));
        System.out.println("Media worker cancellation, timeout, cleanup and recovery: " + checks + " checks passed");
    }
}
