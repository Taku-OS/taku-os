package org.agentos.webpreview;

import android.app.Presentation;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.ImageReader;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.PixelCopy;
import android.view.WindowManager;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/** One bounded, app-owned display. No capture of the user's screen or system input injection. */
final class PreviewSession {
    private static final int WIDTH = 720, HEIGHT = 1280;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final CompletableFuture<Bitmap> result = new CompletableFuture<>();
    private final List<Runnable> steps = new ArrayList<>();
    private Presentation window;
    private VirtualDisplay display;
    private ImageReader sink;
    private WebPage page;
    private long down, loadDeadline;
    private int gestures;
    private Bitmap before;
    private int duration, firstGesture;

    static void run(Context context, String project, ProjectStore.Snapshot files, String plan,
                    JSONObject json, Bundle out) throws Exception {
        PreviewSession session = new PreviewSession();
        try {
            session.plan(new JSONArray(plan));
        } catch (Exception e) {
            throw new IOException("INVALID_PLAN");
        }
        session.ui.post(() -> {
            try {
                session.open(context, project, files);
            } catch (RuntimeException e) {
                session.fail("DISPLAY_UNAVAILABLE");
            }
        });
        try {
            Bitmap image = session.result.get(files.blobs().isEmpty() ? 20 : 36, TimeUnit.SECONDS);
            json.put("frameChanged", session.before != null && !session.before.sameAs(image));
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            for (int quality : new int[]{85, 64, 42, 24}) {
                bytes.reset();
                if (!image.compress(Bitmap.CompressFormat.JPEG, quality, bytes)) throw new IOException("CAPTURE_FAILED");
                if (bytes.size() < 480 * 1024) break;
            }
            image.recycle();
            if (bytes.size() >= 480 * 1024) throw new IOException("FRAME_TOO_LARGE");
            out.putByteArray("jpeg", bytes.toByteArray());
            WebPage page = session.page;
            synchronized (page) {
                if (page.hasModels()) {
                    json.put("assetsServed", page.servedCount()).put("assetsReady", page.assetsReady());
                    if (!page.assetsReady()) page.errors.add("CLAW_MODELS_NOT_READY");
                }
                boolean passed = page.errors.isEmpty();
                out.putBoolean("passed", passed);
                json.put("passed", passed).put("gestures", session.gestures)
                        .put("width", WIDTH).put("height", HEIGHT)
                        .put("errors", new JSONArray(page.errors)).put("logs", new JSONArray(page.logs));
            }
        } catch (java.util.concurrent.ExecutionException e) {
            throw new IOException(e.getCause().getMessage());
        } catch (java.util.concurrent.TimeoutException e) {
            throw new IOException("PREVIEW_TIMEOUT");
        } finally {
            session.ui.post(session::close);
        }
    }

    private void open(Context context, String project, ProjectStore.Snapshot files) {
        sink = ImageReader.newInstance(WIDTH, HEIGHT, PixelFormat.RGBA_8888, 3);
        sink.setOnImageAvailableListener(reader -> {
            try (var ignored = reader.acquireLatestImage()) { /* drain the display */ }
        }, ui);
        display = context.getSystemService(DisplayManager.class).createVirtualDisplay("Web test",
                WIDTH, HEIGHT, 320, sink.getSurface(), DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
                        | DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION);
        if (display == null) { fail("NO_DISPLAY"); return; }
        window = new Presentation(context, display.getDisplay(), android.R.style.Theme_Material_NoActionBar);
        window.getWindow().addFlags(WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
                | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);
        page = new WebPage(window.getContext(), project, files, this::fail);
        window.setContentView(page.view);
        window.show();
        loadDeadline = SystemClock.elapsedRealtime() + 15000;
        page.load();
        ui.postDelayed(this::startWhenReady, 100);
    }

    private void startWhenReady() {
        if (result.isDone()) return;
        if (!page.ready || page.view.getWidth() == 0
                || (!page.assetsReady() && page.errors.isEmpty() && SystemClock.elapsedRealtime() < loadDeadline)) {
            ui.postDelayed(this::startWhenReady, 100);
            return;
        }
        if (!steps.isEmpty()) ui.postDelayed(() -> capture(true), firstGesture - 100);
        for (Runnable action : steps) action.run();
        ui.postDelayed(() -> capture(false), duration + 350);
    }

    private void capture(boolean initial) {
        if (result.isDone()) return;
        try {
            Bitmap image = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
            PixelCopy.request(window.getWindow(), image, status -> {
                if (status != PixelCopy.SUCCESS) fail("CAPTURE_FAILED");
                else if (initial) before = image;
                else result.complete(image);
            }, ui);
        } catch (RuntimeException e) {
            fail("CAPTURE_UNAVAILABLE");
        }
    }

    private void plan(JSONArray actions) throws Exception {
        if (actions.length() > 24) throw new IOException();
        duration = 400;
        for (int i = 0; i < actions.length(); i++) {
            JSONObject action = actions.getJSONObject(i);
            if (action.length() != 1) throw new IOException();
            if (action.has("wait")) {
                duration += number(action.get("wait"), 0, 8000);
            } else {
                boolean tap = action.has("tap");
                JSONArray tuple = action.getJSONArray(tap ? "tap" : "swipe");
                if (tuple.length() != (tap ? 2 : 5)) throw new IOException();
                int x = number(tuple.get(0), 0, WIDTH - 1), y = number(tuple.get(1), 0, HEIGHT - 1);
                int endX = tap ? x : number(tuple.get(2), 0, WIDTH - 1);
                int endY = tap ? y : number(tuple.get(3), 0, HEIGHT - 1);
                int ms = tap ? 80 : number(tuple.get(4), 80, 5000);
                if (steps.isEmpty()) firstGesture = duration;
                touch(duration, MotionEvent.ACTION_DOWN, x, y);
                if (!tap) for (int j = 20; j < ms; j += 20) {
                    touch(duration + j, MotionEvent.ACTION_MOVE, x + (endX - x) * j / ms, y + (endY - y) * j / ms);
                }
                touch(duration + ms, MotionEvent.ACTION_UP, endX, endY);
                duration += ms + 120;
            }
            if (duration > 12500) throw new IOException();
        }
    }

    private static int number(Object value, int low, int high) throws IOException {
        if (!(value instanceof Integer v) || v < low || v > high) throw new IOException();
        return v;
    }

    private void touch(int delay, int action, int x, int y) {
        steps.add(() -> ui.postDelayed(() -> {
            if (result.isDone()) return;
            long time = SystemClock.uptimeMillis();
            if (action == MotionEvent.ACTION_DOWN) down = time;
            MotionEvent event = MotionEvent.obtain(down, time, action, x, y, 0);
            event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
            try {
                if (!page.view.dispatchTouchEvent(event)) fail("TOUCH_REJECTED");
                else if (action == MotionEvent.ACTION_UP) gestures++;
            } finally {
                event.recycle();
            }
        }, delay));
    }

    private void fail(String code) { result.completeExceptionally(new IOException(code)); }

    private void close() {
        ui.removeCallbacksAndMessages(null);
        if (window != null && window.isShowing()) window.dismiss();
        if (page != null) page.destroy();
        if (before != null) before.recycle();
        if (display != null) display.release();
        if (sink != null) sink.close();
    }
}
