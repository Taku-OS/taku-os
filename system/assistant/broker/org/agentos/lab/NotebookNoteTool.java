package org.agentos.lab;

import java.io.IOException;
import java.net.URI;
import java.util.List;
import org.agentos.ai.NotebookSocialSource;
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
    private static String validate(JSONObject args) throws IOException {
        try {
            UiCardRequest.validateSchema(args, UiCardRequest.object(schema(), new JSONArray().put("title")));
            if (args.getString("title").isBlank()) throw new IllegalArgumentException();
            for (var keys = args.keys(); keys.hasNext();) if (args.getString(keys.next()).indexOf(0) >= 0) throw new IllegalArgumentException();
            String input = args.optString("sourceUrl").strip();
            if (input.isEmpty()) return input;
            String url = NotebookSocialSource.verifiedWebUrl(input);
            if (url == null) throw new IllegalArgumentException();
            return url;
        } catch (Exception invalid) { throw new IOException("INVALID_NOTE_ARGUMENT"); }
    }

    /** Prepares the broker's private call snapshot and returns the fields the user will save. */
    static JSONArray prepareApproval(JSONObject note) throws Exception {
        String url = validate(note);
        // NotebookNoteRequest strips surrounding whitespace before persisting each value.
        for (String field : List.of("title", "summary")) {
            if (note.has(field)) note.put(field, note.getString(field).strip());
        }
        if (note.has("sourceUrl")) note.put("sourceUrl", url);
        JSONArray details = new JSONArray().put("Title: " + note.getString("title"));
        String summary = note.optString("summary");
        if (!summary.isEmpty()) append(details, "Summary", summary);
        if (url.isEmpty()) {
            details.put("Source URL: No link");
        } else {
            append(details, "Source host", URI.create(url).getHost());
            append(details, "Source URL", url);
        }
        return details;
    }

    private static void append(JSONArray details, String label, String value) {
        // Keep each block below the 2,000-character limit used by the background surface.
        for (int start = 0; start < value.length();) {
            int end = Math.min(value.length(), start + 1900);
            if (end < value.length() && Character.isHighSurrogate(value.charAt(end - 1))) end--;
            details.put(label + (start == 0 ? ": " : " (continued): ") + value.substring(start, end));
            start = end;
        }
    }

    static void admit(JSONObject args, String permission, boolean approved) throws Exception {
        validate(args);
        if ("readOnly".equals(permission)) throw new IOException("NOTEBOOK_READ_ONLY");
        if (!"full".equals(permission) && !approved) throw new IOException("NOTEBOOK_CONFIRMATION_REQUIRED");
    }
}
