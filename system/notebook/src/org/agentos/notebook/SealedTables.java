package org.agentos.notebook;

import android.content.ContentValues;
import android.database.Cursor;
import android.database.DatabaseUtils;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteDatabaseCorruptException;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Puts encryption and soft deletion under the SQL the stores already use. The rows live in {@code <name>_sealed}; a view
 * keeps the original name, decrypts what it returns and leaves out deleted rows, and its triggers encrypt every write.
 * No caller can read a deleted row or write plain text by forgetting a step.
 */
public final class SealedTables {
    public static final String SUFFIX = "_sealed";

    /** @param key columns that identify a row; they are part of the associated data and never change */
    public record Table(String name, List<String> key, Set<String> text, Set<String> blobs, boolean deletable) {
        public Table(String name, List<String> key, Set<String> text) { this(name, key, text, Set.of(), false); }
        boolean sealed(String column) { return text.contains(column) || blobs.contains(column); }
    }

    private record Column(String name, String fallback, boolean rowid) {}

    /** Rewrites a value while it moves from the plain library, for example an unkeyed digest. */
    @FunctionalInterface
    public interface Rewrite { Object apply(String table, String column, Object value); }

    @FunctionalInterface
    public interface Step { void run(SQLiteDatabase database) throws IOException; }

    private final String library;
    private final List<Table> tables;
    private final LibraryCipher cipher;

    public SealedTables(String library, LibraryCipher cipher, Table... tables) {
        this.library = library;
        this.cipher = cipher;
        this.tables = List.of(tables);
    }

    public void register(SQLiteDatabase database) { cipher.register(database); }

    private static List<Column> columns(SQLiteDatabase database, String table) {
        List<Column> columns = new ArrayList<>();
        int keys = 0;
        try (Cursor rows = database.rawQuery("PRAGMA table_info(" + table + ")", null)) {
            while (rows.moveToNext()) {
                if (rows.getInt(5) > 0) keys++;
                columns.add(new Column(rows.getString(1), rows.getString(4),
                        rows.getInt(5) > 0 && "INTEGER".equalsIgnoreCase(rows.getString(2))));
            }
        }
        if (keys != 1) columns.replaceAll(column -> new Column(column.name, column.fallback, false));
        return columns;
    }

    private String place(Table table, String column, String row) {
        StringBuilder place = new StringBuilder("'" + library + "|" + table.name + "|" + column + "|'");
        for (String key : table.key) place.append("||").append(row).append(key).append("||':'");
        return place.append("||'|'").toString();
    }

    private String seal(Table table, String column, String row, String value) {
        return table.sealed(column) ? "CASE WHEN " + value + " IS NULL THEN NULL ELSE unhex(library_seal("
                + place(table, column, row) + "||hex(" + value + "))) END" : value;
    }

    /** Converts the plain tables of a new, empty database. */
    public void install(SQLiteDatabase database) {
        // Android defaults to the old rename, which leaves foreign keys and trigger bodies pointing at the view.
        database.execSQL("PRAGMA legacy_alter_table=OFF");
        for (Table table : tables) database.execSQL("ALTER TABLE " + table.name + " RENAME TO " + table.name + SUFFIX);
        for (Table table : tables) {
            String view = table.name, rows = table.name + SUFFIX;
            List<Column> columns = columns(database, rows);
            List<String> selected = new ArrayList<>(List.of("rowid AS rowid")), names = new ArrayList<>(), values = new ArrayList<>();
            if (columns.stream().noneMatch(Column::rowid)) {
                names.add("rowid");
                values.add("NEW.rowid");
            }
            for (Column column : columns) {
                String name = column.name;
                selected.add(table.sealed(name) ? opened(table, name) + " AS " + name : name);
                names.add(name);
                values.add(seal(table, name, "NEW.", column.fallback == null ? "NEW." + name
                        : "coalesce(NEW." + name + "," + column.fallback + ")"));
            }
            database.execSQL("CREATE VIEW " + view + " AS SELECT " + String.join(",", selected) + " FROM " + rows
                    + (table.deletable ? " WHERE deleted_at IS NULL" : ""));
            database.execSQL("CREATE TRIGGER " + view + "_insert INSTEAD OF INSERT ON " + view + " BEGIN INSERT INTO " + rows
                    + "(" + String.join(",", names) + ") VALUES(" + String.join(",", values) + "); END");
            database.execSQL("CREATE TRIGGER " + view + "_delete INSTEAD OF DELETE ON " + view
                    + " BEGIN DELETE FROM " + rows + " WHERE rowid=OLD.rowid; END");
            // One trigger per column: a statement touches only what it names, as it did on the plain table.
            for (Column column : columns) {
                String name = column.name;
                database.execSQL("CREATE TRIGGER " + view + "_set_" + name + " INSTEAD OF UPDATE OF " + name + " ON " + view
                        + " BEGIN " + (table.key.contains(name)
                        ? "SELECT RAISE(ABORT,'SEALED_KEY_IMMUTABLE') WHERE NEW." + name + " IS NOT OLD." + name
                        : "UPDATE " + rows + " SET " + name + "=" + seal(table, name, "OLD.", "NEW." + name)
                                + " WHERE rowid=OLD.rowid") + "; END");
            }
        }
    }

    /** Reads a sealed text column of every stored row, those hidden by a soft deletion included. */
    public Cursor stored(SQLiteDatabase database, String name, String column) {
        Table table = tables.stream().filter(known -> known.name.equals(name)).findFirst().orElseThrow();
        return database.rawQuery("SELECT " + opened(table, column) + " FROM " + name + SUFFIX, null);
    }

    /** Opens every sealed value of every stored row with the given key, without SQL functions or their cache in between. */
    void verifyStored(SQLiteDatabase database, LibraryCipher key) {
        for (Table table : tables) {
            List<String> sealed = new ArrayList<>(table.text);
            sealed.addAll(table.blobs);
            try (Cursor rows = database.rawQuery("SELECT " + String.join(",", table.key) + "," + String.join(",", sealed)
                    + " FROM " + table.name + SUFFIX, null)) {
                while (rows.moveToNext()) {
                    StringBuilder row = new StringBuilder();
                    for (int i = 0; i < table.key.size(); i++) row.append(rows.getString(i)).append(':');
                    for (int i = 0; i < sealed.size(); i++) {
                        int column = table.key.size() + i;
                        if (!rows.isNull(column))
                            key.open(library + "|" + table.name + "|" + sealed.get(i) + "|" + row, rows.getBlob(column));
                    }
                }
            }
        }
    }

    private String opened(Table table, String column) {
        String plain = "unhex(library_open(" + place(table, column, "") + "||hex(" + column + ")))";
        return "CASE WHEN " + column + " IS NULL THEN NULL ELSE "
                + (table.text.contains(column) ? "CAST(" + plain + " AS TEXT)" : plain) + " END";
    }

    /** The version of the library in this file; 0 when there is none: the file is missing, empty, or not a library at all. */
    public static int version(File file) {
        if (!file.isFile()) return 0;
        try (SQLiteDatabase database = SQLiteDatabase.openDatabase(file,
                new SQLiteDatabase.OpenParams.Builder().addOpenFlags(SQLiteDatabase.OPEN_READWRITE)
                        .setErrorHandler(SealedTables::keepDamaged).build())) {
            return database.getVersion();
        } catch (SQLiteDatabaseCorruptException damaged) {
            return 0;
        }
    }

    // The platform default deletes a file it considers corrupt.
    public static void keepDamaged(SQLiteDatabase failed) { android.util.Log.e("SealedLibrary", "Library is damaged"); }

    /**
     * Builds the encrypted library beside the plain one, compares every row, then replaces the plain file in one rename.
     * The file's own version is the persisted stage: below {@code version} the shadow is discarded and built again, at
     * {@code version} the switch has happened. Nothing is ever encrypted in place, so no content trigger fires. A library
     * that does not exist yet starts beside its place too: an interrupted creation must not look like a damaged library.
     */
    public void replace(File file, int version, Step upgradePlain, Step createPlain, Step finish, Step beforeSwitch,
            Rewrite rewrite) throws IOException {
        File shadow = new File(file.getPath() + ".sealing");
        File created = new File(file.getPath() + ".creating"), source = file.exists() ? file : created;
        discard(shadow);
        discard(created);
        Files.createDirectories(file.getParentFile().toPath());
        try (SQLiteDatabase plain = open(source); SQLiteDatabase sealed = open(shadow)) {
            upgradePlain.run(plain);
            register(sealed);
            sealed.beginTransaction();
            try {
                createPlain.run(sealed);
                clearSeeds(sealed);
                install(sealed);
                copy(plain, sealed, rewrite);
                verify(plain, sealed, rewrite);
                finish.run(sealed);
                sealed.setVersion(version);
                sealed.setTransactionSuccessful();
            } finally {
                sealed.endTransaction();
            }
            beforeSwitch.run(sealed);
        }
        for (String suffix : new String[]{"-journal", "-wal"})
            if (new File(source.getPath() + suffix).length() > 0) throw new IOException("LIBRARY_PLAIN_STILL_OPEN");
        try (var flushed = new FileOutputStream(shadow, true)) { flushed.getFD().sync(); }
        discard(created);
        Files.move(shadow.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        Files.deleteIfExists(new File(file.getPath() + "-shm").toPath());
    }

    private static void discard(File database) throws IOException {
        for (String suffix : new String[]{"", "-journal", "-wal", "-shm"})
            Files.deleteIfExists(new File(database.getPath() + suffix).toPath());
    }

    private static SQLiteDatabase open(File file) {
        SQLiteDatabase database = SQLiteDatabase.openDatabase(file, new SQLiteDatabase.OpenParams.Builder()
                .addOpenFlags(SQLiteDatabase.CREATE_IF_NECESSARY).setErrorHandler(SealedTables::keepDamaged)
                .setJournalMode("DELETE").setSynchronousMode("FULL").build());
        return database;
    }

    private static List<String> tables(SQLiteDatabase database) {
        List<String> names = new ArrayList<>();
        try (Cursor rows = database.rawQuery("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'"
                + " AND name<>'android_metadata' ORDER BY rowid", null)) {
            while (rows.moveToNext()) names.add(rows.getString(0));
        }
        return names;
    }

    private static void clearSeeds(SQLiteDatabase sealed) {
        List<String> created = tables(sealed);
        java.util.Collections.reverse(created);
        for (String table : created) sealed.delete(table, null, null);
    }

    private static boolean ownsRowid(SQLiteDatabase plain, String table) {
        return columns(plain, table).stream().anyMatch(Column::rowid);
    }

    private static Object value(Cursor row, int column) {
        return switch (row.getType(column)) {
            case Cursor.FIELD_TYPE_NULL -> null;
            case Cursor.FIELD_TYPE_INTEGER -> row.getLong(column);
            case Cursor.FIELD_TYPE_FLOAT -> row.getDouble(column);
            case Cursor.FIELD_TYPE_BLOB -> row.getBlob(column);
            default -> row.getString(column);
        };
    }

    private static void copy(SQLiteDatabase plain, SQLiteDatabase sealed, Rewrite rewrite) {
        for (String table : tables(plain)) {
            boolean ownsRowid = ownsRowid(plain, table);
            try (Cursor rows = plain.rawQuery("SELECT rowid AS rowid,* FROM " + table + " ORDER BY rowid", null)) {
                while (rows.moveToNext()) {
                    ContentValues values = new ContentValues();
                    for (int i = ownsRowid ? 1 : 0; i < rows.getColumnCount(); i++) {
                        String column = rows.getColumnName(i);
                        Object value = rewrite.apply(table, column, value(rows, i));
                        if (value instanceof byte[] bytes) values.put(column, bytes);
                        else if (value instanceof Long number) values.put(column, number);
                        else if (value instanceof Double number) values.put(column, number);
                        else values.put(column, (String) value);
                    }
                    sealed.insertOrThrow(table, null, values);
                }
            }
        }
        if (DatabaseUtils.longForQuery(plain, "SELECT count(*) FROM sqlite_master WHERE name='sqlite_sequence'", null) == 0) return;
        try (Cursor rows = plain.rawQuery("SELECT name,seq FROM sqlite_sequence", null)) {
            while (rows.moveToNext()) {
                // Only tables behind a view were renamed.
                String table = rows.getString(0);
                Object[] next = {sealedName(sealed, table) ? table + SUFFIX : table, rows.getLong(1)};
                sealed.execSQL("DELETE FROM sqlite_sequence WHERE name=?", new Object[]{next[0]});
                sealed.execSQL("INSERT INTO sqlite_sequence(name,seq) VALUES(?,?)", next);
            }
        }
    }

    private static void verify(SQLiteDatabase plain, SQLiteDatabase sealed, Rewrite rewrite) throws IOException {
        for (String table : tables(plain)) {
            String query = "SELECT rowid AS rowid,* FROM " + table + " ORDER BY rowid";
            try (Cursor before = plain.rawQuery(query, null);
                 Cursor after = sealed.rawQuery("SELECT * FROM (" + (sealedName(sealed, table) ? "SELECT * FROM " + table
                         : "SELECT rowid AS rowid,* FROM " + table) + ") ORDER BY rowid", null)) {
                Map<String, Integer> positions = new HashMap<>();
                for (int i = 0; i < after.getColumnCount(); i++) positions.putIfAbsent(after.getColumnName(i), i);
                if (before.getCount() != after.getCount()) throw new IOException("LIBRARY_COPY_INCOMPLETE");
                while (before.moveToNext() && after.moveToNext()) {
                    for (int i = 0; i < before.getColumnCount(); i++) {
                        String column = before.getColumnName(i);
                        Object expected = rewrite.apply(table, column, value(before, i));
                        Object actual = value(after, positions.get(column));
                        if (expected instanceof byte[] a && actual instanceof byte[] b ? !Arrays.equals(a, b)
                                : !Objects.equals(expected, actual)) throw new IOException("LIBRARY_COPY_MISMATCH");
                    }
                }
            }
        }
        try (Cursor broken = sealed.rawQuery("PRAGMA foreign_key_check", null)) {
            if (broken.moveToFirst()) throw new IOException("LIBRARY_COPY_MISMATCH");
        }
        if (!"ok".equals(DatabaseUtils.stringForQuery(sealed, "PRAGMA integrity_check", null)))
            throw new IOException("LIBRARY_COPY_MISMATCH");
    }

    private static boolean sealedName(SQLiteDatabase database, String table) {
        return DatabaseUtils.longForQuery(database, "SELECT count(*) FROM sqlite_master WHERE type='view' AND name=?",
                new String[]{table}) == 1;
    }
}
