package org.agentos.notebook;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/** Controllable catalog availability for the isolated Memory instrumentation package. */
public final class NotebookStore {
    public static final long UNDO_MS = 86_400_000;
    public record Entry(String id) { public boolean hasImage() { return true; } }
    private static long generation;
    private static Map<String,Integer> revisions = Map.of();

    public NotebookStore(android.content.Context context) {}
    public static long generation() { return generation; }

    public static void change(Map<String,Integer> current) {
        revisions = current;
        generation++;
    }

    public static void reopen(Map<String,Integer> current) {
        revisions = current; // Same generation. A failed check must remain retryable.
    }

    public Entry get(String id) { return revisions != null && revisions.containsKey(id) ? new Entry(id) : null; }
    public List<Entry> recent(Boolean notes, long from, int limit, int offset) { return List.of(); }
    public org.json.JSONObject transferStatus(boolean retry) throws org.json.JSONException {
        return new org.json.JSONObject().put("state", "complete");
    }
    public void reviewInbox() {}
    public void purgeDeleted() {}

    public record NoteState(boolean present, int revision, int removals) {}

    public Map<String,NoteState> noteStates(List<String> ids) throws IOException {
        if (revisions == null) throw new IOException("NOTEBOOK_UNAVAILABLE");
        Map<String,NoteState> states = new java.util.HashMap<>();
        for (String id : ids) states.put(id, new NoteState(revisions.containsKey(id), revisions.getOrDefault(id, 0), 0));
        return states;
    }
}
