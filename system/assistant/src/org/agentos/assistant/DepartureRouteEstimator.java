package org.agentos.assistant;

import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.json.*;

/** Keyless OSM geocoding + OSRM driving. No live traffic; endpoints are fixed HTTPS, never supplied by events. */
final class DepartureRouteEstimator implements RouteEstimateProvider {
    static final String SOURCE = "OpenStreetMap.de OSRM driving / OpenStreetMap contributors (no live traffic)";
    interface Transport { String get(String url) throws Exception; }
    private final Transport transport;
    private final Map<String, Place> places = new LinkedHashMap<>();
    private long lastGeocodeAt;
    record Place(double latitude, double longitude, String address) {}
    DepartureRouteEstimator() { this(DepartureRouteEstimator::https); }
    DepartureRouteEstimator(Transport transport) { this.transport = transport; }

    static void physical(String destination) {
        if (destination == null || destination.isBlank() || destination.length() > 1000)
            throw new IllegalArgumentException("DEPARTURE_LOCATION_REQUIRED");
        String s = destination.toLowerCase(Locale.ROOT).trim();
        if (s.matches("(?s).*(https?://|tel:|mailto:|zoom\\.us|meet\\.google\\.com|teams\\.microsoft\\.com).*" )
                || s.matches("(zoom|google meet|meet|microsoft teams|teams|online|virtual|线上|線上)( meeting| call|会议|會議)?"))
            throw new IllegalArgumentException("DEPARTURE_VIRTUAL_LOCATION");
    }
    static void fix(Fix fix) {
        if (fix == null) throw new IllegalArgumentException("LOCATION_FIX_UNAVAILABLE");
        if (fix.mock()) throw new IllegalArgumentException("LOCATION_MOCK_REJECTED");
        if (fix.ageMs() < 0 || fix.ageMs() > 120_000) throw new IllegalArgumentException("LOCATION_FIX_STALE");
        coordinate(fix.latitude(), fix.longitude());
        if (!Double.isFinite(fix.accuracyMeters()) || fix.accuracyMeters() <= 0 || fix.accuracyMeters() > 5000)
            throw new IllegalArgumentException("LOCATION_ACCURACY_UNAVAILABLE");
    }
    static void coordinate(double lat, double lon) {
        if (!Double.isFinite(lat) || !Double.isFinite(lon) || Math.abs(lat) > 90 || Math.abs(lon) > 180)
            throw new IllegalArgumentException("DEPARTURE_COORDINATES_INVALID");
    }
    static Place geocode(String body) throws Exception {
        JSONArray rows = new JSONArray(body);
        if (rows.length() == 0) throw new IllegalArgumentException("DEPARTURE_ADDRESS_UNRESOLVED");
        JSONObject row = rows.getJSONObject(0);
        double lat = row.getDouble("lat"), lon = row.getDouble("lon");
        coordinate(lat, lon);
        if (row.optString("display_name").isBlank()) throw new IllegalArgumentException("DEPARTURE_ADDRESS_UNRESOLVED");
        return new Place(lat, lon, row.getString("display_name"));
    }
    static Estimate route(String body, String destination, Place place, Fix origin, long observedAt) throws Exception {
        JSONObject data = new JSONObject(body);
        if (!"Ok".equals(data.optString("code"))) throw new IllegalArgumentException("DEPARTURE_ROUTE_UNAVAILABLE");
        JSONArray routes = data.getJSONArray("routes"), waypoints = data.getJSONArray("waypoints");
        if (routes.length() == 0 || waypoints.length() != 2) throw new IllegalArgumentException("DEPARTURE_ROUTE_UNAVAILABLE");
        for (int i = 0; i < 2; i++) {
            double distance = waypoints.getJSONObject(i).getDouble("distance");
            if (!Double.isFinite(distance) || distance < 0 || distance > 1500)
                throw new IllegalArgumentException("DEPARTURE_ROUTE_SNAP_TOO_FAR");
        }
        JSONObject route = routes.getJSONObject(0);
        double seconds = route.getDouble("duration"), meters = route.getDouble("distance");
        if (!Double.isFinite(seconds) || seconds <= 0 || seconds > 86400 || !Double.isFinite(meters) || meters <= 0)
            throw new IllegalArgumentException("DEPARTURE_DURATION_INVALID");
        return new Estimate(destination, place.address(), place.latitude(), place.longitude(), (long) Math.ceil(seconds * 1000),
                meters, observedAt, SOURCE, false, origin);
    }
    @Override public synchronized Estimate estimate(String destination, Fix origin, long now) throws Exception {
        physical(destination); fix(origin);
        Place place = places.get(destination);
        if (place == null) {
            // Respect the public geocoder's one-request-per-second limit, including scans of many events.
            long wait = 1100 - (System.nanoTime() / 1_000_000 - lastGeocodeAt);
            if (wait > 0) Thread.sleep(wait);
            lastGeocodeAt = System.nanoTime() / 1_000_000;
            place = geocode(transport.get("https://nominatim.openstreetmap.org/search?format=json&limit=1&q=" +
                    URLEncoder.encode(destination, StandardCharsets.UTF_8)));
            if (places.size() >= 100) places.remove(places.keySet().iterator().next());
            places.put(destination, place);
        }
        String url = "https://routing.openstreetmap.de/routed-car/route/v1/driving/" + origin.longitude() + "," + origin.latitude()
                + ";" + place.longitude() + "," + place.latitude() + "?overview=false";
        return route(transport.get(url), destination, place, origin, System.currentTimeMillis());
    }
    private static String https(String address) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(address).openConnection();
        connection.setConnectTimeout(6000); connection.setReadTimeout(6000); connection.setInstanceFollowRedirects(false);
        connection.setRequestProperty("User-Agent", "TakuOS-Departure/1.0 (https://github.com/haiproai/taku-os)");
        try {
            if (connection.getResponseCode() != 200) throw new IllegalStateException("DEPARTURE_ROUTE_HTTP_ERROR");
            try (var input = connection.getInputStream()) {
                byte[] bytes = input.readNBytes(256_001);
                if (bytes.length > 256_000) throw new IllegalStateException("DEPARTURE_ROUTE_RESPONSE_TOO_LARGE");
                return new String(bytes, StandardCharsets.UTF_8);
            }
        } finally { connection.disconnect(); }
    }
}
