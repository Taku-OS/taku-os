package org.agentos.assistant;

import java.io.IOException;
import org.json.JSONObject;

/** An archive that needs its conversation idle, asked of a broker of this version and of an older one. */
public final class SessionRemovalRequestsTest {
    private static JSONObject submit(String target) throws Exception {
        return new JSONObject().put("action", "submit").put("threadId", HostBroker.THREAD).put("target", target);
    }
    private static void refused(String code, JSONObject input) throws Exception {
        try { SessionRemovalRequests.exchange(input); }
        catch (IOException failure) {
            if (!code.equals(failure.getMessage())) throw new AssertionError(input + ": " + failure.getMessage() + " instead of " + code);
            return;
        }
        throw new AssertionError(input + ": expected " + code);
    }
    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }

    public static void main(String[] args) throws Exception {
        for (boolean older : new boolean[] {false, true}) {
            HostBroker broker = new HostBroker().install();
            broker.older = older;
            for (JSONObject invalid : new JSONObject[] {submit("archive").put("requireIdle", "true"), submit("archive").put("requireIdle", JSONObject.NULL),
                    submit("delete").put("requireIdle", true), submit("restore").put("requireIdle", false),
                    submit("archive").put("action", "get").put("requireIdle", true)}) refused("INVALID_ARGUMENT", invalid);
            check(broker.received.isEmpty(), "an invalid request goes nowhere: " + broker.received);

            JSONObject idle = submit("archive").put("requireIdle", true);
            if (older) {
                refused("SESSION_IDLE_UNCONFIRMED", idle);
                check(broker.removal == null && broker.count("sessionRemovals/submit") == 0, "an older broker archives nothing: " + broker.received);
            } else {
                check(SessionRemovalRequests.exchange(idle).getBoolean("accepted"), "accepted");
                check(broker.removal.getString("action").equals("submitIdle") && broker.removal.getString("target").equals("archive")
                        && broker.removal.getString("threadId").equals(HostBroker.THREAD), "asked for by name: " + broker.removal);
                broker.removalRefusal = "THREAD_BUSY";
                refused("THREAD_BUSY", idle);
                check(broker.count("sessionRemovals/submit") == 0, "a refusal is not asked again without the condition");
                broker.removalRefusal = null;
            }
            check(idle.getBoolean("requireIdle") && idle.getString("action").equals("submit"), "the caller's request is left as it was");

            // Without the condition every broker is asked the way it always was.
            for (JSONObject plain : new JSONObject[] {submit("archive"), submit("archive").put("requireIdle", false), submit("delete")}) {
                check(SessionRemovalRequests.exchange(plain).getBoolean("accepted"), "accepted");
                check(broker.removal.getString("action").equals("submit") && !broker.removal.has("requireIdle"), "" + broker.removal);
            }
            refused("UNKNOWN_SESSION_REMOVAL_ACTION", new JSONObject().put("action", "unknown"));
        }
        System.out.println("PASS SessionRemovalRequestsTest: an older broker never archives a conversation that has to be idle");
        System.exit(0); // The client's idle threads outlive the test.
    }
}
