package org.agentos.notebook;

import static org.junit.Assert.*;

import android.app.KeyguardManager;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.security.keystore.KeyProperties;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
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

    @After public void settle() throws Exception { HostKeystore.settle(); }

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

    @Test public void onlyALinkIdentifiesAFoundItemForGood() throws Exception {
        NotebookStore store = new NotebookStore(context);
        String app = "com.instagram.android", title = "今日分享";
        assertNotNull(store.saveFound(app, "Instagram", title, "anna", "", () -> true));
        assertNotNull("another author's post", store.saveFound(app, "Instagram", title, "ben", "", () -> true));
        assertNull("the same save reported again", store.saveFound(app, "Instagram", title, "anna", "", () -> true));
        assertNotNull(store.saveFound(app, "Instagram", title, "anna", "https://a.example/1", () -> true));
        assertNotNull("another page", store.saveFound(app, "Instagram", title, "anna", "https://a.example/2", () -> true));
        NotebookStore.Entry first = store.recent(null, 0, 50, 0).stream().filter(entry -> entry.sourceUrl == null).findFirst().orElseThrow();
        assertFalse("the author is only compared", first.toJson().toString().contains("anna") || contains(directory, "anna"));

        try (SQLiteDatabase db = SQLiteDatabase.openDatabase(new File(directory, "catalog.db").getPath(), null, SQLiteDatabase.OPEN_READWRITE)) {
            db.execSQL("UPDATE entries_sealed SET saved_at=saved_at-?", new Object[]{NotebookStore.FOUND_REPEAT_MS + 1});
        }
        assertNotNull("later it may be another post", store.saveFound(app, "Instagram", title, "anna", "", () -> true));
        assertNull("a page stays the same page", store.saveFound(app, "Instagram", "改过的标题", "", "https://a.example/1#top", () -> true));
        assertEquals(5, store.recent(null, 0, 50, 0).size());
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
                new File(directory, IMAGE + "/sealed"), store.get(IMAGE).id, () -> true);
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
        assertEquals(new NotebookStore.NoteState(false, 0, 1), store.noteStates(List.of(NOTE)).get(NOTE));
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

    private void screen(String action) {
        context.sendBroadcast(new android.content.Intent(action));
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
    }

    private static void refused(SealedImage.Reader reader) {
        assertThrows(android.system.ErrnoException.class, () -> reader.onRead(0, 10, new byte[10]));
    }

    private SealedImage.Reader reader(NotebookStore store) throws Exception {
        return new SealedImage.Reader(context, LibraryCipher.get(context), new File(directory, IMAGE + "/sealed"), IMAGE,
                () -> store.get(IMAGE) != null);
    }

    @Test public void imagesAlreadyHandedOutEndWithALockOrADeletion() throws Exception {
        plainLibrary();
        NotebookStore store = new NotebookStore(context);
        store.list();
        var beforeLock = reader(store);
        assertEquals(10, beforeLock.onRead(0, 10, new byte[10]));
        String grants = NotebookStore.imageGrants();
        screen(android.content.Intent.ACTION_SCREEN_OFF);
        refused(beforeLock);   // Unlocking does not revive it.
        assertNotEquals("grants passed on before the lock have to be asked for again", grants, NotebookStore.imageGrants());
        var beforeDeletion = reader(store);
        assertEquals(10, beforeDeletion.onRead(0, 10, new byte[10]));
        store.removeEntries(List.of(IMAGE));
        refused(beforeDeletion);
        refused(reader(store));
        store.restoreEntries(List.of(IMAGE));
        refused(beforeDeletion);
        assertEquals(10, reader(store).onRead(0, 10, new byte[10]));
    }

    @Test public void oneFailingLockListenerDoesNotStopTheOthersOrTheProcess() throws Exception {
        var cleared = new java.util.concurrent.atomic.AtomicInteger();
        LibraryAccess.onLock(context, () -> { throw new IllegalArgumentException("x"); });
        LibraryAccess.onLock(context, cleared::incrementAndGet);
        screen(android.content.Intent.ACTION_SCREEN_OFF);
        assertEquals(1, cleared.get());
        var runs = new java.util.concurrent.LinkedBlockingQueue<String>();
        LibraryAccess.whenReadable(context, () -> {
            runs.add("run");
            if (runs.size() == 1) throw new IllegalStateException(LibraryCipher.KEY_UNAVAILABLE);
        });
        for (int i = 0; i < 100 && runs.isEmpty(); i++) Thread.sleep(20);
        for (Thread thread : Thread.getAllStackTraces().keySet()) if (thread.getName().equals("library-unlocked")) thread.join();
        screen(android.content.Intent.ACTION_USER_PRESENT);
        for (int i = 0; i < 100 && runs.size() < 2; i++) Thread.sleep(20);
        assertEquals("work that lost the hardware key runs again after the next unlock", 2, runs.size());
    }

    @Test public void logsAndRepliesNeverCarryAnExceptionsOwnText() {
        assertEquals("JSONException", LibraryAccess.code(new org.json.JSONException("Value 我的银行卡 of type")));
        assertEquals("NOTEBOOK_ORIGINAL_INCOMPLETE", LibraryAccess.code(new java.io.IOException("NOTEBOOK_ORIGINAL_INCOMPLETE")));
        assertEquals("DEVICE_LOCKED", LibraryAccess.code(new RuntimeException("x", new LibraryAccess.LockedException())));
    }

    @Test public void derivedTextIsSealedToItsCacheAndOldPlainCachesGo() throws Exception {
        for (String name : List.of("notebook_resolved_places", "sealed_resolved_places", "notebook_arrival_intents", "sealed_arrival_intents"))
            context.getSharedPreferences(name, 0).edit().putString(IMAGE, "{\"place\":\"外滩十八号\"}").commit();
        plainLibrary();
        new NotebookStore(context).list();
        assertFalse(contains(context.getDataDir(), "外滩十八号"));
        var places = SealedCache.open(context, SealedCache.PLACES);
        assertTrue(places.put(IMAGE, "{\"place\":\"外滩十八号\"}", java.util.Set.of()));
        assertEquals("{\"place\":\"外滩十八号\"}", places.get(IMAGE));
        assertFalse(contains(context.getDataDir(), "外滩十八号"));
        // A value moved to the other cache, or damaged, is a missing value.
        String sealed = context.getSharedPreferences("derived_resolved_places", 0).getString(IMAGE, null);
        context.getSharedPreferences("derived_arrival_intents", 0).edit().putString(IMAGE, sealed).putString(NOTE, "zz").commit();
        assertNull(SealedCache.open(context, SealedCache.INTENTS).get(IMAGE));
        assertNull(SealedCache.open(context, SealedCache.INTENTS).get(NOTE));
    }

    @Test public void everyWayInMasksNumbersAndRefusesCredentials() throws Exception {
        plainLibrary();
        NotebookStore store = new NotebookStore(context);
        String link = "https://example.org/invite?token=abc";
        for (JSONObject note : List.of(new JSONObject().put("title", "邀请").put("sourceUrl", link),
                new JSONObject().put("title", "邀请").put("sourceUrl", "https://example.org/?%74oken=abcdefgh"),
                new JSONObject().put("title", "密码是 hunter2!")))
            assertEquals(SensitiveText.REJECTED, assertThrows(IllegalArgumentException.class, () -> store.saveNote(note)).getMessage());
        var note = store.saveNote(new JSONObject().put("title", "电话 13812345678").put("sourceUrl", "https://example.org/a?q=token"));
        assertEquals("电话 (number omitted)", note.title);
        assertEquals("https://example.org/a?q=token", note.sourceUrl);
        assertThrows(IllegalArgumentException.class, () -> store.updateNote(note.id, 1, new JSONObject().put("title", "x").put("sourceUrl", link)));
        assertThrows(IllegalArgumentException.class, () -> store.attachSource(IMAGE, link));
        assertThrows(IllegalArgumentException.class, () -> store.createList("密码是 hunter2!", ""));
        var list = store.createList("老周 13812345678", "他的电话 13812345678");
        assertEquals("老周 (number omitted)|他的电话 (number omitted)", list.name + "|" + list.rule);
        assertThrows(IllegalArgumentException.class, () -> store.updateList(list.id, null, "密码是 hunter2!"));
        try (SQLiteDatabase db = SQLiteDatabase.openDatabase(new File(directory, "catalog.db").getPath(), null, SQLiteDatabase.OPEN_READWRITE)) {
            db.execSQL("UPDATE entries_sealed SET source_package='com.twitter.android',source_resolution='pending' WHERE id=?", new Object[]{IMAGE});
        }
        store.removeEntries(List.of(note.id));
        assertEquals("credential links are kept only for the post parameter", "https://www.xiaohongshu.com/explore/1?xsec_token=abcdefgh",
                SensitiveText.acceptUrl("https://www.xiaohongshu.com/explore/1?xsec_token=abcdefgh"));
        assertNull(SensitiveText.acceptUrl(link));
    }

    @Test public void modelTextWithACredentialIsNotStored() throws Exception {
        plainLibrary();
        NotebookStore store = new NotebookStore(context);
        store.list();
        LibraryCipher cipher = LibraryCipher.get(context);
        try (SQLiteDatabase db = SQLiteDatabase.openDatabase(new File(directory, "catalog.db").getPath(), null, SQLiteDatabase.OPEN_READWRITE)) {
            for (String[] field : new String[][]{{"title", "Screenshot"}, {"summary", ""}})
                db.execSQL("UPDATE entries_sealed SET " + field[0] + "=? WHERE id=?", new Object[]{
                        cipher.seal("catalog|entries|" + field[0] + "|" + IMAGE + ":", field[1].getBytes(StandardCharsets.UTF_8)), IMAGE});
        }
        assertEquals("Screenshot", store.get(IMAGE).title);
        store.enrich(IMAGE, new NotebookAnalysis.Identification("密码是 hunter2!", "验证码 482913", "inbox", ""), store.filingLists(IMAGE));
        assertEquals("Screenshot", store.get(IMAGE).title);
        assertEquals(SensitiveText.MASK, store.get(IMAGE).summary);
    }

    private void deletedAt(long at) {
        try (SQLiteDatabase db = SQLiteDatabase.openDatabase(new File(directory, "catalog.db").getPath(), null, SQLiteDatabase.OPEN_READWRITE)) {
            db.execSQL("UPDATE entries_sealed SET deleted_at=? WHERE deleted_at IS NOT NULL", new Object[]{at});
        }
    }

    @Test public void undoEndsAfterADayEvenBeforeTheCleanUpRuns() throws Exception {
        plainLibrary();
        NotebookStore store = new NotebookStore(context);
        store.removeEntries(List.of(NOTE));
        deletedAt(System.currentTimeMillis() - NotebookStore.UNDO_MS - 1000);
        assertEquals("ENTRY_NOT_RESTORABLE", assertThrows(java.io.IOException.class, () -> store.restoreEntries(List.of(NOTE))).getMessage());
        deletedAt(System.currentTimeMillis() - NotebookStore.UNDO_MS + 60_000);
        assertEquals(1, store.restoreEntries(List.of(NOTE)).size());
    }

    @Test public void aNoteIsDeletedOnlyAtTheVersionTheCallerRead() throws Exception {
        plainLibrary();
        NotebookStore store = new NotebookStore(context);
        store.updateNote(NOTE, 1, new JSONObject().put("title", "改过"));
        assertEquals("NOTE_CHANGED", assertThrows(IllegalArgumentException.class, () -> store.deleteNote(NOTE, 1)).getMessage());
        assertEquals("改过", store.get(NOTE).title);
        store.deleteNote(NOTE, 2);
        assertNull(store.get(NOTE));
    }

    /** A saved screenshot as an earlier save left it. The library has to be open. */
    public static void savedScreenshot(Context context, String id, byte[] picture, String summary) throws Exception {
        File folder = new File(context.getNoBackupFilesDir(), "notebook/" + id);
        folder.mkdirs();
        SealedImage.write(LibraryCipher.get(context), new File(folder, "sealed"), id, picture);
        var field = NotebookStore.class.getDeclaredField("sharedCatalog");
        field.setAccessible(true);
        ((NotebookCatalog) field.get(null)).insertEntry(new NotebookStore.Entry(id, "原来的标题", "Temporary", "p", "相册", null, 5,
                NotebookStore.digest(picture), "image/png", picture.length, summary, "inbox", "备注", 5, true, true, "", 0, "", false, ""));
    }

    @Test public void savingADeletedScreenshotAgainNeverLosesTheOldOne() throws Exception {
        plainLibrary();
        NotebookStore store = new NotebookStore(context);
        store.list();
        var original = android.net.Uri.parse("content://media/external/images/media/42");
        String id = NotebookStore.digest(original.toString().getBytes(StandardCharsets.UTF_8));
        savedScreenshot(context, id, picture, "");
        store.removeEntries(List.of(id));
        // The original is no longer readable, which used to be found out only after the old record had gone.
        var again = store.saveScreenshot(original, "新标题", "p", "相册", null, 6, "");
        assertEquals("原来的标题|备注", again.title + "|" + again.description);
        assertArrayEquals(picture, store.readImage(id));
    }

    /** The real old package in a directory of its own, answering under its own authority. */
    private final File oldFiles = new File(context.getDataDir(), "old-package"), oldLibrary = new File(oldFiles, "notebook");
    private LibraryTransfer oldPackage;

    private android.content.SharedPreferences oldPreferences(String name) { return context.getSharedPreferences("old." + name, 0); }

    private void installOldPackage(boolean done) throws Exception {
        oldLibrary.mkdirs();
        if (done) oldPreferences("library-transfer").edit().putBoolean("done", true).commit();
        var info = new android.content.pm.ProviderInfo();
        info.authority = "org.agentos.notebook.transfer";
        info.packageName = "org.agentos.notebook";
        info.name = LibraryTransfer.class.getName();
        oldPackage = new LibraryTransfer();
        oldPackage.attachInfo(new android.content.ContextWrapper(context) {
            @Override public File getNoBackupFilesDir() { return oldFiles; }
            @Override public android.content.SharedPreferences getSharedPreferences(String name, int mode) { return oldPreferences(name); }
            @Override public boolean deleteSharedPreferences(String name) { return context.deleteSharedPreferences("old." + name); }
        }, info);
        Shadows.shadowOf(oldPackage).setCallingPackage("org.agentos.memory");
        var packages = Shadows.shadowOf(context.getPackageManager());
        for (String name : new String[]{"org.agentos.notebook", "org.agentos.memory"}) {
            var installed = new android.content.pm.PackageInfo();
            installed.packageName = name;
            installed.signatures = new android.content.pm.Signature[]{new android.content.pm.Signature("00")};
            installed.applicationInfo = new android.content.pm.ApplicationInfo();
            installed.applicationInfo.packageName = name;
            packages.installPackage(installed);
        }
        packages.addOrUpdateProvider(info);
        org.robolectric.shadows.ShadowContentResolver.registerProviderInternal(info.authority, oldPackage);
    }

    private void copyToOldPackage() throws Exception {
        try (var files = Files.walk(directory.toPath())) {
            for (var file : files.filter(Files::isRegularFile).toList()) {
                var copy = oldLibrary.toPath().resolve(directory.toPath().relativize(file));
                Files.createDirectories(copy.getParent());
                Files.copy(file, copy);
            }
        }
    }

    /** As after the first receipt: the encrypted library is in use and the old package still holds the plain one. */
    private NotebookStore movedLibrary() throws Exception {
        plainLibrary();
        copyToOldPackage();
        installOldPackage(true);
        NotebookStore store = new NotebookStore(context);
        store.list();
        return store;
    }

    private static NotebookTransfer.Status transferStatus() throws Exception {
        var status = NotebookTransfer.class.getDeclaredField("status");
        status.setAccessible(true);
        return (NotebookTransfer.Status) status.get(null);
    }

    private void stillKept(NotebookStore store, String reason) throws Exception {
        NotebookTransfer.confirmSealed(context, store);
        assertEquals(reason, transferStatus().oldCopy());
        assertTrue(reason, new File(oldLibrary, IMAGE + "/original").isFile());
        assertFalse(oldPackage.call("status", null, null).getBoolean("sealed"));
    }

    private void released(NotebookStore store) throws Exception {
        NotebookTransfer.confirmSealed(context, store);
        assertEquals("", transferStatus().oldCopy());
        assertTrue(oldPackage.call("status", null, null).getBoolean("sealed"));
        assertFalse(oldLibrary.exists());
    }

    private interface Change { void run(SQLiteDatabase database) throws Exception; }

    private void edit(File library, Change change) throws Exception {
        try (SQLiteDatabase db = SQLiteDatabase.openDatabase(new File(library, "catalog.db").getPath(), null, SQLiteDatabase.OPEN_READWRITE)) {
            change.run(db);
        }
    }

    @Test public void theOldCopyIsKeptWhileAnythingInTheNewLibraryCannotBeRead() throws Exception {
        NotebookStore store = movedLibrary();
        var image = new File(directory, IMAGE + "/sealed").toPath();
        byte[] sealed = Files.readAllBytes(image), damaged = sealed.clone();
        damaged[damaged.length - 1] ^= 1;
        store.removeEntries(List.of(IMAGE));   // Still restorable, so it counts.
        Files.write(image, damaged);
        stillKept(store, "IMAGE_UNAVAILABLE");
        Files.delete(image);
        stillKept(store, "NOTEBOOK_ORIGINAL_INCOMPLETE");
        Files.write(image, sealed);
        edit(directory, db -> db.execSQL("UPDATE entries_sealed SET description=x'0102' WHERE id=?", new Object[]{NOTE}));
        stillKept(store, "LIBRARY_CONTENT_DAMAGED");
        edit(directory, db -> db.execSQL("UPDATE entries_sealed SET description=? WHERE id=?", new Object[]{
                LibraryCipher.get(context).seal("catalog|entries|description|" + NOTE + ":", new byte[0]), NOTE}));
        released(store);
    }

    @Test public void theKeyIsProvedFromDiskAndNotFromThisProcess() throws Exception {
        NotebookStore store = movedLibrary();
        File key = new File(context.getNoBackupFilesDir(), "library.key");
        byte[] wrapped = Files.readAllBytes(key.toPath()), damaged = wrapped.clone();
        damaged[damaged.length - 1] ^= 1;
        Files.write(key.toPath(), damaged);
        assertEquals("the key in memory still works", 2, store.list().size());
        stillKept(store, "LIBRARY_KEY_UNAVAILABLE");
        assertTrue(key.delete());
        stillKept(store, "LIBRARY_KEY_MISSING");
        assertFalse("checking never issues a key", key.exists());
        Files.write(key.toPath(), wrapped);
        released(store);
    }

    @Test public void everyOldEntryAndListIsAccountedFor() throws Exception {
        NotebookStore store = movedLibrary();
        String lost = "c".repeat(64);
        edit(oldLibrary, db -> db.execSQL("INSERT INTO entries(id,title,source_package,source_label,captured_at,sha256,mime_type,size_bytes,"
                + "summary,list_id,description,saved_at,kind) VALUES(?,'x','','Note',6,'','text/plain',0,'','inbox','',6,'knowledge')", new Object[]{lost}));
        stillKept(store, "NOTEBOOK_ENTRY_NOT_TRANSFERRED");
        edit(oldLibrary, db -> {
            db.delete("entries", "id=?", new String[]{lost});
            db.execSQL("INSERT INTO lists VALUES('lost','旅行','旅行','')");
        });
        stillKept(store, "NOTEBOOK_LIST_NOT_TRANSFERRED");
        edit(oldLibrary, db -> db.delete("lists", "id='lost'", null));
        // Gone for good, but by the user's own hand.
        store.deleteList("mine");
        store.removeEntries(List.of(IMAGE));
        deletedAt(1);
        store.purgeDeleted();
        assertFalse(new File(directory, IMAGE).exists());
        released(store);
    }

    @Test public void aDeletionWithoutARecordKeepsTheOldCopy() throws Exception {
        NotebookStore store = movedLibrary();
        edit(directory, db -> db.delete("entries_sealed", "id=?", new String[]{NOTE}));
        stillKept(store, "NOTEBOOK_ENTRY_NOT_TRANSFERRED");
    }

    @Test public void aLockDuringTheCheckOnlyPostponesIt() throws Exception {
        NotebookStore store = movedLibrary();
        lock(true);
        stillKept(store, "DEVICE_LOCKED");
        lock(false);
        screen(android.content.Intent.ACTION_USER_PRESENT);
        for (int i = 0; i < 200 && oldLibrary.exists(); i++) Thread.sleep(20);
        assertFalse(oldLibrary.exists());
    }

    private void startImport() throws Exception {
        restart();
        var status = NotebookTransfer.class.getDeclaredField("status");
        status.setAccessible(true);
        status.set(null, null);
        NotebookTransfer.start(context, directory, false);
    }

    private NotebookTransfer.Status importAgain() throws Exception {
        startImport();
        return importEnded();
    }

    private NotebookTransfer.Status importEnded() throws Exception {
        for (int i = 0; i < 500 && transferStatus().state().equals("pending"); i++) Thread.sleep(20);
        return afterTheWorker();
    }

    private static NotebookTransfer.Status afterTheWorker() throws Exception {
        var worker = NotebookTransfer.class.getDeclaredField("WORKER");
        worker.setAccessible(true);
        ((java.util.concurrent.ExecutorService) worker.get(null)).submit(() -> { }).get();
        return transferStatus();
    }

    @Test public void aLostLibraryIsMovedAgainAndNeverReplacedByAnEmptyOne() throws Exception {
        movedLibrary();
        restart();
        for (String name : new String[]{"catalog.db", "catalog.db-journal"}) Files.deleteIfExists(new File(directory, name).toPath());
        var moved = importAgain();
        assertEquals("complete||", moved.state() + "|" + moved.error() + "|" + moved.oldCopy());
        NotebookStore store = new NotebookStore(context);
        assertEquals("绝密旅行计划😀", store.get(IMAGE).title);
        assertEquals(2, store.list().size());
        assertFalse(oldLibrary.exists());
        // Now the old package has nothing left to move from.
        restart();
        assertTrue(new File(directory, "catalog.db").delete());
        var lost = importAgain();
        assertEquals("failed|NOTEBOOK_LIBRARY_MISSING", lost.state() + "|" + lost.error());
        assertFalse(new File(directory, "catalog.db").exists());
    }

    /** The old package, with something happening while Memory reads the original image from it. */
    private final class Interrupted extends android.content.ContentProvider {
        final java.util.Set<String> opened = new java.util.HashSet<>();
        Damage onImage = () -> { };
        @Override public boolean onCreate() { return true; }
        @Override public Bundle call(String method, String arg, Bundle extras) { return oldPackage.call(method, arg, extras); }
        @Override public ParcelFileDescriptor openFile(android.net.Uri uri, String mode) throws java.io.FileNotFoundException {
            opened.add(uri.getLastPathSegment());
            try {
                if (uri.getLastPathSegment().equals(IMAGE + "/original")) onImage.run();
            } catch (Exception failure) {
                throw new java.io.FileNotFoundException(failure.getMessage());
            }
            return oldPackage.openFile(uri, mode);
        }
        @Override public Cursor query(android.net.Uri u, String[] p, String s, String[] a, String o) { return null; }
        @Override public String getType(android.net.Uri u) { return null; }
        @Override public android.net.Uri insert(android.net.Uri u, android.content.ContentValues v) { return null; }
        @Override public int delete(android.net.Uri u, String s, String[] a) { return 0; }
        @Override public int update(android.net.Uri u, android.content.ContentValues v, String s, String[] a) { return 0; }
    }

    @Test public void aFailedMoveLeavesNoPlainCopyBehind() throws Exception {
        plainLibrary();
        copyToOldPackage();
        installOldPackage(false);
        deleteTree(directory);
        var source = new Interrupted();
        source.attachInfo(context, context.getPackageManager().resolveContentProvider("org.agentos.notebook.transfer", 0));
        org.robolectric.shadows.ShadowContentResolver.registerProviderInternal("org.agentos.notebook.transfer", source);
        File mine = context.getNoBackupFilesDir(), staging = new File(mine, "notebook-transfer");
        // Without a hardware key nothing is even read, and what a killed process had left goes too.
        new File(staging, IMAGE).mkdirs();
        Files.write(new File(staging, IMAGE + "/original").toPath(), picture);
        HostKeystore.level = KeyProperties.SECURITY_LEVEL_SOFTWARE;
        var refused = importAgain();
        assertEquals("failed|LIBRARY_HARDWARE_KEY_REQUIRED", refused.state() + "|" + refused.error());
        assertEquals(java.util.Set.of(), source.opened);
        assertFalse(staging.exists());
        HostKeystore.level = KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT;
        // The source stops answering when the plain catalog has already been copied.
        source.onImage = () -> {
            assertTrue(contains(staging, "绝密旅行计划"));
            throw new java.io.IOException("NOTEBOOK_TRANSFER_INTERRUPTED");
        };
        assertEquals("failed", importAgain().state());
        assertTrue(source.opened.contains(IMAGE + "/original"));
        assertFalse(staging.exists());
        // Everything is copied, but an original is not what the catalog says.
        source.onImage = () -> { };
        File original = new File(oldLibrary, IMAGE + "/original");
        byte[] changed = picture.clone();
        changed[0] ^= 1;
        Files.write(original.toPath(), changed);
        assertEquals("NOTEBOOK_ORIGINAL_INCOMPLETE", importAgain().error());
        assertFalse(staging.exists());
        Files.write(original.toPath(), picture);
        // A lock while copying only postpones the move, without leaving the copy on the locked phone.
        source.onImage = () -> lock(true);
        startImport();
        assertEquals("pending", afterTheWorker().state());
        assertFalse(staging.exists());
        assertFalse(contains(mine, "绝密旅行计划"));
        assertTrue("the old library is untouched", original.isFile());
        source.onImage = () -> { };
        lock(false);
        screen(android.content.Intent.ACTION_USER_PRESENT);
        var moved = importEnded();
        assertEquals("complete||", moved.state() + "|" + moved.error() + "|" + moved.oldCopy());
        assertArrayEquals(picture, new NotebookStore(context).readImage(IMAGE));
        assertFalse(staging.exists());
        assertFalse(contains(mine, "绝密旅行计划"));
    }

    private static void deleteTree(File root) throws Exception {
        try (var files = Files.walk(root.toPath())) {
            files.sorted(java.util.Comparator.reverseOrder()).map(java.nio.file.Path::toFile).forEach(File::delete);
        }
    }

    public interface Damage { void run() throws Exception; }

    /** Every way a library file can be there without holding a library. */
    public static java.util.Map<String,Damage> emptied(File catalog) {
        return java.util.Map.of(
                "no bytes", () -> Files.write(catalog.toPath(), new byte[0]),
                "no header", () -> Files.write(catalog.toPath(), new byte[8192]),
                "cut off in the header", () -> Files.write(catalog.toPath(), new byte[]{'S', 'Q', 'L'}),
                "cut off behind the version", () -> {
                    Files.delete(catalog.toPath());
                    try (SQLiteDatabase db = SQLiteDatabase.openOrCreateDatabase(catalog, null)) { db.setVersion(3); }
                    Files.write(catalog.toPath(), java.util.Arrays.copyOf(Files.readAllBytes(catalog.toPath()), 80));
                },
                "no version", () -> {
                    Files.delete(catalog.toPath());
                    SQLiteDatabase.openOrCreateDatabase(catalog, null).close();
                });
    }

    @Test public void aDamagedLibraryIsMovedAgainWhileTheOldOneIsThere() throws Exception {
        for (var damage : emptied(new File(directory, "catalog.db")).entrySet()) {
            // Both packages as they were between the two receipts.
            deleteTree(directory);
            directory.mkdirs();
            oldPreferences("library-transfer").edit().clear().commit();
            movedLibrary();
            restart();
            damage.getValue().run();
            var moved = importAgain();
            assertEquals(damage.getKey(), "complete||", moved.state() + "|" + moved.error() + "|" + moved.oldCopy());
            NotebookStore store = new NotebookStore(context);
            assertEquals(damage.getKey(), "绝密旅行计划😀", store.get(IMAGE).title);
            assertEquals(damage.getKey(), 2, store.list().size());
            assertArrayEquals(picture, store.readImage(IMAGE));
            restart();
        }
    }

    @Test public void aDamagedLibraryIsNeverReplacedByAnEmptyOne() throws Exception {
        NotebookStore store = movedLibrary();
        released(store);
        File catalog = new File(directory, "catalog.db");
        for (var damage : emptied(catalog).entrySet()) {
            restart();
            damage.getValue().run();
            var lost = importAgain();
            assertEquals(damage.getKey(), "failed|NOTEBOOK_LIBRARY_DAMAGED", lost.state() + "|" + lost.error());
            assertEquals("NOTEBOOK_LIBRARY_DAMAGED",
                    assertThrows(java.io.IOException.class, () -> new NotebookStore(context).list()).getMessage());
        }
        // Also once the old package itself has gone, when nothing but the file can tell.
        HostKeystore.reset();
        for (var damage : emptied(catalog).entrySet()) {
            restart();
            damage.getValue().run();
            for (int i = 0; i < 2; i++) assertEquals(damage.getKey(), "NOTEBOOK_LIBRARY_DAMAGED",
                    assertThrows(java.io.IOException.class, () -> new NotebookStore(context).list()).getMessage());
            assertEquals(0, NotebookCatalog.version(directory));
        }
    }

    @Test public void anInterruptedFirstStartIsNotADamagedLibrary() throws Exception {
        HostKeystore.level = KeyProperties.SECURITY_LEVEL_SOFTWARE;
        assertThrows(Exception.class, () -> new NotebookStore(context).list());
        assertFalse(new File(directory, "catalog.db").exists());
        Files.write(new File(directory, "catalog.db.creating").toPath(), new byte[0]);
        HostKeystore.level = KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT;
        assertEquals(0, new NotebookStore(context).list().size());
        assertEquals(NotebookCatalog.VERSION, NotebookCatalog.version(directory));
        assertFalse(new File(directory, "catalog.db.creating").exists());
    }

    /** A bridge from before the manifest, which answers that the move is done. */
    public static final class Outdated extends android.content.ContentProvider {
        @Override public boolean onCreate() { return true; }
        @Override public Bundle call(String method, String arg, Bundle extras) {
            Bundle result = new Bundle();
            result.putInt("protocol", 3);
            result.putBoolean("done", true);
            result.putBoolean("plainCopy", true);
            return result;
        }
        @Override public Cursor query(android.net.Uri u, String[] p, String s, String[] a, String o) { return null; }
        @Override public String getType(android.net.Uri u) { return null; }
        @Override public android.net.Uri insert(android.net.Uri u, android.content.ContentValues v) { return null; }
        @Override public int delete(android.net.Uri u, String s, String[] a) { return 0; }
        @Override public int update(android.net.Uri u, android.content.ContentValues v, String s, String[] a) { return 0; }
    }

    @Test public void aFinishedMoveWithoutALibraryIsAnErrorAndNotAnEmptyLibrary() throws Exception {
        installOldPackage(true);
        directory.delete();
        assertEquals("NOTEBOOK_LIBRARY_MISSING", importAgain().error());
        assertFalse(directory.exists());
        org.robolectric.shadows.ShadowContentResolver.registerProviderInternal("org.agentos.notebook.transfer", new Outdated());
        assertEquals("NOTEBOOK_BRIDGE_REQUIRED", importAgain().error());
        assertFalse(directory.exists());
    }

    private static String digestOf(ParcelFileDescriptor manifest) throws Exception {
        try (var in = new ParcelFileDescriptor.AutoCloseInputStream(manifest)) { return NotebookStore.digest(in.readAllBytes()); }
    }

    private final android.net.Uri manifest = android.net.Uri.parse("content://org.agentos.notebook.transfer/manifest");

    @Test public void theOldPackageDeletesOnlyAgainstItsOwnManifest() throws Exception {
        plainLibrary();
        copyToOldPackage();
        installOldPackage(false);
        for (String name : new String[]{"notebook_resolved_places", "notebook_arrival_intents", "notebook_settings"})
            oldPreferences(name).edit().putString(IMAGE, "外滩十八号").commit();
        assertEquals(4, oldPackage.call("status", null, null).getInt("protocol"));
        assertThrows(IllegalStateException.class, () -> oldPackage.call("sealed", "x", null));
        assertEquals("外滩十八号", oldPreferences("notebook_resolved_places").getString(IMAGE, ""));
        assertTrue(oldPackage.call("complete", null, null).getBoolean("done"));
        for (String name : new String[]{"notebook_resolved_places", "notebook_arrival_intents"})
            assertFalse(name, new File(context.getDataDir(), "shared_prefs/old." + name + ".xml").exists());
        assertEquals("外滩十八号", oldPreferences("notebook_settings").getString(IMAGE, ""));
        for (String digest : new String[]{null, "", "0".repeat(64)})
            assertEquals("NOTEBOOK_MANIFEST_MISMATCH", assertThrows(IllegalStateException.class,
                    () -> oldPackage.call("sealed", digest, null)).getMessage());
        assertTrue("still readable after the first receipt", new File(oldLibrary, IMAGE + "/original").isFile());
        String digest = digestOf(oldPackage.openFile(manifest, "r"));
        assertFalse("nothing but the library itself is left behind", new File(oldFiles, "manifest-catalog").exists());
        assertTrue(oldPackage.call("sealed", digest, null).getBoolean("sealed"));
        assertFalse(oldLibrary.exists());
        // An interrupted deletion is finished by the next call, whatever that is.
        new File(oldLibrary, IMAGE).mkdirs();
        Files.write(new File(oldLibrary, IMAGE + "/original").toPath(), picture);
        assertFalse(oldPackage.call("status", null, null).getBoolean("plainCopy"));
        assertThrows(java.io.FileNotFoundException.class, () -> oldPackage.openFile(manifest, "r"));
    }

    @Test public void theManifestCoversFoldersFromBeforeTheCatalogAndNeverShrinks() throws Exception {
        installOldPackage(false);
        File folder = new File(oldLibrary, IMAGE);
        folder.mkdirs();
        Files.writeString(new File(folder, "entry.json").toPath(), new JSONObject().put("id", IMAGE).put("sha256", "s").toString());
        try (var in = new ParcelFileDescriptor.AutoCloseInputStream(oldPackage.openFile(manifest, "r"))) {
            assertEquals(IMAGE, new JSONObject(new String(in.readAllBytes(), StandardCharsets.UTF_8))
                    .getJSONArray("entries").getJSONObject(0).getString("id"));
        }
        Files.writeString(new File(folder, "entry.json").toPath(), "{");
        assertThrows(java.io.FileNotFoundException.class, () -> oldPackage.openFile(manifest, "r"));
        Files.write(new File(oldLibrary, "catalog.db").toPath(), new byte[5000]);
        assertThrows(java.io.FileNotFoundException.class, () -> oldPackage.openFile(manifest, "r"));
    }

    @Test public void deletionsAreCountedAndEveryWriteMovesTheGeneration() throws Exception {
        plainLibrary();
        NotebookStore store = new NotebookStore(context);
        store.list();
        long[] last = {NotebookStore.generation()};
        for (java.util.concurrent.Callable<?> write : List.<java.util.concurrent.Callable<?>>of(
                () -> store.removeEntries(List.of(NOTE)), () -> store.restoreEntries(List.of(NOTE)),
                () -> store.createList("新", ""), () -> store.updateList("mine", "旧", null),
                () -> store.reorderLists(store.listLists().stream().map(list -> list.id).toList()),
                () -> store.removeEntries(List.of(NOTE)), () -> store.restoreEntries(List.of(NOTE)))) {
            write.call();
            assertTrue(NotebookStore.generation() > last[0]);
            last[0] = NotebookStore.generation();
        }
        assertEquals(new NotebookStore.NoteState(true, 1, 2), store.noteStates(List.of(NOTE)).get(NOTE));
        edit(directory, db -> assertEquals("the record does not name the entry", 0,
                android.database.DatabaseUtils.queryNumEntries(db, "entry_removals", "entry=?", new String[]{NOTE})));
    }

    @Test public void workRefusedByTheLockReturnsToItsOwnQueue() throws Exception {
        var queue = java.util.concurrent.Executors.newSingleThreadExecutor(work -> new Thread(work, "own-queue"));
        var threads = new java.util.concurrent.LinkedBlockingQueue<String>();
        lock(true);
        queue.execute(() -> LibraryAccess.attempt(context, queue, () -> {
            threads.add(Thread.currentThread().getName());
            LibraryAccess.require(context);
        }));
        queue.submit(() -> { }).get();
        assertEquals(1, threads.size());
        lock(false);
        screen(android.content.Intent.ACTION_USER_PRESENT);
        queue.submit(() -> { }).get();
        assertEquals(List.of("own-queue", "own-queue"), List.copyOf(threads));
        queue.shutdown();
    }
}
