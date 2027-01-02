package org.agentos.assistant;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import org.json.JSONObject;

/**
 * Who may start, pause, remove or schedule a runtime transfer through the public entry points.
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
            "runtime/cancelDownload", "cancelDownload",
            "runtime/uninstall", "uninstall",
            "runtime/update/check", "checkUpdates",
            "runtime/update", "update",
            "runtime/update/auto", "autoUpdate");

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
            String arg = switch (method) {
                case "runtime/cancelDownload" -> "{\"id\":\"agy\"}";
                case "runtime/update/check" -> "{}";
                case "runtime/update/auto" -> "{\"enabled\":true}";
                default -> "{\"id\":\"dsh\"}";
            };
            JSONObject ownerSent = null;

            for (Caller caller : callers.values()) {
                int[] transfers = {0};
                JSONObject sent = openAccess(method, arg, caller, transfers);
                if (caller.trusted()) {
                    check(transfers[0] == 1 && sent != null, caller.name() + " reaches the Broker for " + method);
                    ownerSent = sent;
                    JSONObject expected = new JSONObject(arg).put("op", "runtime").put("action", entry.getValue());
                    check(expected.similar(sent), method + " -> " + sent);
                } else {
                    check(transfers[0] == 0 && sent == null, caller.name() + " is refused " + method + " with no transfer change");
                }
            }

            // Taku AI and Taku Agent: the gateway admits the method and sends the identical Broker request.
            // (AgentGatewayProvider and AgentOpenAccessProvider both dispatch runtime/ to RuntimeUiBridge.)
            JSONObject ui = RuntimeUiBridge.brokerRequest(method, AgentGatewayProtocol.request(method, arg));
            check(ui.similar(ownerSent), "same Broker action from both entry points: " + ui);

            // No caller can supply download details or override the Broker action.
            for (String extra : List.of("url", "hash", "command", "version", "action", "op")) {
                String code = failure(() -> RuntimeUiBridge.brokerRequest(method, new JSONObject(arg).put(extra, "x")));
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
        for (String id : List.of("codex", "claude", "dsh", "opencode")) {
            JSONObject update = RuntimeUiBridge.brokerRequest("runtime/update", new JSONObject().put("id", id));
            check(id.equals(update.getString("id")), "keep the selected built-in runtime");
        }
        String quote = "89abcdef".repeat(8);
        JSONObject offer = new JSONObject().put("id", "claude").put("quote", quote);
        JSONObject quoted = RuntimeUiBridge.brokerRequest("runtime/update", offer);
        check(quoted.similar(new JSONObject(offer.toString()).put("op", "runtime").put("action", "update")),
                "preserve the exact approved quote for the Broker");
        for (Object bad : List.of("", quote.substring(1), quote + "a", quote.toUpperCase(java.util.Locale.ROOT),
                quote + "\n", "z".repeat(64), 1, true, JSONObject.NULL))
            invalid("runtime/update", new JSONObject().put("id", "codex").put("quote", bad));
        invalid("runtime/update/check", new JSONObject().put("quote", quote));
        invalid("runtime/update/auto", new JSONObject().put("enabled", true).put("quote", quote));
        JSONObject off = RuntimeUiBridge.brokerRequest("runtime/update/auto", new JSONObject().put("enabled", false));
        check(Boolean.FALSE.equals(off.get("enabled")), "disable automatic updates");
        invalid("runtime/update/check", new JSONObject().put("id", "dsh"));
        invalid("runtime/cancelDownload", new JSONObject().put("id", "dsh"));
        check("update".equals(RuntimeUiBridge.brokerRequest("runtime/update", new JSONObject().put("id", "agy")).getString("action")),
                "agy accepts the common signed update action");
        JSONObject agy = new JSONObject().put("id", "agy");
        invalid("runtime/account/auth", new JSONObject().put("id", "agy").put("code", "inline"));
        for (String method : List.of("runtime/account/auth", "runtime/account/login", "runtime/account/cancel",
                "runtime/account/clear", "runtime/account/save", "runtime/select")) {
            check(RuntimeUiBridge.brokerRequest(method, agy).similar(openAccess(method, agy.toString(), callers.get("owner"), new int[1])),
                    method + " agy request uses the shared broker path");
            for (Caller caller : callers.values()) if (!caller.trusted()) {
                check(openAccess(method, agy.toString(), caller, new int[1]) == null, method + " remains owner-only");
            }
        }
        invalid("runtime/update", new JSONObject());
        invalid("runtime/update/auto", new JSONObject());
        for (Object bad : List.of("acp:host", " dsh", "", 1, true, JSONObject.NULL))
            invalid("runtime/update", new JSONObject().put("id", bad));
        for (Object bad : List.of("true", "false", 0, 1, JSONObject.NULL))
            invalid("runtime/update/auto", new JSONObject().put("enabled", bad));
        System.out.println("RuntimeAccessContractTest passed: install and update controls are owner-only and share Broker actions");
    }

    private static void invalid(String method, JSONObject body) {
        String code = failure(() -> RuntimeUiBridge.brokerRequest(method, body));
        check("INVALID_ARGUMENT".equals(code), method + " rejects " + body + ": " + code);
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
