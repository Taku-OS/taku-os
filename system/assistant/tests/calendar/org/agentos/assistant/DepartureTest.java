package org.agentos.assistant;

import java.util.*;
import org.json.*;

/** Synthetic inputs are confined to host policy tests; device acceptance uses real Android observations. */
public final class DepartureTest {
    private static int count;
    private static final long NOW = 1_800_000_000_000L;
    private static void check(boolean value, String label) { count++; if (!value) throw new AssertionError(label); }
    private interface Work { void run() throws Exception; }
    private static void rejects(String code, Work work) throws Exception {
        count++;
        try { work.run(); throw new AssertionError("Expected " + code); }
        catch (IllegalArgumentException expected) { if (!code.equals(expected.getMessage())) throw new AssertionError(expected); }
    }
    private static CalendarChangeTracker.Event event(long id, long start, String location) {
        return new CalendarChangeTracker.Event(id, start, start + 60_000, "Meeting", location, false, false, false);
    }
    private static RouteEstimateProvider.Fix fix() { return new RouteEstimateProvider.Fix(1, 2, 10, NOW, 0, false, "gps"); }
    private static RouteEstimateProvider.Estimate route(long observed, String destination) {
        return new RouteEstimateProvider.Estimate(destination, "Address", 3, 4, 40 * 60_000, 30000, observed, "host fixture", false, fix());
    }
    public static void main(String[] args) throws Exception {
        var a = event(1, NOW + 50 * 60_000, "Physical station");
        var before = CalendarChangeTracker.snapshot(List.of(a), NOW);
        check(CalendarChangeTracker.diff(Map.of(), before).get(0).kind().equals("added"), "add");
        check(CalendarChangeTracker.diff(before, before).isEmpty(), "idempotent persisted snapshot");
        check(CalendarChangeTracker.diff(before, Map.of()).get(0).kind().equals("cancelled"), "delete");
        var b = event(1, NOW + 80 * 60_000, "Other station");
        var changes = CalendarChangeTracker.diff(before, Map.of(1L, b));
        check(changes.size() == 2 && changes.get(0).kind().equals("rescheduled") && changes.get(1).kind().equals("location_changed"), "both changed");
        check(CalendarChangeTracker.snapshot(List.of(b, a), NOW).get(1L).equals(a), "nearest recurrence only");
        for (var excluded : List.of(
                new CalendarChangeTracker.Event(2, a.start(), a.end(), "", "", true, false, false),
                new CalendarChangeTracker.Event(3, a.start(), a.end(), "", "", false, true, false),
                new CalendarChangeTracker.Event(4, a.start(), a.end(), "", "", false, false, true),
                event(5, NOW, "Station"), event(6, NOW + CalendarChangeTracker.WINDOW_MS + 1, "Station")))
            check(CalendarChangeTracker.snapshot(List.of(excluded), NOW).isEmpty(), "ineligible removed");
        var plan = DeparturePlanner.plan(a, route(NOW, a.location()), 10, NOW);
        check(plan.leaveAt() == NOW && plan.due(), "40m+10m must fire at T-50");
        var future = event(1, NOW + 4 * 60 * 60_000, a.location());
        plan = DeparturePlanner.plan(future, route(NOW, a.location()), 10, NOW);
        check(!plan.due() && plan.refreshAt() <= future.start() - 120 * 60_000, "monitor 120m ahead");
        check(DeparturePlanner.plan(a, route(NOW, a.location()), 0, NOW).leaveAt() == NOW + 10 * 60_000, "zero buffer");
        check(DeparturePlanner.plan(a, route(NOW, a.location()), 180, NOW).due(), "max buffer");
        rejects("DEPARTURE_BUFFER_INVALID", () -> DeparturePlanner.buffer(-1));
        rejects("DEPARTURE_BUFFER_INVALID", () -> DeparturePlanner.buffer(181));
        rejects("DEPARTURE_BUFFER_INVALID", () -> DeparturePlanner.buffer(1.5));
        rejects("DEPARTURE_BUFFER_INVALID", () -> DeparturePlanner.buffer("10"));
        rejects("DEPARTURE_BUFFER_INVALID", () -> DeparturePlanner.buffer(Double.NaN));
        rejects("DEPARTURE_ROUTE_STALE", () -> DeparturePlanner.plan(a, route(NOW-300001, a.location()), 10, NOW));
        rejects("DEPARTURE_ROUTE_STALE", () -> DeparturePlanner.plan(a, route(NOW+1, a.location()), 10, NOW));
        rejects("DEPARTURE_DESTINATION_MISMATCH", () -> DeparturePlanner.plan(a, route(NOW, "Elsewhere"), 10, NOW));
        rejects("DEPARTURE_EVENT_INELIGIBLE", () -> DeparturePlanner.plan(event(1,NOW,"Station"),route(NOW,"Station"),10,NOW));
        for (String virtual : List.of("https://example.com", "tel:123", "mailto:a@b", "Zoom", "Zoom meeting", "Google Meet", "meet.google.com/abc", "Teams", "online"))
            rejects("DEPARTURE_VIRTUAL_LOCATION", () -> DepartureRouteEstimator.physical(virtual));
        rejects("DEPARTURE_LOCATION_REQUIRED", () -> DepartureRouteEstimator.physical(" "));
        DepartureRouteEstimator.physical("Physical station, Main Street");
        rejects("LOCATION_MOCK_REJECTED", () -> DepartureRouteEstimator.fix(new RouteEstimateProvider.Fix(1,2,10,NOW,0,true,"gps")));
        rejects("LOCATION_FIX_STALE", () -> DepartureRouteEstimator.fix(new RouteEstimateProvider.Fix(1,2,10,NOW,120001,false,"gps")));
        rejects("LOCATION_FIX_STALE", () -> DepartureRouteEstimator.fix(new RouteEstimateProvider.Fix(1,2,10,NOW,-1,false,"gps")));
        rejects("LOCATION_ACCURACY_UNAVAILABLE", () -> DepartureRouteEstimator.fix(new RouteEstimateProvider.Fix(1,2,Double.NaN,NOW,0,false,"gps")));
        rejects("DEPARTURE_COORDINATES_INVALID", () -> DepartureRouteEstimator.coordinate(91,0));
        rejects("DEPARTURE_COORDINATES_INVALID", () -> DepartureRouteEstimator.coordinate(Double.NaN,0));
        rejects("DEPARTURE_ADDRESS_UNRESOLVED", () -> DepartureRouteEstimator.geocode("[]"));
        var place = DepartureRouteEstimator.geocode("[{\"lat\":\"1.5\",\"lon\":\"2.5\",\"display_name\":\"Station\"}]");
        check(place.latitude()==1.5 && place.longitude()==2.5, "geocode coordinates");
        JSONObject response = new JSONObject().put("code","Ok").put("routes",new JSONArray().put(new JSONObject().put("duration",123.4).put("distance",1000)))
                .put("waypoints",new JSONArray().put(new JSONObject().put("distance",10)).put(new JSONObject().put("distance",20)));
        var observed = DepartureRouteEstimator.route(response.toString(),"Station",place,fix(),NOW);
        check(observed.durationMs()==123400 && !observed.trafficIncluded() && observed.observedAt()==NOW, "observed duration not fabricated traffic");
        response.getJSONArray("waypoints").getJSONObject(1).put("distance",1501);
        rejects("DEPARTURE_ROUTE_SNAP_TOO_FAR", () -> DepartureRouteEstimator.route(response.toString(),"Station",place,fix(),NOW));
        response.getJSONArray("waypoints").getJSONObject(1).put("distance",0);
        response.getJSONArray("routes").getJSONObject(0).put("duration",-1);
        rejects("DEPARTURE_DURATION_INVALID", () -> DepartureRouteEstimator.route(response.toString(),"Station",place,fix(),NOW));
        rejects("DEPARTURE_ROUTE_UNAVAILABLE", () -> DepartureRouteEstimator.route("{\"code\":\"NoRoute\"}","Station",place,fix(),NOW));
        JSONObject r = new JSONObject().put("latitude",1.5).put("longitude",2.5).put("destination","Station & Coffee")
                .put("resolvedAddress","123 Main Street").put("durationMs",123400).put("source","host fixture");
        check(DepartureCard.maps(r).contains("destination=1.5,2.5"), "exact maps destination");
        check(DepartureCard.uber(r).contains("dropoff[longitude]=2.5") && DepartureCard.uber(r).contains("Station%20%26%20Coffee"), "escaped Uber destination");
        JSONObject state = new JSONObject().put("event",new JSONObject().put("eventId",1).put("start",a.start()).put("title","Meeting").put("location","Station"))
                .put("route",r).put("leaveAt",NOW).put("createdAt",NOW);
        var card = DepartureCard.build(state);
        var accepted = org.agentos.agent.home.feed.FeedCard.Companion.parseGenerated(card);
        check(accepted.getId().equals("travel.departure.1"), "accepted by the production Home Feed parser");
        check(card.getString("id").equals("travel.departure.1"), "deterministic card id");
        check(card.getJSONObject("actions").getJSONObject("dismiss").getJSONObject("intent").getString("type").equals("dismiss"), "real dismiss action");
        check(card.getLong("expiresAt")==a.start(), "expiry at event start");
        check(DepartureSchedulePolicy.refreshAt(a.start(), NOW+30_000, NOW)>NOW, "no immediate refresh busy loop");
        check(DeparturePlanner.remainsDismissed(false,true,false), "explicit dismiss persists within generation");
        check(DeparturePlanner.remainsDismissed(false,false,true), "GUI dismiss persists within generation");
        check(!DeparturePlanner.remainsDismissed(true,true,true), "new destination or time resets old dismissal");
        check(!DeparturePlanner.remainsDismissed(false,false,false), "active reminder remains visible");
        System.out.println("DepartureTest: " + count + " checks passed");
    }
}
