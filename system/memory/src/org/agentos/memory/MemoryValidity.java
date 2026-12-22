package org.agentos.memory;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * A graph revision can cite an entire chain of evidence. Only the sources supporting
 * the current revision should compete with it as independent facts. A page can
 * support more than one node, so retire it only if no current node still needs it.
 * The store owns this snapshot and invalidates it on graph and exclusion writes.
 */
final class MemoryValidity {
    private final Set<String> retiredObservations = new HashSet<>();
    private final Set<String> correctedStatements = new HashSet<>();
    private final Set<String> retiredLabels = new HashSet<>();
    private final Set<String> archived = new HashSet<>();
    private final Set<String> excluded = new HashSet<>();
    private long start = Long.MIN_VALUE, end = Long.MAX_VALUE;

    MemoryValidity(SQLiteDatabase db, long now) throws Exception {
        Set<String> oldRefs = new HashSet<>(), liveRefs = new HashSet<>();
        Set<String> liveLabels = new HashSet<>(), corrections = new HashSet<>();
        // Do not load vector blobs on the first automatic recall after a restart.
        try (Cursor rows = db.rawQuery("SELECT nid,t,data FROM nodes ORDER BY nid,ver DESC", null)) {
            String latest = null;
            while (rows.moveToNext()) {
                long t = rows.getLong(1);
                if (t > now) {
                    end = Math.min(end, t);
                    continue;
                }
                String id = rows.getString(0);
                if (id.equals(latest)) continue;
                latest = id;
                start = Math.max(start, t);
                JSONObject node = new JSONObject(rows.getString(2));
                Set<String> refs = Recall.strings(node.optJSONArray("evidence"));
                oldRefs.addAll(refs);
                Set<String> labels = active(node) ? liveLabels : retiredLabels;
                labels.add(ForgetPolicy.value(node.optString("title")));
                labels.add(ForgetPolicy.value(node.optString("summary")));
                if (active(node)) {
                    liveRefs.addAll(support(node));
                    if (Set.of("preference","fact","place","person").contains(node.optString("type")))
                        corrections.addAll(refs);
                }
            }
        }
        oldRefs.removeAll(liveRefs);
        // Resolve only affected rowids, never a full scan of the capture library on a chat turn.
        List<String> rows = new ArrayList<>();
        for (String ref : oldRefs) if (ref.startsWith("e")) rows.add(ref.substring(1));
        for (int i = 0; i < rows.size(); i += 400) {
            List<String> batch = rows.subList(i, Math.min(i + 400, rows.size()));
            String marks = String.join(",", Collections.nCopies(batch.size(), "?"));
            try (Cursor c = db.rawQuery("SELECT id,title,head,body,rowid,speaker FROM memories WHERE rowid IN (" + marks + ")",
                    batch.toArray(new String[0]))) {
                while (c.moveToNext()) {
                    archived.add(c.getString(0));
                    String text = MemoryStore.visible(c.getString(1),c.getString(2),c.getString(3));
                    String value=ForgetPolicy.value(text);
                    retiredLabels.add(value);
                    if ("user".equals(c.getString(5)) && corrections.contains("e"+c.getLong(4)))
                        correctedStatements.add(value);
                    if (c.getString(5).equals("user")) retiredObservations.add(value);
                }
            }
        }
        retiredObservations.remove("");
        retiredObservations.removeAll(liveLabels);
        correctedStatements.remove("");
        correctedStatements.removeAll(liveLabels);
        retiredLabels.remove("");
        retiredLabels.removeAll(liveLabels);
        if (!archived.isEmpty()) {
            Set<String> copies = new HashSet<>();
            try (Cursor c = db.rawQuery("SELECT original,copy,copy_ref,linked_at FROM observation_copies", null)) {
                while (c.moveToNext()) {
                    if (c.getLong(3) <= now && archived.contains(c.getString(0)) && !liveRefs.contains(c.getString(2)))
                        copies.add(c.getString(1));
                }
            }
            archived.addAll(copies);
        }
        try (Cursor c = db.rawQuery("SELECT id FROM recall_exclusions", null)) {
            while (c.moveToNext()) excluded.add(c.getString(0));
        }
    }

    static void open(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS observation_copies(original TEXT NOT NULL,copy TEXT NOT NULL,"
                + "copy_ref TEXT NOT NULL,linked_at INTEGER NOT NULL,PRIMARY KEY(original,copy))");
        db.execSQL("CREATE INDEX IF NOT EXISTS observation_by_copy ON observation_copies(copy)");
        for (String event : List.of("DELETE","UPDATE OF revision"))
            db.execSQL("CREATE TRIGGER IF NOT EXISTS clear_copies_" + event.split(" ")[0] + " AFTER " + event
                    + " ON memories BEGIN DELETE FROM observation_copies WHERE original=OLD.id OR copy=OLD.id; END");
    }

    private record Source(String id,String source,String sender,long day) {
        boolean sameOccurrence(Source other) {
            if (day!=other.day || id.equals(other.id)) return false;
            if (source.equals(ChatTurn.SOURCE) || other.source.equals(ChatTurn.SOURCE))
                return !source.equals(other.source);
            return !sender.isEmpty() && sender.equals(other.sender);
        }
    }

    // Bind copies already observed at the transition, never future invitations.
    // A sender and the local day of the observation disambiguate recurring messages.
    static void linkCopies(SQLiteDatabase db, Collection<JSONObject> changes, long at) {
        Set<String> retired = new HashSet<>();
        for (JSONObject node : changes) {
            Set<String> refs = Recall.strings(node.optJSONArray("evidence"));
            if (active(node)) refs.removeAll(support(node));
            retired.addAll(refs);
        }
        if (retired.isEmpty()) return;
        Map<String,List<Source>> originals = new HashMap<>();
        Set<Long> days = new HashSet<>();
        String sql="SELECT id,source,title,head,body,first_seen,rowid FROM memories WHERE speaker<>'assistant' AND ";
        for (String ref : retired) {
            try (Cursor c = db.rawQuery(sql+"rowid=?", new String[]{ref.substring(1)})) {
                if (!c.moveToFirst()) continue;
                Source original=source(c);
                String text=content(c);
                if (text.isEmpty()) continue;
                originals.computeIfAbsent(text, k->new ArrayList<>()).add(original);
                days.add(original.day);
            }
        }
        for (long day : days) {
            java.time.LocalDate date=java.time.LocalDate.ofEpochDay(day);
            java.time.ZoneId zone=java.time.ZoneId.systemDefault();
            long start=date.atStartOfDay(zone).toInstant().toEpochMilli();
            long end=Math.min(at,date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()-1);
            try (Cursor c=db.rawQuery(sql+"first_seen BETWEEN ? AND ? AND revision=1",
                    new String[]{Long.toString(start),Long.toString(end)})) {
                while (c.moveToNext()) {
                    List<Source> matches=originals.get(content(c));
                    if (matches==null) continue;
                    Source other=source(c);
                    for (Source original : matches) if (original.sameOccurrence(other))
                        db.execSQL("INSERT OR IGNORE INTO observation_copies VALUES(?,?,?,?)",
                                new Object[]{original.id,other.id,"e"+c.getLong(6),at});
                }
            }
        }
    }

    private static String content(Cursor c) {
        return ForgetPolicy.value(MemoryStore.visible(c.getString(2),c.getString(3),c.getString(4)));
    }

    private static Source source(Cursor c) {
        long day=java.time.Instant.ofEpochMilli(c.getLong(5)).atZone(java.time.ZoneId.systemDefault()).toLocalDate().toEpochDay();
        return new Source(c.getString(0),c.getString(1),c.getString(2),day);
    }

    static boolean active(JSONObject node) {
        return "active".equals(node.optString("status"));
    }

    static Set<String> support(JSONObject node) {
        return Recall.strings(node.optJSONArray(node.has("support") ? "support" : "evidence"));
    }

    // The nightly board and personal card can lag behind the graph. Project a fresh
    // copy on read; keep the original snapshots available for local management.
    void filter(JSONArray entries, String... fields) {
        if (entries == null || retiredLabels.isEmpty()) return;
        for (int i = entries.length() - 1; i >= 0; i--) {
            JSONObject entry = entries.optJSONObject(i);
            for (String field : fields) {
                String text = entry == null ? entries.optString(i) : entry.optString(field);
                if (retiredLabels.contains(ForgetPolicy.value(text))) {
                    entries.remove(i);
                    break;
                }
            }
        }
    }

    JSONObject currentProfile(JSONObject profile) {
        filter(profile.optJSONArray("me"), "item");
        JSONArray people = profile.optJSONArray("people");
        for (int i=0; people!=null && i<people.length(); i++) {
            JSONObject person = people.optJSONObject(i);
            if (person == null) continue;
            filter(person.optJSONArray("notes"), "note");
            filter(person.optJSONArray("dates"), "date");
        }
        return profile;
    }

    // A new screenshot of the same retired message is not a new user confirmation.
    boolean replay(String text) {
        return !retiredObservations.isEmpty() && retiredObservations.contains(ForgetPolicy.value(text));
    }

    boolean correctedStatement(String text) {
        return !correctedStatements.isEmpty() && correctedStatements.contains(ForgetPolicy.value(text));
    }

    boolean covers(long now) { return start <= now && now < end; }

    boolean allows(String id, boolean history) {
        return !excluded.contains(id) && (history || !archived.contains(id));
    }

    String state(String id) { return archived.contains(id) ? "historical" : "observed"; }
}
