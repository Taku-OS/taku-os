package org.taku.go2lab;

import android.net.Uri;
import android.webkit.*;
import java.io.*;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Routes WebView requests over the same pinned transport as the native controls.
 * WebResourceRequest omits POST bodies, so fetch stages each body once in memory. */
final class WebTransport {
  private static final String STAGED = "/_go2_post/";
  private final Map<String,byte[]> pending = new LinkedHashMap<>();
  private int buffered;

  @JavascriptInterface public synchronized String stage(String data) {
    if (data.length()>14000000 || pending.size()>=32) return "";
    byte[] bytes=Base64.getDecoder().decode(data);
    if (bytes.length>10485760 || buffered+bytes.length>12582912) return "";
    String id=UUID.randomUUID().toString();
    pending.put(id,bytes);
    buffered+=bytes.length;
    return id;
  }

  @JavascriptInterface public synchronized void discard(String id) { take(id); }
  private synchronized byte[] take(String id) {
    byte[] body=pending.remove(id);
    if(body!=null) buffered-=body.length;
    return body;
  }

  static WebResourceResponse error() {
    return new WebResourceResponse("text/plain","utf-8",503,"Unavailable",
        Collections.emptyMap(),new ByteArrayInputStream(new byte[0]));
  }

  WebResourceResponse load(WebResourceRequest request) {
    if (!"GET".equals(request.getMethod())) return error();
    Uri uri=request.getUrl();
    int port=uri.getPort();
    String path=uri.getEncodedPath();
    HttpURLConnection c=null;
    try {
      byte[] post=null;
      if(path.startsWith(STAGED)) {
        post=take(path.substring(STAGED.length()));
        if(post==null || request.isForMainFrame()) return error();
        path=uri.getQueryParameter("path");
        port=Integer.parseInt(uri.getQueryParameter("port"));
      } else if(uri.getEncodedQuery()!=null) path+="?"+uri.getEncodedQuery();
      c=Session.open(port,path);
      c.setConnectTimeout(1500);
      c.setReadTimeout(75000);
      if(post!=null) {
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type",path.startsWith("/api/audio/import?") ?
            "application/octet-stream":"application/json");
        c.setFixedLengthStreamingMode(post.length);
        try(OutputStream out=c.getOutputStream()) {out.write(post);}
      }
      int status=c.getResponseCode();
      if(status>=300 && status<400) return error();
      Map<String,String> headers=new HashMap<>();
      for(String key:List.of("Content-Security-Policy","X-Content-Type-Options","Cache-Control")) {
        String value=c.getHeaderField(key);
        if(value!=null) headers.put(key,value);
      }
      if(port==18846) headers.put("Access-Control-Allow-Origin","http://127.0.0.1:18845");
      String type=c.getContentType().split(";")[0];
      try(InputStream input=status>=400 ? c.getErrorStream():c.getInputStream()) {
        byte[] data=input.readNBytes(24*1024*1024+1);
        if(data.length>24*1024*1024) return error();
        if("text/html".equals(type)) data=inject(data);
        return new WebResourceResponse(type,type.startsWith("text/")?"UTF-8":null,
            status,status==200?"OK":"Error",headers,new ByteArrayInputStream(data));
      }
    } catch(Exception unavailable) { return error(); }
    finally { if(c!=null)c.disconnect(); }
  }

  static byte[] inject(byte[] html) {
    return new String(html, StandardCharsets.UTF_8).replaceFirst("(?i)<head>",
        "<head><script src=\"/phone-transport.js\"></script>").getBytes(StandardCharsets.UTF_8);
  }
}
