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

    public JSONObject publish(String app, String key, long postedAt, String text) throws Exception {
        JSONObject fields = new JSONObject().put("packageName", app).put("key", key)
                .put("postedAt", postedAt).put("text", text).put("compareSchedule", true);
        JSONObject result = ProactiveEventSources.publish(bus, ProactiveEventSources.MEMORY_APP,
                ProactiveEventSources.NOTIFICATION, fields, postedAt);
        if (result.getInt("deliveries") != 0 || !result.isNull("eventId") || result.getBoolean("duplicate"))
            throw new AssertionError("Expected an unbound notification receipt");
        return new JSONObject().put("ok", true).put("result", result);
    }
}
