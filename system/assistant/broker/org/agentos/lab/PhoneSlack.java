package org.agentos.lab;

import org.json.*;
import java.io.IOException;

/** Local extraction only. No account lookup, network or writes. */
final class PhoneSlack {
    static JSONObject execute(JSONObject args)throws Exception {
        if(args==null)throw new IOException("SLACK_INVALID_ARGUMENT");
        switch(args.optString("action")) {
            case "extract_signals": return SlackSignalExtractor.extract(args);
            default: throw new IOException("SLACK_UNSUPPORTED_ACTION");
        }
    }
    static JSONObject definition()throws Exception {
        JSONObject properties=new JSONObject().put("action",new JSONObject().put("type","string")
            .put("enum",new JSONArray().put("extract_signals")));
        properties.put("user",new JSONObject().put("type","string"));
        properties.put("messages",new JSONObject().put("type","array").put("maxItems",200).put("items",new JSONObject().put("type","object")));
        properties.put("unreadOnly",new JSONObject().put("type","boolean"));
        return new JSONObject().put("type","function").put("name","slack")
            .put("description","Extract task, decision and deadline candidates only from supplied Slack messages. Read-only. No workspace access, outbound messages or automatic actions.")
            .put("inputSchema",new JSONObject().put("type","object").put("properties",properties).put("required",new JSONArray().put("action")).put("additionalProperties",false));
    }
}
