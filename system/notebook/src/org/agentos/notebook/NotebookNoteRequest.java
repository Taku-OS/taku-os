package org.agentos.notebook;

import java.util.Set;
import org.agentos.ai.NotebookSocialSource;
import org.json.JSONObject;

/** Shared provider/store validation for image-free entries. No source text is executable. */
record NotebookNoteRequest(String title, String summary, String description, String sourceUrl, String listId, String kind) {
    static NotebookNoteRequest parse(JSONObject input) {
        Set<String> keys = Set.of("title", "summary", "sourceUrl", "kind");
        for (var it = input.keys(); it.hasNext();) if (!keys.contains(it.next())) throw invalid();
        String title = text(input, "title", 300, true), summary = text(input, "summary", 4000, false);
        String url = text(input, "sourceUrl", 2048, false);
        String kind = input.has("kind") ? text(input, "kind", 40, true) : "knowledge";
        if (!"knowledge".equals(kind)) throw invalid();
        if (!url.isEmpty()) {
            url = NotebookSocialSource.verifiedWebUrl(url);
            if (url == null) throw invalid();
        }
        return new NotebookNoteRequest(title, summary, "", url, "inbox", kind);
    }
    private static String text(JSONObject input, String key, int max, boolean required) {
        if (!input.has(key) && !required) return "";
        if (!(input.opt(key) instanceof String value) || value.length() > max
                || (required && value.isBlank()) || value.indexOf(0) >= 0) throw invalid();
        return value.strip();
    }
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("INVALID_NOTE_ARGUMENT"); }
}
