package org.taku.weather;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

final class WeatherHttp {
    private static final int LIMIT = 256 * 1024;

    static JSONObject fetch(String url) throws Exception {
        return fetch((HttpURLConnection) new URL(url).openConnection());
    }

    static JSONObject fetch(HttpURLConnection connection) throws Exception {
        long start = System.nanoTime();
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(10_000);
        connection.setReadTimeout(10_000);
        try {
            if (Thread.interrupted()) throw new InterruptedException();
            int status = connection.getResponseCode();
            if (status != 200) throw new IOException("HTTP_" + status);
            if (connection.getContentLengthLong() > LIMIT) throw new IOException("RESPONSE_TOO_LARGE");
            try (InputStream input = connection.getInputStream()) {
                byte[] bytes = new byte[LIMIT + 1];
                int size = 0;
                while (true) {
                    if (Thread.interrupted()) throw new InterruptedException();
                    if (System.nanoTime() - start > TimeUnit.SECONDS.toNanos(20)) throw new IOException("WEATHER_TIMEOUT");
                    int n = input.read(bytes, size, bytes.length - size);
                    if (n == -1) return new JSONObject(new String(bytes, 0, size, StandardCharsets.UTF_8));
                    size += n;
                    if (size > LIMIT) throw new IOException("RESPONSE_TOO_LARGE");
                }
            }
        } finally { connection.disconnect(); }
    }
}
