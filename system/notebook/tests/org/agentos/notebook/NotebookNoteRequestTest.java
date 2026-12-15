package org.agentos.notebook;

import org.json.JSONObject;

public final class NotebookNoteRequestTest {
    public static void main(String[] args) throws Exception {
        var source = new JSONObject().put("title", "Lesson").put("kind", "knowledge")
                .put("summary", "Attributed text").put("sourceUrl", "https://example.com/video");
        NotebookNoteRequest request = NotebookNoteRequest.parse(source);
        if (!request.listId().equals("inbox") || !request.kind().equals("knowledge")
                || !request.title().equals("Lesson") || !request.summary().equals("Attributed text")
                || !request.sourceUrl().equals("https://example.com/video") || !request.description().isEmpty())
            throw new AssertionError("knowledge note");
        NotebookNoteRequest plain = NotebookNoteRequest.parse(new JSONObject().put("title", "Only text"));
        if (!plain.sourceUrl().isEmpty() || !plain.kind().equals("knowledge") || !plain.listId().equals("inbox"))
            throw new AssertionError("default knowledge note");
        NotebookNoteRequest normalized = NotebookNoteRequest.parse(new JSONObject(source.toString())
                .put("sourceUrl", "HTTPS://example.com/例"));
        if (!normalized.sourceUrl().equals("https://example.com/%E4%BE%8B"))
            throw new AssertionError("normalize the scheme and Unicode path for opening");
        int count = 3;
        for (JSONObject invalid : new JSONObject[]{new JSONObject(), new JSONObject().put("title", " "),
                new JSONObject().put("title", "x").put("sourceUrl", "file:///secret"),
                new JSONObject().put("title", "x").put("sourceUrl", "https://user@example.com/"),
                new JSONObject().put("title", "x").put("sourceUrl", "https://example.com/" + "例".repeat(700)),
                new JSONObject().put("title", "x").put("summary", 5), new JSONObject().put("title", "x").put("image", "anything"),
                new JSONObject().put("title", "x").put("kind", "place"), new JSONObject().put("title", "x").put("listId", "inbox"),
                new JSONObject().put("title", "x").put("approved", true), new JSONObject().put("title", "x").put("description", "extra"),
                new JSONObject().put("title", "x").put("dedupeKey", "extra"), new JSONObject().put("title", "x".repeat(301)),
                new JSONObject().put("title", "x").put("summary", "x".repeat(4001))}) {
            try { NotebookNoteRequest.parse(invalid); throw new AssertionError("accepted invalid note"); }
            catch (IllegalArgumentException expected) { if (!expected.getMessage().equals("INVALID_NOTE_ARGUMENT")) throw expected; count++; }
        }
        System.out.println("NotebookNoteRequestTest: " + count + " checks passed");
    }
}
