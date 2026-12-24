package org.agentos.notebook;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/** StoreTests has no notebook catalog. Linked notes are tested against the installed providers. */
public final class NotebookStore {
    public NotebookStore(android.content.Context context) {}
    public static long generation(){return 0;}
    public Map<String,Integer> noteRevisions(List<String> ids) throws IOException {
        throw new AssertionError("Unexpected note lookup on the isolated Memory database");
    }
}
