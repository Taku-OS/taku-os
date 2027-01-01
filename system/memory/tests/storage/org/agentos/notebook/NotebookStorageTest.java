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

    /** The old package as Memory sees it: the protocol version, and every receipt it was given. */
    public static final class OldPackage extends android.content.ContentProvider {
        static int protocol;
        static final List<String> RECEIPTS = new java.util.ArrayList<>();
        @Override public boolean onCreate() { return true; }
        @Override public Bundle call(String method, String arg, Bundle extras) {
            if (!"status".equals(method)) RECEIPTS.add(method);
            Bundle result = new Bundle();
            result.putInt("protocol", protocol);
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

    @Test public void theOldCopyIsReleasedOnlyOnceEveryImageHasBeenReadBack() throws Exception {
        plainLibrary();
        NotebookStore store = new NotebookStore(context);
        store.removeEntries(List.of(NOTE));
        var info = new android.content.pm.ProviderInfo();
        info.authority = "org.agentos.notebook.transfer";
        info.packageName = "org.agentos.notebook";
        info.name = OldPackage.class.getName();
        Shadows.shadowOf(context.getPackageManager()).addOrUpdateProvider(info);
        org.robolectric.shadows.ShadowContentResolver.registerProviderInternal(info.authority,
                Robolectric.buildContentProvider(OldPackage.class).create(info).get());
        OldPackage.RECEIPTS.clear();
        OldPackage.protocol = 2;
        NotebookTransfer.confirmSealed(context, store);
        assertEquals("an older bridge would delete on the first receipt", List.of(), OldPackage.RECEIPTS);
        OldPackage.protocol = 3;
        var image = new File(directory, IMAGE + "/sealed").toPath();
        byte[] sealed = Files.readAllBytes(image), damaged = sealed.clone();
        damaged[damaged.length - 1] ^= 1;
        store.removeEntries(List.of(IMAGE));   // Still restorable, so it counts.
        Files.write(image, damaged);
        NotebookTransfer.confirmSealed(context, store);
        Files.delete(image);
        NotebookTransfer.confirmSealed(context, store);
        assertEquals(List.of(), OldPackage.RECEIPTS);
        Files.write(image, sealed);
        NotebookTransfer.confirmSealed(context, store);
        assertEquals(List.of("sealed"), OldPackage.RECEIPTS);
    }

    @Test public void theOldPackageKeepsItsFilesUntilTheSecondReceipt() throws Exception {
        plainLibrary();
        var old = Robolectric.buildContentProvider(LibraryTransfer.class).create().get();
        Shadows.shadowOf(old).setCallingPackage("org.agentos.memory");
        assertEquals(3, old.call("status", null, null).getInt("protocol"));
        assertThrows(IllegalStateException.class, () -> old.call("sealed", null, null));
        assertTrue(old.call("complete", null, null).getBoolean("done"));
        assertTrue(new File(directory, IMAGE + "/original").isFile());
        assertTrue(old.call("status", null, null).getBoolean("plainCopy"));
        Bundle sealed = old.call("sealed", null, null);
        assertTrue(sealed.getBoolean("sealed"));
        assertFalse(sealed.getBoolean("plainCopy"));
        assertFalse(directory.exists());
    }
}
