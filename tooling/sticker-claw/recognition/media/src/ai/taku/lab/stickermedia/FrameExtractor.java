package ai.taku.lab.stickermedia;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.res.AssetManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** One private, offline WebView per authorized sticker. The caller owns storage and permissions. */
public final class FrameExtractor {
    private FrameExtractor() {}

    private static final String ROOT = "https://appassets.androidplatform.net/assets/convert/";
    private static final String PAGE = ROOT + "index.html";
    private static final int LIMIT = 8 * 1024 * 1024;
    private static final int TIMEOUT_MS = 18000;

    /** Blocks the calling worker, never the UI looper. No filesystem paths cross the JS boundary. */
    public static byte[] convert(Context context, byte[] bytes) throws IOException {
        if (Looper.myLooper() == Looper.getMainLooper()) throw new IOException("WORKER_REQUIRED");
        if (context == null || bytes == null || bytes.length < 14 || bytes.length > LIMIT) {
            throw new IOException("INVALID_STICKER_INPUT");
        }
        String digest = sha256(bytes);
        String encoded = Base64.encodeToString(bytes, Base64.NO_WRAP);
        Job job = new Job(context, "window.TakuSticker.start(" + JSONObject.quote(encoded) + ",21)");
        if (!job.ui.post(job::open)) throw new IOException("UI_UNAVAILABLE");
        try {
            if (!job.complete.await(TIMEOUT_MS + 1000, TimeUnit.MILLISECONDS)) {
                throw new IOException("FRAME_TIMEOUT");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("FRAME_INTERRUPTED");
        } finally {
            job.cancelled = true;
            // Also covers a UI thread blocked inside WebView initialization.
            if (job.complete.getCount() != 0) job.ui.postAtFrontOfQueue(job::dispose);
        }
        if (job.failure != null) throw new IOException(job.failure);
        return checkResult(job.result, digest);
    }

    private static String sha256(byte[] bytes) throws IOException {
        try {
            String alphabet = "0123456789abcdef";
            StringBuilder hex = new StringBuilder(64);
            for (byte b : MessageDigest.getInstance("SHA-256").digest(bytes)) {
                hex.append(alphabet.charAt((b >>> 4) & 15)).append(alphabet.charAt(b & 15));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IOException("SHA256_UNAVAILABLE");
        }
    }

    private static byte[] checkResult(String value, String sourceHash) throws IOException {
        if (value == null || value.length() > 3 * 1024 * 1024) throw new IOException("BAD_FRAME_REPLY");
        try {
            JSONObject reply = new JSONObject(value);
            if (!reply.optBoolean("ok")) {
                String error = reply.optString("error", "");
                throw new IOException(error.matches("[A-Z_]{2,64}") ? error : "FRAME_DECODE_FAILED");
            }
            if (!"image/png".equals(reply.optString("mime")) ||
                    reply.optInt("outputWidth") != 512 || reply.optInt("outputHeight") != 512 ||
                    !sourceHash.equals(reply.optString("sourceSha256"))) throw new IOException("FRAME_MISMATCH");
            byte[] png = Base64.decode(reply.getString("pngBase64"), Base64.NO_WRAP);
            if (png.length < 33 || png.length > 2 * 1024 * 1024 ||
                    !sha256(png).equals(reply.optString("sha256"))) throw new IOException("FRAME_HASH");
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(png, 0, png.length, bounds);
            if (!"image/png".equals(bounds.outMimeType) || bounds.outWidth != 512 || bounds.outHeight != 512) {
                throw new IOException("BAD_PNG_HEADER");
            }
            Bitmap check = BitmapFactory.decodeByteArray(png, 0, png.length);
            if (check == null) throw new IOException("BAD_PNG_DATA");
            check.recycle();
            return png;
        } catch (JSONException | IllegalArgumentException malformed) {
            throw new IOException("BAD_FRAME_REPLY");
        }
    }

    private static final class Job extends WebViewClient {
        private final Context context;
        private final AssetManager assets;
        private final Handler ui = new Handler(Looper.getMainLooper());
        private final CountDownLatch complete = new CountDownLatch(1);
        private volatile boolean cancelled;
        // All writes below happen on the UI thread; the latch publishes the result to the worker.
        private WebView view;
        private String script;
        private String failure;
        private String result;
        private boolean started;
        private boolean finished;

        Job(Context context, String script) {
            this.context = context;
            this.assets = context.getAssets();
            this.script = script;
        }

        @SuppressLint("SetJavaScriptEnabled")
        void open() {
            if (cancelled) return;
            ui.postDelayed(() -> finish("FRAME_TIMEOUT", null), TIMEOUT_MS);
            try {
                view = new WebView(context);
                WebSettings settings = view.getSettings();
                settings.setAllowFileAccess(false);
                settings.setAllowContentAccess(false);
                settings.setBlockNetworkLoads(true);
                settings.setBlockNetworkImage(true);
                settings.setJavaScriptCanOpenWindowsAutomatically(false);
                settings.setSupportMultipleWindows(false);
                settings.setGeolocationEnabled(false);
                settings.setDomStorageEnabled(false);
                settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
                settings.setCacheMode(WebSettings.LOAD_NO_CACHE);
                settings.setJavaScriptEnabled(true);
                view.setWebViewClient(this);
                view.loadUrl(PAGE);
            } catch (RuntimeException | LinkageError unavailable) {
                finish("WEBVIEW_UNAVAILABLE", null);
            }
        }

        // Called on WebView's IO thread. Never pass an arbitrary path to AssetManager and
        // never fall through to the network, even for error pages or missing assets.
        @Override public WebResourceResponse shouldInterceptRequest(WebView web, WebResourceRequest req) {
            String url = req.getUrl().toString();
            if ("GET".equals(req.getMethod()) && url.startsWith(ROOT)) {
                String file = url.substring(ROOT.length());
                boolean index = "index.html".equals(file);
                boolean code = switch (file) {
                    case "lottie_light_canvas.min.js", "bridge.mjs", "render.mjs", "decode.mjs" -> true;
                    default -> false;
                };
                if ((index && req.isForMainFrame()) || (code && !req.isForMainFrame())) {
                    try {
                        return new WebResourceResponse(index ? "text/html" : "application/javascript",
                                "UTF-8", 200, "OK",
                                Map.of("Cache-Control", "no-store", "X-Content-Type-Options", "nosniff"),
                                assets.open("convert/" + file));
                    } catch (IOException missing) {
                        ui.post(() -> finish("MISSING_CONVERTER_ASSET", null));
                    }
                }
            }
            return new WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden",
                    Map.of("Cache-Control", "no-store"), new ByteArrayInputStream(new byte[0]));
        }

        @Override public boolean shouldOverrideUrlLoading(WebView web, WebResourceRequest request) {
            return true; // Only the initial, native loadUrl(PAGE) is permitted.
        }

        @Override public void onReceivedError(WebView web, WebResourceRequest req, WebResourceError error) {
            if (req.isForMainFrame()) finish("CONVERTER_LOAD_FAILED", null);
        }

        @Override public boolean onRenderProcessGone(WebView web, RenderProcessGoneDetail detail) {
            finish("CONVERTER_PROCESS_GONE", null);
            return true;
        }

        @Override public void onPageFinished(WebView web, String url) {
            if (started || finished || cancelled) return;
            if (!PAGE.equals(url)) {
                finish("UNEXPECTED_CONVERTER_PAGE", null);
                return;
            }
            started = true;
            evaluate("!!(window.TakuSticker && window.TakuSticker.version===1)", ready -> {
                if (!"true".equals(ready)) {
                    finish("CONVERTER_NOT_READY", null);
                    return;
                }
                String request = script;
                script = null;
                evaluate(request, accepted -> {
                    if ("true".equals(accepted)) ui.postDelayed(this::poll, 100);
                    else finish("CONVERTER_REJECTED", null);
                });
            });
        }

        private void poll() {
            evaluate("window.TakuSticker.take()", value -> {
                if ("null".equals(value)) ui.postDelayed(this::poll, 100);
                else finish(null, value);
            });
        }

        private void evaluate(String js, android.webkit.ValueCallback<String> callback) {
            if (finished || cancelled || view == null) return;
            try {
                view.evaluateJavascript(js, value -> {
                    if (!finished && !cancelled) callback.onReceiveValue(value);
                });
            } catch (RuntimeException unavailable) {
                finish("CONVERTER_INVALID_STATE", null);
            }
        }

        private void finish(String error, String json) {
            if (finished || cancelled) return;
            finished = true;
            failure = error;
            result = json;
            ui.removeCallbacksAndMessages(null);
            // Destruction must not run reentrantly inside a WebView callback.
            ui.post(this::dispose);
        }

        private void dispose() {
            ui.removeCallbacksAndMessages(null);
            script = null;
            WebView old = view;
            view = null;
            try {
                if (old != null) old.destroy();
            } catch (RuntimeException ignored) {
                if (failure == null) failure = "CONVERTER_DESTROY_FAILED";
            } finally {
                complete.countDown();
            }
        }
    }
}
