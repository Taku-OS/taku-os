package org.taku.cardrenderer;

import android.app.Service;
import static org.agentos.agent.home.feed.CardRendererMessages.*;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.hardware.display.DisplayManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.net.Uri;
import android.os.*;
import android.view.*;
import android.webkit.*;
import androidx.webkit.WebViewAssetLoader;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import org.json.JSONObject;

/** One surface and message endpoint per mounted document. Only the signed Home app can bind. */
public final class CardService extends Service {
    private static final String HOME = "org.agentos.agent";
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<IBinder,Page> pages = new HashMap<>();
    private final Messenger service = new Messenger(new Handler(Looper.getMainLooper(), this::receive));

    // This instance has never loaded authored code. Discard it when the request goes away.
    private WebView spare;
    private Context window(int id) {
        Display display = getSystemService(DisplayManager.class).getDisplay(id);
        return createDisplayContext(display).createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION,null);
    }

    @Override public IBinder onBind(Intent intent) { return service.getBinder(); }
    @Override public void onDestroy() {
        for (Page page : new ArrayList<>(pages.values())) page.close();
        if (spare != null) spare.destroy();
        super.onDestroy();
    }
    private boolean receive(Message m) {
        PackageManager pm = getPackageManager();
        if (m.replyTo == null || !Arrays.equals(pm.getPackagesForUid(m.sendingUid), new String[]{HOME})
                || pm.checkSignatures(HOME,"android") != PackageManager.SIGNATURE_MATCH) return true;
        IBinder key = m.replyTo.getBinder();
        Page page = pages.get(key);
        try {
            if (m.what == WARM) {
                if (spare == null && pages.size() < 5) {
                    WebView blank = new WebView(window(0));
                    spare = blank;
                    main.postDelayed(() -> {
                        if (spare == blank) { spare = null; blank.destroy(); }
                    }, 8000);
                }
                return true;
            }
            // A Feed full of cards and a draft take up the seven. What is read or tried out for a moment has room beside them.
            if ((m.what == MOUNT || m.what == PREVIEW || m.what == LOCAL_ACTION) && page == null && pages.size() < (m.what == MOUNT ? 7 : 9)) {
                page = new Page(m.replyTo);
                pages.put(key,page);
                key.linkToDeath(page,0);
                page.create(m);
            } else if (page != null && m.what == MESSAGE && page.port != null) {
                String value = m.getData().getString("json");
                JSONObject body = new JSONObject(value);
                if ("attach".equals(body.optString("event"))) {
                    page.behavior = body.getString("script");
                    body.remove("script");
                    value = body.toString();
                }
                page.port.postMessage(new WebMessage(value));
            } else if (page != null && m.what == CLOSE) page.close();
            else if (page != null && m.what == RESIZE) page.host.relayout(m.arg1,m.arg2);
            else if (page != null && m.what == TOUCH) {
                MotionEvent touch = m.getData().getParcelable("touch", MotionEvent.class);
                if (touch != null) {
                    try { page.view.dispatchTouchEvent(touch); }
                    finally { touch.recycle(); }
                }
            } else if (m.what == MOUNT || m.what == PREVIEW || m.what == LOCAL_ACTION) reply(m.replyTo,CLOSE,null);
        } catch (Exception | LinkageError failure) {
            android.util.Log.w("CardSurface","Cannot create surface: "+failure.getClass().getSimpleName()+" "+failure.getStackTrace()[0]);
            if (page != null) page.close();
            reply(m.replyTo,CLOSE,null);
        }
        return true;
    }
    static void reply(Messenger client,int what,Bundle data) {
        Message m = Message.obtain();
        m.what = what;
        m.setData(data);
        try { client.send(m); } catch (RemoteException ignored) { }
    }

    /** What every page may do. WebAdmissionTest loads the same page under the same policy. */
    static String policy(String nonce) {
        return org.agentos.webpreview.WebSandbox.POLICY +
            "; script-src 'nonce-"+nonce+"' 'strict-dynamic'; img-src data: blob:; font-src 'self'";
    }

    /** One ordinary page as its author wrote it, see host.js. */
    private static boolean plain(JSONObject doc) { return "taku-page-1".equals(doc.optString("format")); }

    static String page(JSONObject doc, String nonce) {
        String size = doc.optString("size");
        // A card saved before sizes keeps the page it was made for: its own stylesheet and the system fonts.
        boolean sized = size.matches("large|medium|small");
        // Its stylesheet carries the library's token names; the element copies the rest into its shadow root.
        // A draft may turn out to hold one, and always covers the whole card.
        boolean draft = doc.optBoolean("draft");
        boolean component = sized && (draft || doc.optString("html").contains("<taku-component"));
        return "<!doctype html><html data-taku-theme=light"+(sized ? " data-theme=light data-size="+size+(component ? " data-component" : "")+(draft ? " data-draft" : "") : "")+"><meta charset=utf-8><meta name=viewport content='width=device-width,initial-scale=1,user-scalable=no'>"+
            "<link rel=stylesheet href=/tokens.css>"+(sized ? "<link rel=stylesheet href=/fonts.css>"+(component ? "<link rel=stylesheet href=/components.css>" : "")+"<link rel=stylesheet href=/base.css>" : "<link rel=stylesheet href=/base-unsized.css>")+"<link rel=stylesheet href=/card.css>"+
            "<body>"+(plain(doc) ? plainBody(doc,nonce) : "<main></main><script nonce='"+nonce+"' src=/bootstrap.js></script>");
    }

    private static String plainBody(JSONObject doc, String nonce) {
        String boot = "{\"store\":"+doc.optJSONObject("state")+",\"sources\":"+doc.optJSONArray("sources")+"}";
        return doc.optString("html")+"<script nonce='"+nonce+"'>window.__boot="+boot.replace("<","\\u003c")+"</script>"+
            "<script nonce='"+nonce+"' src=/host.js></script>"+
            (doc.isNull("script") ? "" : "<script nonce='"+nonce+"'"+(doc.optBoolean("module") ? " type=module" : "")+" src=/behavior.js></script>");
    }

    private final class Page implements IBinder.DeathRecipient {
        final Messenger client;
        final String domain = UUID.randomUUID()+".invalid";
        final String origin = "https://"+domain;
        final String nonce = UUID.randomUUID().toString();
        SurfaceControlViewHost host;
        WebView view;
        WebMessagePort port;
        volatile boolean closed;
        final long created = SystemClock.elapsedRealtime();
        long constructed, loaded;
        long rateWindow;
        int messages;
        volatile String behavior;
        Page(Messenger client) { this.client = client; }
        public void binderDied() { main.post(this::close); }
        void close() {
            if (closed) return;
            closed = true;
            pages.remove(client.getBinder(),this);
            client.getBinder().unlinkToDeath(this,0);
            if (port != null) port.close();
            if (host != null) host.release();
            if (view != null) view.destroy();
        }

        WebResourceResponse resource(String path, JSONObject doc) {
            // Without allow-forms a page never hears of its own submit. form-action still sends nothing anywhere.
            String policy = plain(doc) ? policy(nonce).replace("allow-scripts","allow-scripts allow-forms") : policy(nonce);
            Map<String,String> headers = Map.of("Content-Security-Policy",policy,"Cache-Control","no-store",
                "X-Content-Type-Options","nosniff","Permissions-Policy",
                "accelerometer=(), gyroscope=(), magnetometer=(), camera=(), microphone=(), geolocation=(), clipboard-read=(), clipboard-write=(), payment=()");
            try {
                String type = path.endsWith(".css") ? "text/css" : path.endsWith(".js") ? "text/javascript" : path.endsWith(".ttf") ? "font/ttf" : "text/html";
                if (path.matches("fonts/[a-z_]+\\.ttf")) return new WebResourceResponse(type,null,200,"OK",headers,getAssets().open(path));
                InputStream bytes = switch (path) {
                    case "index.html" -> text(page(doc,nonce));
                    case "tokens.css", "fonts.css", "base.css", "base-unsized.css", "bootstrap.js", "host.js", "components.css", "components.js" -> getAssets().open(path);
                    case "card.css" -> text(doc.optString("css"));
                    case "presentation.js" -> text(doc.optString("presentation"));
                    case "behavior.js" -> behavior == null ? null : text(behavior);
                    default -> null;
                };
                if (bytes != null) return new WebResourceResponse(type,"UTF-8",200,"OK",headers,bytes);
            } catch (IOException ignored) { }
            return denied();
        }
        /** The answer with a digest of every pixel the page has drawn, or as it was when it has none. */
        String pictured(String answer) {
            Bitmap picture = Bitmap.createBitmap(view.getWidth(),view.getHeight(),Bitmap.Config.ARGB_8888);
            try {
                view.draw(new Canvas(picture));
                ByteBuffer pixels = ByteBuffer.allocate(picture.getByteCount());
                picture.copyPixelsToBuffer(pixels);
                JSONObject body = new JSONObject(answer);
                if (body.optBoolean("ok")) body.put("picture",HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(pixels.array())));
                return body.toString();
            } catch (org.json.JSONException | java.security.GeneralSecurityException unreadable) { return answer; }
            finally { picture.recycle(); }
        }
        void create(Message m) throws Exception {
            JSONObject doc = new JSONObject(m.getData().getString("json"));
            behavior = doc.isNull("script") ? null : doc.optString("script");
            Context context = window(m.getData().getInt("display"));
            doc.put("preview",m.what == PREVIEW);
            doc.remove("localAction");
            if (m.what == LOCAL_ACTION)
                doc.put("localAction",new JSONObject(m.getData().getString("localAction")));
            if (m.what == MOUNT) host = new SurfaceControlViewHost(context,context.getDisplay(),m.getData().getBinder("token"));
            if (m.what == PREVIEW && spare != null) {
                view = spare;
                spare = null;
            } else view = new WebView(context);
            constructed = SystemClock.elapsedRealtime();
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.MUTE_AUDIO)) throw new IOException("Mute unavailable");
            WebViewCompat.setAudioMuted(view,true);
            WebSettings s = view.getSettings();
            s.setBlockNetworkLoads(true);
            s.setAllowContentAccess(false);
            s.setAllowFileAccess(false);
            s.setCacheMode(WebSettings.LOAD_NO_CACHE);
            s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
            s.setGeolocationEnabled(false);
            s.setSupportMultipleWindows(true);
            s.setJavaScriptEnabled(true);
            CookieManager.getInstance().setAcceptCookie(false);
            view.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
            view.setImportantForContentCapture(View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS);
            view.setFilterTouchesWhenObscured(true);
            view.setOnLongClickListener(v -> true);
            view.setDownloadListener((u,a,d,t,l) -> {});
            view.setWebChromeClient(new WebChromeClient() {
                @Override public void onPermissionRequest(PermissionRequest r) { r.deny(); }
                @Override public boolean onJsAlert(WebView v,String u,String t,JsResult r) { r.cancel(); return true; }
                @Override public boolean onJsConfirm(WebView v,String u,String t,JsResult r) { r.cancel(); return true; }
                @Override public boolean onJsPrompt(WebView v,String u,String t,String d,JsPromptResult r) { r.cancel(); return true; }
            });
            WebViewAssetLoader loader = new WebViewAssetLoader.Builder().setDomain(domain)
                .addPathHandler("/", path -> resource(path,doc)).build();
            view.setWebViewRenderProcessClient(new WebViewRenderProcessClient() {
                @Override public void onRenderProcessUnresponsive(WebView v, WebViewRenderProcess process) {
                    if (closed) return;
                    reply(client,CLOSE,null);
                    close();
                    if (process != null) process.terminate();
                }
                @Override public void onRenderProcessResponsive(WebView v, WebViewRenderProcess process) {}
            });
            view.setWebViewClient(new WebViewClient() {
                @Override public boolean shouldOverrideUrlLoading(WebView v,WebResourceRequest r) { return true; }
                @Override public WebResourceResponse shouldInterceptRequest(WebView v,WebResourceRequest r) {
                    WebResourceResponse response = loader.shouldInterceptRequest(r.getUrl());
                    return response == null ? denied() : response;
                }
                @Override public boolean onRenderProcessGone(WebView v,RenderProcessGoneDetail detail) {
                    reply(client,CLOSE,null);
                    close();
                    return true;
                }
                @Override public void onPageFinished(WebView v,String url) {
                    if (closed || port != null || !url.equals(origin+"/index.html")) return;
                    loaded = SystemClock.elapsedRealtime();
                    WebMessagePort[] channel = view.createWebMessageChannel();
                    port = channel[0];
                    port.setWebMessageCallback(new WebMessagePort.WebMessageCallback() {
                        @Override public void onMessage(WebMessagePort p,WebMessage message) {
                            String data = message.getData();
                            if (closed || data == null) return;
                            long now = SystemClock.elapsedRealtime();
                            if (now-rateWindow >= 1000) { rateWindow = now; messages = 0; }
                            if (data.length() > 65536 || ++messages > 160) {
                                reply(client,CLOSE,null);
                                close();
                                return;
                            }
                            Bundle body = new Bundle();
                            body.putString("json",data);
                            String event;
                            try { event = new JSONObject(data).optString("event"); }
                            catch (org.json.JSONException malformed) { return; }
                            if ("review".equals(event) || "ready".equals(event)) {
                                android.util.Log.i("CardSurface",event+" createMs="+(constructed-created)+
                                    " loadMs="+(loaded-constructed)+" bootstrapMs="+(now-loaded));
                            }
                            if (host != null && ("ready".equals(event) || "frame".equals(event) || "attached".equals(event) || "drawn".equals(event))) {
                                view.postVisualStateCallback(now,new WebView.VisualStateCallback() {
                                    @Override public void onComplete(long ignored) {
                                        if (!closed) reply(client,MESSAGE,body);
                                    }
                                });
                            } else if (doc.optBoolean("look") && "review".equals(event)) {
                                view.postVisualStateCallback(now,new WebView.VisualStateCallback() {
                                    @Override public void onComplete(long ignored) {
                                        if (closed) return;
                                        body.putString("json",pictured(data));
                                        reply(client,MESSAGE,body);
                                    }
                                });
                            } else reply(client,MESSAGE,body);
                        }
                    });
                    view.postWebMessage(new WebMessage(doc.toString(),new WebMessagePort[]{channel[1]}),Uri.parse(origin));
                }
            });
            if (m.what != MOUNT) {
                JSONObject room = doc.optJSONObject("viewport");
                float density = getResources().getDisplayMetrics().density;
                int width = Math.round((room == null ? 340 : room.getInt("width"))*density);
                int height = Math.round((room == null ? 400 : room.getInt("height"))*density);
                view.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height,View.MeasureSpec.EXACTLY));
                view.layout(0,0,width,height);
                view.loadUrl(origin+"/index.html");
                return;
            }
            host.setView(view,m.arg1,m.arg2);
            Bundle surface = new Bundle();
            surface.putParcelable("surface",host.getSurfacePackage());
            reply(client,MOUNT,surface);
            view.loadUrl(origin+"/index.html");
        }
    }

    private static InputStream text(String value) { return new ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8)); }
    private static WebResourceResponse denied() {
        return new WebResourceResponse("text/plain","UTF-8",403,"Denied",Map.of(),text(""));
    }
}
