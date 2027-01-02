package org.agentos.memory;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.os.SystemClock;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** A read of the current grants, revisions and evidence under the MemoryStore monitor. */
final class ImmediateRecall {
    static final int MAX_ITEMS = 2, MAX_CHARS = 300;
    private static final float MIN_RELEVANCE = .50f;
    // A second excerpt must stand on stronger evidence than the best available match.
    private static final float SECOND_RELEVANCE = .60f;
    // Do not fill the second slot with a distant match after a specific lookup.
    private static final float SECOND_FRACTION = .75f;
    private static final int RECENT_LIMIT = 400;
    private static final long RECENT_MS = 7L * 86400000L;
    private final MemoryStore store;
    private final RecallModel model;

    ImmediateRecall(MemoryStore store) {
        this.store = store;
        model = new RecallModel(store.context.getResources().openRawResource(R.raw.recall_weights));
    }

    // Never put saved entries in the general vector index. All updates, including
    // retention expiry and bulk withdrawal, invalidate the vector in the same transaction.
    static void open(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS explicit_vectors(id TEXT PRIMARY KEY, revision INTEGER NOT NULL,"
                + " model TEXT NOT NULL, v BLOB NOT NULL)");
        db.execSQL("CREATE TRIGGER IF NOT EXISTS invalidate_explicit_vector AFTER UPDATE ON explicit_memory"
                + " BEGIN DELETE FROM explicit_vectors WHERE id=OLD.id; END");
    }

    void indexLater(String id) {
        store.embedWorker.execute(() -> {
            try {
                String body;
                int revision;
                synchronized (store) {
                    try (Cursor c = store.getReadableDatabase().rawQuery(
                            "SELECT body,revision FROM explicit_memory WHERE id=? AND allowed=1 AND body IS NOT NULL"
                                    + store.explicit.verified("id"),
                            new String[]{id})) {
                        if (!c.moveToFirst()) return;
                        body = c.getString(0);
                        revision = c.getInt(1);
                    }
                }
                Embedder encoder = Recall.embedder(store.context);
                if (encoder == null) return;
                float[] vector = encoder.encode(body);
                synchronized (store) {
                    store.getWritableDatabase().execSQL("INSERT OR REPLACE INTO explicit_vectors(id,revision,model,v)"
                            + " SELECT id,revision,?,? FROM explicit_memory WHERE id=? AND revision=? AND allowed=1",
                            new Object[]{Embedder.MODEL_ID, Embedder.pack(vector), id, revision});
                }
            } catch (Exception failed) {
                android.util.Log.w("TakuMemory", "Saved memory indexing failed: " + failed.getClass().getSimpleName());
            }
        });
    }

    void indexMissing() {
        synchronized (store) {
            try (Cursor c = store.getReadableDatabase().rawQuery(
                    "SELECT m.id FROM explicit_memory m WHERE m.allowed=1" + store.explicit.verified("m.id") + " AND NOT EXISTS"
                    + " (SELECT 1 FROM explicit_vectors v WHERE v.id=m.id AND v.revision=m.revision AND v.model=?)",
                    new String[]{Embedder.MODEL_ID})) {
                while (c.moveToNext()) indexLater(c.getString(0));
            }
        }
    }

    record Candidate(String id, String body, int revision, long created, long updated,
                             String source, float score) {
        boolean saved() { return id.startsWith("m-"); }
    }

    private static final Comparator<Candidate> ORDER = Comparator.comparing(Candidate::saved).reversed()
            .thenComparing(Comparator.comparingDouble(Candidate::score).reversed())
            .thenComparing(Comparator.comparingLong(Candidate::updated).reversed())
            .thenComparing(Candidate::id);

    private static boolean suitable(String text) {
        return !text.isBlank() && text.codePointCount(0, text.length()) <= MAX_CHARS
                && !ChatTurn.sensitive(text) && !Privacy.instruction(text) && !Privacy.link(text)
                && !Privacy.selfSensitive(text) && !Privacy.thirdPartySensitive(text);
    }

    // A direct question about a saved fact need not be a request for a recommendation.
    // This extra route never searches captured conversations or the inferred profile.
    private static final Pattern QUESTION = Pattern.compile(
            "[?？]|哪|什么|怎么|多少|如何|是否|谁|吗|几[个步点时天次]|还记得|"
            + "(?i)\\b(what|when|where|which|who|how|remember|remind me)\\b");
    private static final Pattern PERSONAL = Pattern.compile(
            "我|之前|上次|当时|记得|记录|笔记|清单|原来|"
            + "(?i)\\b(i|me|my|we|our|remember|previously|notes?)\\b");

    private record SavedQuestion(Set<String> terms, boolean personal) {
        static SavedQuestion from(String prompt) {
            if (!QUESTION.matcher(prompt).find() || Privacy.instruction(prompt)) return null;
            Set<String> terms = Proactive.grams(prompt, null);
            terms.addAll(SearchTerms.hanWords(prompt));
            terms.removeAll(SearchTerms.ZH_FILLER);
            terms.removeAll(SearchTerms.EN_FILLER);
            boolean personal = PERSONAL.matcher(prompt).find();
            return terms.isEmpty() && !personal ? null : new SavedQuestion(terms, personal);
        }

        float rank(RecallModel.Query query, float[] vector, String body) {
            float similarity = query.similarity(vector);
            // Domain projections can rank a generic preference above the exact subject
            // of a question. Match content words as well as the semantic direction.
            if (similarity < .30f && !query.personalize) return 0;
            int matches = similarity >= .30f ? Proactive.overlap(terms, body) : 0;
            float lexical = .10f * Math.min(matches, 2);
            float topic = query.topicBoost(vector);
            // Recommendations retain the full learned topic score, including
            // cross-language matches without shared words.
            if (query.personalize) return similarity + topic + lexical;
            if (matches == 0 && !(personal && similarity >= .45f)) return 0;
            if (matches < 2 && similarity < (personal ? .35f : .40f)) return 0;
            return similarity + Math.min(.12f, topic) + lexical;
        }

        // Give specific words more weight than a topic repeated by most of the
        // eligible records. Only compare the already filtered, authorized shortlist.
        void rerank(List<Candidate> saved) {
            if (saved.size() < 2 || terms.isEmpty()) return;
            Map<String,Integer> counts = new HashMap<>();
            List<Set<String>> shared = new ArrayList<>();
            for (Candidate c : saved) {
                Set<String> hits = Proactive.grams(c.body, null);
                hits.retainAll(terms);
                shared.add(hits);
                for (String term : hits) counts.merge(term, 1, Integer::sum);
            }
            for (int i = 0; i < saved.size(); i++) {
                Candidate c = saved.get(i);
                float weight = 0;
                for (String term : shared.get(i)) weight += 1f / counts.get(term);
                float score = c.score + .20f * Math.min(weight, 2);
                saved.set(i, new Candidate(c.id, c.body, c.revision, c.created, c.updated, c.source, score));
            }
        }
    }

    private void collect(List<Candidate> out, boolean saved, Embedder encoder, RecallModel.Query query,
                         String prompt, long from, long to, boolean automatic, boolean history,
                         SavedQuestion question) throws Exception {
        long now = store.now();
        String sql = saved
                ? "SELECT m.id,m.body,m.revision,m.created,m.modified,m.source,v.v FROM explicit_memory m"
                + " LEFT JOIN explicit_vectors v ON v.id=m.id AND v.revision=m.revision AND v.model=?"
                + " WHERE m.allowed=1 AND m.body IS NOT NULL AND m.created BETWEEN ? AND ?"
                + store.explicit.verified("m.id")
                + (history ? "" : " AND NOT EXISTS (SELECT 1 FROM memory_schedule WHERE memory_id=m.id AND end_at<=?)")
                + " ORDER BY m.modified DESC"
                : "SELECT m.id,m.body,m.revision,m.first_seen,m.last_seen,m.source,v.v FROM memories m"
                + " LEFT JOIN vectors v ON v.id=m.id WHERE m.source=? AND m.speaker='user'"
                + " AND m.first_seen BETWEEN ? AND ? ORDER BY m.first_seen DESC";
        List<String> args = new ArrayList<>(List.of(saved ? Embedder.MODEL_ID : ChatTurn.SOURCE,
                Long.toString(from), Long.toString(to)));
        if (saved && !history) args.add(Long.toString(now));
        // Cover the interval between the commit and its asynchronous embedding.
        // Backfills run on the maintenance worker, never synchronously scan-encode a library.
        MemoryValidity validity = saved ? null : store.validity(now);
        int pending = MAX_ITEMS, recent = 0;
        try (Cursor c = store.getReadableDatabase().rawQuery(sql, args.toArray(new String[0]))) {
            while (c.moveToNext()) {
                if (!saved && !validity.allows(c.getString(0), history)) continue;
                if (!saved && recent++ >= RECENT_LIMIT) break;
                String body = c.getString(1);
                if (automatic && (body.equalsIgnoreCase(prompt) || body.codePointCount(0, body.length()) > MAX_CHARS)) continue;
                float[] vector;
                if (c.isNull(6)) {
                    if (pending <= 0 || (automatic && !suitable(body))) continue;
                    pending--;
                    vector = encoder.encode(saved ? body : Recall.evidenceText(ChatTurn.TITLE, "", body));
                } else vector = Embedder.unpack(c.getBlob(6));
                if (!saved && !model.reusable(vector)) continue;
                float score = question == null ? query.relevance(vector) : question.rank(query, vector, body);
                if (score >= MIN_RELEVANCE && (!automatic || suitable(body))) out.add(new Candidate(c.getString(0), body, c.getInt(2),
                        c.getLong(3), c.getLong(4), c.getString(5), score));
            }
        }
    }

    // A deliberate search can use short keywords even when the personalization
    // classifier would abstain. Keep literal matches first and respect date scope.
    JSONArray search(String query, Recall.Scope window, int limit) throws Exception {
        JSONArray items = store.explicit.list(false, query, window, limit, 0, !window.history);
        if (query.isBlank() || items.length() >= limit) return items;
        float[] vector = Recall.queryVector(store.context, query);
        if (vector == null) return items;
        List<Candidate> candidates = new ArrayList<>();
        collect(candidates, true, Recall.embedder(store.context), model.new Query(vector),
                query, window.from, window.to, false, window.history, null);
        candidates.sort(ORDER);
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (int i = 0; i < items.length(); i++) seen.add(items.getJSONObject(i).getString("id"));
        for (Candidate hit : candidates) {
            if (items.length() >= limit) break;
            if (seen.add(hit.id)) items.put(store.explicit.get(hit.id, false, true));
        }
        return items;
    }

    private JSONObject evidence(Candidate hit) throws Exception {
        JSONObject item = new JSONObject().put("id", hit.id).put("revision", hit.revision)
                .put("kind", hit.saved() ? "explicit" : "chat").put("source", hit.source)
                .put("seenAt", MemoryStore.localTime(hit.created)).put("updatedAt", hit.updated)
                .put("body", hit.body);
        return ScheduleMemory.withSchedule(store,item);
    }

    static List<Candidate> select(List<Candidate> candidates, String board) {
        return select(candidates, board, false);
    }

    static List<Candidate> select(List<Candidate> candidates, String board, boolean directQuestion) {
        candidates = new ArrayList<>(candidates);
        candidates.sort(ORDER);
        List<Candidate> chosen = new ArrayList<>(MAX_ITEMS);
        String existing = Privacy.norm(board);
        int remaining = MAX_CHARS;
        for (Candidate hit : candidates) {
            int size = hit.body.codePointCount(0, hit.body.length());
            if (existing.contains(Privacy.norm(hit.body))) continue;
            Candidate duplicate = null;
            for (Candidate old : chosen) {
                if (Privacy.same(old.body, hit.body)) { duplicate = old; break; }
            }
            if (duplicate != null) {
                // A literal match on an outdated card may outscore a correction.
                if (duplicate.saved() != hit.saved() || duplicate.updated >= hit.updated) continue;
                chosen.remove(duplicate);
                remaining += duplicate.body.codePointCount(0, duplicate.body.length());
            } else if (!chosen.isEmpty()) {
                if (chosen.size() == MAX_ITEMS || hit.score < SECOND_RELEVANCE) continue;
                if (directQuestion && hit.saved() && hit.score < chosen.get(0).score * SECOND_FRACTION) continue;
            }
            if (size > remaining) continue;
            chosen.add(hit);
            remaining -= size;
        }
        return chosen;
    }

    private boolean chatCitationsEnabled() {
        return store.granted("queryEnabled") && store.granted("agentProfile");
    }

    // The tool already read the current row under the MemoryStore lock. Search
    // access alone does not grant permission to expose a chat quote in a reply.
    void markCitationEligibility(JSONObject row) throws Exception {
        boolean saved = "explicit".equals(row.optString("kind")) && row.optBoolean("allowUse")
                && !ScheduleMemory.ended(row);
        boolean chat = ChatTurn.SOURCE.equals(row.optString("source")) && "user".equals(row.optString("speaker"))
                && chatCitationsEnabled() && !"historical".equals(row.optString("validity"));
        row.put("citationEligible", (saved || chat) && row.optInt("revision") > 0
                && !row.optString("id").isEmpty() && !row.optString("body").isBlank());
    }

    private Candidate current(JSONObject ref) throws Exception {
        String id = ref.getString("id");
        boolean saved = id.startsWith("m-");
        if (!saved && (!chatCitationsEnabled() || !store.validity(store.now()).allows(id, false))) return null;
        // Time can invalidate an otherwise unchanged (id, revision, grant).
        String sql = saved
                ? "SELECT body,created,modified,source FROM " + ScheduleMemory.WITH_TIME
                        + " WHERE allowed=1 AND body IS NOT NULL" + ScheduleMemory.CURRENT
                        + store.explicit.verified("id")
                : "SELECT body,first_seen,last_seen,source FROM memories WHERE speaker='user' AND source=?";
        String revision = Integer.toString(ref.getInt("revision"));
        String[] args = saved ? new String[]{Long.toString(store.now()), id, revision}
                : new String[]{ChatTurn.SOURCE, id, revision};
        try (Cursor c = store.getReadableDatabase().rawQuery(sql + " AND id=? AND revision=?", args)) {
            if (!c.moveToFirst()) return null;
            return new Candidate(id, c.getString(0), ref.getInt("revision"), c.getLong(1), c.getLong(2),
                    c.getString(3), 0);
        }
    }

    JSONObject citation(JSONObject input) throws Exception {
        String action = input.getString("action");
        if (action.equals("checkMany")) {
            JSONArray groups = input.getJSONArray("groups"), counts = new JSONArray();
            if (groups.length() > 32) throw new IllegalArgumentException("INVALID_ARGUMENT");
            Map<String, Boolean> visible = new HashMap<>();
            for (int i = 0; i < groups.length(); i++) {
                JSONArray group = groups.optJSONArray(i);
                if (group == null) { counts.put(JSONObject.NULL); continue; }
                if (group.length() > MAX_ITEMS) throw new IllegalArgumentException("INVALID_ARGUMENT");
                int count = 0;
                for (int j = 0; j < group.length(); j++) {
                    JSONObject ref = group.getJSONObject(j);
                    String key = ref.getString("id") + "/" + ref.getInt("revision");
                    if (!visible.containsKey(key)) visible.put(key, current(ref) != null);
                    if (visible.get(key)) count++;
                }
                counts.put(count);
            }
            return new JSONObject().put("counts", counts);
        }
        JSONArray refs = input.getJSONArray("refs");
        if (refs.length() < 1 || refs.length() > MAX_ITEMS) throw new IllegalArgumentException("INVALID_ARGUMENT");
        if (action.equals("read") || action.equals("check")) {
            JSONArray entries = new JSONArray();
            for (int i = 0; i < refs.length(); i++) {
                Candidate hit = current(refs.getJSONObject(i));
                if (hit != null) entries.put((action.equals("read") ? evidence(hit) : new JSONObject()).put("index", i));
            }
            return new JSONObject().put("items", entries);
        }
        int index = input.getInt("index");
        Candidate hit = current(refs.getJSONObject(index));
        if (hit == null) return new JSONObject().put("state", "unavailable");
        JSONObject change = new JSONObject().put("id", hit.id).put("revision", hit.revision);
        switch (action) {
            case "edit" -> {
                String text = input.getString("replacement").strip();
                if (text.isEmpty() || text.length() > ExplicitMemory.MAX_TEXT || ChatTurn.sensitive(text)
                        || store.handoff(text) || text.codePoints().anyMatch(Character::isISOControl))
                    return new JSONObject().put("state", "invalid");
                if (hit.saved()) store.explicit.manage(change.put("action", "edit").put("text", text), false);
                else store.update(hit.id, hit.revision, ChatTurn.TITLE, text);
            }
            case "stop" -> {
                if (!hit.saved()) throw new IllegalArgumentException("INVALID_ARGUMENT");
                store.explicit.manage(change.put("action", "use").put("allowUse", false), false);
            }
            case "forget" -> {
                if (hit.saved()) store.explicit.manage(change.put("action", "forget"), false);
                else store.forget(hit.id);
            }
            default -> throw new IllegalArgumentException("INVALID_ARGUMENT");
        }
        return new JSONObject().put("state", "applied");
    }

    JSONObject context(RecallRequest request) throws Exception {
        long started = SystemClock.elapsedRealtime();
        String prompt = request.text();
        boolean useMemory = !request.skipMemory();
        boolean history = useMemory && store.granted("queryEnabled");
        boolean profile = useMemory && chatCitationsEnabled();
        boolean shared = useMemory && store.explicit.shared();
        JSONObject board = history ? store.agentBoardView() : new JSONObject();
        long now = store.now(), built = profile ? store.profileTime(now) : 0;
        JSONObject card = built > 0 ? store.validity(now).currentProfile(store.profile()) : new JSONObject();
        JSONArray items = new JSONArray(), habits = new JSONArray();
        String state = profile || shared ? "no_match" : "disabled";
        float[] vector = null;
        if ((profile || shared) && !prompt.isBlank() && !ChatTurn.sensitive(prompt)
                && !request.skipPreferences()) {
            Embedder encoder = Recall.embedder(store.context);
            if (encoder == null) state = "unavailable";
            else {
                vector = encoder.encode(prompt);
                RecallModel.Query query = model.new Query(vector);
                SavedQuestion question = shared ? SavedQuestion.from(prompt) : null;
                if (query.personalize || question != null) {
                    List<Candidate> candidates = new ArrayList<>();
                    if (shared) {
                        collect(candidates, true, encoder, query, prompt, 0, now, true, false, question);
                        if (question != null) question.rerank(candidates);
                    }
                    if (profile && query.personalize) {
                        collect(candidates, false, encoder, query, prompt, Math.max(now - RECENT_MS, built + 1), now, true, false, null);
                        JSONArray me = card.optJSONArray("me");
                        for (int i = 0; me != null && i < me.length(); i++) {
                            String fact = me.getJSONObject(i).getString("item");
                            if (!suitable(fact)) continue;
                            float score = query.relevance(Recall.cardVec(encoder, fact));
                            if (score >= MIN_RELEVANCE)
                                candidates.add(new Candidate("", fact, 0, built, built, "profile", score));
                        }
                    }
                    for (Candidate hit : select(candidates, board.optString("text"), question != null)) {
                        if (hit.id.isEmpty()) habits.put(new JSONObject().put("item", hit.body));
                        else items.put(evidence(hit));
                    }
                    if (items.length() + habits.length() > 0) state = "matched";
                }
            }
        }
        long recallMs = SystemClock.elapsedRealtime() - started;
        JSONObject result = new JSONObject().put("state", state).put("items", items)
                .put("revokedAt", store.revokedAt()).put("recallMs", recallMs);
        if (board.optLong("updated") > 0) result.put("board", board);
        if (built > 0) {
            card.put("me", habits);
            String text = Recall.turnProfile(store, card, prompt, built, now, vector);
            if (!text.isBlank()) result.put("profile", new JSONObject().put("updated", built).put("text", text));
        }
        return result;
    }
}
