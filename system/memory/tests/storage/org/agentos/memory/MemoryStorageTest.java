package org.agentos.memory;

import static org.junit.Assert.*;

import android.app.KeyguardManager;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.DatabaseUtils;
import android.database.sqlite.SQLiteDatabase;
import android.os.Bundle;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.UUID;
import org.agentos.notebook.HostKeystore;
import org.agentos.notebook.LibraryAccess;
import org.agentos.notebook.LibraryCipher;
import org.agentos.notebook.NotebookStore;
import org.agentos.notebook.SealedTables;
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
public final class MemoryStorageTest {
    private static final String SOURCE = "com.example.chat";
    private final Context context = RuntimeEnvironment.getApplication();
    private final File file = context.getDatabasePath("memories.db");

    @Before public void newPhone() throws Exception {
        HostKeystore.reset();
        MemoryStore.instance = null;
        Recall.resetVectors();
        Recall.invalidateNodes();
        file.getParentFile().mkdirs();
    }

    private MemoryStore store() throws Exception {
        MemoryStore store = new MemoryStore(context, () -> {});
        store.configure(new JSONObject().put("enabled", true).put("takuChats", true).put("queryEnabled", true)
                .put("sources", new JSONArray().put(SOURCE)));
        return store;
    }

    private JSONObject ingest(MemoryStore store, String title, String body) throws Exception {
        return store.ingest(SOURCE, "notification", title, body, store.config().getLong("generation"));
    }

    private static long count(MemoryStore store, String table) {
        return DatabaseUtils.longForQuery(store.getReadableDatabase(), "SELECT count(*) FROM " + table, null);
    }

    private boolean onDisk(String text) throws Exception {
        try (var files = Files.walk(context.getDataDir().toPath())) {
            for (var path : files.filter(Files::isRegularFile).toList())
                if (new String(Files.readAllBytes(path), StandardCharsets.ISO_8859_1).contains(
                        new String(text.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1))) return true;
        }
        return false;
    }

    /** A version 3 library written in plain text, with its unkeyed fingerprints. */
    private String plainLibrary() throws Exception {
        String id = UUID.randomUUID().toString(), body = "周六去杭州看外婆，带上她爱吃的桂花糕";
        try (SQLiteDatabase db = SQLiteDatabase.openOrCreateDatabase(file, null)) {
            MemorySchema.plain(db);
            db.execSQL("INSERT INTO memories(rowid,id,source,page,title,body,digest,first_seen,last_seen,head,fresh,lines,speaker)"
                    + " VALUES(41,?,?,'notification','妈妈',?,?,100,200,'','','00112233445566aa','')",
                    new Object[]{id, SOURCE, body, MemoryStore.sha256(SOURCE + "\n" + body)});
            db.execSQL("INSERT INTO line_store VALUES('00112233445566aa',?)", new Object[]{body});
            db.execSQL("INSERT INTO forgotten VALUES(?,?)", new Object[]{MemoryStore.sha256("automatic-value\n房租涨到三千二"), Long.MAX_VALUE});
            db.execSQL("INSERT INTO nodes(nid,ver,t,data) VALUES('n3',1,100,?)", new Object[]{new JSONObject().put("type", "event")
                    .put("title", "看望外婆").put("status", "active").put("evidence", new JSONArray().put("e41")).toString()});
            db.execSQL("INSERT INTO explicit_memory(id,operation,revision,body,allowed,source,created,modified)"
                    + " VALUES('m-1','manual:x',2,'喜欢靠窗的座位',1,'manual',10,20)");
            db.execSQL("INSERT INTO memory_schedule VALUES('m-1',5000,9000,'UTC')");
            db.execSQL("INSERT INTO note_evidence VALUES('m-1',?,4)", new Object[]{"c".repeat(64)});
            db.execSQL("INSERT INTO nudges(id,at,kind,title,body) VALUES(7,1,'message','提醒','记得带伞出门')");
        }
        context.getSharedPreferences("memory", 0).edit().putString("userName", "林小满").putBoolean("enabled", true).commit();
        return id;
    }

    @Test public void versionThreeIsReplacedWithoutTouchingWhatTriggersWatch() throws Exception {
        String id = plainLibrary();
        assertTrue(onDisk("桂花糕"));
        MemoryStore store = new MemoryStore(context, () -> {});
        assertEquals(1, count(store, "memory_schedule"));
        assertEquals(1, count(store, "note_evidence"));
        JSONObject record = store.read(id, false);
        assertEquals("e41", record.getString("ref"));
        assertTrue(record.getString("body").contains("桂花糕"));
        assertTrue(store.fullText(record.getString("lines")).contains("桂花糕"));
        assertEquals("喜欢靠窗的座位", store.explicit.get("m-1", true, true).getString("body"));
        assertEquals("林小满", store.userName());
        assertEquals(8, store.saveNudge("message", "下一条", "x", "", 2));
        assertEquals("看望外婆", new JSONObject(DatabaseUtils.stringForQuery(store.getReadableDatabase(), "SELECT data FROM nodes", null)).getString("title"));
        // Old fingerprints still recognise the same content, in their keyed form.
        store.prefs.edit().putStringSet("sources", java.util.Set.of(SOURCE)).commit();
        assertTrue(store.forgotten.matches("房租涨到三千二"));
        assertEquals(4, SealedTables.version(file));
        store.close();
        for (String secret : List.of("桂花糕", "看望外婆", "靠窗", "记得带伞", "林小满", "下一条")) assertFalse(secret, onDisk(secret));
    }

    @Test public void versionOneTakesTheSamePath() throws Exception {
        try (SQLiteDatabase db = SQLiteDatabase.openOrCreateDatabase(file, null)) {
            db.execSQL("CREATE TABLE memories(id TEXT PRIMARY KEY,source TEXT NOT NULL,page TEXT NOT NULL,title TEXT NOT NULL,body TEXT NOT NULL,digest TEXT UNIQUE NOT NULL,first_seen INTEGER NOT NULL,last_seen INTEGER NOT NULL,revision INTEGER NOT NULL DEFAULT 1,category TEXT NOT NULL DEFAULT '未分类',analysis TEXT NOT NULL DEFAULT 'pending',model TEXT NOT NULL DEFAULT '',score REAL NOT NULL DEFAULT 0,decision TEXT NOT NULL DEFAULT 'none',confidence REAL NOT NULL DEFAULT 0,suggested_at INTEGER NOT NULL DEFAULT 0,task_id TEXT NOT NULL DEFAULT '',task_state TEXT NOT NULL DEFAULT '')");
            db.execSQL("CREATE TABLE revisions(id TEXT NOT NULL,revision INTEGER NOT NULL,title TEXT NOT NULL,body TEXT NOT NULL,at INTEGER NOT NULL,PRIMARY KEY(id,revision))");
            db.execSQL("CREATE TABLE forgotten(digest TEXT PRIMARY KEY,until_at INTEGER NOT NULL)");
            db.execSQL("INSERT INTO memories(id,source,page,title,body,digest,first_seen,last_seen) VALUES(?,?,'p','旧标题','第一行' || char(10) || '第二行','d',1,2)", new Object[]{new UUID(1, 1).toString(), SOURCE});
            db.setVersion(1);
        }
        MemoryStore store = new MemoryStore(context, () -> {});
        assertEquals("第一行", store.read(new UUID(1, 1).toString(), false).getString("head"));
        assertEquals(1, count(store, "analysis_queue"));
    }

    @Test public void aFailedOrNewerLibraryIsLeftAlone() throws Exception {
        plainLibrary();
        HostKeystore.level = android.security.keystore.KeyProperties.SECURITY_LEVEL_SOFTWARE;
        assertThrows(IllegalStateException.class, () -> new MemoryStore(context, () -> {}).getReadableDatabase());
        assertEquals(3, SealedTables.version(file));
        assertTrue(onDisk("桂花糕"));
        assertEquals("林小满", context.getSharedPreferences("memory", 0).getString("userName", ""));
        HostKeystore.level = android.security.keystore.KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT;
        try (SQLiteDatabase db = SQLiteDatabase.openOrCreateDatabase(file, null)) { db.setVersion(5); }
        assertEquals("MEMORY_VERSION_UNSUPPORTED", assertThrows(IllegalStateException.class,
                () -> new MemoryStore(context, () -> {}).getReadableDatabase()).getMessage());
    }

    @Test public void deletedRecordsAreGoneEverywhereAndCanComeBackAfterARestart() throws Exception {
        MemoryStore store = store();
        JSONObject record = ingest(store, "老周", "酒店今天要报人数了，你们几个人来杭州");
        String id = record.getString("id");
        store.applyGraph(new JSONArray().put(new JSONObject().put("id", "new:a").put("type", "event").put("title", "报人数")
                .put("summary", "酒店要报人数").put("status", "active").put("evidence", new JSONArray().put(record.getString("ref")))),
                List.of(record), System.currentTimeMillis());
        assertEquals(1, store.search("杭州", 10).length() > 0 ? 1 : 0);
        store.delete(id);
        assertEquals(0, store.search("杭州", 10).length());
        assertEquals(0, store.search("报人数", 10).length());
        assertThrows(IllegalArgumentException.class, () -> store.readAny(id, true));
        assertEquals(0, store.browse("", "", "", 50, 0).getInt("total"));
        assertEquals(0, store.recent(null, 0, 50, 0).length());
        assertEquals(0, store.status().getInt("count"));
        assertNull("not captured again while hidden", ingest(store, "老周", "酒店今天要报人数了，你们几个人来杭州"));
        store.close();
        MemoryStore again = new MemoryStore(context, () -> {});
        again.prune();
        assertEquals(0, again.recent(null, 0, 50, 0).length());
        again.restore(id);
        assertTrue(again.search("杭州", 10).length() > 0);
        assertTrue(again.graphRedo().toString().contains(id));
        again.delete(id);
        again.getWritableDatabase().execSQL("UPDATE memories_sealed SET deleted_at=1");
        again.prune();
        assertEquals(0, count(again, "memories_sealed"));
        assertEquals(0, count(again, "line_store"));
        assertThrows(IllegalArgumentException.class, () -> again.restore(id));
        assertNull("still forgotten for thirty days", ingest(again, "老周", "酒店今天要报人数了，你们几个人来杭州"));
    }

    @Test public void stoppingUseIsImmediateForSearchGetAndContext() throws Exception {
        MemoryStore store = store();
        JSONObject saved = store.explicitAction("explicitSave", new JSONObject().put("operationId", "1").put("text", "订酒店喜欢安静的房间"), true);
        assertTrue("saving on the phone allows use", saved.getBoolean("allowUse"));
        String id = saved.getString("id");
        assertEquals(id, store.agentQuery("get", new JSONObject().put("id", id)).getString("id"));
        store.explicitAction("explicitManage", new JSONObject().put("id", id).put("revision", 1).put("action", "use").put("allowUse", false), true);
        assertThrows(IllegalArgumentException.class, () -> store.agentQuery("get", new JSONObject().put("id", id)));
        assertFalse(store.agentQuery("search", new JSONObject().put("query", "酒店")).getJSONArray("items").toString().contains(id));
        assertFalse(store.agentQuery("context", new JSONObject().put("text", "帮我订酒店")).toString().contains(id));
        // JSON alone never grants use again.
        assertThrows(SecurityException.class, () -> store.explicitAction("explicitSave",
                new JSONObject().put("operationId", "2").put("text", "别的事").put("allowUse", true), false));
        assertThrows(Exception.class, () -> store.explicitAction("explicitManage", new JSONObject().put("id", id)
                .put("revision", 2).put("action", "use").put("allowUse", true).put("local", true), false));
    }

    @Test public void retentionClearsRecordsButNotWhatTheUserSaved() throws Exception {
        MemoryStore store = store();
        store.explicitAction("explicitSave", new JSONObject().put("operationId", "1").put("text", "生日是六月三号"), true);
        ingest(store, "老周", "上个月的旧消息，已经过期了");
        store.getWritableDatabase().execSQL("UPDATE explicit_memory SET created=0");
        store.getWritableDatabase().execSQL("UPDATE memories SET first_seen=1");
        store.prune();
        assertEquals("no limit set means nothing expires", 1, count(store, "memories"));
        store.configure(new JSONObject().put("retentionDays", 1));
        store.prune();
        assertEquals(0, count(store, "memories"));
        assertEquals(1, store.explicitPage(10).length());
        assertEquals(0, store.clearCaptures().getInt("removed"));
        assertEquals(1, store.explicitPage(10).length());
    }

    @Test public void forgottenContentStaysOutForThirtyDays() throws Exception {
        MemoryStore store = store();
        JSONObject record = ingest(store, "房东", "下个月开始房租涨到三千二");
        store.forget(record.getString("id"));
        assertNull(ingest(store, "房东", "下个月开始房租涨到三千二"));
        long until = DatabaseUtils.longForQuery(store.getReadableDatabase(), "SELECT min(until_at) FROM forgotten", null);
        assertTrue(until - System.currentTimeMillis() > 29L * 86400000);
        store.getWritableDatabase().execSQL("UPDATE forgotten SET until_at=1");
        store.prune();
        assertFalse(store.forgotten.matches("下个月开始房租涨到三千二"));
    }

    @Test public void capturesAreMaskedOrRefused() throws Exception {
        MemoryStore store = store();
        assertFalse(ingest(store, "快递", "请联系 138-1234-5678 取件，谢谢").toString().contains("1234"));
        assertNull(ingest(store, "银行", "您的验证码为 482913，请勿告诉他人"));
        assertNull(ingest(store, "同事", "服务器密码是 hunter2-prod，你先登录"));
    }

    @Test public void lockedPhoneKeepsMemoryClosed() throws Exception {
        MemoryStore store = store();
        MemoryStore.instance = store;
        store.explicitAction("explicitSave", new JSONObject().put("operationId", "1").put("text", "订酒店喜欢安静的房间"), true);
        var keyguard = Shadows.shadowOf(context.getSystemService(KeyguardManager.class));
        keyguard.setKeyguardLocked(true);
        LibraryCipher.get(context).clear();
        assertThrows(IllegalStateException.class, () -> store.explicitPage(10));
        var provider = Robolectric.buildContentProvider(MemoryOpenAccessProvider.class).create().get();
        for (String method : List.of("search", "get", "status", "librarySearch", "explicitList", "invitationHome")) {
            JSONObject refused = new JSONObject(provider.call(method, "{\"query\":\"酒店\"}", null).getString("result"));
            assertEquals(method, "DEVICE_LOCKED", refused.getString("code"));
            assertEquals(method, "DEVICE_LOCKED", refused.getString("message"));
        }
        JSONObject context = new JSONObject(provider.call("context", "{\"text\":\"订酒店\"}", null).getString("result")).getJSONObject("result");
        assertEquals(0, context.getJSONArray("items").length());
        assertTrue(new JSONObject(provider.call("lockStatus", null, null).getString("result")).getJSONObject("result").getBoolean("locked"));
        assertTrue(new JSONObject(provider.call("explicitRevokeAll", null, null).getString("result")).getBoolean("ok"));
        assertFalse(store.prefs.getBoolean("queryEnabled", true));
        keyguard.setKeyguardLocked(false);
        assertEquals(1, store.explicitPage(10).length());
    }

    @Test public void editedSourcesAreMarkedAndDeletedOnesStopUse() throws Exception {
        MemoryStore store = store();
        NotebookStore notes = new NotebookStore(context);
        var note = notes.saveNote(new JSONObject().put("title", "酒店").put("summary", "喜欢安静的房间，远离电梯"));
        var library = new PersonalLibrary(store);
        JSONObject memory = library.excerpt(new JSONObject().put("noteId", note.id).put("noteRevision", 1)
                .put("text", "喜欢安静的房间").put("operationId", "q"), true);
        assertTrue(memory.getBoolean("allowUse"));
        String id = memory.getString("id");
        notes.updateNote(note.id, 1, new JSONObject().put("title", "酒店").put("summary", "改成喜欢热闹"));
        store.prune();
        JSONObject kept = store.explicit.get(id, false, true);
        assertEquals("喜欢安静的房间", kept.getString("body"));
        assertEquals(1, kept.getInt("noteRevision"));
        assertTrue(kept.getBoolean("sourceModified"));
        notes.deleteNote(note.id, 2);
        assertThrows(IllegalArgumentException.class, () -> { store.prune(); store.explicit.get(id, false, true); });
        assertEquals("喜欢安静的房间", store.explicit.get(id, true, true).getString("body"));
    }

    @Test public void onlyANewUserGetsTheDefaults() throws Exception {
        MemoryStore store = new MemoryStore(context, () -> {});
        JSONArray apps = new JSONArray().put(SOURCE);
        assertTrue(FirstSetup.needed(store));
        assertFalse(store.config().getBoolean("enabled"));
        assertThrows(SecurityException.class, () -> new LibraryControls(store).call("setup", new JSONObject().put("sources", apps), false));
        JSONObject config = new LibraryControls(store).call("setup", new JSONObject().put("sources", apps), true);
        for (String key : List.of("enabled", "takuChats", "queryEnabled")) assertTrue(key, config.getBoolean(key));
        assertEquals(30, config.getInt("retentionDays"));
        assertEquals(SOURCE, config.getJSONArray("sources").getString(0));
        store.configure(new JSONObject().put("enabled", false).put("retentionDays", 0));
        assertThrows(IllegalStateException.class, () -> FirstSetup.confirm(store, apps));
        assertFalse(store.config().getBoolean("enabled"));
    }

    @Test public void anExistingUserKeepsEveryChoiceIncludingAMissingOne() throws Exception {
        plainLibrary();
        MemoryStore store = new MemoryStore(context, () -> {});
        assertFalse(FirstSetup.needed(store));
        assertThrows(IllegalStateException.class, () -> FirstSetup.confirm(store, new JSONArray().put(SOURCE)));
        assertFalse(store.prefs.contains("retentionDays"));
        assertFalse(store.prefs.contains("queryEnabled"));
        assertEquals(0, store.config().getInt("retentionDays"));
    }

    @Test public void timelineShowsBothStoresAndKindsItDoesNotKnow() throws Exception {
        MemoryStore store = store();
        LibraryControls controls = new LibraryControls(store);
        NotebookStore notes = new NotebookStore(context);
        var note = notes.saveNote(new JSONObject().put("title", "酒店").put("summary", "远离电梯"));
        JSONObject seen = ingest(store, "老周", "酒店今天要报人数了，你们几个人来杭州");
        notes.list();
        assertEquals(2, controls.call("timeline", new JSONObject().put("today", true), false).getJSONArray("items").length());
        assertEquals(1, controls.call("timeline", new JSONObject().put("today", true), false).getJSONObject("today").getInt("notification"));
        JSONArray only = controls.call("timeline", new JSONObject().put("kind", "note"), false).getJSONArray("items");
        assertEquals(note.id, only.getJSONObject(0).getString("id"));
        assertTrue(controls.call("timeline", new JSONObject().put("limit", 1), false).getBoolean("more"));
        assertEquals(0, controls.call("timeline", new JSONObject().put("kind", "recording"), false).getJSONArray("items").length());
        store.configure(new JSONObject().put("queryEnabled", false));
        assertEquals("the Agent sees saved items only", 1, controls.call("timeline", new JSONObject(), false).getJSONArray("items").length());
        assertEquals(2, controls.call("timeline", new JSONObject(), true).getJSONArray("items").length());
        store.configure(new JSONObject().put("queryEnabled", true));
        new PersonalLibrary(store).write(new JSONObject().put("kind", "capture").put("action", "delete").put("id", seen.getString("id")));
        assertEquals(1, controls.call("timeline", new JSONObject(), false).getJSONArray("items").length());
        controls.call("libraryRestore", new JSONObject().put("store", "memory").put("id", seen.getString("id")), false);
        assertEquals(2, controls.call("timeline", new JSONObject(), false).getJSONArray("items").length());
    }

    @Test public void aPersonOrDetailIsSharedOnlyWhileAllowed() throws Exception {
        MemoryStore store = store();
        LibraryControls controls = new LibraryControls(store);
        store.saveProfile(System.currentTimeMillis() - 1000, new JSONObject().put("me", new JSONArray()).put("people", new JSONArray()
                .put(new JSONObject().put("name", "老周").put("relation", "同事").put("closeness", "核心").put("notes", new JSONArray()))));
        assertTrue(store.agentProfileFor("老周").getString("text").contains("老周"));
        controls.call("personAllow", new JSONObject().put("name", "老周").put("allowed", false), false);
        assertFalse(store.agentProfileFor("你好").getString("text").contains("老周"));
        assertTrue("still shown to the user", store.profileView().toString().contains("老周"));
        assertThrows(SecurityException.class, () -> controls.call("personAllow", new JSONObject().put("name", "老周").put("allowed", true), false));
        controls.call("profileSet", new JSONObject().put("key", "diet").put("value", "不吃香菜"), true);
        assertTrue(store.agentProfileFor("你好").getString("text").contains("不吃香菜"));
        controls.call("profileSet", new JSONObject().put("key", "diet").put("value", "不吃香菜").put("allowUse", false), true);
        assertFalse(store.agentProfileFor("你好").getString("text").contains("不吃香菜"));
    }

    @Test public void calendarFilesImportOnceAndSkipWhatIsNotExact() throws Exception {
        MemoryStore store = store();
        LibraryControls controls = new LibraryControls(store);
        String file = String.join("\r\n", "BEGIN:VCALENDAR",
                "BEGIN:VEVENT", "SUMMARY:和老周开会\\, 三楼", "DTSTART;TZID=Asia/Shanghai:20270305T140000", "DTEND;TZID=Asia/Shanghai:20270305T150000",
                "BEGIN:VALARM", "DESCRIPTION:x", "END:VALARM", "END:VEVENT",
                "BEGIN:VEVENT", "SUMMARY:航班", "DTSTART:20270306T010000Z", "DURATION:PT2H", "END:VEVENT",
                "BEGIN:VEVENT", "SUMMARY:生日", "DTSTART;VALUE=DATE:20270307", "END:VEVENT",
                "BEGIN:VEVENT", "SUMMARY:周会", "RRULE:FREQ=WEEKLY", "DTSTART:20270306T010000Z", "DTEND:20270306T020000Z", "END:VEVENT",
                "END:VCALENDAR");
        JSONObject first = controls.call("planImport", new JSONObject().put("ics", file), true);
        assertEquals(2, first.getJSONArray("items").length());
        assertEquals(2, first.getInt("skipped"));
        assertTrue(first.getJSONArray("items").getJSONObject(0).getBoolean("allowUse"));
        controls.call("planImport", new JSONObject().put("ics", file), true);
        assertEquals(2, store.explicitPage(10).length());
    }

    @Test public void oneCallWritesBothHalvesOfTheSettings() throws Exception {
        LibraryControls controls = new LibraryControls(store());
        JSONObject now = controls.configure(new JSONObject().put("autoOrganize", false)
                .put("library", new JSONObject().put("aiFiling", false).put("appearance", "dark").put("screenshots", true)));
        assertFalse(now.getBoolean("autoOrganize"));
        assertFalse(now.getJSONObject("library").getBoolean("aiFiling"));
        assertEquals("dark", now.getJSONObject("library").getString("appearance"));
        assertThrows(IllegalArgumentException.class, () -> controls.configure(new JSONObject().put("autoOrganize", true)
                .put("library", new JSONObject().put("aiFiling", "yes"))));
        assertFalse(controls.configure(new JSONObject()).getBoolean("autoOrganize"));
        assertEquals(0, controls.call("reminders", new JSONObject(), false).getJSONArray("nearby").length());
    }
}
