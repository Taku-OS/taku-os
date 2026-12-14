package org.agentos.lab;

import java.io.IOException;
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
            rejects(note, mode, false, "NOTEBOOK_CONFIRMATION_REQUIRED");
        }
        rejects(note, "readOnly", true, "NOTEBOOK_READ_ONLY");
        for (String field : new String[]{"approved", "confirmed", "listId", "image", "dedupeKey", "description"}) {
            rejects(new JSONObject(note.toString()).put(field, "ignored"), "full", true, "INVALID_NOTE_ARGUMENT");
        }
        rejects(new JSONObject(note.toString()).put("kind", "place"), "full", true, "INVALID_NOTE_ARGUMENT");
        rejects(new JSONObject(note.toString()).put("sourceUrl", "file:///secret"), "full", true, "INVALID_NOTE_ARGUMENT");
        rejects(new JSONObject(note.toString()).put("sourceUrl", "https://user@example.org/"), "full", true, "INVALID_NOTE_ARGUMENT");
        rejects(new JSONObject(note.toString()).put("title", " "), "full", true, "INVALID_NOTE_ARGUMENT");
        rejects(new JSONObject(note.toString()).put("summary", 12), "full", true, "INVALID_NOTE_ARGUMENT");
        System.out.println("NotebookNoteToolTest: approval gates, limited fields and URL checks passed");
    }
}
