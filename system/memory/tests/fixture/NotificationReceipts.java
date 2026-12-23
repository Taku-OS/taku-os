package org.agentos.lab;

import java.time.ZoneId;
import org.json.JSONObject;

/** Exercise the real source normalization and routing with an empty set of bindings. */
public final class NotificationReceipts {
    private final ProactiveEventBus bus;

    public NotificationReceipts() throws Exception {
        bus = new ProactiveEventBus(new ProactiveEventBus.Persistence() {
            public JSONObject load() { return null; }
            public void save(JSONObject state) { }
        }, System::currentTimeMillis, ZoneId.of("UTC"));
    }

    public void subscribe(String source) throws Exception {
        bus.setBinding(ProactiveEventBus.Caller.user(),new JSONObject()
                .put("threadId","11111111-1111-4111-8111-111111111111").put("source",source)
                .put("authorization","proposal").put("matchKey","*"));
    }

    public JSONObject inspect(JSONObject snapshot) throws Exception {
        var coordinator=new ProactiveDecisionCoordinator(()->snapshot,bus::sharedWakeTarget,System::currentTimeMillis);
        return coordinator.inspect();
    }

    public JSONObject reminder(long now) throws Exception {
        JSONObject result=ProactiveEventSources.publish(bus,ProactiveEventSources.MEMORY_APP,
                ProactiveEventSources.MEMORY_NUDGE,new JSONObject().put("kind","message").put("nudgeId",17)
                .put("body","A private reminder").put("createdAt",now),now);
        return new JSONObject().put("ok",true).put("result",result);
    }

    public JSONObject post(String app, String key, long postedAt, String text) throws Exception {
        JSONObject fields = new JSONObject().put("packageName", app).put("key", key)
                .put("postedAt", postedAt).put("text", text).put("compareSchedule", true);
        JSONObject result = ProactiveEventSources.publish(bus, ProactiveEventSources.MEMORY_APP,
                ProactiveEventSources.NOTIFICATION, fields, postedAt);
        return new JSONObject().put("ok", true).put("result", result);
    }

    public JSONObject publish(String app, String key, long postedAt, String text) throws Exception {
        JSONObject result=post(app,key,postedAt,text).getJSONObject("result");
        if (result.getInt("deliveries") != 0 || !result.isNull("eventId") || result.getBoolean("duplicate"))
            throw new AssertionError("Expected an unbound notification receipt");
        return new JSONObject().put("ok", true).put("result", result);
    }
}
