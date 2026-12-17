package org.taku.widgets;

import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSession;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONArray;
import org.json.JSONObject;

public final class ShelfStoreTest {
    private static final String TRACK = "https://music.youtube.com/watch?v=Zi_XLOBDo_Y";

    public static void main(String[] args) {
        try { run(new File(args[0])); }
        catch (Throwable failed) { failed.printStackTrace(); System.exit(1); }
        System.exit(0);
    }

    private static void run(File directory) throws Exception {
        AtomicInteger grants = new AtomicInteger();
        Context context = new Context() {
            @Override public ContentResolver getContentResolver() {
                return new ContentResolver() {
                    @Override public Bundle call(Uri uri, String method, String arg, Bundle extras) {
                        grants.incrementAndGet();
                        Bundle result = new Bundle();
                        result.putString("result", new JSONObject().put("ok", true).put("allowed", true).toString());
                        return result;
                    }
                };
            }
        };
        context.setPrefsDir(directory);
        DataProvider provider = new DataProvider();
        provider.attach(context);
        Binder.uid = 21001;
        assert call(provider, "help").getBoolean("ok") && grants.get() == 1;
        for (String method : List.of("get", "help", "ui", "pin", "pin-current", "add-link", "remove", "open", "play", "toggle", "future"))
            assert "PERMISSION_DENIED".equals(call(provider, "music/" + method).getString("code"));
        assert grants.get() == 1;
        for (int uid : new int[]{0, 1000, 2000, 11000, 11001}) {
            Binder.uid = uid;
            assert call(provider, "music/help").getBoolean("ok") && Binder.uid == uid;
        }
        for (int i = 0; i < ShelfWriteLimit.MAX_WRITES; i++) call(provider, "music/pin");
        assert "RATE_LIMITED".equals(call(provider, "music/add-link").getString("code"));
        Binder.uid = 2000;
        assert !call(provider, "music/add-link").has("code");
        ShelfWriteLimit writes = new ShelfWriteLimit();
        for (int i = 0; i < ShelfWriteLimit.MAX_WRITES; i++) assert writes.allow(1000, 0);
        assert !writes.allow(1000, ShelfWriteLimit.WINDOW_MS - 1);
        assert writes.allow(1000, ShelfWriteLimit.WINDOW_MS);

        File covers = new File(directory, "music-shelf-art");
        Files.createDirectories(covers.toPath());
        File orphan = new File(covers, "orphan.jpg"), retained = new File(covers, "kept.jpg");
        Files.createFile(orphan.toPath());
        Files.createFile(retained.toPath());
        JSONObject history = new JSONObject();
        for (int i = 0; i < 300; i++) {
            String id = "old-" + i;
            history.put(id, new JSONObject().put("id", id).put("title", id).put("everPinned", true)
                    .put("lastPinnedAt", i).put("artPath", i == 299 ? retained.getPath() : ""));
        }
        history.put(TRACK, new JSONObject().put("id", TRACK).put("uri", TRACK)
                .put("package", MusicSource.YOUTUBE_MUSIC.packageName).put("title", "YouTube Music track"));
        JSONArray slots = new JSONArray().put(TRACK);
        while (slots.length() < 9) slots.put(JSONObject.NULL);
        context.getSharedPreferences("music-shelf-v1", 0).edit().putString("state", new JSONObject()
                .put("version", 1).put("revision", 0).put("slots", slots).put("known", history).toString()).commit();
        JSONObject snapshot = MusicShelfStore.read(context);
        assert snapshot.getJSONArray("known").length() == 256;
        assert TRACK.equals(snapshot.getJSONArray("slots").getJSONObject(0).getString("id"));
        assert "old-299".equals(MusicShelfStore.get(context, "old-299").getString("id"));
        try { MusicShelfStore.get(context, "old-0"); throw new AssertionError("Old pin survived eviction"); }
        catch (IllegalArgumentException expected) {}
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (orphan.exists() && System.nanoTime() < deadline) Thread.sleep(5);
        assert !orphan.exists() && retained.isFile();
        metadataRetry(context);
        slowOperations(context);
        lazyQueueCovers(context);
    }

    private static JSONObject call(DataProvider provider, String method) {
        return new JSONObject(provider.call(method, "{}", null).getString("result"));
    }

    private static void metadataRetry(Context context) {
        AtomicInteger requests = new AtomicInteger();
        URL.setURLStreamHandlerFactory(protocol -> new URLStreamHandler() {
            @Override protected URLConnection openConnection(URL url) {
                int request = requests.incrementAndGet();
                return new HttpURLConnection(url) {
                    @Override public int getResponseCode() { return request <= 2 ? 503 : 200; }
                    @Override public ByteArrayInputStream getInputStream() {
                        return new ByteArrayInputStream(new JSONObject().put("title", "Recovered title")
                                .toString().getBytes(StandardCharsets.UTF_8));
                    }
                    @Override public void disconnect() {}
                    @Override public boolean usingProxy() { return false; }
                    @Override public void connect() {}
                };
            }
        });
        class Timer implements ShelfMetadataWorker.Timer {
            Runnable next;
            long delayMs;
            public Runnable schedule(Runnable task, long delay) {
                assert next == null;
                next = task;
                delayMs = delay;
                return () -> next = null;
            }
            void fire() { Runnable task = next; next = null; task.run(); }
        }
        Timer timer = new Timer();
        AtomicLong now = new AtomicLong(System.currentTimeMillis());
        ShelfMetadataWorker worker = new ShelfMetadataWorker(timer);
        for (int i = 0; i < 100; i++) worker.wake(() -> MusicShelfStore.resolveNext(context, now.get()));
        timer.fire();
        assert requests.get() == 2 && MusicShelfWidget.updates == 0;
        JSONObject failed = MusicShelfStore.get(context, TRACK);
        assert "pending".equals(failed.getString("metadataStatus"));
        now.set(failed.getLong("metadataNextAttemptAt") - 900_000);
        timer.fire();
        assert timer.delayMs == 900_000 && requests.get() == 2;
        now.addAndGet(timer.delayMs);
        timer.fire();
        assert requests.get() == 4 && MusicShelfWidget.updates == 1;
        assert "resolved".equals(MusicShelfStore.get(context, TRACK).getString("metadataStatus"));
        timer.fire();
        assert timer.next == null;
    }

    private static void slowOperations(Context context) throws Exception {
        CountDownLatch ipc = new CountDownLatch(1), releaseIpc = new CountDownLatch(1);
        CountDownLatch jpeg = new CountDownLatch(1), releaseJpeg = new CountDownLatch(1);
        CountDownLatch disk = new CountDownLatch(1), releaseDisk = new CountDownLatch(1);
        MediaController media = new MediaController(MusicSource.SPOTIFY.packageName, new MediaSession.Token("live")) {
            @Override public List<MediaSession.QueueItem> getQueue() {
                block(ipc, releaseIpc);
                return Collections.emptyList();
            }
        };
        media.setMetadata(new MediaMetadata.Builder().putString(MediaMetadata.METADATA_KEY_TITLE, "Live")
                .putBitmap(MediaMetadata.METADATA_KEY_ART, Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)).build());
        Bitmap.beforeCompress = () -> block(jpeg, releaseJpeg);
        SharedPreferences.beforeApply = () -> block(disk, releaseDisk);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Future<?> refresh = workers.submit(() -> MusicShelfStore.refresh(context, MusicSource.SPOTIFY, media, true));
            assert ipc.await(2, TimeUnit.SECONDS);
            assert workers.submit(() -> MusicShelfStore.slots(context)).get(2, TimeUnit.SECONDS).length() == 9;
            releaseIpc.countDown();
            assert jpeg.await(2, TimeUnit.SECONDS) && disk.await(2, TimeUnit.SECONDS);
            JSONObject pinned = workers.submit(() -> MusicShelfStore.pinCurrent(context, 1, "", "")).get(2, TimeUnit.SECONDS);
            assert "Live".equals(pinned.getString("title"));
            assert "Live".equals(MusicShelfStore.read(context).getJSONArray("slots").getJSONObject(1).getString("title"));
            releaseJpeg.countDown();
            refresh.get(2, TimeUnit.SECONDS);
            assert !MusicShelfStore.get(context, pinned.getString("id")).getString("artPath").isEmpty();
        } finally {
            releaseDisk.countDown();
            releaseIpc.countDown();
            releaseJpeg.countDown();
            workers.shutdownNow();
        }
    }

    private static void lazyQueueCovers(Context context) {
        AtomicInteger encodes = new AtomicInteger();
        Bitmap.beforeCompress = encodes::incrementAndGet;
        MediaController media = new MediaController(MusicSource.SPOTIFY.packageName, new MediaSession.Token("queue"));
        List<MediaSession.QueueItem> queue = new java.util.ArrayList<>();
        for (int i = 0; i < 12; i++) {
            android.media.MediaDescription entry = new android.media.MediaDescription.Builder()
                    .setMediaId("opaque-" + i).setTitle("Queued track " + i)
                    .setIconBitmap(Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)).build();
            queue.add(new MediaSession.QueueItem(entry, i));
        }
        media.setQueue(queue);
        ClockData.active = media;
        MusicShelfStore.refresh(context, MusicSource.SPOTIFY, media, true);
        assert encodes.get() == 4;
        JSONObject last = MusicShelfStore.read(context).getJSONArray("queue").getJSONObject(11);
        String id = last.getString("id");
        assert last.getString("artPath").isEmpty();
        MusicShelfStore.pin(context, 2, id, "");
        assert encodes.get() == 5 && !MusicShelfStore.get(context, id).getString("artPath").isEmpty();
    }

    private static void block(CountDownLatch started, CountDownLatch release) {
        started.countDown();
        try { if (!release.await(8, TimeUnit.SECONDS)) throw new AssertionError("Operation held the shelf lock"); }
        catch (InterruptedException error) { throw new AssertionError(error); }
    }
}
