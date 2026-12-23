package org.agentos.lab;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Keeps saved conversations on the model provider the broker asks for. Codex refuses to resume a thread
 * saved on another one, and Magpie moves idle threads from "magpie" to "openai" whenever it syncs, unless
 * a profile in Codex's config.toml names magpie. Runs before Codex starts, so nothing else writes these files.
 */
final class CodexThreadProviders {
    static final File HOME = new File("/data/local/agentos/home/.codex");
    /** Never selected; Magpie only looks for it. */
    static final String PROFILE = "[profiles.taku-magpie]\nmodel_provider = \"magpie\"\n";
    private static final int MAX_HEAD = 4 * 1024 * 1024;

    /** The threads table of Codex's state database. */
    interface Rows extends AutoCloseable {
        /** Rollout path by thread id. */
        Map<String, String> on(String provider) throws Exception;
        void move(String id, String provider) throws Exception;
        @Override void close();
    }

    /** Without its own table Magpie would write one here, with its gateway token in it. This one holds no secret. */
    static String table(String base) {
        return "[model_providers.magpie]\nname = \"Magpie · Local\"\nbase_url = \"" + base + "\"\nwire_api = \"responses\"\n"
                + "env_key = \"TAKU_MAGPIE_WORKER_TOKEN\"\nrequires_openai_auth = false\nsupports_websockets = false\n";
    }

    /** A failure costs old conversations at most; new ones must still work, so it never stops Codex from starting. */
    static void prepare(boolean magpie, String base) {
        try {
            if (magpie) keepFromMagpie(HOME, base);
            File state = new File(HOME, "state_5.sqlite");
            if (!state.isFile()) return;
            try (Rows rows = new Database(state)) {
                int moved = relabel(HOME, rows, magpie ? "openai" : "magpie", magpie ? "magpie" : "openai");
                if (moved > 0) System.err.println("codex: " + moved + " saved conversations moved back to the current provider");
            }
        } catch (Exception | LinkageError unavailable) {
            System.err.println("codex: saved conversations were not checked: " + unavailable.getClass().getSimpleName());
        }
    }

    static void keepFromMagpie(File home, String base) throws IOException {
        Path config = new File(home, "config.toml").toPath();
        String text = Files.exists(config) ? new String(Files.readAllBytes(config), StandardCharsets.UTF_8) : "";
        // Written as dotted or inline keys, a table of ours beside them could make the file invalid.
        if (Pattern.compile("(?m)^\\s*(profiles|model_providers)\\s*[.=]").matcher(text).find()) return;
        StringBuilder next = new StringBuilder(text);
        if (!has(text, "profiles.taku-magpie")) append(next, PROFILE);
        if (!has(text, "model_providers.magpie")) append(next, table(base));
        if (next.length() == text.length()) return;
        Path temporary = new File(home, "config.toml.taku").toPath();
        Files.deleteIfExists(temporary);
        Files.createFile(temporary, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Files.write(temporary, next.toString().getBytes(StandardCharsets.UTF_8));
        Files.move(temporary, config, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    private static boolean has(String text, String table) {
        return Pattern.compile("(?m)^\\s*\\[\\s*" + Pattern.quote(table) + "\\s*]").matcher(text).find();
    }

    private static void append(StringBuilder text, String table) {
        if (text.length() > 0) text.append(text.charAt(text.length() - 1) == '\n' ? "\n" : "\n\n");
        text.append(table);
    }

    /** The file first, then its row: a row still on the old provider is what brings an interrupted move back here. */
    static int relabel(File home, Rows rows, String from, String to) throws Exception {
        int moved = 0;
        for (Map.Entry<String, String> thread : rows.on(from).entrySet()) {
            try {
                if (!patch(home, new File(thread.getValue()).toPath(), from, to)) continue;
            } catch (IOException unreadable) {
                continue;
            }
            rows.move(thread.getKey(), to);
            moved++;
        }
        return moved;
    }

    /** Writes the provider over in the session's first line, both names being equally long. True when the file agrees. */
    private static boolean patch(File home, Path file, String from, String to) throws IOException {
        if (from.length() != to.length()) throw new IllegalArgumentException();
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                || !file.toRealPath().startsWith(home.toPath().toRealPath())) return false;
        FileTime time = Files.getLastModifiedTime(file);
        try (RandomAccessFile session = new RandomAccessFile(file.toFile(), "rw")) {
            byte[] head = new byte[(int) Math.min(MAX_HEAD, session.length())];
            session.readFully(head);
            // One character per byte, so an index in the text is an offset in the file.
            String line = new String(head, StandardCharsets.ISO_8859_1);
            int end = line.indexOf('\n');
            if (end >= 0) line = line.substring(0, end);
            String key = "\"model_provider\":\"";
            int at = line.indexOf(key);
            if (at < 0 || line.indexOf(key, at + 1) >= 0) return false;
            at += key.length();
            if (line.startsWith(to + "\"", at)) return true;
            if (!line.startsWith(from + "\"", at)) return false;
            session.seek(at);
            session.write(to.getBytes(StandardCharsets.US_ASCII));
        }
        Files.setLastModifiedTime(file, time);
        return true;
    }

    private static final class Database implements Rows {
        private final SQLiteDatabase database;

        Database(File file) {
            // Codex keeps it in WAL mode; without collators Android adds no table of its own.
            database = SQLiteDatabase.openDatabase(file, new SQLiteDatabase.OpenParams.Builder()
                    .setOpenFlags(SQLiteDatabase.OPEN_READWRITE | SQLiteDatabase.NO_LOCALIZED_COLLATORS)
                    .setJournalMode("WAL").build());
        }

        @Override public Map<String, String> on(String provider) {
            Map<String, String> found = new LinkedHashMap<>();
            try (Cursor rows = database.rawQuery("SELECT id, rollout_path FROM threads WHERE model_provider = ?", new String[]{provider})) {
                while (rows.moveToNext()) found.put(rows.getString(0), rows.getString(1));
            }
            return found;
        }

        @Override public void move(String id, String provider) {
            database.execSQL("UPDATE threads SET model_provider = ? WHERE id = ?", new Object[]{provider, id});
        }

        @Override public void close() { database.close(); }
    }
}
