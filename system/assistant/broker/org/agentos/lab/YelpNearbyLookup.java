package org.agentos.lab;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.*;
import org.json.*;

/** Read-only nearby Yelp restaurant lookup via Taku Business Proxy. No GPS, persistence, or write actions. */
final class YelpNearbyLookup {
    private static final int MAX_CANDIDATES = 20, MAX_CARDS = 3, MAX_PAYLOAD_BYTES = 7500;
    private static final Set<String> ALLOWED_FIELDS = Set.of("area", "countryCode", "cuisines", "prices",
            "savedNames", "wishlistNames", "groupMeal");
    private final TakuBusinessProxy proxy;

    YelpNearbyLookup() { this(new TakuBusinessProxy()); }
    YelpNearbyLookup(TakuBusinessProxy proxy) { this.proxy = proxy; }

    static JSONObject schema() throws JSONException {
        JSONObject fields = new JSONObject()
                .put("groupMeal", new JSONObject().put("type", "boolean"))
                .put("area", new JSONObject().put("type", "string").put("minLength", 2).put("maxLength", 160))
                .put("countryCode", new JSONObject().put("type", "string").put("minLength", 2).put("maxLength", 2));
        for (String key : new String[]{"cuisines", "savedNames", "wishlistNames"}) {
            fields.put(key, new JSONObject().put("type", "array").put("maxItems", 20)
                    .put("items", new JSONObject().put("type", "string").put("minLength", 1).put("maxLength", 120)));
        }
        fields.put("prices", new JSONObject().put("type", "array").put("maxItems", 4)
                .put("items", new JSONObject().put("type", "string")
                        .put("enum", new JSONArray().put("$").put("$$").put("$$$").put("$$$$"))));
        return fields;
    }

    JSONObject search(JSONObject args) throws Exception {
        return search(args, new RestaurantMetadataResolver.YelpCalls());
    }

    JSONObject search(JSONObject args, RestaurantMetadataResolver.YelpCalls calls) throws Exception {
        if (args == null) throw new IOException("DINING_ARGUMENT_INVALID");
        for (Iterator<String> keys = args.keys(); keys.hasNext();) {
            if (!ALLOWED_FIELDS.contains(keys.next())) throw new IOException("DINING_ARGUMENT_INVALID");
        }
        if (args.has("groupMeal") && !(args.opt("groupMeal") instanceof Boolean))
            throw new IOException("DINING_ARGUMENT_INVALID");
        boolean groupMeal = args.optBoolean("groupMeal", false);
        String area = text(args, "area", 160, true);
        // Coarse labels only: no URLs, street numbers, coordinate strings, or geohashes.
        if (!area.matches("[\\p{L}\\p{M} ,.'’()-]{2,160}")) throw new IOException("DINING_COARSE_AREA_REQUIRED");
        String country = text(args, "countryCode", 2, false).toUpperCase(Locale.ROOT);
        if (!country.isEmpty() && !country.matches("[A-Z]{2}")) throw new IOException("DINING_ARGUMENT_INVALID");
        JSONArray cuisines = stringList(args, "cuisines", false);
        JSONArray prices = stringList(args, "prices", true);
        JSONArray savedNames = stringList(args, "savedNames", false);
        JSONArray wishlistNames = stringList(args, "wishlistNames", false);

        JSONObject out = boundary().put("cards", new JSONArray()).put("area", area).put("untrustedContent", true);
        if ("CN".equals(country)) {
            return out.put("status", "unsupported_region")
                    .put("message", "Yelp does not cover Mainland China. Ask for a supported city without opening Yelp or substituting another destination.");
        }

        String term = cuisines.length() == 0 ? "restaurants" : cuisines.getString(0) + " restaurants";
        // The paid request path is also the turn cache key. Disambiguate same-named cities at source.
        String destination = area;
        if (!country.isEmpty() && !area.substring(area.lastIndexOf(',') + 1).strip().equalsIgnoreCase(country))
            destination += ", " + country;
        String path = "/service/yelp_business/search/search_by_term?search_term=" + TakuBusinessProxy.encode(term)
                + "&location=" + TakuBusinessProxy.encode(destination) + "&limit=" + MAX_CANDIDATES + "&business_details_type=basic";
        JSONObject data;
        try {
            data = calls.get(proxy, path, null);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw interrupted;
        } catch (TakuBusinessProxy.Failure failure) {
            if ("TAKU_PROXY_TIMEOUT".equals(failure.getMessage()))
                out.put("reason", "timeout").put("retryable", false);
            if (failure.status > 0) out.put("httpStatus", failure.status);
            return out.put("status", "unavailable").put("code", "DINING_PROXY_UNAVAILABLE");
        } catch (Exception failure) {
            return out.put("status", "unavailable").put("code", "DINING_PROXY_UNAVAILABLE");
        }

        List<JSONObject> candidates = YelpBusinessResults.rows(data, MAX_CANDIDATES);
        List<JSONObject> ranked = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (JSONObject row : candidates) {
            try {
                String name = text(row, "name", 120, true);
                String id = text(row, "id", 160, false);
                if (id.isEmpty()) id = text(row, "business_id", 160, true);
                if (!id.matches("[A-Za-z0-9_-]+") || seen.contains(id) || row.optBoolean("is_closed")) continue;
                JSONObject location = row.optJSONObject("location");
                if (location == null) location = row;
                String region = YelpBusinessResults.firstNonBlank(location, "country_code", "countryCode", "country");
                if (!country.isEmpty() && region.matches("[a-zA-Z]{2}") && !country.equalsIgnoreCase(region)) continue;
                String address = YelpBusinessResults.address(row);
                if (groupMeal) address = branchAddress(location, address, area);
                address = text(address, 400, true);

                JSONObject card = boundary().put("name", name).put("yelpBusinessId", id)
                        .put("source", "taku_proxy_yelp_business").put("address", address);
                String url = YelpBusinessResults.publicYelpUrl(YelpBusinessResults.firstNonBlank(row, "url", "business_url"), false);
                String photo = YelpBusinessResults.photo(row, value -> YelpBusinessResults.publicYelpUrl(value, true));
                card.put("url", url).put("image", photo).put("photoUrl", photo).put("photoVerified", false);
                String price = text(YelpBusinessResults.price(row), 16, false);
                if (!price.isEmpty()) card.put("priceRange", price);
                Number rating = YelpBusinessResults.rating(row);
                Integer reviews = YelpBusinessResults.reviewCount(row);
                int saved = contains(savedNames, name) || contains(wishlistNames, name) ? 1 : 0;
                int cuisine = cuisineMatch(cuisines, row.optJSONArray("categories")) ? 1 : 0;
                int priceMatch = literalContains(prices, price) ? 1 : 0;
                double score = saved * 10000 + cuisine * 1000 + priceMatch * 100
                        + (rating == null ? 0 : rating.doubleValue() * 10)
                        + Math.log10(1.0 + (reviews == null ? 0 : Math.min(1000000, reviews)));
                card.put("score", score).put("savedMatch", saved == 1).put("cuisineMatch", cuisine == 1)
                        .put("priceMatch", priceMatch == 1)
                        .put("rating", rating == null ? JSONObject.NULL : rating.doubleValue())
                        .put("reviewCount", reviews == null ? JSONObject.NULL : reviews);
                if (!photo.isEmpty()) media(card, "dining-" + ranked.size());
                seen.add(id);
                ranked.add(card);
            } catch (Exception malformed) {
                // Drop malformed upstream candidates; never echo raw upstream data.
            }
        }
        // TakuBusinessProxy.call returns a JSON object only after HTTP 200.
        out.put("httpStatus", 200).put("candidateCount", candidates.size()).put("eligibleCount", ranked.size());
        ranked.sort((a, b) -> Double.compare(b.optDouble("score"), a.optDouble("score")));
        JSONArray cards = out.getJSONArray("cards");
        Set<String> pollNames = new HashSet<>();
        // Reserve the longest status possible with nonempty cards, including the JSON envelope.
        out.put("status", groupMeal ? "insufficient_candidates" : "recommendations");
        int remaining = MAX_PAYLOAD_BYTES - out.toString().getBytes(StandardCharsets.UTF_8).length;
        for (JSONObject card : ranked) {
            if (cards.length() == MAX_CARDS) break;
            String name = normalize(card.getString("name"));
            if (groupMeal && (name.isEmpty() || pollNames.contains(name))) continue;
            int size = card.toString().getBytes(StandardCharsets.UTF_8).length + (cards.length() == 0 ? 0 : 1);
            if (size > remaining) continue;
            cards.put(card);
            remaining -= size;
            if (groupMeal) pollNames.add(name);
        }
        if (groupMeal && !candidates.isEmpty() && cards.length() < 2) return out;
        return out.put("status", cards.length() == 0 ? "no_candidates_or_unsupported_region" : "recommendations");
    }

    private static String branchAddress(JSONObject location, String formatted, String area) {
        // A display label can contain just the city and postcode even when a street is available.
        String street = YelpBusinessResults.streetAddress(location);
        if (!street.isEmpty() && isBranch(location, street, area, true)) {
            String line = location.optString("address1").strip();
            return formatted.startsWith(line) && formatted.length() > street.length() ? formatted : street;
        }
        return isBranch(location, formatted, area, false) ? formatted : "";
    }

    private static boolean isBranch(JSONObject location, String address, String area, boolean structured) {
        if (address.isBlank() || address.length() > 400) return false;
        String first = address.split("[,，]", 2)[0].strip();
        String key = normalize(first);
        if (!first.codePoints().anyMatch(Character::isLetter)) return false;
        for (String field : List.of("city", "state", "country", "neighborhood")) {
            if (key.equals(normalize(location.optString(field, "")))) return false;
        }
        for (String part : area.split("[,，]")) if (key.equals(normalize(part))) return false;
        // In unstructured text a number in a later component may be only a postal code.
        if (first.matches(".*\\s\\d{5}(?:-\\d{4})?$")) return false;
        return structured || first.codePoints().anyMatch(Character::isDigit)
                || first.matches("(?i).+\\s(?:st|street|ave|avenue|road|rd|blvd|boulevard|lane|ln|way|drive|dr|plaza|pier|station|market)\\.?");
    }

    private static JSONObject boundary() throws JSONException {
        return new JSONObject().put("actionsPerformed", false).put("submitted", false);
    }

    private static JSONArray stringList(JSONObject args, String key, boolean priceOnly) throws IOException, JSONException {
        JSONArray list = args.has(key) ? args.optJSONArray(key) : new JSONArray();
        if (list == null || list.length() > (priceOnly ? 4 : 20)) throw new IOException("DINING_ARGUMENT_INVALID");
        JSONArray clean = new JSONArray();
        for (int i = 0; i < list.length(); i++) {
            String value = text(list.get(i), 120, true);
            if (priceOnly && !value.matches("\\${1,4}")) throw new IOException("DINING_ARGUMENT_INVALID");
            clean.put(value);
        }
        return clean;
    }

    private static boolean cuisineMatch(JSONArray prefs, JSONArray categories) {
        if (categories == null) return false;
        for (int i = 0; i < Math.min(30, categories.length()); i++) {
            Object v = categories.opt(i);
            if (v instanceof JSONObject o && (contains(prefs, o.optString("title")) || contains(prefs, o.optString("alias"))
                    || contains(prefs, o.optString("name")) || contains(prefs, o.optString("category_filter")))) return true;
            if (v instanceof String s && contains(prefs, s)) return true;
        }
        return false;
    }

    private static void media(JSONObject card, String id) throws JSONException {
        String title = YelpBusinessResults.truncateSafe(card.getString("name"), 80);
        JSONObject block = new JSONObject().put("type", "block").put("id", id).put("kind", "media").put("title", title)
                .put("text", "Yelp · source-declared image").put("image", card.getString("image"))
                .put("url", card.getString("url")).put("config", new JSONObject().put("mediaType", "image"));
        card.put("replyBlock", block);
    }

    private static String text(JSONObject object, String key, int max, boolean required) throws IOException {
        return text(object.opt(key), max, required);
    }

    private static String text(Object raw, int max, boolean required) throws IOException {
        if ((raw == null || raw == JSONObject.NULL) && !required) return "";
        if (!(raw instanceof String s) || s.length() > max || s.codePoints().anyMatch(Character::isISOControl)
                || s.contains("://") || required && s.isBlank()) throw new IOException("DINING_ARGUMENT_INVALID");
        return s.strip();
    }

    private static String normalize(String value) {
        return Normalizer.normalize(value, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]", "");
    }

    private static boolean literalContains(JSONArray values, String value) {
        for (int i = 0; i < values.length(); i++) if (value.equals(values.optString(i))) return true;
        return false;
    }

    private static boolean contains(JSONArray values, String name) {
        String norm = normalize(name);
        if (norm.isEmpty()) return false;
        for (int i = 0; i < values.length(); i++) if (norm.equals(normalize(values.optString(i)))) return true;
        return false;
    }
}
