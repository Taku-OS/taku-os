package org.agentos.assistant;

import org.json.JSONObject;

/** Connector requests: the page's and an Agent's operations, their fields, and who may call them. */
public final class ConnectorsRequestTest {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static String code(String operation, String input) throws Exception {
        try {
            ConnectorsRequest.request(operation, new JSONObject(input));
        } catch (java.io.IOException failure) {
            return failure.getMessage();
        }
        return "";
    }

    public static void main(String[] args) throws Exception {
        JSONObject list = ConnectorsRequest.request("list", new JSONObject());
        check(list.getString("op").equals("connectors") && list.getString("action").equals("list") && list.length() == 2, "list");
        JSONObject connect = ConnectorsRequest.request("connect", new JSONObject("{\"id\":\"google-docs\"}"));
        check(connect.getString("action").equals("connect") && connect.getString("id").equals("google-docs"), "connect");
        check(code("list", "{\"id\":\"gmail\"}").equals("UNSUPPORTED_PARAMETER"), "list takes nothing");
        check(code("connect", "{}").equals("INVALID_ARGUMENT"), "connect needs an id");
        check(code("connect", "{\"id\":\"../gmail\"}").equals("INVALID_ARGUMENT"), "id shape");
        check(code("connect", "{\"id\":\"gmail\",\"op\":\"byok\"}").equals("UNSUPPORTED_PARAMETER"), "the broker operation cannot be replaced");
        check(code("link", "{}").equals("UNSUPPORTED_CONNECTOR_ACTION"), "unknown operation");

        JSONObject permit = ConnectorsRequest.request("permit", new JSONObject("{\"id\":\"gmail\",\"risk\":\"write\",\"policy\":\"allow\"}"));
        check(permit.getString("action").equals("permit") && permit.getString("risk").equals("write") && permit.getString("policy").equals("allow"), "permit");
        check(code("permit", "{\"id\":\"gmail\",\"risk\":\"admin\",\"policy\":\"allow\"}").equals("INVALID_ARGUMENT"), "permit risk");
        check(code("permit", "{\"id\":\"gmail\",\"risk\":\"write\",\"policy\":\"always\"}").equals("INVALID_ARGUMENT"), "permit policy");
        check(code("permit", "{\"id\":\"gmail\",\"risk\":\"write\"}").equals("INVALID_ARGUMENT"), "permit needs a policy");
        check(ConnectorsRequest.request("detail", new JSONObject("{\"id\":\"gmail\"}")).getString("action").equals("detail"), "detail");
        check(code("detail", "{\"id\":\"gmail\",\"risk\":\"read\"}").equals("UNSUPPORTED_PARAMETER"), "detail takes an id only");

        JSONObject tools = ConnectorsRequest.request("tools", new JSONObject("{\"id\":\"gmail\",\"query\":\"send\",\"limit\":5}"));
        check(tools.getString("query").equals("send") && tools.getInt("limit") == 5, "tools");
        check(code("tools", "{\"id\":\"gmail\",\"limit\":500}").equals("INVALID_ARGUMENT"), "tools limit");

        JSONObject read = ConnectorsRequest.request("execute", new JSONObject("{\"id\":\"gmail\",\"tool\":\"GMAIL_FETCH_EMAILS\",\"arguments\":{\"max\":3}}"));
        check(read.getString("tool").equals("GMAIL_FETCH_EMAILS") && read.getJSONObject("arguments").getInt("max") == 3 && !read.has("confirmed"), "execute");
        check(code("execute", "{\"id\":\"gmail\",\"tool\":\"a/b\"}").equals("INVALID_ARGUMENT"), "tool shape");
        check(code("execute", "{\"id\":\"gmail\",\"tool\":\"GMAIL_SEND_EMAIL\",\"arguments\":[]}").equals("INVALID_ARGUMENT"), "arguments are an object");
        // No caller can say the user confirmed a change: only the broker's own card does.
        check(code("execute", "{\"id\":\"gmail\",\"tool\":\"GMAIL_SEND_EMAIL\",\"confirmed\":true}").equals("UNSUPPORTED_PARAMETER"), "a caller cannot confirm for the user");

        // The page's gateway action offers the list, connecting and an app's sheet; never tools.
        check(AgentGatewayProtocol.request("connectors", "{\"operation\":\"permit\",\"id\":\"gmail\",\"risk\":\"read\",\"policy\":\"ask\"}").getString("policy").equals("ask"), "gateway permit");
        check(AgentGatewayProtocol.request("connectors", "{\"operation\":\"detail\",\"id\":\"gmail\"}").getString("operation").equals("detail"), "gateway detail");
        check(AgentGatewayProtocol.request("connectors", "{\"operation\":\"list\"}").getString("operation").equals("list"), "gateway list");
        check(AgentGatewayProtocol.request("connectors", "{\"operation\":\"connect\",\"id\":\"gmail\"}").getString("id").equals("gmail"), "gateway connect");
        for (String rejected : new String[] {"{\"operation\":\"execute\",\"id\":\"gmail\"}", "{\"operation\":\"tools\",\"id\":\"gmail\"}"}) {
            String failure = "";
            try { AgentGatewayProtocol.request("connectors", rejected); } catch (java.io.IOException expected) { failure = expected.getMessage(); }
            check(failure.equals("UNSUPPORTED_CONNECTOR_ACTION"), "the page cannot run tools");
        }

        // Trusted callers only: an app's grant, whichever scope, never reaches the user's outside accounts.
        for (String method : new String[] {"connectors/list", "connectors/connect", "connectors/disconnect", "connectors/detail", "connectors/permit", "connectors/tools", "connectors/execute"}) {
            check("PERMISSION_DENIED".equals(AgentOpenAccessPolicy.denial(method, false, scope -> true)), method + " refuses an app");
            check(AgentOpenAccessPolicy.denial(method, true, scope -> true) == null, method + " serves a trusted caller");
        }
        System.out.println("ConnectorsRequestTest passed");
    }
}
