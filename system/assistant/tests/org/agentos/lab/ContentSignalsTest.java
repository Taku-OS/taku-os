package org.agentos.lab;

import android.app.usage.UsageEvents.Event;
import java.time.Instant;
import org.json.JSONArray;
import org.json.JSONObject;

/** Synthetic fixtures for the Instagram evidence and usage calculations. */
public final class ContentSignalsTest {
    static int checks; static final long NOW=Instant.parse("2026-12-08T04:00:00Z").toEpochMilli();
    static final String PKG="com.instagram.android";
    interface Action { void run() throws Exception; }
    static void check(boolean value,String why) {checks++;if(!value)throw new AssertionError(why);}
    static void rejects(Action fn) throws Exception {try{fn.run();}catch(IllegalArgumentException|SecurityException expected){checks++;return;}throw new AssertionError("expected rejection");}
    static JSONObject proof(String quote) throws Exception {return new JSONObject().put("ref","observation:test-1").put("observedAt",NOW).put("quote",quote);}
    static JSONObject usage() throws Exception {return new JSONObject().put("packageName",PKG).put("from",NOW-600_000).put("to",NOW).put("foregroundMs",300_000).put("sessionMs",120_000).put("coverage","lower_bound");}
    static JSONObject budget() throws Exception {return new JSONObject().put("packageName",PKG).put("usage",usage()).put("policy",new JSONObject().put("userRuleRef","user-rule:1").put("windowBudgetMs",300_000));}
    public static void main(String[] args) throws Exception {
        windows(); entities(); usagePackages(); budgets();
        System.out.println("ContentSignalsTest: "+checks+" checks passed");
    }
    static void windows() {
        AppUsageWindow w=new AppUsageWindow(100,1000);w.event(50,"a",Event.ACTIVITY_RESUMED);w.event(200,"b",Event.ACTIVITY_RESUMED);w.event(400,"a",Event.ACTIVITY_PAUSED);w.event(500,"b",Event.ACTIVITY_PAUSED);
        check(w.foregroundMs()==400,"overlapping activity union, clipped left");check(w.sessionMs()==0,"closed session");
        w.event(800,"a",Event.ACTIVITY_RESUMED);check(w.foregroundMs()==600,"open session clipped right");check(w.sessionMs()==950,"short activity navigation keeps browsing session");
        AppUsageWindow missing=new AppUsageWindow(100,1000);missing.event(200,"a",Event.ACTIVITY_PAUSED);check(missing.foregroundMs()==0&&missing.missingPauseStart(),"missing left boundary never invented");
        for (int event : new int[]{Event.DEVICE_SHUTDOWN, Event.DEVICE_STARTUP, Event.KEYGUARD_SHOWN}) {
            AppUsageWindow boundary = new AppUsageWindow(100, 1000);
            boundary.event(100, "a", Event.ACTIVITY_RESUMED);
            boundary.event(400, null, event);
            check(AppUsageWindow.endsSession(event) && boundary.foregroundMs() == 300 && boundary.sessionMs() == 0,
                    "device or lock boundary closes foreground activity");
        }
        AppUsageWindow unlock = new AppUsageWindow(100, 1000);
        unlock.event(100, "a", Event.ACTIVITY_RESUMED);
        unlock.event(300, null, Event.KEYGUARD_HIDDEN);
        unlock.event(600, "a", Event.ACTIVITY_PAUSED);
        check(!AppUsageWindow.endsSession(Event.KEYGUARD_HIDDEN)
                && unlock.foregroundMs() == 500 && !unlock.missingPauseStart(),
                "unlock after resume keeps the full foreground interval");
        check(w.coverage().equals("lower_bound"),"retention uncertainty exposed");
    }
    static void entities() throws Exception {
        JSONArray entities=new JSONArray();for(String type:new String[]{"product","place","restaurant","music","knowledge"})entities.put(new JSONObject().put("type",type).put("label","sample").put("evidence",proof("Observed sample")));
        JSONObject in=new JSONObject().put("packageName",PKG).put("entities",entities),out=ContentSignals.entities(in,NOW);
        check(out.getJSONArray("entities").length()==5,"multi-entity routes retained");check(!out.getBoolean("actionsPerformed"),"no writes");
        check(out.getJSONArray("entities").getJSONObject(2).getString("route").equals("maps_search"),"restaurant map route");
        entities.getJSONObject(0).put("label","invented");rejects(()->ContentSignals.entities(in,NOW));
        entities.getJSONObject(0).put("label","sample").put("type","person_location_guess");rejects(()->ContentSignals.entities(in,NOW));
        rejects(()->ContentSignals.evidence(proof("stale").put("observedAt",NOW-8*ContentSignals.DAY),NOW,ContentSignals.DAY));
        rejects(()->ContentSignals.evidence(proof("future").put("observedAt",NOW+1),NOW,ContentSignals.DAY));
    }
    static void usagePackages() throws Exception {
        for (String pkg : new String[]{"com.zhiliaoapp.musically", "com.google.android.youtube", "com.twitter.android",
                "com.whatsapp", "com.reddit.frontpage", "com.spotify.music", "net.Example.App_v2"}) {
            JSONObject in=new JSONObject().put("packageName",pkg).put("entities",new JSONArray());
            check(pkg.equals(ContentSignals.usagePackage(in)),"exact package preserved for "+pkg);
            rejects(()->ContentSignals.entities(in,NOW));
        }
        for (Object pkg : new Object[]{123,"android","com."," .com.test","com.X; x","com..app","com.foo/bar",
                "com.1foo","com._abc","pkg.test\n","com."+"x".repeat(117)})
            rejects(()->ContentSignals.usagePackage(new JSONObject().put("packageName",pkg)));
    }
    static void budgets() throws Exception {
        JSONObject in=budget(),out=ContentSignals.budget(in,NOW);check(out.getJSONArray("reasons").length()==1,"threshold equality triggers the budget");
        in.getJSONObject("policy").put("windowBudgetMs",600_000);
        check(ContentSignals.budget(in,NOW).getString("status").equals("incomplete_observation"),"lower bound is never compliance");
        in.getJSONObject("usage").put("packageName","com.other.app");rejects(()->ContentSignals.budget(in,NOW));
        JSONObject bad=budget();bad.getJSONObject("policy").put("windowBudgetMs",-1);rejects(()->ContentSignals.budget(bad,NOW));
        bad.getJSONObject("policy").put("windowBudgetMs",1.5);rejects(()->ContentSignals.budget(bad,NOW));
        JSONObject stale=budget();stale.getJSONObject("usage").put("to",NOW-100_000);rejects(()->ContentSignals.budget(stale,NOW));
    }
}
