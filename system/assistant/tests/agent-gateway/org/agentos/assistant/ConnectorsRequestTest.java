package org.agentos.assistant;

import org.json.JSONObject;

/** Connector requests: the page's and an Agent's operations, their fields, and who may confirm a change. */
public final class ConnectorsRequestTest {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static String code(String operation, String input, boolean mayConfirm) throws Exception {
        try {
            ConnectorsRequest.request(operation, new JSONObject(input), mayConfirm);
        } catch (java.io.IOException failure) {
            return failure.getMessage();
        }
        return "";
    }

    public static void main(String[] args) throws Exception {
        JSONObject list = ConnectorsRequest.request("list", new JSONObject(), false);
        check(list.getString("op").equals("connectors") && list.getString("action").equals("list") && list.length() == 2, "list");
        JSONObject connect = ConnectorsRequest.request("connect", new JSONObject("{\"id\":\"google-docs\"}"), false);
        check(connect.getString("action").equals("connect") && connect.getString("id").equals("google-docs"), "connect");
        check(code("list", "{\"id\":\"gmail\"}", true).equals("UNSUPPORTED_PARAMETER"), "list takes nothing");
        check(code("connect", "{}", true).equals("INVALID_ARGUMENT"), "connect needs an id");
        check(code("connect", "{\"id\":\"../gmail\"}", true).equals("INVALID_ARGUMENT"), "id shape");
        check(code("connect", "{\"id\":\"gmail\",\"op\":\"byok\"}", true).equals("UNSUPPORTED_PARAMETER"), "the broker operation cannot be replaced");
        check(code("link", "{}", true).equals("UNSUPPORTED_CONNECTOR_ACTION"), "unknown operation");

        JSONObject tools = ConnectorsRequest.request("tools", new JSONObject("{\"id\":\"gmail\",\"query\":\"send\",\"limit\":5}"), false);
        check(tools.getString("query").equals("send") && tools.getInt("limit") == 5, "tools");
        check(code("tools", "{\"id\":\"gmail\",\"limit\":500}", true).equals("INVALID_ARGUMENT"), "tools limit");

        JSONObject read = ConnectorsRequest.request("execute", new JSONObject("{\"id\":\"gmail\",\"tool\":\"GMAIL_FETCH_EMAILS\",\"arguments\":{\"max\":3}}"), false);
        check(read.getString("tool").equals("GMAIL_FETCH_EMAILS") && read.getJSONObject("arguments").getInt("max") == 3 && !read.has("confirmed"), "execute");
        check(code("execute", "{\"id\":\"gmail\",\"tool\":\"a/b\"}", true).equals("INVALID_ARGUMENT"), "tool shape");
        check(code("execute", "{\"id\":\"gmail\",\"tool\":\"GMAIL_SEND_EMAIL\",\"arguments\":[]}", true).equals("INVALID_ARGUMENT"), "arguments are an object");
        // Only the device's own Agent may say the user confirmed a change.
        check(ConnectorsRequest.request("execute", new JSONObject("{\"id\":\"gmail\",\"tool\":\"GMAIL_SEND_EMAIL\",\"confirmed\":true}"), true).getBoolean("confirmed"), "the Agent confirms");
        check(code("execute", "{\"id\":\"gmail\",\"tool\":\"GMAIL_SEND_EMAIL\",\"confirmed\":true}", false).equals("CONFIRMATION_REQUIRED"), "an app cannot confirm for the user");
        check(code("execute", "{\"id\":\"gmail\",\"tool\":\"GMAIL_SEND_EMAIL\",\"confirmed\":\"yes\"}", true).equals("INVALID_ARGUMENT"), "confirmed is a boolean");

        // The page's gateway action offers list, connect and disconnect only.
        check(AgentGatewayProtocol.request("connectors", "{\"operation\":\"list\"}").getString("operation").equals("list"), "gateway list");
        check(AgentGatewayProtocol.request("connectors", "{\"operation\":\"connect\",\"id\":\"gmail\"}").getString("id").equals("gmail"), "gateway connect");
        for (String rejected : new String[] {"{\"operation\":\"execute\",\"id\":\"gmail\"}", "{\"operation\":\"tools\",\"id\":\"gmail\"}"}) {
            String failure = "";
            try { AgentGatewayProtocol.request("connectors", rejected); } catch (java.io.IOException expected) { failure = expected.getMessage(); }
            check(failure.equals("UNSUPPORTED_CONNECTOR_ACTION"), "the page cannot run tools");
        }

        // Scopes: the list is a control read; changing connections or running tools needs the root scope.
        check(AgentOpenAccessPolicy.requiredScope("connectors/list").equals("taku.control"), "list scope");
        for (String method : new String[] {"connectors/connect", "connectors/disconnect", "connectors/tools", "connectors/execute"})
            check(AgentOpenAccessPolicy.requiredScope(method).equals("taku.root"), method + " scope");
        System.out.println("ConnectorsRequestTest passed");
    }
}
