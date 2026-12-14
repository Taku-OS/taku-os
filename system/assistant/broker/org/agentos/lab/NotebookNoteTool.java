package org.agentos.lab;

import java.io.IOException;
import java.net.URI;
import org.json.*;

/** Broker admission; NotebookStore remains the authoritative write and list validator. */
final class NotebookNoteTool {
    static JSONObject schema() throws Exception {
        return new JSONObject().put("title", UiCardRequest.string(1, 300))
                .put("summary", UiCardRequest.string(0, 4000))
                .put("sourceUrl", UiCardRequest.string(0, 2048))
                .put("kind", new JSONObject().put("type", "string").put("enum",
                        new JSONArray(new String[]{"knowledge"})));
    }
    static void validate(JSONObject args) throws Exception {
        try {
            UiCardRequest.validateSchema(args, UiCardRequest.object(schema(), new JSONArray().put("title")));
            if (args.getString("title").isBlank()) throw new IllegalArgumentException();
            for (var keys = args.keys(); keys.hasNext();) if (args.getString(keys.next()).indexOf(0) >= 0) throw new IllegalArgumentException();
            if (!args.optString("sourceUrl").isEmpty()) {
                URI uri = new URI(args.getString("sourceUrl"));
                if (!("https".equals(uri.getScheme()) || "http".equals(uri.getScheme()))
                        || uri.getHost() == null || uri.getRawUserInfo() != null) throw new IllegalArgumentException();
            }
        } catch (Exception invalid) { throw new IOException("INVALID_NOTE_ARGUMENT"); }
    }
    static void admit(JSONObject args, String permission, boolean approved) throws Exception {
        validate(args);
        if ("readOnly".equals(permission)) throw new IOException("NOTEBOOK_READ_ONLY");
        if (!approved) throw new IOException("NOTEBOOK_CONFIRMATION_REQUIRED");
    }
}
