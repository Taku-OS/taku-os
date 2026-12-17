package org.agentos.webpreview;

import android.content.Context;
import android.graphics.Bitmap;
import android.net.Uri;
import android.net.http.SslError;
import android.os.Message;
import android.view.View;
import android.webkit.*;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;
import java.util.HashMap;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** The same renderer and policies for a test display and a user-opened revision. */
final class WebPage {
    private static final String POLICY = "default-src 'none'; script-src 'self' 'unsafe-inline'; "
            + "style-src 'self' 'unsafe-inline'; img-src 'self' data: blob:; connect-src 'none'; "
            + "worker-src 'none'; frame-src 'none'; object-src 'none'; base-uri 'none'; "
            + "form-action 'none'; frame-ancestors 'none'; sandbox allow-scripts allow-same-origin";
    private static final Map<String, String> HEADERS = Map.of("Content-Security-Policy", POLICY,
            "X-Content-Type-Options", "nosniff", "Cache-Control", "no-store",
            "Referrer-Policy", "no-referrer", "X-DNS-Prefetch-Control", "off");
    private static final Map<String, String> MIME = Map.of("html", "text/html", "js", "text/javascript",
            "mjs", "text/javascript", "css", "text/css", "json", "application/json",
            "png", "image/png", "jpg", "image/jpeg", "jpeg", "image/jpeg", "webp", "image/webp");
    private static final String OBSERVER = """
            <script>
            addEventListener('unhandledrejection', e => console.error('Unhandled rejection',String(e.reason)));
            addEventListener('error', e => console.error(e.message || 'Resource failed',e.lineno || 0),true);
            addEventListener('securitypolicyviolation', e => console.error('Blocked by policy',e.violatedDirective));
            </script>
            """;
    final WebView view;
    private final String origin;
    private final ProjectStore.Snapshot files;
    private final Map<String, String> headers;
    private final Set<String> served = ConcurrentHashMap.newKeySet();
    private volatile boolean decoded;
    final List<String> errors = new ArrayList<>(), logs = new ArrayList<>();
    boolean ready;
    private boolean closed;
    private final android.content.res.AssetManager assets;

    WebPage(Context context, String project, ProjectStore.Snapshot files, Consumer<String> failure) {
        this.files = files;
        assets = context.getAssets();
        origin = "https://app-" + project + ".invalid";
        if (files.blobs().isEmpty()) {
            headers = HEADERS;
        } else {
            var local = new HashMap<>(HEADERS);
            // Fetch is needed for binary data. Only the bound project origin and /claw/ prefix.
            local.put("Content-Security-Policy", POLICY.replace("connect-src 'none'", "connect-src " + origin + "/claw/"));
            headers = Collections.unmodifiableMap(local);
        }
        view = new WebView(context);
        view.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        view.setImportantForContentCapture(View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS);
        view.setLongClickable(false);
        view.setOnLongClickListener(v -> true);
        view.setFilterTouchesWhenObscured(true);
        WebSettings s = view.getSettings();
        s.setBlockNetworkLoads(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        s.setGeolocationEnabled(false);
        s.setJavaScriptCanOpenWindowsAutomatically(false);
        s.setSupportMultipleWindows(true);
        s.setDomStorageEnabled(true);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        s.setJavaScriptEnabled(true);
        CookieManager.getInstance().setAcceptCookie(false);
        WebView.setWebContentsDebuggingEnabled(false);
        view.setDownloadListener((url, agent, disposition, mime, length) -> error("Download denied"));
        view.setWebChromeClient(new WebChromeClient() {
            @Override public boolean onConsoleMessage(ConsoleMessage message) {
                // Scheduling hint only. Diagnostics from untrusted JS are never an authorization.
                if ("claw-assets-ready".equals(message.message()) && message.sourceId() != null
                        && message.sourceId().equals(origin + "/vendor/claw.js")) decoded = true;
                String line = message.lineNumber() + " " + message.message();
                if (message.messageLevel() == ConsoleMessage.MessageLevel.ERROR) error(line);
                else record(logs, line);
                return true;
            }
            @Override public void onPermissionRequest(PermissionRequest request) { request.deny(); }
            @Override public boolean onCreateWindow(WebView v, boolean d, boolean g, Message m) {
                error("Popup denied");
                return false;
            }
            @Override public boolean onJsAlert(WebView v, String url, String text, JsResult result) {
                result.cancel(); error("Use in-page UI"); return true;
            }
            @Override public boolean onJsPrompt(WebView v, String url, String text, String def, JsPromptResult result) {
                result.cancel(); error("Use in-page UI"); return true;
            }
            @Override public boolean onJsConfirm(WebView v, String url, String text, JsResult result) {
                result.cancel(); error("Use in-page UI"); return true;
            }
            @Override public boolean onJsBeforeUnload(WebView v, String url, String text, JsResult result) {
                result.confirm(); return true;
            }
        });
        view.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest request) {
                error("Navigation denied"); return true;
            }
            @Override public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest request) {
                return resource(request);
            }
            @Override public void onPageStarted(WebView v, String url, Bitmap favicon) {
                if (!url.equals(origin + "/index.html")) { v.stopLoading(); error("Unexpected navigation"); }
            }
            @Override public void onPageFinished(WebView v, String url) {
                if (url.equals(origin + "/index.html")) ready = true;
            }
            @Override public void onReceivedError(WebView v, WebResourceRequest request, WebResourceError e) {
                error("Load error " + e.getErrorCode());
            }
            @Override public void onReceivedSslError(WebView v, SslErrorHandler handler, SslError e) {
                handler.cancel(); error("Network denied");
            }
            @Override public boolean onRenderProcessGone(WebView v, RenderProcessGoneDetail detail) {
                if (!closed) failure.accept("RENDERER_STOPPED");
                return true;
            }
        });
    }

    boolean hasModels() { return !files.blobs().isEmpty(); }

    int servedCount() { return served.size(); }

    boolean assetsReady() { return !hasModels() || (decoded && served.containsAll(files.blobs().keySet())); }

    void load() { view.loadUrl(origin + "/index.html"); }

    void destroy() {
        if (closed) return;
        closed = true;
        if (view.getParent() instanceof android.view.ViewGroup parent) parent.removeView(view);
        view.destroy();
    }

    private void error(String message) { record(errors, message); }

    private synchronized void record(List<String> list, String message) {
        if (list.size() < 24) list.add(message.substring(0, Math.min(message.length(), 320)));
    }

    private WebResourceResponse resource(WebResourceRequest request) {
        Uri uri = request.getUrl();
        String path = uri.getEncodedPath();
        if ("GET".equals(request.getMethod()) && "https".equals(uri.getScheme())
                && origin.equals("https://" + uri.getEncodedAuthority())
                && path != null && path.startsWith("/") && uri.getEncodedQuery() == null) {
            String name = path.substring(1);
            if (request.isForMainFrame() == name.equals("index.html")) {
                try {
                    if (name.equals("vendor/three.module.min.js") || name.equals("vendor/three.core.min.js")
                            || (hasModels() && name.equals("vendor/claw.js")))
                        return response("text/javascript", assets.open(name.substring(7)));
                    if (files.blobs().containsKey(name)) {
                        InputStream input = Files.newInputStream(files.blobs().get(name));
                        served.add(name);
                        return response(name.endsWith(".glb") ? "model/gltf-binary" : "image/png", input);
                    }
                    byte[] data = files.source().get(name);
                    if (data != null) {
                        if (name.equals("index.html")) {
                            String html = new String(data, StandardCharsets.UTF_8);
                            // Keep standards mode and install diagnostics before any project script.
                            html = html.replaceFirst("(?i)^\\s*<!doctype\\s+html\\s*>", "");
                            data = ("<!doctype html>" + OBSERVER + html).getBytes(StandardCharsets.UTF_8);
                        }
                        return response(MIME.get(name.substring(name.lastIndexOf('.') + 1)), new ByteArrayInputStream(data));
                    }
                } catch (IOException missing) {
                    error("Library unavailable");
                }
            }
            if ("/favicon.ico".equals(path)) return response("image/x-icon", new ByteArrayInputStream(new byte[0]));
        }
        error("Resource denied or missing " + (path == null ? "" : path));
        return new WebResourceResponse("text/plain", "utf-8", 403, "Denied", HEADERS, new ByteArrayInputStream(new byte[0]));
    }

    private WebResourceResponse response(String mime, InputStream input) {
        return new WebResourceResponse(mime, mime.startsWith("image/") || mime.startsWith("model/")
                ? null : "UTF-8", 200, "OK", headers, input);
    }
}
