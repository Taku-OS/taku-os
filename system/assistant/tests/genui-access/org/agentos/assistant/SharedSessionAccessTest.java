package org.agentos.assistant;

import android.content.Context;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import org.json.JSONObject;

/**
 * Who reaches the owner's conversations: their list, what is pinned or read, and what is archived, restored or
 * deleted. A request passes the checks the open-access provider applies, in its order, before the broker hears of it.
 */
public final class SharedSessionAccessTest {
    private static final int CONTROL_APP = 10_201, ROOT_APP = 10_202, UNGRANTED_APP = 10_203, PLATFORM_APP = 10_100, SHARED_UID = 10_300,
            IMPOSTOR = 10_400, OTHER_USER = 1_000_000;
    private static final String THREAD = "00000000-0000-4000-8000-000000000001";
    /** Each as method and request; a manageAssistant request names its operation. */
    private static final List<String[]> SHARED = List.of(
            new String[] {"manageAssistant", "{\"operation\":\"threads/list\"}"},
            new String[] {"manageAssistant", "{\"operation\":\"threads/list\",\"archived\":true}"},
            new String[] {"manageAssistant", "{\"operation\":\"thread/markRead\",\"threadId\":\"" + THREAD + "\"}"},
            new String[] {"manageAssistant", "{\"operation\":\"thread/pinToTop/set\",\"threadId\":\"" + THREAD + "\",\"pinned\":true}"},
            new String[] {"manageAssistant", "{\"operation\":\"thread/pinToTop/set\",\"threadId\":\"" + THREAD + "\",\"pinned\":false}"},
            removal("manageAssistant", "\"action\":\"list\""), removal("sessions/removals", "\"action\":\"list\""),
            removal("manageAssistant", "\"action\":\"get\""), removal("sessions/removals", "\"action\":\"get\""),
            removal("manageAssistant", "\"action\":\"submit\",\"target\":\"archive\""), removal("sessions/removals", "\"action\":\"submit\",\"target\":\"archive\""),
            removal("manageAssistant", "\"action\":\"submit\",\"target\":\"delete\""), removal("sessions/removals", "\"action\":\"submit\",\"target\":\"delete\""),
            removal("manageAssistant", "\"action\":\"submit\",\"target\":\"restore\""), removal("sessions/removals", "\"action\":\"submit\",\"target\":\"restore\""));

    private static final Context phone = new Context();
    /** What the broker was asked: a preview it would answer with, a receipt or a write each need one. */
    private static final List<String> broker = new ArrayList<>();

    private static String[] removal(String method, String fields) {
        return new String[] {method, "{" + (method.equals("manageAssistant") ? "\"operation\":\"sessions/removals\"," : "") + "\"threadId\":\"" + THREAD + "\"," + fields + "}"};
    }
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    /** Null when the request went on to the broker. */
    private static String call(String[] request, int uid) {
        Predicate<String> grants = scope -> uid == ROOT_APP || uid == CONTROL_APP && scope.equals("taku.control");
        boolean trusted = AppPermissionCatalog.isTrustedSubject(phone, uid, AppPermissionCatalog.SCOPE_TAKU_CONTROL);
        String denied = request[0].equals("manageAssistant")
                ? AgentOpenAccessPolicy.managementDenial(new JSONObject(request[1]).getString("operation"), trusted, grants)
                : AgentOpenAccessPolicy.denial(request[0], trusted, grants);
        if (denied == null) denied = ComposerState.userError(phone, uid);
        if (denied == null) broker.add(request[1]);
        return denied;
    }
    private static boolean gatewayAdmits(int uid) {
        try { GatewayClient.require(phone, uid); return true; } catch (SecurityException refused) { return false; }
    }

    public static void main(String[] args) throws Exception {
        phone.packages.installed.put(CONTROL_APP, new String[] {"com.example.control"});
        phone.packages.installed.put(ROOT_APP, new String[] {"com.example.root"});
        phone.packages.installed.put(UNGRANTED_APP, new String[] {"com.example.ungranted"});
        phone.packages.installed.put(PLATFORM_APP, new String[] {"org.agentos.agent"});
        phone.packages.installed.put(SHARED_UID, new String[] {"org.agentos.agent", "com.example.guest"});
        phone.packages.installed.put(OTHER_USER + PLATFORM_APP, new String[] {"org.agentos.agent"});
        phone.packages.platformSigned.add("org.agentos.agent");

        for (String[] request : SHARED) {
            String asked = request[0] + " " + request[1];
            for (int app : new int[] {UNGRANTED_APP, CONTROL_APP, ROOT_APP, SHARED_UID})
                check("PERMISSION_DENIED".equals(call(request, app)), app + " is refused, whatever it was granted: " + asked);
            check(broker.isEmpty(), "and gets no preview, no receipt and no write: " + asked);
            for (int trusted : new int[] {0, 1000, 2000, PLATFORM_APP}) check(call(request, trusted) == null, trusted + " may ask " + asked);
            check(broker.size() == 4, "each of them reaches the broker: " + asked);
            broker.clear();
            check("USER_UNAVAILABLE".equals(call(request, OTHER_USER + PLATFORM_APP)), "another user's " + asked);
            phone.users.unlocked = false;
            check("USER_LOCKED".equals(call(request, PLATFORM_APP)), "before the first unlock: " + asked);
            phone.users.unlocked = true;
            check(broker.isEmpty(), "neither reaches the broker: " + asked);
        }

        // Every other operation keeps the scope it had, and what cannot be read is judged as one of those.
        for (String operation : new String[] {"thread/name/get", "plugin/list", "mainThread/get", ""}) {
            String[] request = {"manageAssistant", new JSONObject().put("operation", operation).toString()};
            check(call(request, ROOT_APP) == null && "PERMISSION_DENIED".equals(call(request, CONTROL_APP)), "taku.root still opens " + operation);
            check("PERMISSION_DENIED".equals(call(request, PLATFORM_APP)), "a platform signature alone still does not open " + operation);
        }

        // The chat's own way in goes by who signed the app, not by what it calls itself.
        check(gatewayAdmits(PLATFORM_APP), "the signed chat is let in");
        check(!gatewayAdmits(SHARED_UID) && !gatewayAdmits(ROOT_APP) && !gatewayAdmits(1000), "nobody else is");
        phone.packages.platformSigned.clear();
        phone.packages.installed.put(IMPOSTOR, new String[] {"org.agentos.agent"});
        check(!gatewayAdmits(IMPOSTOR), "an app that only took the chat's name is not");

        // Refused while the caller is still known, before anything is dispatched.
        String provider = Files.readString(Path.of("system/assistant/src/org/agentos/assistant/AgentOpenAccessProvider.java"));
        int operation = provider.indexOf("AssistantManagement.parse(arg)"), policy = provider.indexOf("AgentOpenAccessPolicy.managementDenial("),
                user = provider.indexOf("method.equals(\"manageAssistant\") || method.equals(\"sessions/removals\")"),
                cleared = provider.indexOf("long identity = Binder.clearCallingIdentity();\n        JSONObject envelope;"), run = provider.indexOf("AssistantManagement.execute(");
        check(0 < operation && operation < policy && policy < user && user < cleared && cleared < run, "open access: operation, policy, user, identity, dispatch");
        String gateway = Files.readString(Path.of("system/assistant/src/org/agentos/assistant/AgentGatewayProvider.kt"));
        check(gateway.contains("GatewayClient.require(context!!, Binder.getCallingUid())"), "the gateway asks the same rule");
        System.out.println("SharedSessionAccessTest passed");
    }
}
