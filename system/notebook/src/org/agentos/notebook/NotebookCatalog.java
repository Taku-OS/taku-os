package org.agentos.notebook;

import android.content.ContentValues;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.util.Log;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;
import org.agentos.ai.NotebookSocialSource;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class NotebookCatalog {
    static final int VERSION = 9;
    private static final int PLAIN_VERSION = 8;
    private static final int FILING_EXAMPLES_PER_LIST = 2;
    private static final List<String> AUTOMATIC_SOURCE_PACKAGES = Arrays.stream(NotebookSocialSource.values())
            .flatMap(source -> source.packages().stream()).sorted().toList();
    private static final List<String> ACCOUNT_SOURCE_PACKAGES = Stream.concat(
            AUTOMATIC_SOURCE_PACKAGES.stream(), Stream.of("com.discord")).toList();
    private static final String PENDING_SOURCE_LOOKUP =
            "source_resolution=? AND source_url IS NULL";
    private static final String ENTRY_COLUMNS = """
            SELECT e.id,e.title,l.name,e.source_package,e.source_label,e.source_url,
                   e.captured_at,e.sha256,e.mime_type,e.size_bytes,e.summary,e.list_id,
                   e.description,e.saved_at,e.title_edited,e.list_edited,
                   e.source_resolution,e.source_attempts,e.source_zone,e.filing_pending,e.source_evidence,e.kind,e.revision,
                   e.original_text,e.facts,e.place_reminder
            FROM entries e JOIN lists l ON l.id=e.list_id
            """;
    private static final String LIST_COLUMNS = """
            SELECT l.id,l.name,l.rule,(SELECT COUNT(*) FROM entries e WHERE e.list_id=l.id AND e.filing_pending=0)
            FROM lists l
            """;

    @FunctionalInterface
    interface Importer {
        void importEntries(NotebookCatalog catalog) throws IOException;
    }

    private final SQLiteDatabase database;
    private final LibraryCipher cipher;

    /** @param cipher null while the catalog is still the plain library being upgraded */
    private NotebookCatalog(SQLiteDatabase database, LibraryCipher cipher) {
        this.database = database;
        this.cipher = cipher;
    }

    private static SealedTables sealed(LibraryCipher cipher) {
        return new SealedTables("catalog", cipher,
                new SealedTables.Table("lists", List.of("id"), Set.of("name", "rule")),
                new SealedTables.Table("entries", List.of("id"), Set.of("title", "source_label", "source_url", "sha256",
                        "summary", "description", "source_evidence", "original_text", "facts"), Set.of(), true));
    }

    /** Old catalogs, and new ones, take the same path: the plain schema history, then one switch to the sealed file. */
    private static void seal(File directory, LibraryCipher cipher, Importer importer, boolean strictImages,
            boolean remindAll) throws IOException {
        sealed(cipher).replace(new File(directory, "catalog.db"), VERSION,
                plain -> new NotebookCatalog(plain, null).initialize(importer),
                created -> {
                    new NotebookCatalog(created, null).initialize(catalog -> { });
                    created.execSQL("ALTER TABLE lists ADD COLUMN position INTEGER NOT NULL DEFAULT 0");
                    created.execSQL("ALTER TABLE entries ADD COLUMN original_text TEXT NOT NULL DEFAULT ''");
                    created.execSQL("ALTER TABLE entries ADD COLUMN facts TEXT NOT NULL DEFAULT '{}'");
                    created.execSQL("ALTER TABLE entries ADD COLUMN deleted_at INTEGER");
                    created.execSQL("ALTER TABLE entries ADD COLUMN place_reminder INTEGER NOT NULL DEFAULT 0");
                    created.execSQL("ALTER TABLE entries ADD COLUMN capture_key TEXT NOT NULL DEFAULT ''");
                    created.execSQL("CREATE UNIQUE INDEX entries_by_capture ON entries(capture_key)"
                            + " WHERE capture_key<>'' AND deleted_at IS NULL");
                    // How often an entry or list was deleted, by keyed fingerprint. It outlives the row, so a restored
                    // entry does not look as if it had never gone, and a purged one not as if the import had lost it.
                    created.execSQL("CREATE TABLE entry_removals(entry TEXT PRIMARY KEY NOT NULL,times INTEGER NOT NULL)");
                    // Ciphertext differs on every write, so the comparison moves to the decrypted view below.
                    created.execSQL("DROP TRIGGER note_revision");
                },
                catalog -> {
                    catalog.execSQL("""
                            CREATE TRIGGER entry_revision INSTEAD OF UPDATE OF title,summary,source_url,description,original_text
                            ON entries WHEN NEW.title IS NOT OLD.title OR NEW.summary IS NOT OLD.summary
                                OR NEW.source_url IS NOT OLD.source_url OR NEW.description IS NOT OLD.description
                                OR NEW.original_text IS NOT OLD.original_text
                            BEGIN UPDATE entries_sealed SET revision=OLD.revision+1 WHERE id=OLD.id; END
                            """);
                    if (remindAll) catalog.execSQL("UPDATE entries_sealed SET place_reminder=1");
                    List<String> order = new ArrayList<>();
                    try (Cursor rows = catalog.rawQuery("SELECT id FROM lists_sealed ORDER BY rowid", null)) {
                        while (rows.moveToNext()) order.add(rows.getString(0));
                    }
                    order.sort(Comparator.comparingInt(NotebookCatalog::defaultListOrder));
                    new NotebookCatalog(catalog, cipher).orderLists(order);
                },
                catalog -> new NotebookCatalog(catalog, cipher).sealOriginals(directory, strictImages),
                (table, column, value) -> table.equals("lists") && column.equals("name_key")
                        ? cipher.blind((String) value) : value);
    }

    static int version(File directory) { return SealedTables.version(new File(directory, "catalog.db")); }

    /** @param imported an unpublished copy of the old app's library, which may date from before it wrote a catalog */
    static NotebookCatalog open(File directory, LibraryCipher cipher, Importer importer, boolean imported,
            boolean remindAll) throws IOException {
        int version = version(directory);
        // A new catalog only ever appears complete, so a file without a version is one that lost its content.
        if (version == 0 && !imported && new File(directory, "catalog.db").exists()) throw new IOException("NOTEBOOK_LIBRARY_DAMAGED");
        if (version < 0 || version > VERSION) throw new IOException("NOTEBOOK_VERSION_UNSUPPORTED");
        if (version < VERSION) seal(directory, cipher, importer, imported, remindAll);
        SQLiteDatabase database = SQLiteDatabase.openDatabase(new File(directory, "catalog.db"),
                new SQLiteDatabase.OpenParams.Builder()
                        .setErrorHandler(failed -> Log.e("NotebookCatalog", "Catalog is corrupt"))
                        .setSynchronousMode("FULL").build());
        try {
            database.setForeignKeyConstraintsEnabled(true);
            sealed(cipher).register(database);
            return new NotebookCatalog(database, cipher);
        } catch (RuntimeException failure) {
            database.close();
            throw failure;
        }
    }

    /** Writes and reads back an encrypted copy of every original. The plain files go only after the catalog has switched. */
    private void sealOriginals(File directory, boolean strict) throws IOException {
        try (Cursor rows = database.rawQuery(
                "SELECT id,size_bytes,sha256 FROM entries WHERE mime_type LIKE 'image/%' OR kind='screenshot'", null)) {
            while (rows.moveToNext()) {
                String id = rows.getString(0);
                long bytes = rows.getLong(1);
                if (!NotebookStore.validId(id)) throw new IOException("NOTEBOOK_INVALID_IMAGE_ID");
                File original = new File(new File(directory, id), NotebookStore.PLAIN_IMAGE);
                byte[] image = original.isFile() && original.length() <= NotebookStore.MAX_IMAGE_BYTES
                        ? java.nio.file.Files.readAllBytes(original.toPath()) : null;
                if (image == null || bytes <= 0 || image.length != bytes
                        || !NotebookStore.digest(image).equals(rows.getString(2))) {
                    // An image already lost on this phone does not take the rest of the library with it.
                    if (!strict) {
                        Log.w("NotebookCatalog", "An original was already missing before encryption");
                        if (image == null) continue;
                    } else {
                        // Only this unpublished copy may be discarded. A retry otherwise
                        // reuses a corrupt file when the repaired source has the same size.
                        if (original.isFile()) java.nio.file.Files.delete(original.toPath());
                        throw new IOException("NOTEBOOK_ORIGINAL_INCOMPLETE");
                    }
                }
                File encrypted = new File(original.getParentFile(), SealedImage.NAME);
                SealedImage.write(cipher, encrypted, id, image);
                if (!java.util.Arrays.equals(image, SealedImage.read(cipher, encrypted, id)))
                    throw new IOException("NOTEBOOK_IMAGE_COPY_MISMATCH");
            }
        }
    }

    private void initialize(Importer importer) throws IOException {
        int version = database.getVersion();
        if (version == PLAIN_VERSION) return;
        if (version < 0 || version > PLAIN_VERSION) throw new IOException("NOTEBOOK_VERSION_UNSUPPORTED");
        database.beginTransaction();
        try {
            if (version == 0) createCatalog();
            if (version < 2) addManualFiling();
            if (version < 3) addSourceLookup();
            if (version < 5) addPendingFiling();
            if (version < 6) {
                database.execSQL("ALTER TABLE entries ADD COLUMN source_evidence TEXT NOT NULL DEFAULT ''");
            }
            if (version < 7) database.execSQL("ALTER TABLE entries ADD COLUMN kind TEXT NOT NULL DEFAULT 'screenshot'");
            if (version < 8) {
                database.execSQL("ALTER TABLE entries ADD COLUMN revision INTEGER NOT NULL DEFAULT 1");
                // Cover edits through the original catalog too. Moving between lists leaves content intact.
                database.execSQL("""
                        CREATE TRIGGER note_revision AFTER UPDATE OF title,summary,source_url,description ON entries
                        WHEN OLD.kind='knowledge' AND (NEW.title IS NOT OLD.title OR NEW.summary IS NOT OLD.summary
                            OR NEW.source_url IS NOT OLD.source_url OR NEW.description IS NOT OLD.description)
                        BEGIN UPDATE entries SET revision=OLD.revision+1 WHERE id=OLD.id; END
                        """);
            }
            if (version == 0) importer.importEntries(this);
            if (version < 4) initializeSourceLookups();
            if (version < 5) migrateDefaultLists();
            database.setVersion(PLAIN_VERSION);
            database.setTransactionSuccessful();
        } finally {
            database.endTransaction();
        }
    }

    private void createCatalog() {
        database.execSQL("""
                CREATE TABLE lists (
                    id TEXT PRIMARY KEY NOT NULL,
                    name TEXT NOT NULL,
                    name_key TEXT NOT NULL UNIQUE,
                    rule TEXT NOT NULL
                )
                """);
        database.execSQL("""
                CREATE TABLE entries (
                    id TEXT PRIMARY KEY NOT NULL,
                    title TEXT NOT NULL,
                    source_package TEXT NOT NULL,
                    source_label TEXT NOT NULL,
                    source_url TEXT,
                    captured_at INTEGER NOT NULL,
                    sha256 TEXT NOT NULL,
                    mime_type TEXT NOT NULL,
                    size_bytes INTEGER NOT NULL,
                    summary TEXT NOT NULL,
                    list_id TEXT NOT NULL REFERENCES lists(id),
                    description TEXT NOT NULL,
                    saved_at INTEGER NOT NULL,
                    title_edited INTEGER NOT NULL DEFAULT 0,
                    list_edited INTEGER NOT NULL DEFAULT 0
                )
                """);
        database.execSQL("CREATE INDEX entries_by_list ON entries(list_id)");
        for (var list : NotebookStore.DEFAULT_LISTS) {
            if (list.legacyName() != null) insertList(list.id(), list.legacyName(), "");
        }
    }

    private void addPendingFiling() {
        database.execSQL("ALTER TABLE entries ADD COLUMN filing_pending INTEGER NOT NULL DEFAULT 0");
        database.execSQL("""
                CREATE INDEX entries_pending_filing ON entries(saved_at,id)
                WHERE filing_pending=1
                """);
    }

    private void migrateDefaultLists() {
        for (var defaults : NotebookStore.DEFAULT_LISTS) {
            NotebookStore.SavedList existing = getList(defaults.id());
            NotebookStore.SavedList sameName = listNamed(defaults.name());
            if (existing == null) {
                if (sameName == null) insertList(defaults.id(), defaults.name(), defaults.rule());
            } else if (existing.name.equals(defaults.legacyName())
                    && (sameName == null || sameName.id.equals(existing.id))) {
                String rule = existing.rule.isEmpty() ? defaults.rule() : existing.rule;
                updateList(existing.id, defaults.name(), rule);
            }
        }
    }

    private void addManualFiling() {
        database.execSQL("ALTER TABLE entries ADD COLUMN filed_at INTEGER NOT NULL DEFAULT 0");
        database.execSQL("UPDATE entries SET filed_at=saved_at WHERE list_edited=1");
        database.execSQL("""
                CREATE INDEX entries_by_manual_filing ON entries(list_id,filed_at DESC)
                WHERE list_edited=1
                """);
    }

    private void addSourceLookup() {
        database.execSQL("ALTER TABLE entries ADD COLUMN source_resolution TEXT NOT NULL DEFAULT ''");
        database.execSQL("ALTER TABLE entries ADD COLUMN source_attempts INTEGER NOT NULL DEFAULT 0");
        database.execSQL("ALTER TABLE entries ADD COLUMN source_zone TEXT NOT NULL DEFAULT ''");
        database.execSQL("""
                CREATE INDEX entries_by_source_lookup
                ON entries(source_package,source_resolution,source_attempts,saved_at,id)
                WHERE source_url IS NULL
                """);
    }

    private void initializeSourceLookups() {
        List<String> args = new ArrayList<>();
        args.add(NotebookStore.SOURCE_PENDING);
        args.add(ZoneId.systemDefault().getId());
        args.addAll(AUTOMATIC_SOURCE_PACKAGES);
        database.execSQL("""
                UPDATE entries SET source_url=NULL, source_resolution=?,
                    source_zone=CASE WHEN source_zone='' THEN ? ELSE source_zone END
                WHERE source_resolution='' AND source_attempts=0
                    AND (source_url IS NULL OR trim(source_url, char(9,10,11,12,13,32))='')
                    AND
                """ + idsClause("source_package", AUTOMATIC_SOURCE_PACKAGES), args.toArray());
    }

    void close() {
        database.close();
    }

    NotebookStore.Entry getEntry(String id) {
        try (Cursor row = database.rawQuery(ENTRY_COLUMNS + "WHERE e.id=?", new String[]{id})) {
            return row.moveToFirst() ? readEntry(row) : null;
        }
    }

    java.util.Map<String,NotebookStore.NoteState> noteStates(List<String> ids) {
        var revisions = new HashMap<String,Integer>();
        for (int i=0; i<ids.size(); i+=500) {
            List<String> batch = ids.subList(i,Math.min(ids.size(),i+500));
            try (Cursor rows=database.rawQuery("SELECT id,revision FROM entries WHERE "
                    + idsClause("id",batch),batch.toArray(new String[0]))) {
                while (rows.moveToNext()) revisions.put(rows.getString(0),rows.getInt(1));
            }
        }
        var result = new HashMap<String,NotebookStore.NoteState>();
        for (String id : ids) result.put(id,new NotebookStore.NoteState(
                revisions.containsKey(id),revisions.getOrDefault(id,0),removals(id,cipher)));
        return result;
    }

    List<NotebookStore.Entry> getEntries(List<String> ids) {
        try (Cursor rows = database.rawQuery(ENTRY_COLUMNS + "WHERE " + idsClause("e.id", ids),
                ids.toArray(new String[0]))) {
            var byId = new HashMap<String, NotebookStore.Entry>();
            while (rows.moveToNext()) {
                NotebookStore.Entry entry = readEntry(rows);
                byId.put(entry.id, entry);
            }
            List<NotebookStore.Entry> ordered = new ArrayList<>(ids.size());
            for (String id : ids) {
                NotebookStore.Entry entry = byId.get(id);
                if (entry != null) ordered.add(entry);
            }
            return ordered;
        }
    }

    List<NotebookStore.Entry> entries(String listId, Long from, Long to, String order, int limit,
            int offset, Predicate<NotebookStore.Entry> matches) {
        StringBuilder sql = new StringBuilder(ENTRY_COLUMNS).append("WHERE 1");
        List<String> args = new ArrayList<>();
        if (listId != null) {
            sql.append(" AND e.list_id=? AND e.filing_pending=0");
            args.add(listId);
        }
        if (from != null) {
            sql.append(" AND e.saved_at>=?");
            args.add(from.toString());
        }
        if (to != null) {
            sql.append(" AND e.saved_at<?");
            args.add(to.toString());
        }
        sql.append(" ORDER BY ").append(order).append(",e.id");
        if (matches == null) {
            sql.append(" LIMIT ? OFFSET ?");
            args.add(Integer.toString(limit));
            args.add(Integer.toString(offset));
        }
        try (Cursor rows = database.rawQuery(sql.toString(), args.toArray(new String[0]))) {
            List<NotebookStore.Entry> entries = new ArrayList<>();
            int matchingRows = 0;
            while (entries.size() < limit && rows.moveToNext()) {
                NotebookStore.Entry entry = readEntry(rows);
                if (matches == null || (matches.test(entry) && matchingRows++ >= offset)) {
                    entries.add(entry);
                }
            }
            return entries;
        }
    }

    List<NotebookStore.Entry> pendingAnalysisEntries(int limit) {
        String accounts = idsClause("e.source_package", ACCOUNT_SOURCE_PACKAGES);
        try (Cursor rows = database.rawQuery(ENTRY_COLUMNS
                + "WHERE e.filing_pending=1 OR e.summary='' OR e.source_url IS NOT NULL OR "
                + accounts + " ORDER BY e.filing_pending DESC,(e.summary='') DESC,e.saved_at DESC,e.id",
                ACCOUNT_SOURCE_PACKAGES.toArray(new String[0]))) {
            List<NotebookStore.Entry> entries = new ArrayList<>();
            while (entries.size() < limit && rows.moveToNext()) {
                var entry = readEntry(rows);
                if (entry.hasImage() && (entry.filingPending || entry.summary.isEmpty() || entry.needsSourceEvidence())) entries.add(entry);
            }
            return entries;
        }
    }

    private static NotebookStore.Entry readEntry(Cursor row) {
        return new NotebookStore.Entry(row.getString(0), row.getString(1), row.getString(2),
                row.getString(3), row.getString(4), row.getString(5), row.getLong(6),
                row.getString(7), row.getString(8), row.getLong(9), row.getString(10),
                row.getString(11), row.getString(12), row.getLong(13),
                row.getInt(14) != 0, row.getInt(15) != 0,
                row.getString(16), row.getInt(17), row.getString(18), row.getInt(19) != 0, row.getString(20), row.getString(21), row.getInt(22),
                row.getString(23), row.getString(24), row.getInt(25) != 0);
    }

    void insertEntry(NotebookStore.Entry entry) { insertEntry(entry, ""); }

    /** @param captureKey what makes this the same item when it is found again; empty for what the user saves here */
    void insertEntry(NotebookStore.Entry entry, String captureKey) {
        ContentValues values = new ContentValues();
        values.put("id", entry.id);
        values.put("kind", entry.kind);
        values.put("title", entry.title);
        values.put("source_package", entry.sourcePackage);
        values.put("source_label", entry.sourceLabel);
        values.put("source_url", entry.sourceUrl);
        values.put("captured_at", entry.capturedAt);
        values.put("sha256", entry.sha256);
        values.put("mime_type", entry.mimeType);
        values.put("size_bytes", entry.sizeBytes);
        values.put("summary", entry.summary);
        values.put("list_id", entry.listId);
        values.put("description", entry.description);
        values.put("saved_at", entry.savedAt);
        values.put("title_edited", entry.titleEdited);
        values.put("list_edited", entry.listEdited);
        if (entry.listEdited) values.put("filed_at", entry.savedAt);
        values.put("source_resolution", entry.sourceResolution);
        values.put("source_attempts", entry.sourceAttempts);
        values.put("source_zone", entry.sourceZone);
        values.put("filing_pending", entry.filingPending);
        values.put("source_evidence", entry.sourceEvidence);
        if (cipher != null) {
            values.put("place_reminder", entry.placeReminder);
            values.put("capture_key", captureKey);
        }
        database.insertOrThrow("entries", null, values);
    }

    boolean captured(String captureKey) {
        return android.database.DatabaseUtils.queryNumEntries(database, "entries", "capture_key=?", new String[]{captureKey}) > 0;
    }

    /** For an item without a lasting identity: the key of this one save, so a later item that looks the same is kept too. */
    static String momentKey(String item, long savedAt) { return item + "@" + savedAt; }

    boolean capturedBetween(String item, long from, long to) {
        return android.database.DatabaseUtils.queryNumEntries(database, "entries", "saved_at BETWEEN ? AND ? AND capture_key LIKE ?",
                new String[]{Long.toString(from), Long.toString(to), item + "@%"}) > 0;
    }

    int found(java.util.Collection<String> packages, long from) {
        List<String> args = new ArrayList<>(List.of(NotebookStore.FOUND, Long.toString(from)));
        args.addAll(packages);
        return (int) android.database.DatabaseUtils.queryNumEntries(database, "entries", "kind=? AND saved_at>=? AND "
                + idsClause("source_package", List.copyOf(packages)), args.toArray(new String[0]));
    }

    NotebookStore.Entry nextSourceLookup() {
        List<String> args = new ArrayList<>();
        args.add(NotebookStore.SOURCE_PENDING);
        args.addAll(AUTOMATIC_SOURCE_PACKAGES);
        try (Cursor row = database.rawQuery(ENTRY_COLUMNS + "WHERE " + PENDING_SOURCE_LOOKUP
                + " AND (e.source_evidence<>'' OR e.summary<>'') AND " + idsClause("source_package", AUTOMATIC_SOURCE_PACKAGES)
                + " ORDER BY e.source_attempts,e.saved_at DESC,e.id LIMIT 1",
                args.toArray(new String[0]))) {
            return row.moveToFirst() ? readEntry(row) : null;
        }
    }

    boolean updateSourceLookup(NotebookStore.Entry lookup, ContentValues values) {
        // A view reports no changed rows. Callers hold the store lock, so the match cannot move before the update.
        String unchanged = PENDING_SOURCE_LOOKUP + " AND source_package=? AND id=? AND saved_at=? AND source_attempts=?";
        String[] args = {NotebookStore.SOURCE_PENDING, lookup.sourcePackage, lookup.id,
                Long.toString(lookup.savedAt), Integer.toString(lookup.sourceAttempts)};
        if (android.database.DatabaseUtils.queryNumEntries(database, "entries", unchanged, args) != 1) return false;
        database.update("entries", values, unchanged, args);
        return true;
    }

    void updateEntries(List<String> ids, ContentValues values) {
        database.update("entries", values, idsClause("id", ids), ids.toArray(new String[0]));
    }

    // Deleted rows are invisible through the view. The methods down to purge are the only ones that look past it.
    void markDeleted(List<String> ids, long at) {
        database.beginTransaction();
        try {
            for (String id : ids) {
                database.execSQL("UPDATE entries_sealed SET deleted_at=? WHERE id=?", new Object[]{at, id});
                recordRemoval(id);
            }
            database.setTransactionSuccessful();
        } finally {
            database.endTransaction();
        }
    }

    private void recordRemoval(String id) {
        database.execSQL("INSERT INTO entry_removals(entry,times) VALUES(?,1)"
                + " ON CONFLICT(entry) DO UPDATE SET times=times+1", new Object[]{cipher.blind(id)});
    }

    /** Deletions so far. Restoring or purging the entry does not lower it. */
    int removals(String id, LibraryCipher key) {
        return (int) android.database.DatabaseUtils.longForQuery(database,
                "SELECT coalesce(max(times),0) FROM entry_removals WHERE entry=?", new String[]{key.blind(id)});
    }

    /** All or nothing, and only what was deleted after the cutoff. An entry saved again under the same capture key keeps its place. */
    void restore(List<String> ids, long deletedAfter) throws IOException {
        database.beginTransaction();
        try {
            for (String id : ids) {
                if (android.database.DatabaseUtils.longForQuery(database,
                        "SELECT count(*) FROM entries_sealed WHERE id=? AND deleted_at>?",
                        new String[]{id, Long.toString(deletedAfter)}) != 1) throw new IOException("ENTRY_NOT_RESTORABLE");
                database.execSQL("UPDATE entries_sealed SET deleted_at=NULL WHERE id=?", new Object[]{id});
            }
            database.setTransactionSuccessful();
        } catch (android.database.sqlite.SQLiteConstraintException savedAgain) {
            throw new IOException("ENTRY_ALREADY_SAVED", savedAgain);
        } finally {
            database.endTransaction();
        }
    }

    boolean deleted(String id) {
        return android.database.DatabaseUtils.longForQuery(database,
                "SELECT count(*) FROM entries_sealed WHERE id=? AND deleted_at IS NOT NULL", new String[]{id}) == 1;
    }

    boolean stored(String id) {
        return android.database.DatabaseUtils.longForQuery(database,
                "SELECT count(*) FROM entries_sealed WHERE id=?", new String[]{id}) == 1;
    }

    boolean live(String id) { return stored(id) && !deleted(id); }

    /**
     * The library holds everything the manifest of the old one lists, and all of it can be read with the key on disk:
     * every sealed column, and every image with its size and digest, deleted entries still in their undo period included.
     * What the user has deleted here since the move is accounted for by the deletion record.
     */
    void requireAll(File directory, LibraryCipher key, JSONArray entries, JSONArray lists) throws IOException, JSONException {
        sealed(cipher).verifyStored(database, key);
        var digests = new HashMap<String, String>();
        try (Cursor rows = database.rawQuery(
                "SELECT id,sha256,size_bytes,mime_type LIKE 'image/%' OR kind='screenshot' FROM entries_sealed", null)) {
            while (rows.moveToNext()) {
                String id = rows.getString(0);
                String sha256 = new String(key.open("catalog|entries|sha256|" + id + ":", rows.getBlob(1)), StandardCharsets.UTF_8);
                digests.put(id, sha256);
                if (rows.getInt(3) == 0) continue;
                File image = new File(new File(directory, id), SealedImage.NAME);
                if (!image.isFile()) throw new IOException("NOTEBOOK_ORIGINAL_INCOMPLETE");
                byte[] plain = SealedImage.read(key, image, id);
                if (plain.length != rows.getLong(2) || !NotebookStore.digest(plain).equals(sha256))
                    throw new IOException("NOTEBOOK_ORIGINAL_INCOMPLETE");
            }
        }
        for (int i = 0; i < entries.length(); i++) {
            JSONObject old = entries.getJSONObject(i);
            if (!old.getString("sha256").equals(digests.get(old.getString("id"))) && removals(old.getString("id"), key) == 0)
                throw new IOException("NOTEBOOK_ENTRY_NOT_TRANSFERRED");
        }
        for (int i = 0; i < lists.length(); i++) {
            String id = lists.getString(i);
            if (android.database.DatabaseUtils.longForQuery(database, "SELECT count(*) FROM lists_sealed WHERE id=?",
                    new String[]{id}) == 0 && removals(id, key) == 0) throw new IOException("NOTEBOOK_LIST_NOT_TRANSFERRED");
        }
    }

    List<String> purge(long deletedBefore) {
        List<String> ids = new ArrayList<>();
        String[] args = {Long.toString(deletedBefore)};
        try (Cursor rows = database.rawQuery("SELECT id FROM entries_sealed WHERE deleted_at<=?", args)) {
            while (rows.moveToNext()) ids.add(rows.getString(0));
        }
        database.delete("entries_sealed", "deleted_at<=?", args);
        return ids;
    }

    /** Hands a list's entries, deleted ones included, back to the inbox for filing and removes the list. */
    void removeList(String id) {
        database.beginTransaction();
        try {
            database.execSQL("UPDATE entries_sealed SET list_id=?,list_edited=0,filed_at=0 WHERE list_id=?",
                    new Object[]{NotebookStore.INBOX_ID, id});
            database.delete("lists", "id=?", new String[]{id});
            recordRemoval(id);
            database.setTransactionSuccessful();
        } finally {
            database.endTransaction();
        }
    }

    void orderLists(List<String> ids) {
        database.beginTransaction();
        try {
            for (int i = 0; i < ids.size(); i++)
                database.execSQL("UPDATE lists SET position=? WHERE id=?", new Object[]{i, ids.get(i)});
            database.setTransactionSuccessful();
        } finally {
            database.endTransaction();
        }
    }

    /** Offers images still in the inbox to automatic filing again. Anything the user placed there by hand stays. */
    boolean reviewInbox() {
        String waiting = "list_id='inbox' AND list_edited=0 AND filing_pending=0 AND mime_type LIKE 'image/%'";
        if (android.database.DatabaseUtils.queryNumEntries(database, "entries", waiting) == 0) return false;
        database.execSQL("UPDATE entries SET filing_pending=1 WHERE " + waiting);
        return true;
    }

    private static String idsClause(String column, List<String> ids) {
        return column + " IN (" + String.join(",", Collections.nCopies(ids.size(), "?")) + ")";
    }

    List<NotebookStore.SavedList> lists() {
        try (Cursor rows = database.rawQuery(LIST_COLUMNS + "ORDER BY l.position,l.rowid", null)) {
            List<NotebookStore.SavedList> lists = new ArrayList<>();
            while (rows.moveToNext()) lists.add(readList(rows));
            return lists;
        }
    }

    private static int defaultListOrder(String id) {
        List<NotebookStore.DefaultList> defaults = NotebookStore.DEFAULT_LISTS;
        for (int index = 0; index < defaults.size(); index++) {
            if (defaults.get(index).id().equals(id)) return index;
        }
        return defaults.size();
    }

    List<NotebookStore.FilingExample> filingExamples(String listId, String excludedEntryId) {
        List<NotebookStore.FilingExample> examples = new ArrayList<>(FILING_EXAMPLES_PER_LIST);
        try (Cursor rows = database.rawQuery("""
                SELECT title,summary FROM entries
                WHERE list_id=? AND list_edited=1 AND id<>?
                ORDER BY filed_at DESC,rowid DESC
                """, new String[]{listId, excludedEntryId})) {
            while (examples.size() < FILING_EXAMPLES_PER_LIST && rows.moveToNext()) {
                var example = new NotebookStore.FilingExample(rows.getString(0), rows.getString(1));
                if (example.summary().isEmpty()
                        && (example.title().isEmpty() || "Screenshot".equalsIgnoreCase(example.title()))) {
                    continue;
                }
                examples.add(example);
            }
        }
        return List.copyOf(examples);
    }

    NotebookStore.SavedList getList(String id) {
        return findList("id", id);
    }

    NotebookStore.SavedList listNamed(String name) {
        return findList("name_key", nameKey(name));
    }

    private NotebookStore.SavedList findList(String column, String value) {
        try (Cursor row = database.rawQuery(LIST_COLUMNS + "WHERE l." + column + "=?",
                new String[]{value})) {
            return row.moveToFirst() ? readList(row) : null;
        }
    }

    private static NotebookStore.SavedList readList(Cursor row) {
        return new NotebookStore.SavedList(row.getString(0), row.getString(1), row.getString(2),
                row.getInt(3));
    }

    void insertList(String id, String name, String rule) {
        ContentValues values = listValues(name, rule);
        values.put("id", id);
        if (cipher != null) values.put("position", android.database.DatabaseUtils.longForQuery(database,
                "SELECT coalesce(max(position),-1)+1 FROM lists", null));
        database.insertOrThrow("lists", null, values);
    }

    void updateList(String id, String name, String rule) {
        database.update("lists", listValues(name, rule), "id=?", new String[]{id});
    }

    private String nameKey(String name) {
        String key = name.toLowerCase(Locale.ROOT);
        return cipher == null ? key : cipher.blind(key);
    }

    private ContentValues listValues(String name, String rule) {
        ContentValues values = new ContentValues();
        values.put("name", name);
        values.put("name_key", nameKey(name));
        values.put("rule", rule);
        return values;
    }
}
