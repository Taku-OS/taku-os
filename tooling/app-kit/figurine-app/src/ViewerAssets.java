package org.agentos.generated.figurine;

import android.content.res.AssetManager;
import android.net.Uri;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;

// Serves the packaged viewer and figurine from a virtual HTTPS origin, so the page's ES modules
// load under one same-origin policy. Everything comes from the APK's assets:
//   /viewer/...    the fixed viewer template and its vendored three.js modules
//   /figurine/...  figurine.json, model.glb and reference.jpg of this build
final class ViewerAssets {
    private static final String HOST = "appassets.androidplatform.net";
    static final String HOME = "https://" + HOST + "/viewer/index.html";
    private static final Pattern PATH = Pattern.compile("/(viewer|figurine)(/[A-Za-z0-9_-]+)*/[A-Za-z0-9_.-]+");
    private static final Map<String, String> TYPES = Map.of(
            "html", "text/html", "js", "text/javascript", "css", "text/css", "json", "application/json",
            "glb", "model/gltf-binary", "jpg", "image/jpeg", "woff2", "font/woff2");

    static WebResourceResponse serve(AssetManager assets, WebResourceRequest request) {
        Uri uri = request.getUrl();
        String path = uri.getEncodedPath();
        if (!"GET".equals(request.getMethod()) || !"https".equals(uri.getScheme())
                || !HOST.equals(uri.getEncodedAuthority()) || path == null || !PATH.matcher(path).matches()
                || path.contains("..")) return missing();
        String type = TYPES.get(path.substring(path.lastIndexOf('.') + 1));
        if (type == null) return missing();
        try {
            InputStream stream = assets.open(path.substring(1), AssetManager.ACCESS_STREAMING);
            Map<String, String> headers = new HashMap<>();
            headers.put("Cache-Control", "no-store");
            headers.put("X-Content-Type-Options", "nosniff");
            headers.put("Content-Length", Long.toString(stream.available()));
            String charset = type.startsWith("text/") || type.equals("application/json") ? StandardCharsets.UTF_8.name() : null;
            return new WebResourceResponse(type, charset, 200, "OK", headers, stream);
        } catch (IOException absent) {
            return missing();
        }
    }

    private static WebResourceResponse missing() {
        return new WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", null, new ByteArrayInputStream(new byte[0]));
    }

    private ViewerAssets() {}
}
