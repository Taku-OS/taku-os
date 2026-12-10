package org.agentos.agent.home.ui;

import android.annotation.SuppressLint;
import android.content.Context;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import java.util.function.Consumer;

/** Official players only. Remote documents have no native JavaScript bridge or local file access. */
public final class InlineVideoPlayer extends WebView {
    private final String descriptor;
    public static boolean valid(String value) {
        return value!=null && value.matches("youtube/[A-Za-z0-9_-]{11}");
    }
    @SuppressLint("SetJavaScriptEnabled")
    InlineVideoPlayer(Context context, String value, Consumer<InlineVideoPlayer> onRendererGone) {
        super(context);
        if (!valid(value)) throw new IllegalArgumentException("Invalid media identity");
        descriptor=value;
        WebSettings settings=getSettings(); settings.setJavaScriptEnabled(true); settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(false); settings.setAllowContentAccess(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        // This view is created exclusively after a tap. The embed can still require its own play gesture.
        settings.setMediaPlaybackRequiresUserGesture(false);
        setBackgroundColor(0xff151515);
        setWebChromeClient(new WebChromeClient());
        setWebViewClient(new WebViewClient(){
            @Override public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                onRendererGone.accept(InlineVideoPlayer.this);
                return true;
            }

            @Override public boolean shouldOverrideUrlLoading(WebView v,WebResourceRequest r) {
                return r.isForMainFrame() || !"https".equals(r.getUrl().getScheme());
            }
        });
    }
    public void start() {
        String id=descriptor.substring(descriptor.indexOf('/')+1);
        String origin="https://"+getContext().getPackageName();
        String api="https://www.youtube.com/iframe_api";
        String setup=
            "window.onYouTubeIframeAPIReady=()=>{let p=new YT.Player('player',{width:'100%',height:'100%',videoId:'"+id+
            "',playerVars:{playsinline:1,origin:location.origin},events:{onReady:()=>{window.play=()=>p.playVideo();window.pause=()=>p.pauseVideo();p.playVideo()},"+
            "onStateChange:e=>{window.takuState=e.data===1?'playing':e.data===0?'ended':'paused'},onError:fail}})};";
        String page="<!doctype html><html><head><meta name='viewport' content='width=device-width,initial-scale=1'><style>"+
            "html,body,#player,iframe{width:100%;height:100%;margin:0;border:0;overflow:hidden;background:#151515}</style></head>"+
            "<body><div id='player'></div><script>window.takuState='loading';function fail(){window.takuState='error'};"+setup+
            "setTimeout(()=>{if(window.takuState==='loading')fail()},18000)</script><script src='"+api+"' onerror='fail()'></script></body></html>";
        loadDataWithBaseURL(origin+"/",page,"text/html","UTF-8",null);
    }
    public void command(String command) {
        if ("play".equals(command)||"pause".equals(command)) evaluateJavascript("window."+command+" && window."+command+"()",null);
    }
}
