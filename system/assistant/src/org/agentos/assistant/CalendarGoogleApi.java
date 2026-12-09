package org.agentos.assistant;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.*;
import org.json.*;

/** Pure-Java Google Calendar API v3 OAuth PKCE, FreeBusy, and cloud RSVP client. */
final class CalendarGoogleApi {
    static final String AUTH_ENDPOINT = "https://accounts.google.com/o/oauth2/v2/auth";
    static final String TOKEN_ENDPOINT = "https://oauth2.googleapis.com/token";
    static final String USERINFO_ENDPOINT = "https://openidconnect.googleapis.com/v1/userinfo";
    static final String FREEBUSY_ENDPOINT = "https://www.googleapis.com/calendar/v3/freeBusy";
    static final String EVENTS_BASE = "https://www.googleapis.com/calendar/v3/calendars/";
    static final String SCOPES = "openid email https://www.googleapis.com/auth/calendar.freebusy https://www.googleapis.com/auth/calendar.events";
    static final int MAX_RESPONSE_BYTES = 256 * 1024;
    private static final int CONNECT_TIMEOUT_MS = 15_000;
    private static final int READ_TIMEOUT_MS = 20_000;

    interface Connection { HttpURLConnection open(URL url) throws IOException; }

    record TokenSet(String accessToken, String refreshToken, long expiresAtMs) {}
    record FreeBusyResult(List<CalendarLogic.Busy> busy, Map<String, String> errors) {}
    record CloudRsvpResult(boolean updated, String responseStatus) {}

    static final class ApiError extends IOException {
        ApiError(String code) { super(code); }
    }

    static String randomUrlSafe(int bytes) {
        byte[] raw = new byte[bytes];
        new SecureRandom().nextBytes(raw);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
    }

    static String codeChallenge(String verifier) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII));
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
    }

    static String validClientId(String value) {
        if (value == null || value.isBlank() || value.length() > 256 || !value.matches("[A-Za-z0-9._-]+"))
            throw new IllegalArgumentException("CALENDAR_OAUTH_CLIENT_ID_INVALID");
        return value.trim();
    }

    static String validClientSecret(String value) {
        if (value == null || value.isBlank() || value.length() > 512 || !value.matches("[\\x21-\\x7e]+"))
            throw new IllegalArgumentException("CALENDAR_OAUTH_CLIENT_SECRET_INVALID");
        return value.trim();
    }

    static String validRedirectUri(String value) {
        if (value == null || value.isBlank() || value.length() > 512)
            throw new IllegalArgumentException("CALENDAR_OAUTH_REDIRECT_INVALID");
        URI uri;
        try { uri = new URI(value.trim()); }
        catch (Exception invalid) { throw new IllegalArgumentException("CALENDAR_OAUTH_REDIRECT_INVALID"); }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        boolean loopbackHttp = scheme.equals("http") && (host.equals("127.0.0.1") || host.equals("localhost") || host.equals("[::1]"));
        boolean customUri = scheme.equals("taku-calendar") && host.equals("oauth");
        if (!loopbackHttp && !customUri) throw new IllegalArgumentException("CALENDAR_OAUTH_REDIRECT_INVALID");
        return value.trim();
    }

    static String buildAuthUrl(String clientId, String redirectUri, String state, String verifier) throws Exception {
        String cid = validClientId(clientId), redir = validRedirectUri(redirectUri);
        if (state == null || state.length() < 16 || verifier == null || verifier.length() < 43)
            throw new IllegalArgumentException("CALENDAR_OAUTH_STATE_INVALID");
        return AUTH_ENDPOINT
                + "?client_id=" + encode(cid)
                + "&redirect_uri=" + encode(redir)
                + "&response_type=code"
                + "&scope=" + encode(SCOPES)
                + "&access_type=offline"
                + "&prompt=consent"
                + "&state=" + encode(state)
                + "&code_challenge=" + encode(codeChallenge(verifier))
                + "&code_challenge_method=S256";
    }

    static TokenSet exchangeCode(String clientId, String clientSecret, String code, String verifier,
                                 String redirectUri, long nowMs, Connection connector) throws Exception {
        if (code == null || code.isBlank() || code.length() > 2048)
            throw new IllegalArgumentException("CALENDAR_OAUTH_CODE_INVALID");
        String body = "grant_type=authorization_code"
                + "&client_id=" + encode(validClientId(clientId))
                + "&client_secret=" + encode(validClientSecret(clientSecret))
                + "&code=" + encode(code.trim())
                + "&code_verifier=" + encode(verifier)
                + "&redirect_uri=" + encode(validRedirectUri(redirectUri));
        JSONObject json = postForm(TOKEN_ENDPOINT, body, connector);
        String access = json.optString("access_token", "").trim();
        String refresh = json.optString("refresh_token", "").trim();
        long expiresIn = json.optLong("expires_in", 0);
        if (access.isEmpty() || refresh.isEmpty() || expiresIn <= 0)
            throw new ApiError("CALENDAR_OAUTH_TOKEN_INCOMPLETE");
        return new TokenSet(access, refresh, nowMs + expiresIn * 1000L);
    }

    static TokenSet refreshAccessToken(String clientId, String clientSecret, String refreshToken,
                                       long nowMs, Connection connector) throws Exception {
        if (refreshToken == null || refreshToken.isBlank())
            throw new ApiError("CALENDAR_OAUTH_REQUIRED");
        String body = "grant_type=refresh_token"
                + "&client_id=" + encode(validClientId(clientId))
                + "&client_secret=" + encode(validClientSecret(clientSecret))
                + "&refresh_token=" + encode(refreshToken.trim());
        JSONObject json = postForm(TOKEN_ENDPOINT, body, connector);
        String access = json.optString("access_token", "").trim();
        String nextRefresh = json.optString("refresh_token", "").trim();
        long expiresIn = json.optLong("expires_in", 0);
        if (access.isEmpty() || expiresIn <= 0) throw new ApiError("CALENDAR_OAUTH_REFRESH_FAILED");
        return new TokenSet(access, nextRefresh.isEmpty() ? refreshToken.trim() : nextRefresh, nowMs + expiresIn * 1000L);
    }

    static String verifiedAccountEmail(String accessToken, String expected, Connection connector) throws Exception {
        JSONObject account = requestJson("GET", USERINFO_ENDPOINT, accessToken, null, connector);
        if (!account.optBoolean("email_verified") || account.optString("sub").isBlank())
            throw new ApiError("CALENDAR_OAUTH_ACCOUNT_UNVERIFIED");
        String email;
        try {
            email = CalendarLogic.email(account.optString("email"));
        } catch (IllegalArgumentException invalid) {
            throw new ApiError("CALENDAR_OAUTH_ACCOUNT_UNVERIFIED");
        }
        if (!expected.isEmpty() && !email.equalsIgnoreCase(expected))
            throw new ApiError("CALENDAR_OAUTH_ACCOUNT_MISMATCH");
        return email;
    }

    static FreeBusyResult queryFreeBusy(String accessToken, long startMs, long endMs,
                                        List<String> emails, Connection connector) throws Exception {
        CalendarLogic.window(startMs, endMs);
        if (accessToken == null || accessToken.isBlank()) throw new ApiError("CALENDAR_OAUTH_REQUIRED");
        if (emails == null || emails.isEmpty() || emails.size() > 20)
            throw new IllegalArgumentException("CALENDAR_EMAILS_INVALID");
        JSONArray items = new JSONArray();
        List<String> normalized = new ArrayList<>();
        for (String email : emails) {
            String clean = CalendarLogic.email(email);
            if (!normalized.contains(clean)) {
                normalized.add(clean);
                items.put(new JSONObject().put("id", clean));
            }
        }
        JSONObject payload = new JSONObject()
                .put("timeMin", Instant.ofEpochMilli(startMs).toString())
                .put("timeMax", Instant.ofEpochMilli(endMs).toString())
                .put("items", items);
        JSONObject response = requestJson("POST", FREEBUSY_ENDPOINT, accessToken, payload.toString(), connector);
        JSONObject calendars = response.optJSONObject("calendars");
        if (calendars == null) throw new ApiError("CALENDAR_FREEBUSY_MALFORMED");
        List<CalendarLogic.Busy> busy = new ArrayList<>();
        Map<String, String> errors = new LinkedHashMap<>();
        long syntheticId = -1000L;
        for (String email : normalized) {
            JSONObject entry = findIgnoreCase(calendars, email);
            if (entry == null) {
                errors.put(email, "missing_calendar_entry");
                continue;
            }
            JSONArray errList = entry.optJSONArray("errors");
            if (errList != null && errList.length() > 0) {
                JSONObject first = errList.optJSONObject(0);
                String reason = first == null ? "unknown" : first.optString("reason", "unknown");
                errors.put(email, reason.isBlank() ? "unknown" : reason);
                continue;
            }
            JSONArray spans = entry.optJSONArray("busy");
            if (spans == null) continue;
            for (int i = 0; i < spans.length(); i++) {
                JSONObject span = spans.optJSONObject(i);
                if (span == null) continue;
                long s = parseRfc3339(span.optString("start", ""));
                long e = parseRfc3339(span.optString("end", ""));
                if (e > s) busy.add(new CalendarLogic.Busy(syntheticId--, s, e, false, false, false, "busy:" + email));
            }
        }
        return new FreeBusyResult(busy, errors);
    }

    static CloudRsvpResult patchRsvp(String accessToken, String calendarId, String googleEventId,
                                     String selfEmail, String responseStatus, Connection connector) throws Exception {
        if (accessToken == null || accessToken.isBlank()) throw new ApiError("CALENDAR_OAUTH_REQUIRED");
        if (googleEventId == null || googleEventId.isBlank() || googleEventId.length() > 512)
            throw new IllegalArgumentException("CALENDAR_SYNC_ID_MISSING");
        String status = CalendarLogic.rsvpResponse(responseStatus);
        String self = CalendarLogic.email(selfEmail);
        String cal = (calendarId == null || calendarId.isBlank()) ? "primary" : calendarId.trim();
        String eventUrl = EVENTS_BASE + encodePath(cal) + "/events/" + encodePath(googleEventId.trim());
        JSONObject current = requestJson("GET", eventUrl, accessToken, null, connector);
        if (current.optBoolean("attendeesOmitted", false)) throw new ApiError("CALENDAR_CLOUD_RSVP_ATTENDEES_INCOMPLETE");
        JSONArray existing = current.optJSONArray("attendees");
        if (existing == null || existing.length() == 0) throw new ApiError("CALENDAR_RSVP_NOT_INVITED");
        JSONArray updated = new JSONArray();
        boolean matched = false;
        for (int i = 0; i < existing.length(); i++) {
            JSONObject row = existing.optJSONObject(i);
            if (row == null) throw new ApiError("CALENDAR_CLOUD_RSVP_ATTENDEES_INCOMPLETE");
            String rowEmail = row.optString("email", "").trim();
            if (row.optBoolean("self", false) || rowEmail.equalsIgnoreCase(self)) {
                if (matched || row.optBoolean("organizer", false)) throw new ApiError("CALENDAR_RSVP_NOT_INVITED");
                row.put("responseStatus", status);
                matched = true;
            }
            updated.put(row);
        }
        if (!matched) throw new ApiError("CALENDAR_RSVP_NOT_INVITED");
        // A concrete strong ETag is required for a conditional replacement of the attendee list.
        if (!(current.opt("etag") instanceof String etag) || !etag.matches("\"[\\x21\\x23-\\x7e]*\""))
            throw new ApiError("CALENDAR_CLOUD_RSVP_ETAG_REQUIRED");
        String patchUrl = eventUrl + "?sendUpdates=all";
        JSONObject result;
        try {
            result = requestJson("PATCH", patchUrl, accessToken,
                    new JSONObject().put("attendees", updated).toString(), etag, connector);
        } catch (ApiError conflict) {
            if (!"CALENDAR_CLOUD_RSVP_CONFLICT".equals(conflict.getMessage())) throw conflict;
            JSONObject latest = requestJson("GET", eventUrl, accessToken, null, connector);
            if (hasResponse(latest, self, status)) return new CloudRsvpResult(true, status);
            throw conflict;
        }
        if (hasResponse(result, self, status)) return new CloudRsvpResult(true, status);
        throw new ApiError("CALENDAR_CLOUD_RSVP_VERIFY_FAILED");
    }

    private static boolean hasResponse(JSONObject result, String self, String status) {
        JSONArray returned = result.optJSONArray("attendees");
        if (returned != null) {
            for (int i = 0; i < returned.length(); i++) {
                JSONObject row = returned.optJSONObject(i);
                if (row == null) continue;
                String rowEmail = row.optString("email", "").trim().toLowerCase(Locale.ROOT);
                if (row.optBoolean("self", false) || rowEmail.equals(self)) {
                    String actual = row.optString("responseStatus", "");
                    return !row.optBoolean("organizer", false) && status.equals(actual);
                }
            }
        }
        return false;
    }

    private static JSONObject findIgnoreCase(JSONObject object, String key) {
        if (object.has(key)) return object.optJSONObject(key);
        for (Iterator<String> it = object.keys(); it.hasNext(); ) {
            String k = it.next();
            if (k.equalsIgnoreCase(key)) return object.optJSONObject(k);
        }
        return null;
    }

    private static long parseRfc3339(String value) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException("CALENDAR_FREEBUSY_TIME_INVALID");
        try { return OffsetDateTime.parse(value.trim()).toInstant().toEpochMilli(); }
        catch (Exception invalid) { throw new IllegalArgumentException("CALENDAR_FREEBUSY_TIME_INVALID"); }
    }

    private static JSONObject postForm(String endpoint, String formBody, Connection connector) throws Exception {
        HttpURLConnection conn = connector.open(new URL(endpoint));
        try {
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8");
            conn.setRequestProperty("Accept", "application/json");
            conn.setDoOutput(true);
            byte[] bytes = formBody.getBytes(StandardCharsets.UTF_8);
            try (OutputStream out = conn.getOutputStream()) { out.write(bytes); }
            int code = conn.getResponseCode();
            String body = readBounded(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream());
            if (code < 200 || code >= 300) throw new ApiError("CALENDAR_OAUTH_HTTP_" + code);
            return new JSONObject(body);
        } catch (ApiError e) {
            throw e;
        } catch (Exception failure) {
            throw new ApiError("CALENDAR_OAUTH_NETWORK_ERROR");
        } finally {
            conn.disconnect();
        }
    }

    private static JSONObject requestJson(String method, String endpoint, String accessToken,
                                          String jsonBody, Connection connector) throws Exception {
        return requestJson(method, endpoint, accessToken, jsonBody, null, connector);
    }

    private static JSONObject requestJson(String method, String endpoint, String accessToken,
                                          String jsonBody, String ifMatch, Connection connector) throws Exception {
        HttpURLConnection conn = connector.open(new URL(endpoint));
        try {
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            if ("PATCH".equals(method)) {
                conn.setRequestMethod("POST");
                conn.setRequestProperty("X-HTTP-Method-Override", "PATCH");
            } else {
                conn.setRequestMethod(method);
            }
            conn.setRequestProperty("Authorization", "Bearer " + accessToken.trim());
            conn.setRequestProperty("Accept", "application/json");
            if (ifMatch != null) conn.setRequestProperty("If-Match", ifMatch);
            if (jsonBody != null) {
                conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
                conn.setDoOutput(true);
                byte[] bytes = jsonBody.getBytes(StandardCharsets.UTF_8);
                try (OutputStream out = conn.getOutputStream()) { out.write(bytes); }
            }
            int code = conn.getResponseCode();
            if (ifMatch != null && code == 412) throw new ApiError("CALENDAR_CLOUD_RSVP_CONFLICT");
            String body = readBounded(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream());
            if (code == 401) throw new ApiError("CALENDAR_OAUTH_UNAUTHORIZED");
            if (code == 403) throw new ApiError("CALENDAR_API_FORBIDDEN");
            if (code == 404) throw new ApiError("CALENDAR_API_NOT_FOUND");
            if (code < 200 || code >= 300) throw new ApiError("CALENDAR_API_HTTP_" + code);
            return new JSONObject(body);
        } catch (ApiError e) {
            throw e;
        } catch (Exception failure) {
            throw new ApiError("CALENDAR_API_NETWORK_ERROR");
        } finally {
            conn.disconnect();
        }
    }

    private static String readBounded(InputStream stream) throws IOException {
        if (stream == null) return "{}";
        try (InputStream in = stream; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096]; int count;
            while ((count = in.read(buf)) != -1) {
                if (out.size() + count > MAX_RESPONSE_BYTES) throw new ApiError("CALENDAR_API_RESPONSE_TOO_LARGE");
                out.write(buf, 0, count);
            }
            return out.toString(StandardCharsets.UTF_8);
        }
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String encodePath(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private CalendarGoogleApi() {}
}
