package org.agentos.memory;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONObject;

/** Only user-confirmed commitments. The explicit row owns the quote, grant, source and revision. */
final class ScheduleMemory {
    static void open(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS memory_schedule(memory_id TEXT PRIMARY KEY,"
                + "start_at INTEGER NOT NULL,end_at INTEGER NOT NULL,zone TEXT NOT NULL, CHECK(start_at<end_at))");
        // An ordinary text edit is not confirmation that the old time still applies.
        db.execSQL("CREATE TRIGGER IF NOT EXISTS clear_schedule AFTER UPDATE OF body ON explicit_memory"
                + " BEGIN DELETE FROM memory_schedule WHERE memory_id=OLD.id; END");
        db.execSQL("CREATE TRIGGER IF NOT EXISTS drop_schedule AFTER DELETE ON explicit_memory"
                + " BEGIN DELETE FROM memory_schedule WHERE memory_id=OLD.id; END");
    }

    record Slot(long start, long end, ZoneId zone) {
        Slot {
            if (end <= start) throw new IllegalArgumentException("INVALID_SCHEDULE_INTERVAL");
        }

        static Slot parse(JSONObject input) throws Exception {
            ZoneId zone = ZoneId.of(input.getString("zone"));
            return new Slot(instant(input.getString("start"),zone), instant(input.getString("end"),zone), zone);
        }

        private static long instant(String value, ZoneId zone) {
            LocalDateTime time = LocalDateTime.parse(value);
            List<ZoneOffset> offsets = zone.getRules().getValidOffsets(time);
            if (offsets.size()!=1 || time.getSecond()!=0 || time.getNano()!=0)
                throw new IllegalArgumentException("AMBIGUOUS_SCHEDULE_TIME");
            return time.toInstant(offsets.get(0)).toEpochMilli();
        }

        JSONObject json(long now) throws Exception {
            return new JSONObject().put("start",LocalDateTime.ofInstant(Instant.ofEpochMilli(start),zone).toString())
                    .put("end",LocalDateTime.ofInstant(Instant.ofEpochMilli(end),zone).toString())
                    .put("zone",zone.getId()).put("owner","self").put("state",end<=now?"ended":"confirmed");
        }
    }

    static void attach(SQLiteDatabase db,String id,Slot slot) {
        db.execSQL("INSERT INTO memory_schedule VALUES(?,?,?,?)",
                new Object[]{id,slot.start,slot.end,slot.zone.getId()});
    }

    // Left join for management, including private entries. No additional query per search result.
    static final String WITH_TIME = "explicit_memory LEFT JOIN memory_schedule ON id=memory_id";
    static final String TIME_COLUMNS = ",start_at,end_at,zone";
    static final String CURRENT = " AND (end_at IS NULL OR end_at>?)";

    static boolean ended(JSONObject entry) {
        JSONObject schedule=entry.optJSONObject("schedule");
        return schedule!=null && "ended".equals(schedule.optString("state"));
    }

    static Slot slot(Cursor c,int column) {
        return c.isNull(column)?null:new Slot(c.getLong(column),c.getLong(column+1),ZoneId.of(c.getString(column+2)));
    }

    static JSONObject withSchedule(MemoryStore store,JSONObject evidence) throws Exception {
        if (!"explicit".equals(evidence.optString("kind"))) return evidence;
        try (Cursor c=store.getReadableDatabase().rawQuery(
                "SELECT start_at,end_at,zone FROM memory_schedule WHERE memory_id=?",
                new String[]{evidence.getString("id")})) {
            if(c.moveToFirst())evidence.put("schedule",slot(c,0).json(store.now()));
        }
        return evidence;
    }

    record Plan(String id,int revision,Slot slot,long retainedUntil) {}
    private static final String ACTIVE = " FROM explicit_memory JOIN memory_schedule ON id=memory_id"
            + " WHERE allowed=1 AND body IS NOT NULL AND end_at>? AND created>=?";

    // Enforce the same retention boundary as pruneOnce, even between maintenance runs.
    private static String[] activeArgs(MemoryStore store,long now) {
        return new String[]{Long.toString(now),Long.toString(store.retentionStartMillis())};
    }

    static boolean hasActive(MemoryStore store) {
        try (Cursor c=store.getReadableDatabase().rawQuery("SELECT 1"+ACTIVE+" LIMIT 1",
                activeArgs(store,store.now()))) {
            return c.moveToFirst();
        }
    }

    static List<Plan> active(MemoryStore store,long now) {
        List<Plan> plans=new ArrayList<>();
        try (Cursor c=store.getReadableDatabase().rawQuery(
                "SELECT id,revision,start_at,end_at,zone,created"+ACTIVE+" ORDER BY start_at,id",
                activeArgs(store,now))) {
            long retention=store.retentionMillis();
            while(c.moveToNext())plans.add(new Plan(c.getString(0),c.getInt(1),slot(c,2),
                    retention==0?Long.MAX_VALUE:c.getLong(5)+retention));
        }
        return plans;
    }
}
