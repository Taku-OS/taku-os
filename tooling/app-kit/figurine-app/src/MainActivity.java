package org.agentos.generated.figurine;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Insets;
import android.os.Bundle;
import android.util.Base64;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.ConsoleMessage;
import android.webkit.JavascriptInterface;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.window.OnBackInvokedDispatcher;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONException;
import org.json.JSONObject;

// Hosts the offline viewer of the one figurine packaged in this APK and saves its STL exports.
public final class MainActivity extends Activity {
    private static final String TAG = "TakuFigurine";
    private static final int BACKGROUND = Color.rgb(255, 246, 233);
    private final ArrayDeque<String> commands = new ArrayDeque<>();
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Map<String, Export> exports = new ConcurrentHashMap<>();
    private FrameLayout root;
    private WebView web;
    private Insets safe = Insets.NONE;
    private boolean foreground, pageLoaded;

    // One local STL export that the page streams in chunks; the file is created on the first chunk.
    private static final class Export {
        final String name;
        StlSaver saver;
        Export(String name) { this.name = name; }
    }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        Window window = getWindow();
        WindowManager.LayoutParams params = window.getAttributes();
        params.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        window.setAttributes(params);
        window.setNavigationBarContrastEnforced(false);
        root = new FrameLayout(this);
        root.setBackgroundColor(BACKGROUND);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            // Stable insets keep the layout still when immersive viewing hides the bars.
            safe = insets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            sendInsets();
            return WindowInsets.CONSUMED;
        });
        setContentView(root);
        int light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
        window.getInsetsController().setSystemBarsAppearance(light, light);
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::handleBack);
        loadViewer();
    }

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    private void loadViewer() {
        disposeWeb();
        root.removeAllViews();
        web = new WebView(this);
        final WebView page = web;
        web.addJavascriptInterface(new Bridge(page), "FigurineApp");
        web.setBackgroundColor(BACKGROUND);
        web.setOverScrollMode(View.OVER_SCROLL_NEVER);
        web.setVerticalScrollBarEnabled(false);
        web.setHorizontalScrollBarEnabled(false);
        web.setOnLongClickListener(v -> true);
        web.setLongClickable(false);
        WebSettings settings = web.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setSupportZoom(false);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setBlockNetworkLoads(true);
        settings.setTextZoom(100);
        web.setWebChromeClient(new WebChromeClient() {
            @Override public boolean onConsoleMessage(ConsoleMessage message) {
                if (message.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                    Log.e(TAG, "WebView line " + message.lineNumber() + " " + message.message());
                }
                return true;
            }
        });
        web.setWebViewClient(new WebViewClient() {
            @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                return ViewerAssets.serve(getAssets(), request);
            }
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return !ViewerAssets.HOME.equals(request.getUrl().toString());
            }
            @Override public void onPageStarted(WebView view, String url, Bitmap icon) {
                if (view == web) pageLoaded = false;
            }
            @Override public void onPageFinished(WebView view, String url) {
                if (web != view || !ViewerAssets.HOME.equals(url)) return;
                view.evaluateJavascript("!!window.TakuFigurineHost", result -> {
                    if (view != web) return;
                    if (!"true".equals(result)) {
                        showRetry(view);
                        return;
                    }
                    pageLoaded = true;
                    sendInsets();
                    call("setForeground", String.valueOf(foreground));
                    flushCommands();
                });
            }
            @Override public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (request.isForMainFrame()) showRetry(view);
            }
            @Override public void onReceivedHttpError(WebView view, WebResourceRequest request, WebResourceResponse error) {
                if (request.isForMainFrame()) showRetry(view);
            }
            @Override public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                showRetry(view);
                return true;
            }
        });
        root.addView(web);
        root.requestApplyInsets();
        web.loadUrl(ViewerAssets.HOME);
    }

    // Everything the page may ask for. Calls arrive on the WebView's bridge thread.
    private final class Bridge {
        private final WebView page;
        Bridge(WebView page) { this.page = page; }

        private void ui(Runnable command) {
            runOnUiThread(() -> { if (web == page && !isFinishing()) command.run(); });
        }

        @JavascriptInterface public String language() { return pageLanguage(); }

        @JavascriptInterface public void setImmersive(boolean on) { ui(() -> immersive(on)); }

        @JavascriptInterface public void exportStl(String name) {
            String file = StlSaver.safeName(name);
            String token = UUID.randomUUID().toString();
            exports.put(token, new Export(file));
            try {
                String request = new JSONObject().put("token", token)
                        .put("triangleLimit", StlSaver.MAX_TRIANGLES).toString();
                ui(() -> call("buildStl", request));
            } catch (JSONException e) { throw new IllegalStateException(e); }
        }

        @JavascriptInterface public boolean stlChunk(String token, String base64) {
            Export export = exports.get(token);
            if (export == null) return false;
            try {
                if (export.saver == null) export.saver = new StlSaver(MainActivity.this, export.name);
                byte[] bytes = Base64.decode(base64, Base64.NO_WRAP);
                export.saver.write(bytes, bytes.length);
                return true;
            } catch (IOException | IllegalArgumentException e) {
                failExport(token, failure(e));
                return false;
            }
        }

        @JavascriptInterface public void stlEnd(String token, double length) {
            Export export = exports.remove(token);
            if (export == null || export.saver == null) return;
            io.execute(() -> {
                try (StlSaver saver = export.saver) {
                    saver.finish((long) length);
                    stlResult(saved(export.name));
                } catch (IOException e) {
                    stlResult(failure(e));
                }
            });
        }

        @JavascriptInterface public void stlFailed(String token, String message) {
            try {
                failExport(token, new JSONObject().put("ok", false).put("error", "build").put("message", message));
            } catch (JSONException e) { throw new IllegalStateException(e); }
        }
    }

    // The page words results in its language; the host only reports what happened.
    private static JSONObject saved(String name) {
        try {
            return new JSONObject().put("ok", true).put("name", name);
        } catch (JSONException e) { throw new IllegalStateException(e); }
    }

    private static JSONObject failure(Exception error) {
        try {
            return new JSONObject().put("ok", false)
                    .put("error", error instanceof StlSaver.Failure failure ? failure.code : "save")
                    .put("limit", StlSaver.MAX_TRIANGLES);
        } catch (JSONException e) { throw new IllegalStateException(e); }
    }

    private String pageLanguage() {
        return getResources().getConfiguration().getLocales().get(0).getLanguage();
    }

    private void failExport(String token, JSONObject result) {
        Export export = exports.remove(token);
        if (export == null) return;
        if (export.saver != null) export.saver.close();
        stlResult(result);
    }

    private void stlResult(JSONObject result) {
        runOnUiThread(() -> call("stlSaved", result.toString()));
    }

    private void call(String method, String argument) {
        String script = "window.TakuFigurineHost." + method + "(" + argument + ")";
        if (pageLoaded) web.evaluateJavascript(script, null);
        else commands.add(script);
    }

    private void flushCommands() {
        while (pageLoaded && !commands.isEmpty()) web.evaluateJavascript(commands.remove(), null);
    }

    private void showRetry(WebView view) {
        if (view != web) return;
        disposeWeb();
        Button retry = new Button(this);
        retry.setText(pageLanguage().equals(Locale.CHINESE.getLanguage()) ? "手办展台未能加载，轻触重试" : "Couldn’t load. Tap to retry.");
        retry.setOnClickListener(v -> loadViewer());
        root.addView(retry, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
    }

    private void sendInsets() {
        if (pageLoaded) call("insets", safe.top + "," + safe.right + "," + safe.bottom + "," + safe.left);
    }

    private void immersive(boolean on) {
        WindowInsetsController bars = getWindow().getInsetsController();
        bars.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        if (on) bars.hide(WindowInsets.Type.systemBars());
        else bars.show(WindowInsets.Type.systemBars());
    }

    private void handleBack() {
        if (!pageLoaded) {
            finish();
            return;
        }
        web.evaluateJavascript("window.TakuFigurineHost.back()", handled -> {
            if (!"true".equals(handled)) finish();
        });
    }

    @Override protected void onPause() {
        foreground = false;
        if (pageLoaded) call("setForeground", "false");
        if (web != null) web.onPause();
        super.onPause();
    }

    @Override protected void onResume() {
        super.onResume();
        foreground = true;
        if (web != null) web.onResume();
        if (pageLoaded) call("setForeground", "true");
    }

    private void disposeWeb() {
        pageLoaded = false;
        commands.clear();
        if (web == null) return;
        root.removeView(web);
        web.destroy();
        web = null;
    }

    @Override protected void onDestroy() {
        for (String token : exports.keySet()) {
            Export export = exports.remove(token);
            if (export != null && export.saver != null) export.saver.close();
        }
        io.shutdownNow();
        disposeWeb();
        super.onDestroy();
    }
}
