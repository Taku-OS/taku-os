// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.data;

import java.io.*;
import java.net.*;
import org.json.JSONObject;

/** Bounded HTTPS; authenticated API calls and uncredentialed media downloads are separate. */
public final class HttpTransport {
    public static final class HttpFailure extends IOException {
        public final int status;
        public HttpFailure(int status) { super(message(status)); this.status = status; }
        private static String message(int status) {
            switch (status) {
                case 401: case 403: return "fal 凭据无效或没有模型调用权限";
                case 402: return "fal 账户余额不足";
                case 400: case 422: return "图片或生成参数被服务拒绝";
                case 429: return "fal 请求过于频繁，请稍后查询原任务";
                default: return "远端服务暂不可用（HTTP " + status + "）";
            }
        }
    }
    public static void checkApiUrl(String value) throws IOException {
        try {
            URI uri = new URI(value);
            if (!"https".equals(uri.getScheme()) || !"queue.fal.run".equals(uri.getHost()) || uri.getUserInfo() != null || uri.getPort() != -1 || uri.getFragment() != null)
                throw new IOException("不接受此模型服务地址");
        } catch (URISyntaxException e) { throw new IOException("模型服务地址无效"); }
    }
    public static void checkMediaUrl(String value) throws IOException {
        try {
            URI uri = new URI(value); String host = uri.getHost();
            boolean allowed = host != null && (host.equals("cdn.fashn.ai") || host.equals("media.fashn.ai") || host.equals("fal.media") || host.endsWith(".fal.media"));
            if (!"https".equals(uri.getScheme()) || !allowed || uri.getUserInfo() != null || uri.getPort() != -1 || uri.getFragment() != null)
                throw new IOException("结果图片地址不在可信范围");
        } catch (URISyntaxException e) { throw new IOException("结果图片地址无效"); }
    }
    private HttpURLConnection open(String url) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(15000); connection.setReadTimeout(45000); connection.setInstanceFollowRedirects(false);
        connection.setRequestProperty("Accept", "application/json"); return connection;
    }
    public JSONObject json(String method, String url, JSONObject body, String key) throws IOException {
        checkApiUrl(url); HttpURLConnection connection = open(url);
        try {
            connection.setRequestMethod(method); connection.setRequestProperty("Authorization", "Key " + key);
            if (body != null) {
                byte[] bytes = body.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
                connection.setDoOutput(true); connection.setFixedLengthStreamingMode(bytes.length);
                connection.setRequestProperty("Content-Type", "application/json");
                connection.setRequestProperty("X-Fal-No-Retry", "1");
                connection.setRequestProperty("X-Fal-Request-Start-Timeout", "120");
                try (OutputStream out = connection.getOutputStream()) { out.write(bytes); }
            }
            int code = connection.getResponseCode();
            if (code < 200 || code >= 300) throw new HttpFailure(code);
            try (InputStream in = connection.getInputStream()) {
                return new JSONObject(new String(readBounded(in, 2 * 1024 * 1024), java.nio.charset.StandardCharsets.UTF_8));
            } catch (org.json.JSONException e) { throw new IOException("服务响应格式无效"); }
        } finally { connection.disconnect(); }
    }
    public void download(String url, File output) throws IOException {
        checkMediaUrl(url); HttpURLConnection connection = open(url);
        try {
            int code = connection.getResponseCode(); if (code != 200) throw new HttpFailure(code);
            String mime = connection.getContentType();
            if (mime == null || !(mime.startsWith("image/png") || mime.startsWith("image/jpeg") || mime.startsWith("image/webp"))) throw new IOException("结果不是支持的图片");
            try (InputStream in = connection.getInputStream(); OutputStream out = new FileOutputStream(output)) { copyBounded(in, out, 20 * 1024 * 1024); }
        } finally { connection.disconnect(); }
    }
    public static byte[] readBounded(InputStream in, int limit) throws IOException { ByteArrayOutputStream out = new ByteArrayOutputStream(); copyBounded(in, out, limit); return out.toByteArray(); }
    public static void copyBounded(InputStream in, OutputStream out, int limit) throws IOException {
        byte[] buffer = new byte[8192]; int read, total = 0;
        while ((read = in.read(buffer)) != -1) { total += read; if (total > limit) throw new IOException("文件超过大小限制"); out.write(buffer, 0, read); }
        if (total == 0) throw new IOException("文件为空");
    }
}
