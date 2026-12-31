package org.agentos.lab;

import static org.agentos.lab.YelpBusinessResults.address;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.*;
import javax.net.SocketFactory;
import org.json.*;

/** Bounded restaurant lookup with account proxy and public-source fallback. */
final class RestaurantMetadataResolver {
    static final int BUDGET_MS = 3000, MAX_BYTES = 768 * 1024;
    static final List<String> YELP_FIELDS = List.of("address", "rating", "reviewCount", "priceRange", "categories",
            "openingHours", "telephone", "photoUrl");
    private static final List<String> DEFAULT_YELP_FIELDS = List.of("address", "rating", "priceRange", "categories");
    interface Fetcher { Response get(String url, int timeoutMs, String bearer) throws Exception; }
    record Response(int status, String body, String url) {}
    private static final Pattern SCRIPT = Pattern.compile("<script\\b([^>]*)>(.*?)</script\\s*>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern META = Pattern.compile("<meta\\b([^>]*)>", Pattern.CASE_INSENSITIVE);
    private static final Pattern ATTR = Pattern.compile("([\\w:-]+)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))");
    private static final Map<String, Cached> CACHE = new LinkedHashMap<>();
    private static boolean hasNextOsm;
    private static long nextOsm;
    private record Cached(long at, String json, String url) {}
    static void resetForTests() {
        synchronized (RestaurantMetadataResolver.class) { hasNextOsm = false; nextOsm = 0; }
        synchronized (CACHE) { CACHE.clear(); }
    }
    private final TakuBusinessProxy proxy;
    private final Fetcher fetcher;
    private final String fusionKey, nominatim;

    RestaurantMetadataResolver() {
        this(RestaurantMetadataResolver::http, System.getenv("TAKU_YELP_FUSION_KEY"),
                System.getenv("TAKU_NOMINATIM_URL"), new TakuBusinessProxy());
    }
    RestaurantMetadataResolver(Fetcher fetcher, String key, String osm) { this(fetcher, key, osm, null); }
    RestaurantMetadataResolver(Fetcher fetcher, String key, String osm, TakuBusinessProxy proxy) {
        this.proxy = proxy;
        this.fetcher = fetcher;
        fusionKey = key == null ? "" : key;
        nominatim = osm == null || osm.isBlank() ? "https://nominatim.openstreetmap.org/search" : osm;
    }

    static JSONObject schema() throws JSONException {
        return new JSONObject()
                .put("name", new JSONObject().put("type", "string").put("minLength", 1).put("maxLength", 200))
                .put("location", new JSONObject().put("type", "string").put("minLength", 1).put("maxLength", 200))
                .put("url", new JSONObject().put("type", "string").put("minLength", 1).put("maxLength", 2048))
                .put("yelpBusinessId", new JSONObject().put("type", "string").put("minLength", 1).put("maxLength", 160))
                .put("yelpFields", new JSONObject().put("type", "array").put("minItems", 1)
                        .put("maxItems", YELP_FIELDS.size())
                        .put("items", new JSONObject().put("type", "string").put("enum", new JSONArray(YELP_FIELDS))));
    }

    JSONObject resolve(JSONObject args) throws Exception {
        return resolve(args, new YelpCalls());
    }

    // Share only identical paid requests within one native turn, including errors. Different
    // field projections still validate independently and no provider response is stored on disk.
    static final class YelpCalls {
        private final ConcurrentHashMap<String, FutureTask<JSONObject>> calls = new ConcurrentHashMap<>();
        JSONObject get(TakuBusinessProxy proxy, String path, JSONObject attempt) throws Exception {
            FutureTask<JSONObject> request = new FutureTask<>(() -> proxy.call(path, "GET"));
            FutureTask<JSONObject> prior = calls.putIfAbsent(path, request);
            if (prior == null) request.run();
            else {
                if (attempt != null) attempt.put("reusedInTurn", true);
                request = prior;
            }
            try { return request.get(); }
            catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw interrupted;
            }
            catch (ExecutionException failed) {
                if (failed.getCause() instanceof Exception cause) throw cause;
                throw failed;
            }
        }
    }

    JSONObject resolve(JSONObject args, YelpCalls calls) throws Exception {
        for (Iterator<String> keys = args.keys(); keys.hasNext();)
            if (!Set.of("name", "location", "url", "yelpBusinessId", "yelpFields").contains(keys.next())) throw new IOException("DINING_ARGUMENT_INVALID");
        boolean yelpOnly = args.has("yelpFields");
        List<String> requested = yelpOnly ? yelpFields(args.optJSONArray("yelpFields")) : DEFAULT_YELP_FIELDS;
        String name = field(args, "name", 200, true), location = field(args, "location", 200, true);
        String url = field(args, "url", 2048, false), id = field(args, "yelpBusinessId", 160, false);
        if (!url.isEmpty() && safeUrl(url).isEmpty()) throw new IOException("DINING_HTTPS_URL_REQUIRED");
        if (!id.isEmpty() && !id.matches("[a-zA-Z0-9_-]+")) throw new IOException("DINING_ARGUMENT_INVALID");
        long start = System.nanoTime(), deadline = start + BUDGET_MS * 1_000_000L;
        JSONObject out = empty(name).put("location", location).put("attempts", new JSONArray());
        // Keep the matched provider record separate. Public sources can fill the recommendation
        // card, but neither their fields nor a successful HTTP exchange prove a Yelp answer.
        JSONObject yelp = null;
        if (fusionKey.isEmpty() && proxy != null) {
            yelp = proxyPlace(out, name, location, url, id, calls);
            if (yelp != null) merge(out, yelp, "");
            // Reserve the existing full free-source budget even when account/network calls time out.
            deadline = System.nanoTime() + BUDGET_MS * 1_000_000L;
        }
        if (!yelpOnly && !out.optBoolean("needsBranchSelection") && out.optString("photoUrl").isEmpty() && !url.isEmpty()) {
            Response page = fetch(url, "public_page", "", deadline, out);
            if (page != null) merge(out, parsePage(page.body(), page.url(), name), "");
        }
        if (!yelpOnly && !out.optBoolean("needsBranchSelection") && out.optString("photoUrl").isEmpty()) {
            String search = nominatim + "?format=jsonv2&addressdetails=1&extratags=1&limit=5&q=" + encode(name + ", " + location);
            Response osm = fetch(search, "openstreetmap", "", deadline, out);
            if (osm != null) {
                try {
                    JSONArray rows = new JSONArray(osm.body()), candidates = new JSONArray();
                    for (int i = 0; i < rows.length(); i++) {
                        JSONObject row = rows.optJSONObject(i);
                        if (row != null && sameName(name, row.optString("name"))
                                && Set.of("restaurant", "cafe", "bar", "pub", "fast_food", "food_court").contains(row.optString("type"))) candidates.put(row);
                    }
                    if (candidates.length() == 1) {
                        JSONObject row = candidates.getJSONObject(0), tags = row.optJSONObject("extratags");
                        if (tags == null) tags = new JSONObject();
                        JSONObject place = empty(row.optString("name")).put("dataSource", "openstreetmap")
                                .put("address", row.optString("display_name")).put("openingHours", tags.optString("opening_hours"))
                                .put("attribution", "© OpenStreetMap contributors (ODbL)");
                        String website = safeUrl(tags.optString("website", tags.optString("contact:website")));
                        place.put("website", website);
                        String photo = photoUrl(tags.optString("image"), website);
                        if (!photo.isEmpty()) place.put("photoUrl", photo).put("photoSource", "osm_image");
                        merge(out, place, "");
                        if (out.optString("photoUrl").isEmpty() && !website.isEmpty() && !website.equals(url)) {
                            Response site = fetch(website, "osm_website", "", deadline, out);
                            if (site != null) merge(out, parsePage(site.body(), site.url(), name), "osm_website_");
                        }
                        if (out.optString("photoUrl").isEmpty()) {
                            String commons = tags.optString("wikimedia_commons");
                            if (commons.startsWith("File:")) commonsPhoto(out, commons.substring(5), "osm_wikimedia_commons");
                            String wikidata = tags.optString("wikidata");
                            if (out.optString("photoUrl").isEmpty() && wikidata.matches("Q[1-9][0-9]{0,11}")) {
                                Response entity = fetch("https://www.wikidata.org/wiki/Special:EntityData/" + wikidata + ".json", "wikidata_image", "", deadline, out);
                                if (entity != null) try {
                                    JSONArray claims = new JSONObject(entity.body()).getJSONObject("entities").getJSONObject(wikidata)
                                            .getJSONObject("claims").optJSONArray("P18");
                                    if (claims != null) for (int i = 0; i < claims.length(); i++) {
                                        JSONObject claim = claims.getJSONObject(i);
                                        if ("deprecated".equals(claim.optString("rank"))) continue;
                                        JSONObject snak = claim.getJSONObject("mainsnak");
                                        if (!"value".equals(snak.optString("snaktype")) || !"commonsMedia".equals(snak.optString("datatype"))) continue;
                                        commonsPhoto(out, snak.getJSONObject("datavalue").optString("value"), "osm_wikidata_commons");
                                        if (!out.optString("photoUrl").isEmpty()) break;
                                    }
                                } catch (JSONException invalid) { out.put("wikidataParseError", true); }
                            }
                        }
                    } else if (yelp == null && candidates.length() > 1) {
                        // Never choose a chain's other branch just to fill a picture.
                        JSONArray choices = new JSONArray();
                        for (int i = 0; i < candidates.length(); i++) choices.put(new JSONObject().put("name", candidates.getJSONObject(i).optString("name"))
                                .put("address", candidates.getJSONObject(i).optString("display_name")));
                        out.put("candidates", choices).put("needsBranchSelection", true);
                    }
                } catch (JSONException invalid) { out.put("osmParseError", true); }
            }
        }
        if (!out.optBoolean("needsBranchSelection") && out.optString("photoUrl").isEmpty() && !id.isEmpty() && !fusionKey.isEmpty()) {
            Response fusion = fetch("https://api.yelp.com/v3/businesses/" + id, "yelp_fusion_api", fusionKey, deadline, out);
            if (fusion != null) try {
                JSONObject business = new JSONObject(fusion.body());
                if (sameName(name, business.optString("name")) && matchesLocation(location, business)) {
                    yelp = yelpPlace(business, location, "yelp_fusion_api");
                    merge(out, yelp, "");
                }
            } catch (JSONException invalid) { out.put("fusionParseError", true); }
        }
        out.put("yelpLookup", yelpLookup(yelp, requested, out.optBoolean("needsBranchSelection")))
                .put("untrustedContent", true).put("elapsedMs", elapsed(start)).put("photoVerified", false).put("photoKind", "source_declared_image")
                .put("photoUsage", "Source-declared URL; availability and reuse rights are not guaranteed. Link to the source.")
                .put("card", card(out));
        String cardPhoto = cardPhotoUrl(out);
        if (!out.optBoolean("needsBranchSelection") && !cardPhoto.isEmpty() && cardPhoto.length() <= 500) {
            out.put("replyBlock", replyBlock(out));
            out.put("renderInstruction", "In an answer of data records, send replyBlock with the next n. photoVerified=false does not suppress source-declared HTTPS images.");
        }
        return out;
    }
    private static List<String> yelpFields(JSONArray fields) throws IOException {
        if (fields == null || fields.length() == 0 || fields.length() > YELP_FIELDS.size())
            throw new IOException("DINING_ARGUMENT_INVALID");
        List<String> requested = new ArrayList<>();
        for (int i = 0; i < fields.length(); i++) {
            if (!(fields.opt(i) instanceof String key) || !YELP_FIELDS.contains(key) || requested.contains(key))
                throw new IOException("DINING_ARGUMENT_INVALID");
            requested.add(key);
        }
        return requested;
    }
    private static JSONObject yelpLookup(JSONObject yelp, List<String> requested, boolean ambiguous) throws JSONException {
        JSONObject fields = new JSONObject();
        if (yelp != null) for (String key : YELP_FIELDS)
            if (validYelpField(key, yelp.opt(key))) fields.put(key, yelp.get(key));
        JSONArray missing = new JSONArray();
        for (String key : requested) if (!fields.has(key)) missing.put(key);
        JSONObject lookup = new JSONObject().put("fields", fields).put("missingFields", missing)
                .put("source", yelp == null ? "unavailable" : yelp.getString("dataSource"));
        if (ambiguous) return lookup.put("status", "needs_branch")
                .put("nextStep", "Resolve the exact branch with the user before selecting any candidate.");
        if (missing.length() == 0) return lookup.put("status", "complete");
        return lookup.put("status", "needs_app").put("nextStep",
                "Only if the user requested missing Yelp facts, continue now on the authorized background screen. "
                + "Do not repeat dining_place. Check apps, use request_apps for com.yelp.android only, open_yelp_search once and observe_background. "
                + "On route failure or wrong results, open Yelp if needed, tap the visible search box, enter name and city, select the city and search. "
                + "Scroll past ads, tap the matching name and verify its address under Info. Avoid review and account controls. "
                + "Stop on denied access or required login or verification.");
    }
    private static boolean validYelpField(String key, Object value) {
        return switch (key) {
            case "address", "photoUrl" -> value instanceof String text && !text.isBlank();
            case "rating" -> value instanceof Number n && n.doubleValue() >= 1 && n.doubleValue() <= 5;
            case "reviewCount" -> value instanceof Number n && n.doubleValue() >= 0 && n.doubleValue() == n.intValue();
            case "priceRange" -> value instanceof String text && text.strip().matches("(\\p{Sc})\\1{0,3}");
            case "telephone" -> value instanceof String text && text.chars().anyMatch(Character::isDigit);
            case "categories", "openingHours" -> {
                if (value instanceof JSONArray items) for (int i = 0; i < items.length(); i++) {
                    Object item = items.opt(i);
                    if (item instanceof JSONObject object) {
                        if (key.equals("categories")) item = object.has("title") ? object.opt("title") : object.opt("name");
                        else {
                            JSONArray open = object.optJSONArray("open");
                            if (open != null && open.length() > 0) yield true;
                        }
                    }
                    if (item instanceof String text && !text.isBlank()) yield true;
                }
                yield false;
            }
            default -> false;
        };
    }
    private JSONObject proxyPlace(JSONObject out, String name, String location, String url, String id, YelpCalls calls) throws Exception {
        long started = System.nanoTime();
        JSONObject attempt = new JSONObject().put("source", "taku_proxy_yelp_business");
        out.getJSONArray("attempts").put(attempt);
        try {
            boolean yelpUrl = false;
            if (!url.isEmpty()) {
                URI uri = URI.create(url);
                yelpUrl = Set.of("www.yelp.com", "yelp.com").contains(uri.getHost().toLowerCase(Locale.ROOT))
                        && uri.getPath().startsWith("/biz/");
            }
            String path = !id.isEmpty() ? "/business/details?business_ids=" + encode(id)
                    : yelpUrl ? "/business/details?business_url=" + encode(url)
                    : "/search/search_by_term?search_term=" + encode(name) + "&location=" + encode(location) + "&limit=5&business_details_type=basic";
            JSONObject data = calls.get(proxy, "/service/yelp_business" + path, attempt);
            List<JSONObject> rows = YelpBusinessResults.rows(data, 40);
            List<JSONObject> matches = new ArrayList<>();
            for (JSONObject row : rows) {
                String rowId = YelpBusinessResults.firstNonBlank(row, "id", "business_id");
                if (!id.isEmpty() && !id.equals(rowId)) continue;
                if (sameName(name, row.optString("name")) && matchesLocation(location, row)) matches.add(row);
            }
            attempt.put("status", 200).put("result", matches.isEmpty() ? "empty_or_identity_mismatch" : "fetched");
            if (matches.size() > 1) {
                JSONArray choices = new JSONArray();
                for (JSONObject row : matches) choices.put(new JSONObject().put("name", row.optString("name"))
                        .put("address", address(row)).put("yelpBusinessId", YelpBusinessResults.firstNonBlank(row, "id", "business_id")));
                out.put("needsBranchSelection", true).put("candidates", choices);
            } else if (matches.size() == 1) return yelpPlace(matches.get(0), location, "taku_proxy_yelp_business");
        } catch (TakuBusinessProxy.Failure failure) {
            attempt.put("result", "unavailable").put("code", failure.getMessage());
            if (failure.status != 0) attempt.put("status", failure.status);
        } catch (JSONException invalid) { attempt.put("result", "unavailable").put("code", "TAKU_PROXY_RESPONSE_INVALID"); }
        finally { attempt.put("elapsedMs", elapsed(started)); }
        return null;
    }
    private static final Map<String, String> US_STATES = Map.ofEntries(
            Map.entry("alabama", "al"), Map.entry("alaska", "ak"), Map.entry("arizona", "az"), Map.entry("arkansas", "ar"),
            Map.entry("california", "ca"), Map.entry("colorado", "co"), Map.entry("connecticut", "ct"), Map.entry("delaware", "de"),
            Map.entry("districtofcolumbia", "dc"), Map.entry("florida", "fl"), Map.entry("georgia", "ga"), Map.entry("hawaii", "hi"),
            Map.entry("idaho", "id"), Map.entry("illinois", "il"), Map.entry("indiana", "in"), Map.entry("iowa", "ia"),
            Map.entry("kansas", "ks"), Map.entry("kentucky", "ky"), Map.entry("louisiana", "la"), Map.entry("maine", "me"),
            Map.entry("maryland", "md"), Map.entry("massachusetts", "ma"), Map.entry("michigan", "mi"), Map.entry("minnesota", "mn"),
            Map.entry("mississippi", "ms"), Map.entry("missouri", "mo"), Map.entry("montana", "mt"), Map.entry("nebraska", "ne"),
            Map.entry("nevada", "nv"), Map.entry("newhampshire", "nh"), Map.entry("newjersey", "nj"), Map.entry("newmexico", "nm"),
            Map.entry("newyork", "ny"), Map.entry("northcarolina", "nc"), Map.entry("northdakota", "nd"), Map.entry("ohio", "oh"),
            Map.entry("oklahoma", "ok"), Map.entry("oregon", "or"), Map.entry("pennsylvania", "pa"), Map.entry("rhodeisland", "ri"),
            Map.entry("southcarolina", "sc"), Map.entry("southdakota", "sd"), Map.entry("tennessee", "tn"), Map.entry("texas", "tx"),
            Map.entry("utah", "ut"), Map.entry("vermont", "vt"), Map.entry("virginia", "va"), Map.entry("washington", "wa"),
            Map.entry("westvirginia", "wv"), Map.entry("wisconsin", "wi"), Map.entry("wyoming", "wy"));

    private static boolean matchesLocation(String expected, JSONObject row) {
        String rawAddress = address(row);
        // Don't accept a city name found only in the street of a different city.
        JSONObject location = row.optJSONObject("location");
        if (location == null) location = row;
        String first = expected.split("[,，]", 2)[0];
        if (location.opt("city") instanceof String city && !city.isBlank()) {
            if (first.chars().noneMatch(Character::isDigit) && !normalize(first).startsWith(normalize(city))) return false;
            rawAddress += ", " + city + ", " + location.optString("state", "");
        } else if (first.chars().noneMatch(Character::isDigit)) {
            // With only a formatted address, exclude the street from city matching. A match
            // in e.g. "1 Berkeley St, Oakland, CA" must not satisfy a request for Berkeley.
            String[] parts = rawAddress.split("[,，]", 2);
            if (parts.length == 2 && parts[0].chars().anyMatch(Character::isDigit))
                rawAddress = parts[1];
        }
        String address = normalize(rawAddress);
        if (address.isEmpty() || normalize(expected).isEmpty()) return false;
        // A numeric street address must start at the house number, not a suffix of another one.
        String street = normalize(first);
        if (!street.isEmpty() && Character.isDigit(street.charAt(0)) && !address.startsWith(street)) return false;
        Set<String> tokens = new HashSet<>();
        for (String t : Normalizer.normalize(rawAddress, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}]+")) {
            if (!t.isEmpty()) tokens.add(t);
        }
        // Every supplied city/state/street constraint must match; allow US state full name <-> 2-letter code equivalence.
        for (String part : expected.split("[,，]")) {
            String norm = normalize(part);
            if (norm.isEmpty()) continue;
            if (tokens.contains(norm) || norm.length() > 2 && address.contains(norm)) continue;
            String abbr = US_STATES.get(norm);
            if (abbr != null && tokens.contains(abbr)) continue;
            String fullState = null;
            if (norm.length() == 2) {
                for (var entry : US_STATES.entrySet()) if (entry.getValue().equals(norm)) { fullState = entry.getKey(); break; }
            }
            if (fullState != null && address.contains(fullState)) continue;
            return false;
        }
        return true;
    }
    private static JSONObject yelpPlace(JSONObject row, String location, String source) throws Exception {
        JSONObject out = empty(row.getString("name")).put("dataSource", source);
        // A city match can establish the requested rating, but the city alone is not a street address.
        String address = address(row);
        String first = normalize(address.split("[,，]", 2)[0]);
        String area = normalize(location.split("[,，]", 2)[0]);
        if (!first.isEmpty() && (area.chars().anyMatch(Character::isDigit)
                || !(first.startsWith(area) || area.startsWith(first))))
            out.put("address", address);
        String rawUrl = YelpBusinessResults.firstNonBlank(row, "url", "business_url");
        String url = "taku_proxy_yelp_business".equals(source)
                ? YelpBusinessResults.publicYelpUrl(rawUrl, false) : safeUrl(rawUrl);
        if (!url.isEmpty()) out.put("sourceUrl", url).put("yelpUrl", url);
        out.put("yelpBusinessId", YelpBusinessResults.firstNonBlank(row, "id", "business_id"));
        String photo = YelpBusinessResults.photo(row, value -> "taku_proxy_yelp_business".equals(source)
                ? YelpBusinessResults.publicYelpUrl(value, true) : photoUrl(value, ""));
        if (!photo.isEmpty()) out.put("photoUrl", photo).put("photoSource", source);
        Number rating = YelpBusinessResults.rating(row);
        if (rating != null) out.put("rating", rating).put("ratingSource", source);
        Integer reviews = YelpBusinessResults.reviewCount(row);
        if (reviews != null) out.put("reviewCount", reviews);
        String price = YelpBusinessResults.price(row);
        if (validYelpField("priceRange", price)) out.put("priceRange", price);
        for (String[] field : new String[][]{{"categories","categories"},
                {"hours","openingHours"},{"phone","telephone"},{"is_closed","isClosed"},{"coordinates","coordinates"}})
            if (row.has(field[0])) out.put(field[1], row.get(field[0]));
        return out;
    }
    static JSONObject replyBlock(JSONObject metadata) throws Exception {
        String title = YelpBusinessResults.truncateSafe(metadata.optString("name"), 80);
        String text = YelpBusinessResults.truncateSafe(metadata.optString("photoSource"), 1000);
        String image = cardPhotoUrl(metadata);
        if (image.length() > 500) image = "";
        String sourceLink = safeUrl(YelpBusinessResults.firstNonBlank(metadata, "photoAttributionUrl", "sourceUrl"));
        if (sourceLink.length() > 500) sourceLink = "";
        return new JSONObject().put("type", "block").put("id", "dining-photo").put("kind", "media")
                .put("title", title).put("text", text)
                .put("image", image).put("url", sourceLink)
                .put("config", new JSONObject().put("mediaType", "image"));
    }
    private static String cardPhotoUrl(JSONObject metadata) {
        String raw = metadata.optString("photoUrl");
        if ("taku_proxy_yelp_business".equals(metadata.optString("photoSource")))
            return YelpBusinessResults.publicYelpUrl(raw, true);
        return photoUrl(raw, "");
    }
    private static void commonsPhoto(JSONObject out, String file, String source) throws Exception {
        if (file.length() > 500 || !file.toLowerCase(Locale.ROOT).matches(".+\\.(jpg|jpeg|png|webp)")
                || file.codePoints().anyMatch(Character::isISOControl)) return;
        String image = photoUrl("https://commons.wikimedia.org/wiki/Special:FilePath/" + encode(file), "");
        if (!image.isEmpty()) out.put("photoUrl", image).put("photoSource", source)
                .put("photoAttributionUrl", "https://commons.wikimedia.org/wiki/" + encode("File:" + file));
    }
    static JSONObject card(JSONObject metadata) throws Exception {
        JSONObject card = new JSONObject().put("name", metadata.optString("name"));
        for (String key : new String[]{"photoSource", "dataSource", "sourceUrl", "address", "openingHours", "attribution", "photoAttributionUrl"})
            if (metadata.has(key)) card.put(key, metadata.get(key));
        String photo = cardPhotoUrl(metadata);
        card.put("photoUrl", photo).put("image", photo).put("url", metadata.optString("sourceUrl"));
        if (metadata.has("rating") && metadata.has("ratingSource")) card.put("rating", metadata.get("rating")).put("ratingSource", metadata.get("ratingSource"));
        return card;
    }
    private Response fetch(String url, String source, String bearer, long deadline, JSONObject out) throws Exception {
        long start = System.nanoTime();
        JSONObject attempt = new JSONObject().put("source", source);
        out.getJSONArray("attempts").put(attempt);
        int remaining = (int)((deadline - System.nanoTime()) / 1_000_000);
        if (remaining <= 0) { attempt.put("result", "budget_exhausted").put("elapsedMs", 0); return null; }
        // URLs/query strings stay out of diagnostics: location may be personal.
        try {
            if (safeUrl(url).isEmpty()) throw new IOException("UNSAFE_URL");
            String cacheKey = source + "\n" + url;
            if (bearer.isEmpty()) synchronized (CACHE) {
                Cached cached = CACHE.get(cacheKey);
                if (cached != null && elapsed(cached.at()) < 600_000) {
                    attempt.put("result", "cache_hit").put("status", 200); return new Response(200, cached.json(), cached.url());
                }
            }
            if (source.equals("openstreetmap")) synchronized (RestaurantMetadataResolver.class) {
                long now = System.nanoTime();
                if (hasNextOsm && now - nextOsm < 0) { attempt.put("result", "rate_limited"); return null; }
                hasNextOsm = true;
                nextOsm = now + 1_100_000_000L;
            }
            // A daemon worker also bounds DNS resolution, which URLConnection's connect timeout does not.
            ExecutorService worker = Executors.newSingleThreadExecutor(r -> { Thread t = new Thread(r, "dining-public-fetch"); t.setDaemon(true); return t; });
            Future<Response> pending = worker.submit(() -> fetcher.get(url, remaining, bearer));
            Response response;
            try { response = pending.get(remaining, TimeUnit.MILLISECONDS); }
            finally { pending.cancel(true); worker.shutdownNow(); }
            attempt.put("status", response.status());
            String lower = response.body().toLowerCase(Locale.ROOT);
            boolean challenged = response.status() == 403 || response.status() == 429
                    || lower.contains("captcha-delivery.com") || lower.contains("cf-chl-") || lower.contains("<title>just a moment");
            if (challenged) { attempt.put("result", "blocked_no_retry"); return null; }
            if (response.status() != 200) { attempt.put("result", "http_unavailable"); return null; }
            attempt.put("result", "fetched");
            if (bearer.isEmpty()) synchronized (CACHE) {
                if (CACHE.size() >= 64) CACHE.remove(CACHE.keySet().iterator().next());
                CACHE.put(cacheKey, new Cached(System.nanoTime(), response.body(), response.url()));
            }
            return response;
        } catch (InterruptedException stopped) { Thread.currentThread().interrupt(); throw stopped; }
        catch (Exception unavailable) { attempt.put("result", unavailable instanceof TimeoutException ? "timeout" : "unavailable"); return null; }
        finally { attempt.put("elapsedMs", elapsed(start)); }
    }
    static JSONObject parsePage(String html, String page, String expectedName) throws Exception {
        if (html.length() > MAX_BYTES) throw new IOException("DINING_PAGE_TOO_LARGE");
        JSONObject out = empty(expectedName).put("sourceUrl", page);
        List<JSONObject> places = new ArrayList<>();
        Matcher scripts = SCRIPT.matcher(html);
        while (scripts.find()) if ("application/ld+json".equalsIgnoreCase(attributes(scripts.group(1)).get("type"))) {
            try { collect(new JSONTokener(scripts.group(2).strip()).nextValue(), places, 0); }
            catch (JSONException malformed) { /* A malformed block must not hide a later valid one. */ }
        }
        List<JSONObject> matching = new ArrayList<>();
        for (JSONObject place : places) if (sameName(expectedName, place.optString("name"))) matching.add(place);
        if (matching.size() > 1) return out.put("needsBranchSelection", true);
        if (matching.isEmpty() && !places.isEmpty()) return out.put("identityMismatch", true);
        if (matching.size() == 1) {
            JSONObject place = matching.get(0);
            out.put("name", place.optString("name")).put("dataSource", "public_jsonld");
            for (String key : new String[]{"address", "telephone", "servesCuisine", "priceRange"}) if (place.has(key)) out.put(key, place.get(key));
            if (place.has("openingHoursSpecification")) out.put("openingHours", place.get("openingHoursSpecification"));
            else if (place.has("openingHours")) out.put("openingHours", place.get("openingHours"));
            JSONObject rating = place.optJSONObject("aggregateRating");
            if (rating != null && rating.has("ratingValue")) {
                out.put("rating", rating.get("ratingValue")).put("ratingSource", "public_jsonld");
                for (String key : new String[]{"reviewCount", "ratingCount", "bestRating", "worstRating"}) if (rating.has(key)) out.put(key, rating.get(key));
            }
            // Only summaries published by this exact business page; never synthesize a review.
            if (place.has("review")) out.put("reviews", place.get("review"));
            String photo = image(place.opt("image"), page);
            if (!photo.isEmpty()) out.put("photoUrl", photo).put("photoSource", "public_jsonld");
        }
        if (out.optString("photoUrl").isEmpty()) {
            Matcher metas = META.matcher(html);
            List<JSONObject> images = new ArrayList<>();
            JSONObject current = null;
            while (metas.find()) {
                Map<String,String> attrs = attributes(metas.group(1));
                String property = attrs.getOrDefault("property", attrs.getOrDefault("name", ""));
                if (property.equalsIgnoreCase("og:image") || property.equalsIgnoreCase("og:image:secure_url")) {
                    current = new JSONObject().put("url", attrs.getOrDefault("content", "")); images.add(current);
                } else if (current != null && (property.equalsIgnoreCase("og:image:width") || property.equalsIgnoreCase("og:image:height"))) {
                    current.put(property.substring(9).toLowerCase(Locale.ROOT), attrs.getOrDefault("content", ""));
                }
            }
            for (JSONObject candidate : images) {
                String photo = image(candidate, page);
                if (!photo.isEmpty()) { out.put("photoUrl", photo).put("photoSource", "public_og");
                    if (out.optString("dataSource").equals("unavailable")) out.put("dataSource", "public_og"); break; }
            }
        }
        return out;
    }
    private static void collect(Object node, List<JSONObject> out, int depth) {
        if (depth > 16 || out.size() > 20) return;
        if (node instanceof JSONArray array) { for (int i = 0; i < array.length(); i++) collect(array.opt(i), out, depth + 1); }
        else if (node instanceof JSONObject object) {
            Object type = object.opt("@type");
            List<String> types = new ArrayList<>();
            if (type instanceof String value) types.add(value);
            else if (type instanceof JSONArray values) for (int i = 0; i < values.length(); i++) types.add(values.optString(i));
            if (types.stream().map(t -> t.replace("https://schema.org/", "").replace("http://schema.org/", ""))
                    .anyMatch(t -> Set.of("Restaurant", "LocalBusiness", "FoodEstablishment", "CafeOrCoffeeShop", "BarOrPub").contains(t))) out.add(object);
            else for (Iterator<String> keys = object.keys(); keys.hasNext();) collect(object.opt(keys.next()), out, depth + 1);
        }
    }
    private static String image(Object value, String page) {
        if (value instanceof String text) return photoUrl(text, page);
        if (value instanceof JSONArray array) for (int i = 0; i < array.length(); i++) { String result = image(array.opt(i), page); if (!result.isEmpty()) return result; }
        if (value instanceof JSONObject object) {
            if (object.has("width") && object.optInt("width", 999) <= 2 || object.has("height") && object.optInt("height", 999) <= 2) return "";
            return photoUrl(object.optString("contentUrl", object.optString("url")), page);
        }
        return "";
    }
    static String photoUrl(String text, String page) {
        try {
            if (text == null || text.isBlank()) return "";
            String url = safeUrl(page.isEmpty() ? entities(text) : new URI(page).resolve(entities(text)).toString());
            String path = URLDecoder.decode(url, StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
            if (path.matches(".*(?:placeholder|no[-_]?image|no[-_]?photo|default[-_]?(?:image|photo)|spacer|tracking|pixel|1x1|favicon|logo).*")) return "";
            return url;
        } catch (Exception invalid) { return ""; }
    }
    static String safeUrl(String text) {
        try {
            URI uri = new URI(text.strip()); String host = uri.getHost();
            if (!"https".equalsIgnoreCase(uri.getScheme()) || host == null || uri.getUserInfo() != null || uri.getFragment() != null
                    || uri.getPort() != -1 && uri.getPort() != 443 || text.length() > 4096) return "";
            host = host.toLowerCase(Locale.ROOT);
            if (!host.matches("[a-z0-9][a-z0-9.-]*\\.[a-z]{2,}") || host.endsWith(".local") || host.endsWith(".internal")
                    || host.endsWith(".localhost") || host.endsWith(".test") || host.contains("..")) return "";
            String ascii = YelpBusinessResults.normalizeHttpsScheme(uri.toASCIIString());
            return ascii.length() <= 4096 ? ascii : "";
        } catch (Exception invalid) { return ""; }
    }
    interface DnsResolver { InetAddress[] resolve(String host) throws UnknownHostException; }

    private static Response http(String initial, int timeout, String bearer) throws Exception {
        return http(initial, timeout, bearer, InetAddress::getAllByName);
    }

    static Response http(String initial, int timeout, String bearer, DnsResolver dns) throws Exception {
        if (CookieHandler.getDefault() != null) throw new IOException("AMBIENT_AUTH_DISABLED");
        long deadline = System.nanoTime() + timeout * 1_000_000L;
        String url = initial;
        for (int redirects = 0; redirects <= 3; redirects++) {
            String normalized = safeUrl(url);
            if (normalized.isEmpty()) throw new IOException("UNSAFE_URL");
            url = normalized;
            URI uri = new URI(url);
            if (!bearer.isEmpty() && !"api.yelp.com".equals(uri.getHost())) throw new IOException("CREDENTIAL_ORIGIN_INVALID");
            List<InetAddress> addresses = List.of(dns.resolve(uri.getHost()));
            if (addresses.isEmpty()) throw new UnknownHostException();
            for (InetAddress address : addresses) {
                if (!CardMediaPolicy.publicAddress(address)) throw new IOException("PRIVATE_ADDRESS");
            }
            int left = (int)((deadline - System.nanoTime()) / 1_000_000); if (left <= 0) throw new SocketTimeoutException();
            HttpURLConnection connection = PinnedHttpsConnection.open(uri, addresses, SocketFactory.getDefault());
            connection.setConnectTimeout(left); connection.setReadTimeout(left);
            connection.setInstanceFollowRedirects(false); connection.setUseCaches(false);
            connection.setRequestProperty("User-Agent", "TakuOS-RestaurantMetadata/1.0 (public metadata; https://github.com/taku-os)");
            connection.setRequestProperty("Accept", "application/ld+json, application/json, text/html");
            if (!bearer.isEmpty()) connection.setRequestProperty("Authorization", "Bearer " + bearer);
            try {
                int status = connection.getResponseCode();
                if (Set.of(301,302,303,307,308).contains(status) && bearer.isEmpty()) {
                    String location = connection.getHeaderField("Location");
                    if (location == null) return new Response(status, "", url);
                    url = uri.resolve(location).toString(); continue;
                }
                if (status != 200) return new Response(status, "", url);
                try (InputStream input = connection.getInputStream(); ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
                    byte[] buffer = new byte[8192]; int count;
                    while ((count = input.read(buffer)) != -1) {
                        if (System.nanoTime() >= deadline || Thread.currentThread().isInterrupted()) throw new SocketTimeoutException();
                        if (bytes.size() + count > MAX_BYTES) throw new IOException("DINING_PAGE_TOO_LARGE");
                        bytes.write(buffer, 0, count);
                    }
                    return new Response(status, bytes.toString(StandardCharsets.UTF_8), url);
                }
            } finally { connection.disconnect(); }
        }
        throw new IOException("REDIRECT_LIMIT");
    }
    private static JSONObject empty(String name) throws JSONException {
        return new JSONObject().put("name", name).put("photoUrl", "").put("photoSource", "unavailable").put("dataSource", "unavailable");
    }
    private static void merge(JSONObject out, JSONObject value, String prefix) throws Exception {
        // Optional public photos from several possible branches cannot override a verified Yelp identity.
        if (value.optBoolean("needsBranchSelection") && out.optString("dataSource").equals("taku_proxy_yelp_business")) return;
        for (Iterator<String> keys = value.keys(); keys.hasNext();) {
            String key = keys.next(); Object data = value.get(key);
            if (data instanceof String text && (text.isEmpty() || text.equals("unavailable"))) continue;
            if (key.equals("photoSource") && !prefix.isEmpty()) data = prefix + data.toString().replace("public_", "");
            if (!out.has(key) || out.optString(key).isEmpty() || out.optString(key).equals("unavailable")
                    || key.equals("photoSource") || key.equals("photoUrl")) out.put(key, data);
        }
    }
    private static Map<String,String> attributes(String html) {
        Map<String,String> out = new HashMap<>(); Matcher attrs = ATTR.matcher(html);
        while (attrs.find()) out.put(attrs.group(1).toLowerCase(Locale.ROOT), entities(attrs.group(2) != null ? attrs.group(2) : attrs.group(3) != null ? attrs.group(3) : attrs.group(4)));
        return out;
    }
    private static String entities(String text) { return text.replace("&amp;", "&").replace("&#38;", "&").replace("&quot;", "\"").replace("&#39;", "'"); }
    private static String normalize(String value) { return Normalizer.normalize(value, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]", ""); }
    private static boolean sameName(String a, String b) { return !normalize(a).isEmpty() && normalize(a).equals(normalize(b)); }
    private static String field(JSONObject args, String key, int max, boolean required) throws IOException {
        if (!args.has(key) && !required) return "";
        if (!(args.opt(key) instanceof String value) || value.length() > max || required && value.isBlank()
                || value.codePoints().anyMatch(Character::isISOControl)) throw new IOException("DINING_ARGUMENT_INVALID");
        return value.strip();
    }
    private static String encode(String text) { return URLEncoder.encode(text, StandardCharsets.UTF_8).replace("+", "%20"); }
    private static long elapsed(long start) { return (System.nanoTime() - start) / 1_000_000; }
}
