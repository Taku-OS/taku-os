package org.agentos.assistant;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.json.*;

public final class CalendarGoogleApiTest {
    private static int checks;
    private static void check(boolean cond, String msg) { checks++; if (!cond) throw new AssertionError(msg); }
    interface Action { void run() throws Exception; }
    private static void rejects(String code, Action action) throws Exception {
        try { action.run(); throw new AssertionError("Expected " + code); }
        catch (Exception e) { check(code.equals(e.getMessage()), "expected " + code + " got " + e.getMessage()); }
    }

    private static final class StubConn extends HttpURLConnection {
        final int status; final String response;
        final ByteArrayOutputStream written = new ByteArrayOutputStream();
        String methodOverride, authHeader, ifMatch;
        StubConn(URL url, int status, String response) { super(url); this.status = status; this.response = response; }
        public int getResponseCode() { return status; }
        public InputStream getInputStream() { return new ByteArrayInputStream(response.getBytes(StandardCharsets.UTF_8)); }
        public InputStream getErrorStream() { return new ByteArrayInputStream(response.getBytes(StandardCharsets.UTF_8)); }
        public OutputStream getOutputStream() { return written; }
        public void setRequestProperty(String k, String v) {
            super.setRequestProperty(k, v);
            if ("X-HTTP-Method-Override".equalsIgnoreCase(k)) methodOverride = v;
            if ("Authorization".equalsIgnoreCase(k)) authHeader = v;
            if ("If-Match".equalsIgnoreCase(k)) ifMatch = v;
        }
        public void connect() {}
        public void disconnect() {}
        public boolean usingProxy() { return false; }
    }

    public static void main(String[] args) throws Exception {
        // Email and RSVP validation
        check(CalendarLogic.email("  Alice.Smith+test@Example.COM ").equals("alice.smith+test@example.com"), "email normalized");
        for (String bad : List.of("", "no-at", "a..b@example.com", "a@b", "a@b.c", "a b@example.com"))
            rejects("CALENDAR_EMAIL_INVALID", () -> CalendarLogic.email(bad));
        for (String ok : List.of("accepted", "DECLINED", " Tentative "))
            check(Set.of("accepted", "declined", "tentative").contains(CalendarLogic.rsvpResponse(ok)), "rsvp ok: " + ok);
        for (String bad : List.of("", "yes", "maybe", "needsAction"))
            rejects("CALENDAR_RSVP_INVALID", () -> CalendarLogic.rsvpResponse(bad));

        // OAuth PKCE URL
        String verifier = CalendarGoogleApi.randomUrlSafe(48);
        String state = CalendarGoogleApi.randomUrlSafe(24);
        String url = CalendarGoogleApi.buildAuthUrl("123.apps.googleusercontent.com", "http://127.0.0.1:8765/callback", state, verifier);
        check(url.startsWith(CalendarGoogleApi.AUTH_ENDPOINT + "?"), "google auth endpoint");
        check(url.contains("code_challenge_method=S256") && url.contains("access_type=offline"), "pkce offline");
        check(url.contains("scope=openid%20email"), "account verification scopes");
        rejects("CALENDAR_OAUTH_REDIRECT_INVALID", () -> CalendarGoogleApi.buildAuthUrl("123.apps.googleusercontent.com", "https://evil.example/cb", state, verifier));
        rejects("CALENDAR_OAUTH_CLIENT_ID_INVALID", () -> CalendarGoogleApi.validClientId("bad id with space"));
        rejects("CALENDAR_OAUTH_CLIENT_SECRET_INVALID", () -> CalendarGoogleApi.validClientSecret(" "));

        // Token exchange and refresh
        List<StubConn> tokenCalls = new ArrayList<>();
        CalendarGoogleApi.TokenSet tokens = CalendarGoogleApi.exchangeCode(
                "cid.apps.googleusercontent.com", "secret-val", "auth-code", verifier,
                "http://127.0.0.1:8765/callback", 1_000_000L, u -> {
                    StubConn c = new StubConn(u, 200, "{\"access_token\":\"atk-1\",\"refresh_token\":\"rtk-1\",\"expires_in\":3600}");
                    tokenCalls.add(c);
                    return c;
                });
        check(tokens.accessToken().equals("atk-1") && tokens.refreshToken().equals("rtk-1") && tokens.expiresAtMs() == 4_600_000L, "token exchange");
        check(tokenCalls.get(0).written.toString(StandardCharsets.UTF_8).contains("code_verifier="), "pkce verifier sent");
        CalendarGoogleApi.Connection profile = u -> {
            check(u.toString().equals(CalendarGoogleApi.USERINFO_ENDPOINT), "Google UserInfo endpoint");
            return new StubConn(u, 200, "{\"sub\":\"123\",\"email\":\"Me@Example.com\",\"email_verified\":true}");
        };
        check(CalendarGoogleApi.verifiedAccountEmail("atk-1", "me@example.com", profile).equals("me@example.com"), "verified account");
        rejects("CALENDAR_OAUTH_ACCOUNT_MISMATCH", () -> CalendarGoogleApi.verifiedAccountEmail("atk-1", "other@example.com", profile));
        rejects("CALENDAR_OAUTH_ACCOUNT_UNVERIFIED", () -> CalendarGoogleApi.verifiedAccountEmail("atk-1", "",
                u -> new StubConn(u, 200, "{\"sub\":\"123\",\"email\":\"me@example.com\",\"email_verified\":false}")));

        CalendarGoogleApi.TokenSet refreshed = CalendarGoogleApi.refreshAccessToken(
                "cid.apps.googleusercontent.com", "secret-val", "rtk-1", 5_000_000L,
                u -> new StubConn(u, 200, "{\"access_token\":\"atk-2\",\"expires_in\":1800}"));
        check(refreshed.accessToken().equals("atk-2") && refreshed.refreshToken().equals("rtk-1") && refreshed.expiresAtMs() == 6_800_000L, "refresh preserves rt");
        rejects("CALENDAR_OAUTH_HTTP_400", () -> CalendarGoogleApi.refreshAccessToken(
                "cid.apps.googleusercontent.com", "secret-val", "bad", 5_000_000L,
                u -> new StubConn(u, 400, "{\"error\":\"invalid_grant\",\"secret\":\"must-not-leak\"}")));

        // FreeBusy query + merging + per-email error handling
        long wStart = 1767225600000L; // 2026-01-01T00:00:00Z
        long wEnd = wStart + 4 * 3600_000L;
        String fbJson = new JSONObject().put("calendars", new JSONObject()
                .put("peer@example.com", new JSONObject().put("busy", new JSONArray()
                        .put(new JSONObject().put("start", "2026-01-01T01:00:00Z").put("end", "2026-01-01T02:00:00Z"))))
                .put("private@example.com", new JSONObject().put("errors", new JSONArray()
                        .put(new JSONObject().put("domain", "global").put("reason", "notFound"))))).toString();
        CalendarGoogleApi.FreeBusyResult fb = CalendarGoogleApi.queryFreeBusy(
                "atk-2", wStart, wEnd, List.of("Peer@Example.com", "private@example.com"),
                u -> new StubConn(u, 200, fbJson));
        check(fb.busy().size() == 1 && fb.busy().get(0).start() == wStart + 3600_000L && fb.busy().get(0).end() == wStart + 7200_000L, "busy span parsed");
        check("notFound".equals(fb.errors().get("private@example.com")), "per-email error preserved");
        List<CalendarLogic.Slot> mergedSlots = CalendarLogic.free(fb.busy(), wStart, wEnd, 30, false);
        check(mergedSlots.size() == 2 && mergedSlots.get(0).start() == wStart && mergedSlots.get(0).end() == wStart + 3600_000L
                && mergedSlots.get(1).start() == wStart + 7200_000L && mergedSlots.get(1).end() == wEnd, "merged free slots exact");
        rejects("CALENDAR_OAUTH_UNAUTHORIZED", () -> CalendarGoogleApi.queryFreeBusy(
                "expired", wStart, wEnd, List.of("peer@example.com"),
                u -> new StubConn(u, 401, "{\"error\":\"unauthorized\"}")));

        // Cloud RSVP patch preserves other attendees
        List<StubConn> rsvpCalls = new ArrayList<>();
        String etag = "\"event-version-1\"";
        JSONObject getEvent = new JSONObject().put("etag", etag).put("attendees", new JSONArray()
                .put(new JSONObject().put("email", "boss@example.com").put("organizer", true).put("responseStatus", "accepted"))
                .put(new JSONObject().put("email", "me@example.com").put("self", true).put("responseStatus", "needsAction")));
        String getEventBody = getEvent.toString();
        String patchEventBody = new JSONObject().put("attendees", new JSONArray()
                .put(new JSONObject().put("email", "boss@example.com").put("organizer", true).put("responseStatus", "accepted"))
                .put(new JSONObject().put("email", "me@example.com").put("self", true).put("responseStatus", "accepted"))).toString();
        CalendarGoogleApi.CloudRsvpResult rsvp = CalendarGoogleApi.patchRsvp(
                "atk-2", "me@example.com", "evt123", "me@example.com", "accepted", u -> {
                    StubConn c = rsvpCalls.isEmpty() ? new StubConn(u, 200, getEventBody) : new StubConn(u, 200, patchEventBody);
                    rsvpCalls.add(c);
                    return c;
                });
        check(rsvp.updated() && "accepted".equals(rsvp.responseStatus()), "cloud rsvp verified");
        check(rsvpCalls.size() == 2 && "PATCH".equals(rsvpCalls.get(1).methodOverride), "patch override used");
        check(rsvpCalls.get(0).ifMatch == null && etag.equals(rsvpCalls.get(1).ifMatch), "patch uses exact GET ETag");
        JSONObject sentPatch = new JSONObject(rsvpCalls.get(1).written.toString(StandardCharsets.UTF_8));
        check(sentPatch.getJSONArray("attendees").length() == 2
                && "boss@example.com".equals(sentPatch.getJSONArray("attendees").getJSONObject(0).getString("email"))
                && "accepted".equals(sentPatch.getJSONArray("attendees").getJSONObject(0).getString("responseStatus"))
                && "accepted".equals(sentPatch.getJSONArray("attendees").getJSONObject(1).getString("responseStatus")),
                "other attendees preserved during RSVP");

        rsvpCalls.clear();
        rejects("CALENDAR_CLOUD_RSVP_CONFLICT", () -> CalendarGoogleApi.patchRsvp(
                "atk-2", "me@example.com", "evt123", "me@example.com", "accepted", u -> {
                    StubConn c = rsvpCalls.size() == 1 ? new StubConn(u, 412, "{}") : new StubConn(u, 200, getEventBody);
                    rsvpCalls.add(c);
                    return c;
                }));
        check(rsvpCalls.size() == 3 && etag.equals(rsvpCalls.get(1).ifMatch) && "GET".equals(rsvpCalls.get(2).getRequestMethod()),
                "conflict only triggers readback");
        rsvpCalls.clear();
        check(CalendarGoogleApi.patchRsvp("atk-2", "primary", "evt123", "me@example.com", "accepted", u -> {
            StubConn c = switch (rsvpCalls.size()) {
                case 0 -> new StubConn(u, 200, getEventBody);
                case 1 -> new StubConn(u, 412, "{}");
                default -> new StubConn(u, 200, patchEventBody);
            };
            rsvpCalls.add(c);
            return c;
        }).updated(), "already-synced RSVP is verified after ETag conflict");

        for (Object invalidTag : List.of(JSONObject.NULL, "*", "W/\"version\"", "unquoted", "\"one\", \"two\"")) {
            getEvent.put("etag", invalidTag);
            assertRsvpNotPatched(getEvent, "CALENDAR_CLOUD_RSVP_ETAG_REQUIRED");
        }
        getEvent.remove("etag");
        assertRsvpNotPatched(getEvent, "CALENDAR_CLOUD_RSVP_ETAG_REQUIRED");
        getEvent.put("etag", etag).put("attendeesOmitted", true);
        assertRsvpNotPatched(getEvent, "CALENDAR_CLOUD_RSVP_ATTENDEES_INCOMPLETE");

        System.out.println("CalendarGoogleApiTest: " + checks + " checks passed");
    }

    private static void assertRsvpNotPatched(JSONObject event, String error) throws Exception {
        List<StubConn> calls = new ArrayList<>();
        rejects(error, () -> CalendarGoogleApi.patchRsvp(
                "atk-2", "me@example.com", "evt123", "me@example.com", "accepted", url -> {
                    StubConn conn = new StubConn(url, 200, event.toString());
                    calls.add(conn);
                    return conn;
                }));
        check(calls.size() == 1 && calls.get(0).methodOverride == null, "invalid event never triggers PATCH");
    }
}
