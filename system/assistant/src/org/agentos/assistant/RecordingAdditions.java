package org.agentos.assistant;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/** Recorder.list sorts by modification time. A date-added window needs a bounded full pass. */
final class RecordingAdditions {
    interface Library { JSONObject list(int limit, int offset) throws Exception; }

    static List<JSONObject> read(Library library, long from, long to) throws Exception {
        List<JSONObject> result = new ArrayList<>();
        Set<Long> ids = new HashSet<>();
        int total = -1, offset = 0;
        do {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            JSONObject page = library.list(50, offset);
            int count = page.getInt("total");
            if (count > ActivityHistoryStore.SCAN_LIMIT) throw new IllegalStateException("RECORDING_SCAN_LIMIT");
            if (count < 0 || total >= 0 && total != count) throw new IllegalStateException("RECORDINGS_CHANGED");
            total = count;
            JSONArray rows = page.getJSONArray("items");
            if (rows.length() > 50 || offset + rows.length() > total || rows.length() == 0 && offset < total)
                throw new IllegalStateException("INVALID_RECORDING_PAGE");
            for (int i = 0; i < rows.length(); ++i) {
                JSONObject row = rows.getJSONObject(i);
                if (!ids.add(row.getLong("id"))) throw new IllegalStateException("RECORDINGS_CHANGED");
                long time = row.getLong("dateAddedMs");
                if (time >= from && time < to && !row.getBoolean("isTrashed")) result.add(row);
            }
            offset += rows.length();
            if (offset < total && page.getInt("nextOffset") != offset) throw new IllegalStateException("INVALID_RECORDING_PAGE");
        } while (offset < total);
        result.sort(Comparator.comparingLong((JSONObject r) -> r.optLong("dateAddedMs"))
                .thenComparingLong(r -> r.optLong("id")).reversed());
        return result;
    }

    private RecordingAdditions() {}
}
