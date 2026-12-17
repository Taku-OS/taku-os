package org.agentos.generated.figurine;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Insets;
import android.os.Bundle;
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
import java.util.ArrayDeque;
import java.util.Locale;
import java.util.function.Consumer;
import org.json.JSONException;
import org.json.JSONObject;

// Hosts the offline viewer of the one figurine packaged in this APK and saves its STL exports, for
// the export button and for the Agent alike.
public final class MainActivity extends Activity implements AgentExports.Viewer {
    private static final String TAG = "TakuFigurine";
    private static final int BACKGROUND = Color.rgb(255, 246, 233);
    private final ArrayDeque<String> commands = new ArrayDeque<>();
    private final StlExports exports = new StlExports(this, this::settled);
    private final Consumer<JSONObject> settingsChanged = state -> runOnUiThread(() -> showSettings(state));
    private FrameLayout root;
    // The page on screen and its exports change together, on the UI thread; the Agent reads them
    // from its own thread.
    private WebView web;
    private volatile StlExports.Page page;
    private volatile String viewerState = AgentExports.LOADING;
    private Insets safe = Insets.NONE;
    private boolean foreground, pageLoaded;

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
        FigurineSettings.listen(settingsChanged);
        AgentExports.attach(this);
        loadViewer();
    }

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    private void loadViewer() {
        disposeWeb();
        root.removeAllViews();
        web = new WebView(this);
        page = exports.page();
        viewerState = AgentExports.LOADING;
        web.addJavascriptInterface(new Bridge(web, page), "FigurineApp");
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
        private final WebView view;
        private final StlExports.Page page;
        Bridge(WebView view, StlExports.Page page) {
            this.view = view;
            this.page = page;
        }

        private void ui(Runnable command) {
            runOnUiThread(() -> { if (web == view && !isFinishing()) command.run(); });
        }

        @JavascriptInterface public String language() { return pageLanguage(); }

        @JavascriptInterface public void setImmersive(boolean on) { ui(() -> immersive(on)); }

        @JavascriptInterface public String settings() { return FigurineSettings.read(MainActivity.this).toString(); }

        @JavascriptInterface public String updateSettings(String change) {
            return FigurineSettings.change(MainActivity.this, change).toString();
        }

        // The model is on stage with the current settings applied, or it could not be shown.
        @JavascriptInterface public void ready(boolean shown) {
            ui(() -> viewerState = shown ? AgentExports.READY : AgentExports.UNAVAILABLE);
        }

        @JavascriptInterface public void exportStl() {
            try {
                startExport(page, null);
            } catch (StlExports.Refused refused) {
                if ("busy".equals(refused.code)) ui(() -> call("stlSaved", "{\"ok\":false,\"error\":\"busy\"}"));
            }
        }

        @JavascriptInterface public boolean stlChunk(String token, String base64) {
            return exports.chunk(page, token, base64);
        }

        @JavascriptInterface public void stlEnd(String token, double length) {
            exports.end(page, token, (long) length);
        }

        @JavascriptInterface public void stlFailed(String token, String error, String message) {
            exports.failed(page, token, error, message);
        }
    }

    private String pageLanguage() {
        return getResources().getConfiguration().getLocales().get(0).getLanguage();
    }

    // The export button and the Agent both start here: one snapshot of the settings names the file,
    // cuts the geometry and goes into the result.
    private void startExport(StlExports.Page target, String request) throws StlExports.Refused {
        JSONObject current = FigurineSettings.read(this), settings;
        try {
            settings = new JSONObject().put("height", current.getInt("height")).put("dish", current.getBoolean("dish"));
        } catch (JSONException e) { throw new IllegalStateException(e); }
        if (target == null) throw new StlExports.Refused("closed");
        String build = exports.start(target, settings, request).toString();
        if (request != null) AgentExports.started(request, settings, StlExports.fileName(settings));
        runOnUiThread(() -> { if (page == target && !isDestroyed()) call("buildStl", build); });
    }

    @Override public String state() { return viewerState; }

    @Override public void export(String request) throws AgentExports.Refused {
        try {
            startExport(page, request);
        } catch (StlExports.Refused refused) {
            throw "busy".equals(refused.code)
                    ? new AgentExports.Refused("EXPORT_BUSY", "Another STL export is running")
                    : new AgentExports.Refused("VIEWER_CLOSED", "The viewer page closed");
        }
    }

    // The Agent's request settles here, on the export worker; a result reaches only the page that
    // started the export, while it is still on screen.
    private void settled(StlExports.Page from, String request, JSONObject result) {
        if (request != null) AgentExports.settled(request, result);
        runOnUiThread(() -> { if (from == page && !isDestroyed()) call("stlSaved", result.toString()); });
    }

    private void showSettings(JSONObject state) {
        if (pageLoaded) call("settings", state.toString());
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
        showSettings(FigurineSettings.read(this));
    }

    // Unbinds the page first, so nothing more is delivered to it, then cancels its unfinished exports.
    private void disposeWeb() {
        pageLoaded = false;
        commands.clear();
        if (web == null) return;
        StlExports.Page closed = page;
        root.removeView(web);
        web.destroy();
        web = null;
        page = null;
        viewerState = AgentExports.UNAVAILABLE;
        exports.close(closed);
    }

    @Override protected void onDestroy() {
        AgentExports.detach(this);
        FigurineSettings.unlisten(settingsChanged);
        disposeWeb();
        exports.shutdown();
        super.onDestroy();
    }
}
