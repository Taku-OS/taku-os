package org.agentos.memory;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import org.json.JSONArray;
import org.json.JSONObject;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Automatic capture and derived content only. Independent user saves keep their own grants. */
final class ForgetPolicy {
    private static final Pattern SPACES = Pattern.compile("[\\s\\p{Z}]+");
    private static final Pattern END = Pattern.compile("[。.!！]+$");
    private final MemoryStore store;
    ForgetPolicy(MemoryStore store) { this.store = store; }

    static void open(SQLiteDatabase db) {
        boolean marked = false;
        try (Cursor c = db.rawQuery("PRAGMA table_info(revisions)",null)) {
            while (c.moveToNext()) if (c.getString(1).equals("local_only")) marked=true;
        }
        if (!marked) db.execSQL("ALTER TABLE revisions ADD COLUMN local_only INTEGER NOT NULL DEFAULT 0");
        db.execSQL("CREATE TABLE IF NOT EXISTS recall_exclusions(id TEXT PRIMARY KEY)");
        db.execSQL("CREATE TRIGGER IF NOT EXISTS drop_exclusion AFTER DELETE ON memories"
                + " BEGIN DELETE FROM recall_exclusions WHERE id=OLD.id; END");
    }

    // The existing forget ledger stores opaque keys, never a copy of a removed message.
    // Keep numbers, signs, negation and internal punctuation. Topic similarity alone
    // cannot establish that two observations describe the same plan or person.
    static String value(String body) {
        String text = Normalizer.normalize(body, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        return END.matcher(SPACES.matcher(text).replaceAll(" ").strip()).replaceFirst("").strip();
    }

    static String key(String text) throws Exception {
        return MemoryStore.digest("automatic-value\n" + value(text));
    }

    boolean matches(String body) throws Exception {
        return blockedKey(key(body));
    }

    private boolean blockedKey(String key) {
        try (Cursor c = store.getReadableDatabase().rawQuery(
                "SELECT 1 FROM forgotten WHERE digest=? AND until_at>?",
                new String[]{key, Long.toString(System.currentTimeMillis())})) {
            return c.moveToFirst();
        }
    }

    // A different source may be worded differently yet normalize to the same
    // organizer fact. Match the structured content, not the incoming node or app id.
    private static String factKey(JSONObject node) throws Exception {
        JSONArray fields = new JSONArray();
        for (String field : List.of("type","title","summary","when","due","amount","status"))
            fields.put(value(node.optString(field)));
        Set<String> people = new java.util.TreeSet<>();
        for (String person : Recall.strings(node.optJSONArray("people"))) people.add(value(person));
        return MemoryStore.digest("organized-value\n" + fields.put(new JSONArray(people)));
    }

    void rememberFact(SQLiteDatabase db, JSONObject node) throws Exception {
        if (!node.optString("summary").isBlank())
            db.execSQL("INSERT OR REPLACE INTO forgotten(digest,until_at) VALUES(?,?)",
                    new Object[]{factKey(node), System.currentTimeMillis() + 30L * 86400000});
    }

    boolean blockedFact(JSONObject node) throws Exception {
        return !node.optString("summary").isBlank() && blockedKey(factKey(node));
    }

    // When an isolated observation has just been recognized as the same forgotten
    // fact, keeping its raw copy in the search lane would bypass graph suppression.
    // A multi-fact document or corrected record is never hidden on that basis.
    void excludeRebuilt(SQLiteDatabase db, String ref, String id) throws Exception {
        try (Cursor c = db.rawQuery("SELECT page,speaker,body,head FROM memories"
                + " WHERE rowid=? AND id=? AND revision=1 AND id NOT IN (SELECT id FROM recall_exclusions)",
                new String[]{ref.substring(1),id})) {
            if (!c.moveToFirst()) return;
            String page = c.getString(0), body = c.getString(2), head = c.getString(3);
            if (body.contains("\n") || (!head.isEmpty() && !body.isEmpty() && !page.equals("notification"))) return;
            String text = body.isEmpty() ? head : body;
            if (text.isBlank()) return;
            exclude(db,id);
            if ("user".equals(c.getString(1))) {
                db.execSQL("INSERT OR IGNORE INTO recall_exclusions(id) SELECT id FROM memories"
                        + " WHERE speaker='assistant' AND page=?", new Object[]{page.replace(":user",":assistant")});
            }
            store.invitations.forget(key(text));
            store.markRevoked();
        }
    }

    private static void exclude(SQLiteDatabase db, String id) {
        db.execSQL("INSERT OR IGNORE INTO recall_exclusions(id) VALUES(?)", new Object[]{id});
        db.delete("analysis_queue", "id=?", new String[]{id});
    }

    String capture(String text, boolean passivePage) throws Exception {
        MemoryValidity validity = passivePage ? store.validity(store.now()) : null;
        if ((validity!=null && validity.replay(text)) || matches(text)) return "";
        if (text.indexOf('\n') < 0) return text;
        // A screen can have thousands of lines. Read the short-lived ledger once.
        Set<String> keys = new HashSet<>();
        try (Cursor c = store.getReadableDatabase().rawQuery(
                "SELECT digest FROM forgotten WHERE until_at>?", new String[]{Long.toString(System.currentTimeMillis())})) {
            while (c.moveToNext()) keys.add(c.getString(0));
        }
        List<String> keep = new ArrayList<>();
        for (String line : text.split("\n", -1)) {
            if ((validity==null || !validity.replay(line)) && (keys.isEmpty() || !keys.contains(key(line)))) keep.add(line);
        }
        return String.join("\n", keep).strip();
    }

    private record Copy(String id,String ref,long seen,String title,String remaining) {
        static Copy whole(Cursor row) {
            return new Copy(row.getString(0),"e"+row.getLong(1),row.getLong(2),null,null);
        }
    }

    private static boolean containsValue(String text,String normalized) {
        if (value(text).equals(normalized)) return true;
        for (String line : text.split("\n")) if (value(line).equals(normalized)) return true;
        return false;
    }

    // A page stores the full ordered line keys but only the latest delta as text.
    // Look up matching keys once. Reconstruct only the affected pages, including
    // ones whose matching line is no longer in the delta.
    private Map<String,Copy> copies(SQLiteDatabase db,String removedId,String normalized) throws Exception {
        Set<String> lines = new HashSet<>();
        try (Cursor c=db.rawQuery("SELECT k,x FROM line_store",null)) {
            while (c.moveToNext()) if (value(c.getString(1)).equals(normalized)) lines.add(c.getString(0));
        }
        Map<String,Copy> copies = new LinkedHashMap<>();
        try (Cursor c=db.rawQuery("SELECT id,rowid,first_seen,head,body,page,speaker,title,lines FROM memories"
                +" WHERE id NOT IN (SELECT id FROM recall_exclusions)",null)) {
            while (c.moveToNext()) {
                String id=c.getString(0), head=c.getString(3), body=c.getString(4), page=c.getString(5);
                String title=c.getString(7), keys=c.getString(8);
                boolean notification=page.equals("notification");
                boolean whole=removedId.equals(id) || normalized.equals(value(MemoryStore.visible("",head,body)))
                        || (notification && normalized.equals(value(body)));
                if (!whole) {
                    boolean hit=normalized.equals(value(title)) || containsValue(body,normalized)
                            || normalized.equals(value(head));
                    if (!hit && !lines.isEmpty()) for (String k:keys.split(",")) if (lines.contains(k)) {hit=true;break;}
                    if (!hit) continue;
                    String full=keys.isEmpty()?MemoryStore.visible("",head,body):store.fullText(keys);
                    List<String> keep=new ArrayList<>();
                    for (String line:full.split("\n",-1)) if (!normalized.equals(value(line))) keep.add(line);
                    String clean=String.join("\n",keep).strip();
                    if (!clean.isEmpty() && !(notification && clean.equals(title))) {
                        copies.put(id,new Copy(id,"e"+c.getLong(1),c.getLong(2),
                                normalized.equals(value(title))?"":title,clean));
                    } else whole=true;
                }
                if (whole && !removedId.equals(id)) copies.put(id,Copy.whole(c));
                if ("user".equals(c.getString(6)) && page.startsWith("taku-chat:") && page.endsWith(":user")) {
                    store.skipChatTurn(page.substring("taku-chat:".length(),page.length()-":user".length()));
                    try (Cursor reply=db.rawQuery("SELECT id,rowid,first_seen FROM memories WHERE page=? AND speaker='assistant'",
                            new String[]{page.replace(":user",":assistant")})) {
                        while (reply.moveToNext()) copies.put(reply.getString(0),Copy.whole(reply));
                    }
                }
            }
        }
        copies.remove(removedId);
        return copies;
    }

    private static void hidePriorVersions(SQLiteDatabase db,String normalized) {
        List<Long> hidden=new ArrayList<>();
        try (Cursor c=db.rawQuery("SELECT rowid,title,body FROM revisions WHERE local_only=0",null)) {
            while (c.moveToNext()) if (containsValue(c.getString(1),normalized)
                    || containsValue(c.getString(2),normalized)) hidden.add(c.getLong(0));
        }
        for (long row:hidden) db.execSQL("UPDATE revisions SET local_only=1 WHERE rowid=?",new Object[]{row});
    }

    /** Runs inside the deletion transaction. Unrelated lines keep their source ID but
     * get a new revision. Only the local history may show the original mixed page. */
    void forget(String text,String removedId,String removedRef) throws Exception {
        String normalized=value(text);
        SQLiteDatabase db=store.getWritableDatabase();
        if (normalized.isEmpty()) {
            if (removedRef!=null) store.purgeNodes(db,Set.of(removedRef),Set.of(),true);
            return;
        }
        String forgottenKey=key(text);
        db.execSQL("INSERT OR REPLACE INTO forgotten(digest,until_at) VALUES(?,?)",
                new Object[]{forgottenKey,System.currentTimeMillis()+30L*86400000});
        store.invitations.forget(forgottenKey);
        hidePriorVersions(db,normalized);
        Map<String,Copy> copies=copies(db,removedId,normalized);
        Set<String> refs=new HashSet<>(), changed=new HashSet<>();
        if (removedRef!=null) refs.add(removedRef);
        long since=Long.MAX_VALUE;
        for (Copy copy:copies.values()) {
            if (copy.remaining==null) exclude(db,copy.id);
            else {
                store.replaceContent(db,store.readRow(copy.id,false),copy.title,copy.remaining,true);
                changed.add(copy.id);
            }
            refs.add(copy.ref);
            since=Math.min(since,copy.seen);
        }
        if (!refs.isEmpty()) store.purgeNodes(db,refs,changed,true);
        if (!copies.isEmpty()) {
            store.invalidateGraph();
            store.invalidateDerived(since);
        }
    }

    /** Reuse the board/card deletion scope when the organizer writes to the graph.
     * A note about one person must not suppress the same preference of another. */
    record Rules(JSONArray board, JSONArray profile) {
        boolean blocks(JSONObject node) {
            String title = node.optString("title"), summary = node.optString("summary");
            for (int i = 0; i < board.length(); i++) {
                JSONObject item = board.optJSONObject(i);
                String name = item == null ? board.optString(i) : item.optString("name");
                if ((Privacy.sameBoard(name, title) || value(name).equals(value(summary)))
                        && Privacy.sameOccurrence(item, title+" "+node.optString("when"))) return true;
            }
            Set<String> people = Recall.strings(node.optJSONArray("people"));
            for (int i = 0; i < profile.length(); i++) {
                JSONObject item = profile.optJSONObject(i);
                if (item == null) continue;
                String name = item.optString("name");
                switch (item.optString("kind")) {
                    case "me" -> {
                        if (Privacy.same(item.optString("item"), title)
                                || Privacy.same(item.optString("item"), summary)) return true;
                    }
                    case "person" -> {
                        if (people.contains(name) || Privacy.norm(title).equals(Privacy.norm(name))) return true;
                    }
                    case "note" -> {
                        if ((people.contains(name) || title.contains(name))
                                && (Privacy.same(item.optString("note"), title)
                                || Privacy.same(item.optString("note"), summary))) return true;
                    }
                }
            }
            return false;
        }
    }

    Rules rules() throws Exception { return new Rules(store.suppressed("board"), store.suppressed("profile")); }

    // Dismissing a card changes presentation, not the lifecycle of the evidence.
    // Keep inactive versions so their sources cannot silently become current again.
    void suppressVersions(SQLiteDatabase db) throws Exception {
        Rules rules = rules();
        java.util.Map<Long,String> versions = new java.util.LinkedHashMap<>();
        try (Cursor c = db.rawQuery("SELECT rowid,data FROM nodes", null)) {
            while (c.moveToNext()) {
                JSONObject node = new JSONObject(c.getString(1));
                if (!node.optBoolean("hidden") && rules.blocks(node))
                    versions.put(c.getLong(0),node.put("hidden",true).toString());
            }
        }
        for (var entry : versions.entrySet())
            db.execSQL("UPDATE nodes SET data=? WHERE rowid=?",new Object[]{entry.getValue(),entry.getKey()});
        if (!versions.isEmpty()) store.invalidateGraph();
    }
}
