package ai.taku.lab.claw;

import android.annotation.SuppressLint;
import android.content.Context;
import android.util.Log;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.util.Map;

/** Offline renderer for one verified Android export. The only app action is a user-initiated share. */
public final class GameView extends WebView {
    private static final String TAG = "ClawLab";
    private final String root;
    private static final String SHARE = "https://claw.invalid/share";
    private static final String CSP = "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; "
            + "img-src data: blob:; connect-src data: blob:; media-src data: blob:; worker-src blob:; "
            + "frame-src 'none'; object-src 'none'; base-uri 'none'; form-action 'none'";
    // Install before the game registers handlers. Never use the URL/text produced by its offline share code.
    private static final String HOOK = """
            <script>
            (() => {
              const action = 'https://claw.invalid/share';
              document.addEventListener('click', event => {
                if (!(event.target instanceof Element) ||
                    !event.target.closest('#share,#invite,#whatsapp,#copy')) return;
                event.preventDefault();
                event.stopImmediatePropagation();
                if (event.isTrusted) location.assign(action);
              }, true);
            })();
            </script>
            """;
    private boolean destroyed;

    @SuppressLint("SetJavaScriptEnabled")
    public GameView(Context c, File htmlFile, String owner, Runnable share) {
        super(c);
        // Chromium stores collection data by origin. Never share it between accounts or editions.
        root = "https://" + Works.hash(owner + "/" + htmlFile.getName()).substring(0, 40) + ".claw.invalid/";
        WebSettings s = getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setBlockNetworkLoads(true);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        s.setJavaScriptCanOpenWindowsAutomatically(false);
        s.setSupportMultipleWindows(false);
        s.setGeolocationEnabled(false);
        setOnLongClickListener(view -> true);
        setDownloadListener((url, userAgent, contentDisposition, mimeType, length) -> {});
        setWebViewClient(new WebViewClient() {
            @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest req) {
                if (req.isForMainFrame() && "GET".equals(req.getMethod()) && root.equals(req.getUrl().toString())) {
                    try {
                        return new WebResourceResponse("text/html", "UTF-8", 200, "OK", Map.of(
                                "Content-Security-Policy", CSP,
                                "X-DNS-Prefetch-Control", "off",
                                "X-Content-Type-Options", "nosniff",
                                "Referrer-Policy", "no-referrer",
                                "Cache-Control", "no-store"), Preview.open(htmlFile, c.getAssets()::open, HOOK));
                    } catch (IOException ignored) {
                        Log.w(TAG, "preview input unavailable");
                    }
                }
                // Never return null, which would ask WebView to use the network.
                return new WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden",
                        Map.of("Cache-Control", "no-store"), new ByteArrayInputStream(new byte[0]));
            }

            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                if (!destroyed && req.isForMainFrame() && req.hasGesture() && !req.isRedirect()
                        && "GET".equals(req.getMethod()) && root.equals(view.getUrl())
                        && SHARE.equals(req.getUrl().toString())) {
                    Log.i(TAG, "preview share tapped");
                    share.run();
                }
                return true;
            }

            @Override public void onPageFinished(WebView view, String url) {
                if (root.equals(url) && !destroyed) {
                    Log.i(TAG, "preview document loaded");
                    checkReady(180);
                }
            }
        });
        loadUrl(root);
    }

    private void checkReady(int attempts) {
        if (destroyed || !root.equals(getUrl())) return;
        evaluateJavascript("!!document.getElementById('loader')?.hidden", value -> {
            if (destroyed) return;
            if ("true".equals(value)) Log.i(TAG, "preview game ready");
            else if (attempts > 0) postDelayed(() -> checkReady(attempts - 1), 500);
            else Log.w(TAG, "preview readiness timeout");
        });
    }

    @Override public void destroy() {
        destroyed = true;
        super.destroy();
    }
}
