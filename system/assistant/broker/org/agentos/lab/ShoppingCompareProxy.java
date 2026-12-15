package org.agentos.lab;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.*;

/**
 * Read-only Google Shopping price comparison via the existing authenticated
 * Taku Proxy SerpAPI route (`/service/serpapi/search`). Only the Taku backend holds SERP_API_KEY.
 */
final class ShoppingCompareProxy {
    static final String SERPAPI_PATH = "/service/serpapi/search";
    private static final int MAX_OFFERS = 5;
    private static final Pattern NUMBER_TOKEN = Pattern.compile("([0-9][0-9,]*(?:\\.[0-9]{1,2})?)");

    interface Lookup { JSONObject call(JSONObject body) throws Exception; }
    private final Lookup lookup;

    ShoppingCompareProxy() { this(ShoppingCompareProxy::callLiveSerpApi); }
    ShoppingCompareProxy(Lookup lookup) { this.lookup = lookup; }

    static JSONObject schema() throws Exception {
        return new JSONObject().put("query", UiCardRequest.string(1, 300));
    }

    static void validate(JSONObject args) throws Exception {
        try {
            UiCardRequest.validateSchema(args, UiCardRequest.object(schema(), new JSONArray().put("query")));
            if (args.getString("query").isBlank() || args.getString("query").indexOf(0) >= 0) throw new IllegalArgumentException();
        } catch (Exception invalid) { throw new IOException("SHOPPING_ARGUMENT_INVALID"); }
    }

    private static JSONObject callLiveSerpApi(JSONObject body) throws Exception {
        TakuBusinessProxy proxy = new TakuBusinessProxy();
        JSONArray combinedOffers = new JSONArray();
        String query = body.getString("query");
        String shopPath = SERPAPI_PATH + "?engine=google_shopping&q=" + TakuBusinessProxy.encode(query)
                + "&gl=us&hl=en";
        JSONObject shopResp = proxy.call(shopPath, "GET");
        JSONArray results = shopResp.optJSONArray("shopping_results");
        if (results != null) {
            for (int i = 0; i < results.length(); i++) {
                JSONObject offer = normalizeSerpOffer(results.optJSONObject(i), "google_shopping");
                if (offer != null) combinedOffers.put(offer);
            }
        }
        return new JSONObject().put("ok", true).put("offers", dedupeAndRank(combinedOffers));
    }

    static JSONObject normalizeSerpOffer(JSONObject raw, String sourceEngine) throws Exception {
        if (raw == null) return null;
        String url = sanitizePublicUrl(raw.optString("product_link", ""));
        if (url == null) url = sanitizePublicUrl(raw.optString("link", ""));
        if (url == null) return null;
        String title = raw.optString("title", "").trim();
        if (title.isBlank()) return null;
        if (title.length() > 300) title = title.substring(0, 300);
        String merchant = raw.optString("source", raw.optString("merchant", "")).trim();
        if (merchant.length() > 200) merchant = merchant.substring(0, 200);
        JSONObject offer = new JSONObject()
                .put("title", title)
                .put("merchant", merchant)
                .put("url", url)
                .put("engine", sourceEngine);
        JSONObject price = extractPrice(raw);
        if (price != null) offer.put("price", price);
        String thumb = sanitizePublicUrl(raw.optString("thumbnail", ""));
        if (thumb != null) offer.put("thumbnailUrl", thumb);
        return offer;
    }

    private static JSONObject extractPrice(JSONObject raw) throws Exception {
        if (raw.has("extracted_price") && raw.opt("extracted_price") instanceof Number num) {
            return minorUnits(num.doubleValue(), inferCurrency(raw.optString("price", "$")));
        }
        Object pObj = raw.opt("price");
        if (pObj instanceof JSONObject priceObj) {
            if (priceObj.has("amountMinor") && priceObj.has("currency") && priceObj.has("scale")) return priceObj;
            if (priceObj.has("extracted_value") && priceObj.opt("extracted_value") instanceof Number num) {
                return minorUnits(num.doubleValue(), inferCurrency(priceObj.optString("currency", priceObj.optString("value", "$"))));
            }
            String val = priceObj.optString("value", "");
            if (!val.isBlank()) return parsePriceString(val);
        } else if (pObj instanceof String s && !s.isBlank()) {
            return parsePriceString(s);
        }
        return null;
    }

    private static JSONObject parsePriceString(String raw) throws Exception {
        Matcher m = NUMBER_TOKEN.matcher(raw);
        if (!m.find()) return null;
        double value = Double.parseDouble(m.group(1).replace(",", ""));
        return minorUnits(value, inferCurrency(raw));
    }

    private static JSONObject minorUnits(double value, String currency) throws Exception {
        if (!Double.isFinite(value) || value < 0 || value > 1_000_000_000d) return null;
        BigDecimal cents = BigDecimal.valueOf(value).movePointRight(2).setScale(0, RoundingMode.HALF_UP);
        return new JSONObject()
                .put("amountMinor", cents.toPlainString())
                .put("currency", currency)
                .put("scale", 2);
    }

    private static String inferCurrency(String hint) {
        if (hint == null) return "USD";
        String u = hint.toUpperCase(Locale.ROOT);
        if (u.contains("EUR") || hint.contains("€")) return "EUR";
        if (u.contains("GBP") || hint.contains("£")) return "GBP";
        if (u.contains("JPY") || hint.contains("¥") && u.contains("JP")) return "JPY";
        if (u.contains("CNY") || u.contains("RMB") || hint.contains("¥")) return "CNY";
        if (u.contains("CAD") || u.contains("C$")) return "CAD";
        return "USD";
    }

    private static JSONArray dedupeAndRank(JSONArray rawOffers) throws Exception {
        Map<String, JSONObject> byUrl = new LinkedHashMap<>();
        for (int i = 0; i < rawOffers.length(); i++) {
            JSONObject o = rawOffers.getJSONObject(i);
            String key = o.getString("url");
            if (!byUrl.containsKey(key) || (!byUrl.get(key).has("price") && o.has("price"))) {
                byUrl.put(key, o);
            }
        }
        List<JSONObject> list = new ArrayList<>(byUrl.values());
        list.sort(Comparator.comparingLong(o -> {
            JSONObject p = o.optJSONObject("price");
            if (p == null) return Long.MAX_VALUE;
            try { return Long.parseLong(p.optString("amountMinor", String.valueOf(Long.MAX_VALUE))); }
            catch (NumberFormatException ignored) { return Long.MAX_VALUE; }
        }));
        JSONArray out = new JSONArray();
        for (int i = 0; i < Math.min(MAX_OFFERS, list.size()); i++) out.put(list.get(i));
        return out;
    }

    JSONObject compare(JSONObject args) throws Exception {
        validate(args);
        long started = System.nanoTime();
        JSONObject out = new JSONObject().put("provider", "taku_proxy_serpapi").put("executed", false)
                .put("autoExecute", false).put("untrustedSource", true).put("query", args.getString("query"));
        try {
            JSONObject body = new JSONObject(args.toString()).put("limit", MAX_OFFERS)
                    .put("sources", new JSONArray().put("google_shopping"));
            JSONObject result = lookup.call(body);
            JSONArray rawOffers = null;
            if (result != null && result.optBoolean("ok") && result.opt("offers") instanceof JSONArray offers) {
                rawOffers = offers;
            }
            if (rawOffers == null || rawOffers.length() > MAX_OFFERS) throw new IOException("SHOPPING_RESPONSE_INVALID");
            JSONArray normalized = new JSONArray();
            for (int i = 0; i < rawOffers.length(); i++) {
                JSONObject item = rawOffers.getJSONObject(i);
                String url = item.optString("url"), title = item.optString("title"), merchant = item.optString("merchant");
                if (!publicUrl(url) || title.isBlank() || title.length() > 300 || merchant.length() > 200)
                    throw new IOException("SHOPPING_RESPONSE_INVALID");
                JSONObject offer = new JSONObject().put("title", title).put("merchant", merchant).put("url", url);
                if (item.has("engine")) offer.put("engine", item.getString("engine"));
                if (item.has("thumbnailUrl") && publicUrl(item.optString("thumbnailUrl"))) {
                    offer.put("thumbnailUrl", item.getString("thumbnailUrl"));
                }
                if (item.has("price")) {
                    JSONObject price = item.getJSONObject("price");
                    if (!(price.opt("amountMinor") instanceof String amount) || !amount.matches("[0-9]{1,15}")
                            || !price.optString("currency").matches("[A-Z]{3}")
                            || !(price.opt("scale") instanceof Integer scale) || scale < 0 || scale > 6)
                        throw new IOException("SHOPPING_RESPONSE_INVALID");
                    offer.put("price", new JSONObject().put("amountMinor", amount).put("currency", price.getString("currency")).put("scale", scale));
                }
                offer.put("shipping", JSONObject.NULL).put("tax", JSONObject.NULL).put("availabilityVerified", false);
                normalized.put(offer);
            }
            out.put("ok", true).put("offers", normalized);
        } catch (InterruptedException stopped) { throw stopped; }
        catch (Exception unavailable) {
            String code = unavailable instanceof TakuBusinessProxy.Failure failure
                    ? (failure.status == 404 || failure.status == 501 || failure.status == 503 ? "SHOPPING_PROXY_UNCONFIGURED" : failure.getMessage())
                    : "SHOPPING_UNAVAILABLE";
            out.put("ok", false).put("code", code).put("offers", new JSONArray())
                    .put("fallback", new JSONObject().put("type", "web_search").put("query", args.getString("query") + " compare prices")
                            .put("executed", false).put("autoExecute", false));
        }
        return out.put("elapsedMs", java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
    }

    /**
     * Percent-encodes unescaped RFC-3986 path/query/fragment characters (such as spaces and '|'
     * returned by SerpAPI Google Shopping product_link URLs) without touching scheme or authority,
     * then enforces {@link #publicUrl(String)}.
     */
    static String sanitizePublicUrl(String raw) {
        if (raw == null) return null;
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || trimmed.length() > 2048 || !trimmed.startsWith("https://")) return null;
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c <= 0x1F || c == 0x7F) return null;
        }
        int suffixStart = trimmed.length();
        for (int i = "https://".length(); i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c == '/' || c == '?' || c == '#') {
                suffixStart = i;
                break;
            }
        }
        StringBuilder sb = new StringBuilder(trimmed.length() + 32);
        sb.append(trimmed, 0, suffixStart);
        for (int i = suffixStart; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            switch (c) {
                case ' ' -> sb.append("%20");
                case '|' -> sb.append("%7C");
                case '"' -> sb.append("%22");
                case '<' -> sb.append("%3C");
                case '>' -> sb.append("%3E");
                case '\\' -> sb.append("%5C");
                case '^' -> sb.append("%5E");
                case '`' -> sb.append("%60");
                case '{' -> sb.append("%7B");
                case '}' -> sb.append("%7D");
                case '[' -> sb.append("%5B");
                case ']' -> sb.append("%5D");
                default -> sb.append(c);
            }
        }
        String sanitized = sb.toString();
        return publicUrl(sanitized) ? sanitized : null;
    }

    static boolean publicUrl(String value) {
        try {
            URI uri = new URI(value);
            String host = uri.getHost();
            return value.length() <= 2048 && "https".equals(uri.getScheme()) && uri.getRawUserInfo() == null
                    && (uri.getPort() == -1 || uri.getPort() == 443) && host != null
                    && host.matches("(?i)[a-z0-9.-]+\\.[a-z]{2,}") && !host.endsWith(".local") && !host.endsWith(".localhost");
        } catch (Exception invalid) { return false; }
    }
}
