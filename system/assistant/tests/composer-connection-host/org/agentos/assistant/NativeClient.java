package org.agentos.assistant;

import org.json.JSONObject;

/** Only the broker transport is replaced; tests execute the production connection coordinator. */
public final class NativeClient {
    public static final class Failure extends java.io.IOException {
        public final String code;
        public Failure(String code, String message) { super(message); this.code = code; }
        public String getCode() { return code; }
    }
    interface Exchange { JSONObject call(JSONObject request) throws Exception; }
    static volatile Exchange transport;
    public static JSONObject exchange(JSONObject request) throws Exception { return transport.call(request); }
    public static JSONObject state(String thread) throws Exception {
        return exchange(new JSONObject().put("op", "state").put("threadId", thread));
    }
    public static JSONObject rpcSync(String method, JSONObject params) throws Exception {
        return transport.call(new JSONObject().put("op", "rpc").put("method", method).put("params", params));
    }
    public static JSONObject rpcSyncUserWords(String method, JSONObject params) throws Exception {
        return rpcSyncUserWords(method, params, null);
    }
    public static JSONObject rpcSyncUserWords(String method, JSONObject params, org.json.JSONArray attachments) throws Exception {
        return rpcSyncUserWords(method, params, attachments, null, null);
    }
    public static JSONObject rpcSyncUserWords(String method, JSONObject params, org.json.JSONArray attachments,
                                              String songMessage, org.json.JSONArray songFiles) throws Exception {
        JSONObject request = new JSONObject().put("op", "rpc").put("method", method).put("params", params).put("userWords", true);
        if (attachments != null && attachments.length() > 0) request.put("attachments", attachments);
        return transport.call(request.put("songMessage", songMessage).put("songFiles", songFiles));
    }
}
