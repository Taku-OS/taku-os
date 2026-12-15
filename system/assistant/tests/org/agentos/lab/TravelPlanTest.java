package org.agentos.lab;

import java.io.IOException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import org.json.*;

/** Calculation and bridge boundaries. Android location reads use a fixture. */
public final class TravelPlanTest {
    static int checks;
    static final long NOW = 1_800_000_000_000L;
    static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
    static JSONObject input() throws Exception {
        return new JSONObject().put("action","plan").put("event",new JSONObject().put("id","synthetic-event")
                .put("start",NOW+3600_000).put("location","Public Museum"))
                .put("route",new JSONObject().put("origin","Public Station").put("destination","Public Museum")
                        .put("mode","driving").put("source","observed route preview").put("observedAt",NOW)
                        .put("durationSeconds",1200).put("trafficDurationSeconds",1800));
    }
    interface Attempt { void run() throws Exception; }
    static void rejects(String code, Attempt attempt) throws Exception {
        try { attempt.run(); } catch (Exception e) { check(code.equals(e.getMessage()),code+" got "+e); return; }
        throw new AssertionError("Accepted "+code);
    }
    public static void main(String[] args) throws Exception {
        JSONObject plan=TravelPlan.calculate(input(),NOW);
        check(plan.getLong("leaveAt")==NOW+1200_000,"traffic total replaces base duration");
        check(plan.getLong("arrivalIfLeavingNow")==NOW+1800_000,"ETA");
        check(plan.getLong("waitSeconds")==300,"refresh before stale traffic");
        check(plan.getBoolean("trafficIncluded")&&!plan.getBoolean("liveTrafficQueried"),"provenance explicit");
        JSONObject noTraffic=input();noTraffic.getJSONObject("route").remove("trafficDurationSeconds");
        check(!TravelPlan.calculate(noTraffic,NOW).getBoolean("trafficIncluded"),"no invented traffic");
        for (long buffer : new long[]{0,10,180}) {
            JSONObject p=TravelPlan.calculate(input().put("bufferMinutes",buffer),NOW);
            check(p.getLong("leaveAt")==NOW+1800_000-buffer*60_000,"buffer "+buffer);
        }
        JSONObject late=input();late.getJSONObject("event").put("start",NOW+600_000);
        plan=TravelPlan.calculate(late,NOW);check(plan.getBoolean("leaveNow")&&plan.getLong("lateBySeconds")==1800,"late departure");
        for (long age : new long[]{0,240_000,241_000,300_000}) {
            JSONObject v=input();v.getJSONObject("route").put("observedAt",NOW-age);
            check(TravelPlan.calculate(v,NOW).getLong("waitSeconds")== (age<=240_000 ? (300_000-age)/1000 : 0),"60s floor "+age);
        }
        for (long delta : new long[]{1,-300_001}) {
            JSONObject v=input();v.getJSONObject("route").put("observedAt",NOW+delta);
            rejects("TRAVEL_ROUTE_STALE",()->TravelPlan.calculate(v,NOW));
        }
        for (String f:new String[]{"allDay","cancelled","declined"}) {
            JSONObject v=input();v.getJSONObject("event").put(f,true);
            rejects("TRAVEL_EVENT_NOT_ELIGIBLE",()->TravelPlan.calculate(v,NOW));
            v.getJSONObject("event").put(f,"false");rejects("TRAVEL_INVALID_"+f,()->TravelPlan.calculate(v,NOW));
        }
        for (long start:new long[]{NOW,NOW-1,NOW+7*TravelPlan.DAY_MS+1}) {
            JSONObject v=input();v.getJSONObject("event").put("start",start);
            rejects("TRAVEL_EVENT_OUTSIDE_WINDOW",()->TravelPlan.calculate(v,NOW));
        }
        for (Object value:new Object[]{-1,181,1.5,"10",Long.MAX_VALUE})
            rejects("TRAVEL_INVALID_bufferMinutes",()->TravelPlan.calculate(input().put("bufferMinutes",value),NOW));
        for (Object value:new Object[]{0,-1,604801,1.2,"1200",Long.MAX_VALUE}) {
            JSONObject v=input();v.getJSONObject("route").put("durationSeconds",value);
            rejects("TRAVEL_INVALID_durationSeconds",()->TravelPlan.calculate(v,NOW));
        }
        JSONObject changed=input();changed.getJSONObject("event").put("location","Other Museum");
        rejects("TRAVEL_DESTINATION_MISMATCH",()->TravelPlan.calculate(changed,NOW));
        JSONObject online=input();online.getJSONObject("event").put("location","https://meet.example.test/room");
        rejects("TRAVEL_VIRTUAL_LOCATION",()->TravelPlan.calculate(online,NOW));
        rejects("TRAVEL_UNSUPPORTED_FIELD",()->TravelPlan.calculate(input().put("navigate",true),NOW));
        for(String mode:new String[]{"driving","walking","transit","bicycling","two-wheeler"}) {
            JSONObject v=input();v.getJSONObject("route").put("mode",mode);check(TravelPlan.calculate(v,NOW).getString("mode").equals(mode),mode);
        }
        // Boundary/property sweep: no wake later than departure or evidence expiry; no negative durations.
        for(int sec=1;sec<=7200;sec+=37) {
            JSONObject v=input();v.getJSONObject("route").put("trafficDurationSeconds",sec);
            JSONObject p=TravelPlan.calculate(v,NOW); long wait=p.getLong("waitSeconds");
            check(wait==0 || (wait>=60 && NOW+wait*1000<=p.getLong("leaveAt") && wait<=300),"bounded wake "+sec);
        }
        long now = System.currentTimeMillis();
        JSONObject observed = input();
        observed.getJSONObject("event").put("start", now + 3600_000);
        observed.getJSONObject("route").put("observedAt", now).put("durationSeconds", 1008).remove("trafficDurationSeconds");
        JSONObject actual = TravelPlanBridge.control("travel", observed);
        check(actual.getLong("leaveAt") == now + 3600_000 - 1008_000 - 600_000, "baseline estimate plus default buffer");
        check(!actual.getBoolean("trafficIncluded") && !actual.getBoolean("navigationStarted") && !actual.has("reminderScheduled"),
                "no live traffic, navigation or reminder");
        rejects("TRAVEL_ACTION_UNSUPPORTED", () -> TravelPlanBridge.control("travel", input().put("action", "remind")));
        JSONObject read = new JSONObject().put("action", "current");
        rejects("LOCATION_ACTION_UNSUPPORTED", () -> LocationBridge.control("travel", new JSONObject().put("action", "register")));
        rejects("TRAVEL_UNSUPPORTED_FIELD", () -> LocationBridge.control("travel", new JSONObject().put("action", "current").put("radius", 20)));
        MemoryBridge.locationOutput = "TAKU_LOCATION_ERROR:LOCATION_DISABLED";
        rejects("LOCATION_DISABLED", () -> LocationBridge.control("travel", read));
        MemoryBridge.locationOutput = "unavailable";
        rejects("LOCATION_UNAVAILABLE", () -> LocationBridge.control("travel", read));
        MemoryBridge.locationOutput = "TAKU_LOCATION:{invalid JSON";
        rejects("LOCATION_UNAVAILABLE", () -> LocationBridge.control("travel", read));
        try {
            for (Exception failure : new Exception[]{
                    new IOException("Memory service timed out"),
                    new IOException("Memory service denied access"),
                    new ExecutionException(new IOException("Memory result is too large")),
                    new TimeoutException("reader stalled")}) {
                MemoryBridge.locationFailure = failure;
                rejects("LOCATION_UNAVAILABLE", () -> LocationBridge.control("travel", read));
                JSONObject rejected = LocationBridge.tool("travel", read);
                check(!rejected.getBoolean("success") && rejected.getString("text").equals("LOCATION_UNAVAILABLE"),
                        "location reply preserves its public code");
            }
            InterruptedException stopped = new InterruptedException("cancelled");
            MemoryBridge.locationFailure = stopped;
            try {
                LocationBridge.tool("travel", read);
                throw new AssertionError("Location ignored cancellation");
            } catch (InterruptedException actualStop) {
                check(actualStop == stopped, "cancellation propagates unchanged");
            }
        } finally {
            MemoryBridge.locationFailure = null;
        }
        JSONObject fix = new JSONObject().put("latitude", 0).put("longitude", 0).put("provider", "fixture")
                .put("ageMs", 23).put("accuracyMeters", 12).put("mock", true).put("cached", false);
        MemoryBridge.locationOutput = "TAKU_LOCATION:" + fix;
        check(LocationBridge.control("travel", read).similar(fix), "preserve location evidence and mock status");
        MemoryBridge.locationOutput = null;
        for (JSONObject tool : new JSONObject[]{LocationBridge.definition(), TravelPlanBridge.definition()}) {
            JSONArray actions = tool.getJSONObject("properties").getJSONObject("action").getJSONArray("enum");
            check(actions.length() == 1 && (tool.getString("name").equals("location") ? "current" : "plan").equals(actions.getString(0)),
                    "only read-only action advertised");
        }
        System.out.println("TravelPlanTest: "+checks+" checks passed");
    }
}
