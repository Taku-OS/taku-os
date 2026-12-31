package org.agentos.lab;

import org.json.JSONObject;

/** Stands in for the model tools' envelopes; only what {@link PhoneGenUi} answers with is used here. */
final class PhoneNativeTools {
    static JSONObject tool(String name, String description, JSONObject properties, String... required) { throw new UnsupportedOperationException(); }
    static JSONObject text(String value) { return new JSONObject().put("success", true).put("text", value); }
    static JSONObject failure(String code) { return new JSONObject().put("success", false).put("text", code); }
}
