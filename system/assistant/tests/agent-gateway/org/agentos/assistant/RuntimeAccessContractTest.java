package org.agentos.assistant;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import org.json.JSONObject;

/**
 * Who may start, pause or remove a runtime download, through the public entry points.
 *
 * Open access (AgentOpenAccessProvider) applies {@link AgentOpenAccessPolicy#denial} and then
 * sends {@link RuntimeUiBridge#brokerRequest} to the Broker; the Taku Agent UI gateway
 * admits {@link AgentGatewayProtocol#ACTIONS} and sends the same request. An ordinary
 * app is refused before any Broker request, whatever its grants, so its call cannot start,
 * pause or remove a transfer. The host itself answers only the system server
 * (RuntimeHostAccess, MultiRuntimeHostTest).
 */
public final class RuntimeAccessContractTest {
    private static final Map<String, String> ACTIONS = Map.of(
            "runtime/install", "install",
            "runtime/install/cancel", "cancelInstall",
            "runtime/uninstall", "uninstall");

    private record Caller(String name, boolean trusted, Predicate<String> grants) {}

    public static void main(String[] args) throws Exception {
        Map<String, Caller> callers = new LinkedHashMap<>();
        callers.put("app with taku.root", new Caller("app with taku.root", false, scope -> true));
        callers.put("app with taku.control", new Caller("app with taku.control", false, "taku.control"::equals));
        callers.put("app without grants", new Caller("app without grants", false, scope -> false));
        callers.put("owner", new Caller("owner (root, system, shell, platform-signed)", true, scope -> true));

        for (Map.Entry<String, String> entry : ACTIONS.entrySet()) {
            String method = entry.getKey();
            check(AgentOpenAccessPolicy.CREDENTIAL_METHODS.contains(method), method + " is trusted-only");
            check(AgentGatewayProtocol.ACTIONS.contains(method), method + " is a gateway action");
            check(RuntimeUiBridge.ACTIONS.contains(method), method + " is a runtime bridge action");
            String arg = "{\"id\":\"dsh\"}";
            JSONObject ownerSent = null;

            for (Caller caller : callers.values()) {
                int[] transfers = {0};
                JSONObject sent = openAccess(method, arg, caller, transfers);
                if (caller.trusted()) {
                    check(transfers[0] == 1 && sent != null, caller.name() + " reaches the Broker for " + method);
                    ownerSent = sent;
                    check(sent.getString("op").equals("runtime") && sent.getString("action").equals(entry.getValue())
                            && sent.getString("id").equals("dsh") && sent.length() == 3, method + " -> " + sent);
                } else {
                    check(transfers[0] == 0 && sent == null, caller.name() + " is refused " + method + " with no transfer change");
                }
            }

            // Taku AI and Taku Agent: the gateway admits the method and sends the identical Broker request.
            // (AgentGatewayProvider and AgentOpenAccessProvider both dispatch runtime/ to RuntimeUiBridge.)
            JSONObject ui = RuntimeUiBridge.brokerRequest(method, AgentGatewayProtocol.request(method, arg));
            check(ui.similar(ownerSent), "same Broker action from both entry points: " + ui);

            // Only the runtime id: never a URL, hash or command.
            for (String extra : List.of("url", "hash", "command")) {
                String code = failure(() -> RuntimeUiBridge.brokerRequest(method, new JSONObject().put("id", "dsh").put(extra, "x")));
                check("INVALID_ARGUMENT".equals(code), method + " rejects " + extra + ": " + code);
            }
        }
        for (String field : List.of("goModel", "directModel")) {
            String method = "runtime/account/save";
            String request = new JSONObject().put("id", "opencode").put("connectionMode", "direct")
                    .put("authKind", field.equals("goModel") ? "subscription" : "api_key").put(field, "fixture").toString();
            JSONObject ui = RuntimeUiBridge.brokerRequest(method, AgentGatewayProtocol.request(method, request));
            check("fixture".equals(ui.getString(field)), "model selection reaches the Broker");
            check(ui.similar(openAccess(method, request, callers.get("owner"), new int[1])), "same model selection via Agent");
        }
        System.out.println("RuntimeAccessContractTest passed: install, cancel and uninstall are owner-only; owner and Taku AI reach the same Broker actions");
    }

    /** The open-access sequence: policy first, then the Broker request; returns what reached the Broker. */
    private static JSONObject openAccess(String method, String arg, Caller caller, int[] transfers) throws Exception {
        String denied = AgentOpenAccessPolicy.denial(method, caller.trusted(), caller.grants());
        if (denied != null) {
            check(denied.equals("PERMISSION_DENIED"), method + " denial code: " + denied);
            return null;
        }
        JSONObject payload = RuntimeUiBridge.brokerRequest(method, AgentGatewayProtocol.request(method, arg));
        transfers[0]++;
        return payload;
    }

    private interface Call { Object run() throws Exception; }

    private static String failure(Call call) {
        try {
            call.run();
            return null;
        } catch (Exception error) {
            return error.getMessage();
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
