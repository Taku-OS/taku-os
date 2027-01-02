package org.agentos.lab;

import java.io.File;
import java.nio.file.Files;
import java.util.UUID;
import org.json.JSONObject;

/** Exercise the real durable bus, including restart, quiet hours, revocation and no model jobs. */
public final class LiveInvitationTest {
    static int checks;
    static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
    static void rejects(String code, ProactiveEventBusTest.Action action) throws Exception {
        ProactiveEventSourcesTest.rejects(code, action); checks++;
    }
    static JSONObject fields() throws Exception {
        return new JSONObject().put("eventId", "shopping-" + UUID.randomUUID()).put("pageRevision", 7);
    }
    static JSONObject publish(ProactiveEvents events, JSONObject fields) throws Exception {
        return ProactiveEventSourcesTest.produce(events, ProactiveEventSources.SHOPPING_APP, "live_tryon", fields);
    }
    static JSONObject choice(JSONObject invitation) throws Exception {
        return new JSONObject().put("operation", "choice").put("token", invitation.getString("token")).put("actionId", "accept");
    }
    public static void main(String[] args) throws Exception {
        File root = Files.createTempDirectory("live-invitation-test").toFile();
        try {
            ProactiveEvents events = ProactiveEventSourcesTest.open(root);
            var bus = events.bus;
            check(!bus.liveInvitationStatus().getBoolean("allowed"), "default deny");
            rejects("EVENT_LIVE_INVITATION_BLOCKED", () -> publish(events, fields()));
            rejects("EVENT_PRODUCER_NOT_AUTHORIZED", () -> ProactiveEventSourcesTest.produce(events,
                    ProactiveEventSources.MEMORY_APP, "live_tryon", fields()));
            rejects("EVENT_SOURCE_USER_GRANT_REQUIRED", () -> bus.setBinding(ProactiveEventBus.Caller.agent(ProactiveEventBusTest.A),
                    new JSONObject().put("source", "live_tryon").put("matchKey", "*")));
            JSONObject binding = bus.setBinding(ProactiveEventBus.Caller.user(), new JSONObject()
                    .put("threadId", ProactiveEventBusTest.A).put("source", "live_tryon").put("matchKey", "*")
                    .put("authorization", "proposal"));
            String id = binding.getString("id");
            rejects("EVENT_LIVE_INVITATION_POLICY", () -> bus.authorize(ProactiveEventBus.Caller.user(), id, "preauthorized", "readOnly", 0, null));
            rejects("EVENT_LIVE_INVITATION_POLICY", () -> bus.setBinding(ProactiveEventBus.Caller.user(),
                    new JSONObject().put("id", id).put("cadence", "silent_buffer")));
            check(bus.liveInvitationStatus().getBoolean("eligible"), "user grant enables invitations");
            JSONObject submitted = fields().put("roomText", "must never be stored"), invitation = publish(events, submitted);
            check(!bus.liveInvitationStatus().getBoolean("eligible"), "global cooldown after publish");
            rejects("EVENT_LIVE_INVITATION_BLOCKED", () -> publish(events, fields()));
            events.tick();
            check(bus.snapshot().getJSONArray("wakes").length() == 0, "invitation never wakes a model");
            check(bus.snapshot().getJSONArray("events").getJSONObject(0).getJSONObject("payload").length() == 2, "only ID and revision stored");
            rejects("EVENT_LIVE_INVITATION_EXPIRED", () -> publish(events, choice(invitation).put("token", "forged")));
            JSONObject receipt = publish(events, choice(invitation));
            check("accept".equals(receipt.getString("actionId")) && "choice".equals(receipt.getString("promptType")), "explicit choice receipt");
            rejects("EVENT_LIVE_INVITATION_EXPIRED", () -> publish(events, choice(invitation)));
            ProactiveEventsTest.clock.addAndGet(60_000);
            rejects("EVENT_LIVE_INVITATION_DUPLICATE", () -> publish(events, submitted));
            JSONObject revoked = publish(events, fields());
            bus.setBinding(ProactiveEventBus.Caller.user(), new JSONObject().put("id", id).put("enabled", false));
            rejects("EVENT_LIVE_INVITATION_EXPIRED", () -> publish(events, choice(revoked)));
            bus.setBinding(ProactiveEventBus.Caller.user(), new JSONObject().put("id", id).put("enabled", true));
            rejects("EVENT_LIVE_INVITATION_EXPIRED", () -> publish(events, choice(revoked)));
            ProactiveEvents restarted = ProactiveEventsTest.open(root);
            check(!restarted.bus.liveInvitationStatus().getBoolean("eligible"), "cooldown persists across restart");
            ProactiveEventsTest.clock.addAndGet(60_000);
            JSONObject expired = publish(restarted, fields());
            ProactiveEventsTest.clock.addAndGet(60_000);
            rejects("EVENT_LIVE_INVITATION_EXPIRED", () -> publish(restarted, choice(expired)));
            restarted.bus.setBinding(ProactiveEventBus.Caller.user(), new JSONObject().put("id", id)
                    .put("doNotDisturb", new JSONObject().put("start", "00:00").put("end", "02:00").put("timeZone", "UTC")));
            check(!restarted.bus.liveInvitationStatus().getBoolean("allowed"), "quiet hours use bus wall-clock policy");
            rejects("EVENT_LIVE_INVITATION_BLOCKED", () -> publish(restarted, fields()));
            restarted.bus.deleteBinding(ProactiveEventBus.Caller.user(), id);
            check(!restarted.bus.liveInvitationStatus().getBoolean("allowed"), "delete revokes");
            System.out.println(checks + " LIVE invitation assertions passed");
        } finally { ProactiveEventsTest.delete(root); }
    }
}
