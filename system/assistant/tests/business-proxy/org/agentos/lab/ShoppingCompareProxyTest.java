package org.agentos.lab;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.*;

/** Run in its own JVM. All HTTPS is intercepted before any network connection. */
public final class ShoppingCompareProxyTest {
    private static final AtomicInteger calls = new AtomicInteger();
    private static int status = 200;
    private static String payload;
    private static String observed;
    private static int checks;

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
        checks++;
    }

    private static class Fixture extends HttpURLConnection {
        Fixture(URL url) { super(url); }
        public void connect() { throw new AssertionError("real connection"); }
        public void disconnect() {}
        public boolean usingProxy() { return false; }
        public int getResponseCode() {
            calls.incrementAndGet();
            observed = url.toString();
            check(getRequestMethod().equals("GET") && !getDoOutput(), "read only");
            check(!getInstanceFollowRedirects() && !getUseCaches(), "no credential forwarding or caching");
            check(getConnectTimeout() == 15000 && getReadTimeout() == 15000, "request limits");
            check("Bearer fixture-session".equals(getRequestProperty("Authorization")), "account boundary");
            return status;
        }
        public InputStream getInputStream() {
            return new ByteArrayInputStream(payload.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static void reject(JSONObject request) throws Exception {
        int before = calls.get();
        try {
            new ShoppingCompareProxy().compare(request);
            throw new AssertionError("invalid input accepted");
        } catch (IOException expected) {
            check("SHOPPING_ARGUMENT_INVALID".equals(expected.getMessage()), "reject input");
        }
        check(calls.get() == before, "reject before transport");
    }

    public static void main(String[] args) throws Exception {
        URL.setURLStreamHandlerFactory(protocol -> protocol.equals("https") ? new URLStreamHandler() {
            protected URLConnection openConnection(URL url) { return new Fixture(url); }
        } : null);
        ShoppingCompareProxy client = new ShoppingCompareProxy();
        JSONObject request = new JSONObject().put("query", "Sony WH-1000XM5");
        JSONArray rows = new JSONArray();
        rows.put(new JSONObject().put("source", "invalid").put("title", "discard").put("link", "http://example.com"));
        rows.put(new JSONObject().put("title", "no price").put("link", "https://example.com/item 1|black"));
        for (int i = 7; i > 0; i--) {
            rows.put(new JSONObject().put("title", "model " + i).put("source", "seller " + i)
                    .put("product_link", "https://example.com/item " + i + "|black").put("price", "$" + i + ".95"));
        }
        payload = new JSONObject().put("shopping_results", rows).toString();
        JSONObject answer = client.compare(request);
        check(calls.get() == 1 && observed.equals("https://worker.taku.ai/service/serpapi/search?engine=google_shopping&q=Sony+WH-1000XM5&gl=us&hl=en"), "one fixed destination");
        check(answer.getBoolean("ok") && answer.getBoolean("untrustedSource"), "external results");
        check(!answer.getBoolean("executed") && !answer.getBoolean("autoExecute"), "no follow-up");
        JSONArray offers = answer.getJSONArray("offers");
        check(offers.length() == 5, "bounded list");
        for (int i = 1; i <= 5; i++) {
            JSONObject offer = offers.getJSONObject(i - 1);
            check(offer.getString("url").equals("https://example.com/item%20" + i + "%7Cblack"), "URLs and rank");
            JSONObject price = offer.getJSONObject("price");
            check(price.getInt("scale") == 2 && price.getString("currency").equals("USD")
                    && price.getString("amountMinor").equals(i + "95"), "price and currency");
            check(offer.isNull("shipping") && offer.isNull("tax") && !offer.getBoolean("availabilityVerified"), "no inferred extras");
        }
        payload = "{\"shopping_results\":[]}";
        check(client.compare(new JSONObject().put("query", "A&B + X")).getJSONArray("offers").length() == 0
                && observed.endsWith("&q=A%26B+%2B+X&gl=us&hl=en"), "encoded query and empty results");
        status = 429;
        JSONObject busy = client.compare(request);
        check(!busy.getBoolean("ok") && busy.getString("code").equals("TAKU_PROXY_RATE_LIMITED"), "provider failure");
        check(calls.get() == 3 && !busy.getJSONObject("fallback").getBoolean("executed"), "no retry or automatic search");
        reject(new JSONObject());
        reject(new JSONObject().put("query", "  "));
        reject(new JSONObject().put("query", "x".repeat(301)));
        reject(new JSONObject().put("query", "x").put("imageUrl", "https://example.com/image.jpg"));
        reject(new JSONObject().put("query", "x").put("apparel", true));
        System.out.println("ShoppingCompareProxyTest: " + checks + " checks passed");
    }
}
