package org.agentos.lab;

import java.io.IOException;
import org.json.JSONArray;
import org.json.JSONObject;

public final class NotebookNoteToolTest {
    private static void rejects(JSONObject note, String mode, boolean approved, String code) throws Exception {
        try {
            NotebookNoteTool.admit(note, mode, approved);
            throw new AssertionError("Expected " + code);
        } catch (IOException rejected) {
            if (!code.equals(rejected.getMessage())) throw rejected;
        }
    }
    public static void main(String[] args) throws Exception {
        JSONObject note = new JSONObject().put("title", "Lesson").put("kind", "knowledge")
                .put("summary", "An attributed summary").put("sourceUrl", "https://example.com/video");
        for (String mode : new String[]{"ask", "full"}) {
            NotebookNoteTool.admit(note, mode, true);
            if ("ask".equals(mode)) rejects(note, mode, false, "NOTEBOOK_CONFIRMATION_REQUIRED");
            else NotebookNoteTool.admit(note, mode, false);
        }
        rejects(note, "readOnly", true, "NOTEBOOK_READ_ONLY");
        for (String field : new String[]{"approved", "confirmed", "listId", "image", "dedupeKey", "description"}) {
            rejects(new JSONObject(note.toString()).put(field, "ignored"), "full", true, "INVALID_NOTE_ARGUMENT");
        }
        rejects(new JSONObject(note.toString()).put("kind", "place"), "full", true, "INVALID_NOTE_ARGUMENT");
        rejects(new JSONObject(note.toString()).put("sourceUrl", "file:///secret"), "full", true, "INVALID_NOTE_ARGUMENT");
        rejects(new JSONObject(note.toString()).put("sourceUrl", "https://user@example.org/"), "full", true, "INVALID_NOTE_ARGUMENT");
        rejects(new JSONObject(note.toString()).put("sourceUrl", "https://example.org/" + "例".repeat(700)),
                "full", true, "INVALID_NOTE_ARGUMENT");
        rejects(new JSONObject(note.toString()).put("title", " "), "full", true, "INVALID_NOTE_ARGUMENT");
        rejects(new JSONObject(note.toString()).put("summary", 12), "full", true, "INVALID_NOTE_ARGUMENT");
        String summary = "x".repeat(1899) + "📌" + "y".repeat(2099);
        String url = "https://example.com/" + "x".repeat(2028);
        JSONArray details = NotebookNoteTool.prepareApproval(new JSONObject(note.toString())
                .put("summary", summary).put("sourceUrl", url));
        if (details.length() != 7 || !details.getString(2).startsWith("Summary (continued): 📌")
                || !summary.equals(value(details, 1) + value(details, 2) + value(details, 3))
                || !url.equals(value(details, 5) + value(details, 6))) {
            throw new AssertionError("Long fields must be shown in full and preserve surrogate pairs");
        }
        for (int i = 0; i < details.length(); i++) {
            if (details.getString(i).length() > 2000) throw new AssertionError("Oversized approval block");
        }
        if (!"Source URL: No link".equals(NotebookNoteTool.prepareApproval(new JSONObject().put("title", "Lesson"))
                .getString(1))) throw new AssertionError("The card distinguishes a missing link");
        JSONObject normalized = new JSONObject().put("title", "Lesson").put("sourceUrl", "HTTPS://example.com/例");
        JSONArray normalizedPreview = NotebookNoteTool.prepareApproval(normalized);
        if (!"https://example.com/%E4%BE%8B".equals(normalized.getString("sourceUrl"))
                || !normalized.getString("sourceUrl").equals(value(normalizedPreview, 2))) {
            throw new AssertionError("The card and save use the same normalized link");
        }
        System.out.println("NotebookNoteToolTest: approval gates, exact previews and URL checks passed");
    }

    private static String value(JSONArray details, int index) {
        String detail = details.getString(index);
        return detail.substring(detail.indexOf(": ") + 2);
    }
}
