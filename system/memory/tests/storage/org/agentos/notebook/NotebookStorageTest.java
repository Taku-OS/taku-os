package org.agentos.notebook;

import static org.junit.Assert.*;

import android.app.KeyguardManager;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.os.Bundle;
import android.security.keystore.KeyProperties;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;

@RunWith(RobolectricTestRunner.class)
public final class NotebookStorageTest {
    private static final String IMAGE = "a".repeat(64), NOTE = "b".repeat(64);
    private final Context context = RuntimeEnvironment.getApplication();
    private final File directory = new File(context.getNoBackupFilesDir(), "notebook");
    private final byte[] picture = new byte[200_000];

    @Before public void newPhone() throws Exception {
        HostKeystore.reset();
        directory.mkdirs();
        new java.util.Random(7).nextBytes(picture);
    }

    private void lock(boolean locked) {
        Shadows.shadowOf(context.getSystemService(KeyguardManager.class)).setKeyguardLocked(locked);
        if (locked) LibraryCipher.get(context).clear();
    }

    /** The catalog exactly as version 8 wrote it, with one screenshot, one note and a user list. */
    private void plainLibrary() throws Exception {
        try (SQLiteDatabase db = SQLiteDatabase.openOrCreateDatabase(new File(directory, "catalog.db"), null)) {
            db.execSQL("CREATE TABLE lists (id TEXT PRIMARY KEY NOT NULL,name TEXT NOT NULL,name_key TEXT NOT NULL UNIQUE,rule TEXT NOT NULL)");
            db.execSQL("CREATE TABLE entries (id TEXT PRIMARY KEY NOT NULL,title TEXT NOT NULL,source_package TEXT NOT NULL,source_label TEXT NOT NULL,"
                    + "source_url TEXT,captured_at INTEGER NOT NULL,sha256 TEXT NOT NULL,mime_type TEXT NOT NULL,size_bytes INTEGER NOT NULL,summary TEXT NOT NULL,"
                    + "list_id TEXT NOT NULL REFERENCES lists(id),description TEXT NOT NULL,saved_at INTEGER NOT NULL,title_edited INTEGER NOT NULL DEFAULT 0,"
                    + "list_edited INTEGER NOT NULL DEFAULT 0,filed_at INTEGER NOT NULL DEFAULT 0,source_resolution TEXT NOT NULL DEFAULT '',"
                    + "source_attempts INTEGER NOT NULL DEFAULT 0,source_zone TEXT NOT NULL DEFAULT '',filing_pending INTEGER NOT NULL DEFAULT 0,"
                    + "source_evidence TEXT NOT NULL DEFAULT '',kind TEXT NOT NULL DEFAULT 'screenshot',revision INTEGER NOT NULL DEFAULT 1)");
            db.execSQL("INSERT INTO lists VALUES('mine','家庭资料','家庭资料','只收家里的事'),('restaurants','Restaurant','restaurant','r'),('inbox','Temporary','temporary','t')");
            db.execSQL("INSERT INTO entries(id,title,source_package,source_label,captured_at,sha256,mime_type,size_bytes,summary,list_id,description,saved_at,revision)"
                    + " VALUES(?,'绝密旅行计划😀','p','小红书',5,?,'image/png',?,'海边的房间','mine','备注正文',5,3)",
                    new Object[]{IMAGE, NotebookStore.digest(picture), picture.length});
            db.execSQL("INSERT INTO entries(id,title,source_package,source_label,captured_at,sha256,mime_type,size_bytes,summary,list_id,description,saved_at,kind)"
                    + " VALUES(?,'笔记','','Note',6,'','text/plain',0,'安静的酒店','inbox','',6,'knowledge')", new Object[]{NOTE});
            db.setVersion(8);
        }
        new File(directory, IMAGE).mkdirs();
        Files.write(new File(directory, IMAGE + "/original").toPath(), picture);
    }

    private static boolean contains(File root, String text) throws Exception {
        byte[] wanted = text.getBytes(StandardCharsets.UTF_8);
        try (var files = Files.walk(root.toPath())) {
            for (var file : files.filter(Files::isRegularFile).toList())
                if (new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1)
                        .contains(new String(wanted, StandardCharsets.ISO_8859_1))) return true;
        }
        return false;
    }

    private JSONObject call(String method, JSONObject input) throws Exception {
        Bundle answer = Robolectric.buildContentProvider(NotebookProvider.class).create().get().call(method, input.toString(), null);
        return new JSONObject(answer.getString("result"));
    }

    @Test public void plainLibraryIsReplacedByAnEncryptedOne() throws Exception {
        plainLibrary();
        assertTrue(contains(directory, "绝密旅行计划"));
        NotebookStore store = new NotebookStore(context);
        NotebookStore.Entry entry = store.get(IMAGE);
        assertEquals("绝密旅行计划😀", entry.title);
        assertEquals("备注正文", entry.description);
        assertEquals(3, entry.revision);
        assertArrayEquals(picture, store.readImage(IMAGE));
        for (String secret : List.of("绝密旅行计划", "海边的房间", "备注正文", "安静的酒店", "家庭资料", "只收家里的事", "小红书"))
            assertFalse(secret, contains(directory, secret));
        assertFalse(new File(directory, IMAGE + "/original").exists());
        assertFalse(new File(directory, "catalog.db.sealing").exists());
        // Defaults first, then the user's own list: the order the old version showed.
        assertEquals(List.of("inbox", "restaurants", "mine"), store.listLists().stream().map(list -> list.id).toList());
        assertEquals("mine", store.queryEntries("旅行", null, null, null, null, "newest", 10, 0).get(0).listId);
        assertThrows(IllegalArgumentException.class, () -> store.createList("家庭资料", ""));
    }

    @Test public void interruptedSwitchStartsOverAndAFailedOneKeepsThePlainLibrary() throws Exception {
        plainLibrary();
        Files.write(new File(directory, "catalog.db.sealing").toPath(), new byte[]{1, 2, 3});
        HostKeystore.level = KeyProperties.SECURITY_LEVEL_SOFTWARE;
        assertThrows(Exception.class, () -> new NotebookStore(context).list());
        assertEquals(8, SealedTables.version(new File(directory, "catalog.db")));
        assertTrue(new File(directory, IMAGE + "/original").isFile());
        HostKeystore.level = KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT;
        assertEquals(2, new NotebookStore(context).list().size());
        assertEquals(NotebookCatalog.VERSION, SealedTables.version(new File(directory, "catalog.db")));
    }

    @Test public void newerCatalogIsNotOpened() throws Exception {
        plainLibrary();
        try (SQLiteDatabase db = SQLiteDatabase.openOrCreateDatabase(new File(directory, "catalog.db"), null)) { db.setVersion(10); }
        assertEquals("NOTEBOOK_VERSION_UNSUPPORTED",
                assertThrows(java.io.IOException.class, () -> new NotebookStore(context).list()).getMessage());
    }

    @Test public void onlyHardwareKeysMayProtectContent() throws Exception {
        for (int level : new int[]{KeyProperties.SECURITY_LEVEL_SOFTWARE, KeyProperties.SECURITY_LEVEL_UNKNOWN,
                KeyProperties.SECURITY_LEVEL_UNKNOWN_SECURE}) {
            HostKeystore.reset();
            HostKeystore.level = level;
            var refused = assertThrows(IllegalStateException.class, () -> LibraryCipher.get(context).seal("x", new byte[1]));
            assertEquals("LIBRARY_HARDWARE_KEY_REQUIRED", refused.getMessage());
            assertTrue(HostKeystore.KEYS.isEmpty());
        }
    }

    @Test public void tamperedMovedOrOrphanedContentIsRefused() throws Exception {
        LibraryCipher cipher = LibraryCipher.get(context);
        byte[] sealed = cipher.seal("entries|title|1", "正文".getBytes(StandardCharsets.UTF_8));
        assertEquals("正文", new String(cipher.open("entries|title|1", sealed), StandardCharsets.UTF_8));
        assertFalse(java.util.Arrays.equals(sealed, cipher.seal("entries|title|1", "正文".getBytes(StandardCharsets.UTF_8))));
        assertThrows(IllegalStateException.class, () -> cipher.open("entries|title|2", sealed));
        byte[] changed = sealed.clone();
        changed[changed.length - 1] ^= 1;
        assertThrows(IllegalStateException.class, () -> cipher.open("entries|title|1", changed));
        // A lost key never turns into a new one over existing content.
        File key = new File(context.getNoBackupFilesDir(), "library.key");
        byte[] wrapped = Files.readAllBytes(key.toPath());
        HostKeystore.KEYS.clear();
        cipher.clear();
        assertEquals("LIBRARY_KEY_MISSING",
                assertThrows(IllegalStateException.class, () -> cipher.seal("x", new byte[1])).getMessage());
        assertArrayEquals(wrapped, Files.readAllBytes(key.toPath()));
        assertTrue(key.delete());
        assertEquals("LIBRARY_KEY_MISSING",
                assertThrows(IllegalStateException.class, () -> cipher.seal("x", new byte[1])).getMessage());
        assertFalse(key.exists());
    }

    @Test public void lockedPhoneAnswersNothing() throws Exception {
        plainLibrary();
        NotebookStore store = new NotebookStore(context);
        var reader = new SealedImage.Reader(context, LibraryCipher.get(context),
                new File(directory, IMAGE + "/sealed"), store.get(IMAGE).id);
        byte[] middle = new byte[70_000];
        assertEquals(70_000, reader.onRead(60_000, 70_000, middle));
        assertArrayEquals(java.util.Arrays.copyOfRange(picture, 60_000, 130_000), middle);
        lock(true);
        assertThrows(android.system.ErrnoException.class, () -> reader.onRead(0, 10, new byte[10]));
        assertThrows(LibraryAccess.LockedException.class, () -> store.get(IMAGE));
        assertEquals("DEVICE_LOCKED", call("list", new JSONObject()).getString("error"));
        assertEquals("DEVICE_LOCKED", call("setEnabled", new JSONObject().put("enabled", true)).getString("error"));
        assertTrue(call("lockStatus", new JSONObject()).getJSONObject("result").getBoolean("locked"));
        assertTrue(call("setEnabled", new JSONObject().put("enabled", false)).getBoolean("ok"));
        var provider = Robolectric.buildContentProvider(NotebookProvider.class).create().get();
        assertThrows(IllegalStateException.class, () -> provider.query(NotebookStore.ENTRIES_URI, null, null, null, null));
        assertNull(provider.getType(store.getClass() == null ? null : NotebookStore.URI.buildUpon().appendPath("images").appendPath(IMAGE).build()));
        assertThrows(java.io.FileNotFoundException.class, () -> provider.openFile(
                NotebookStore.URI.buildUpon().appendPath("images").appendPath(IMAGE).build(), "r"));
        lock(false);
        assertEquals("绝密旅行计划😀", store.get(IMAGE).title);
    }

    @Test public void deletedEntriesDisappearAndCanComeBackAfterARestart() throws Exception {
        plainLibrary();
        NotebookStore store = new NotebookStore(context);
        store.removeEntries(List.of(IMAGE, NOTE));
        assertNull(store.get(IMAGE));
        assertTrue(store.list().isEmpty());
        assertTrue(store.queryEntries("旅行", null, null, null, null, "newest", 10, 0).isEmpty());
        assertTrue(store.noteRevisions(List.of(NOTE)).isEmpty());
        assertTrue(store.pendingAnalysisEntries(10).isEmpty());
        assertEquals(0, store.getList("mine").count);
        assertThrows(java.io.IOException.class, () -> store.readImage(IMAGE));
        restart();
        assertTrue(new NotebookStore(context).list().isEmpty());
        assertTrue(new File(directory, IMAGE + "/sealed").isFile());
        assertEquals(2, new NotebookStore(context).restoreEntries(List.of(IMAGE, NOTE)).size());
        assertArrayEquals(picture, store.readImage(IMAGE));
        store.removeEntries(List.of(IMAGE));
        try (SQLiteDatabase db = SQLiteDatabase.openDatabase(new File(directory, "catalog.db").getPath(), null, SQLiteDatabase.OPEN_READWRITE)) {
            db.execSQL("UPDATE entries_sealed SET deleted_at=1 WHERE deleted_at IS NOT NULL");
        }
        store.purgeDeleted();
        assertFalse(new File(directory, IMAGE).exists());
        assertThrows(java.io.IOException.class, () -> store.restoreEntries(List.of(IMAGE)));
    }

    private void restart() throws Exception {
        for (String name : new String[]{"sharedCatalog", "catalogDirectory"}) {
            var field = NotebookStore.class.getDeclaredField(name);
            field.setAccessible(true);
            if (field.get(null) instanceof NotebookCatalog open) open.close();
            field.set(null, null);
        }
    }

    @Test public void listsCanBeReorderedAndRemoved() throws Exception {
        plainLibrary();
        NotebookStore store = new NotebookStore(context);
        store.reorderLists(List.of("mine", "inbox", "restaurants"));
        assertEquals("mine", store.listLists().get(0).id);
        assertThrows(IllegalArgumentException.class, () -> store.reorderLists(List.of("mine", "inbox")));
        assertThrows(IllegalArgumentException.class, () -> store.deleteList("inbox"));
        store.deleteList("mine");
        assertNull(store.getList("mine"));
        assertEquals("inbox", store.get(IMAGE).listId);
        assertEquals("最后", store.createList("最后", "").name);
        assertEquals("最后", store.listLists().get(2).name);
    }

    @Test public void nightlyReviewLeavesManualPlacementAlone() throws Exception {
        plainLibrary();
        NotebookStore store = new NotebookStore(context);
        store.moveEntries(List.of(IMAGE), "inbox");
        store.reviewInbox();
        assertFalse(store.get(IMAGE).filingPending);
        var filed = new NotebookAnalysis.Identification("", "", "restaurants", "");
        store.enrich(IMAGE, filed, store.filingLists(IMAGE));
        assertEquals("inbox", store.get(IMAGE).listId);
        store.moveEntries(List.of(IMAGE), "mine");
        store.deleteList("mine");
        store.reviewInbox();
        assertTrue(store.get(IMAGE).filingPending);
        store.enrich(IMAGE, filed, store.filingLists(IMAGE));
        assertEquals("restaurants", store.get(IMAGE).listId);
    }

    @Test public void editsThroughTheProvider() throws Exception {
        plainLibrary();
        JSONObject edited = call("editEntry", new JSONObject().put("id", IMAGE).put("description", "")).getJSONObject("result");
        assertEquals("", edited.getString("description"));
        assertEquals(4, edited.getInt("revision"));
        assertEquals("INVALID_DESCRIPTION", call("editEntry", new JSONObject().put("id", IMAGE)
                .put("description", "a").put("appendDescription", "b")).getString("error"));
        assertEquals("SENSITIVE_CONTENT_REJECTED", call("editEntry", new JSONObject().put("id", IMAGE)
                .put("description", "密码是 hunter2!")).getString("error"));
        assertEquals("电话 (number omitted)", call("editEntry", new JSONObject().put("id", IMAGE)
                .put("description", "电话 138 1234 5678")).getJSONObject("result").getString("description"));
        assertTrue(call("setEntryReminder", new JSONObject().put("id", IMAGE).put("enabled", true))
                .getJSONObject("result").getBoolean("placeReminder"));
        JSONArray ids = new JSONArray().put(IMAGE);
        assertTrue(call("batchEntries", new JSONObject().put("ids", ids).put("operation", "delete")).getBoolean("ok"));
        assertEquals("ENTRY_NOT_FOUND", call("get", new JSONObject().put("id", IMAGE)).getString("error"));
        assertTrue(call("batchEntries", new JSONObject().put("ids", ids).put("operation", "restore")).getBoolean("ok"));
        assertEquals("{}", call("get", new JSONObject().put("id", IMAGE)).getJSONObject("result").getJSONObject("facts").toString());
    }

    @Test public void onlyOneLiveEntryPerCapture() throws Exception {
        plainLibrary();
        NotebookStore store = new NotebookStore(context);
        store.list();
        try (SQLiteDatabase db = SQLiteDatabase.openDatabase(new File(directory, "catalog.db").getPath(), null, SQLiteDatabase.OPEN_READWRITE);
             Cursor keys = db.rawQuery("SELECT capture_key FROM entries_sealed", null)) {
            assertEquals(2, keys.getCount());
            db.execSQL("UPDATE entries_sealed SET capture_key='k',deleted_at=9999999999999 WHERE id=?", new Object[]{IMAGE});
            db.execSQL("UPDATE entries_sealed SET capture_key='k' WHERE id=?", new Object[]{NOTE});
        }
        assertEquals("ENTRY_ALREADY_SAVED", assertThrows(java.io.IOException.class,
                () -> store.restoreEntries(List.of(IMAGE))).getMessage());
    }
}
