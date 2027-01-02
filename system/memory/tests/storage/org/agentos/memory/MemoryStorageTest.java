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
import org.junit.After;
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

    @After public void settle() throws Exception {
        HostKeystore.settle();
        ProactiveNotice.FEED.submit(() -> { }).get();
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

    @Test public void aDamagedLibraryIsNeverReplacedByAnEmptyOne() throws Exception {
        for (var damage : org.agentos.notebook.NotebookStorageTest.emptied(file).entrySet()) {
            Files.deleteIfExists(file.toPath());
            MemoryStore store = new MemoryStore(context, () -> {});
            assertEquals(0, count(store, "memories"));
            store.close();
            damage.getValue().run();
            // As if nothing but the file could still tell that this user had a library.
            store.prefs.edit().clear().commit();
            for (int i = 0; i < 2; i++) assertEquals(damage.getKey(), "MEMORY_LIBRARY_DAMAGED", assertThrows(IllegalStateException.class,
                    () -> new MemoryStore(context, () -> {}).getReadableDatabase()).getMessage());
            assertEquals(damage.getKey(), 0, SealedTables.version(file));
            assertEquals(damage.getKey(), "existing", store.prefs.getString("setup", ""));
        }
    }

    @Test public void anInterruptedFirstStartIsNotADamagedLibrary() throws Exception {
        List<File> unfinished = List.of(new File(file.getPath() + ".creating"), new File(file.getPath() + ".sealing"));
        for (File left : unfinished) Files.write(left.toPath(), new byte[0]);
        MemoryStore store = new MemoryStore(context, () -> {});
        assertEquals(0, count(store, "memories"));
        assertTrue(FirstSetup.needed(store));
        for (File left : unfinished) assertFalse(left.exists());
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
        assertEquals(0, store.recent(null, 0, 50, 0, true).length());
        assertEquals(0, store.status().getInt("count"));
        assertNull("not captured again while hidden", ingest(store, "老周", "酒店今天要报人数了，你们几个人来杭州"));
        store.close();
        MemoryStore again = new MemoryStore(context, () -> {});
        again.prune();
        assertEquals(0, again.recent(null, 0, 50, 0, true).length());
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
        assertTrue("revoking entries leaves the general switch alone", store.prefs.getBoolean("queryEnabled", false));
        store.close();
        keyguard.setKeyguardLocked(false);
        // The process was killed before the unlock: nothing but the note on the disk is left.
        MemoryStore later = new MemoryStore(this.context, () -> {});
        assertFalse(later.explicit.shared());
        assertEquals(1, later.explicitPage(10).length());
        assertFalse(later.explicitPage(10).getJSONObject(0).getBoolean("allowUse"));
        assertTrue(later.revokedAt() > 0);
        assertFalse(later.prefs.contains("withdrawn"));
        // Done once: what the user allows afterwards stays allowed.
        later.explicitAction("explicitSave", new JSONObject().put("operationId", "2").put("text", "飞机喜欢靠窗"), true);
        assertTrue(new MemoryStore(this.context, () -> {}).explicit.shared());
    }

    @Test public void switchesTurnedOffOnALockedPhoneSurviveTheProcess() throws Exception {
        MemoryStore store = store();
        store.explicitAction("explicitSave", new JSONObject().put("operationId", "1").put("text", "订酒店喜欢安静的房间"), true);
        var keyguard = Shadows.shadowOf(context.getSystemService(KeyguardManager.class));
        keyguard.setKeyguardLocked(true);
        assertNotNull(MemoryOpenAccessProvider.whileLocked(store, "configure", new JSONObject().put("queryEnabled", false)));
        assertNotNull(MemoryOpenAccessProvider.whileLocked(store, "configure", new JSONObject().put("agentProfile", false)));
        assertFalse(store.prefs.getBoolean("queryEnabled", true));
        store.close();
        keyguard.setKeyguardLocked(false);
        MemoryStore later = new MemoryStore(context, () -> {});
        assertFalse(later.explicit.shared());
        assertFalse(later.prefs.getBoolean("agentProfile", true));
        assertTrue(later.prefs.getBoolean("enabled", false));
    }

    @Test public void oldErrorTextGoesWithoutAUserName() throws Exception {
        context.getSharedPreferences("memory", 0).edit().putString("lastError", "Notification：JSONException 我的银行卡").commit();
        MemoryStore store = new MemoryStore(context, () -> {});
        store.failed("Page", new org.json.JSONException("Value 我的银行卡 of type"));
        assertEquals("Page: JSONException", store.status().getString("lastError"));
        assertFalse(context.getSharedPreferences("memory", 0).getAll().toString().contains("银行卡"));
        assertEquals("JSONException", org.agentos.notebook.LibraryAccess.reason(new org.json.JSONException("Value 我的银行卡 of type")));
        assertEquals("MEMORY_FORGOTTEN", org.agentos.notebook.LibraryAccess.reason(new IllegalArgumentException("MEMORY_FORGOTTEN")));
    }

    @Test public void everyEditorMasksNumbersAndRefusesCredentials() throws Exception {
        MemoryStore store = store();
        String id = ingest(store, "老周", "酒店今天要报人数了，你们几个人来杭州").getString("id");
        JSONObject edited = store.update(id, 1, "电话 138\u200b1234\u200b5678", "回拨 １３８-1234-5678，房间已经订好");
        assertEquals("电话 (number omitted)", edited.getString("title"));
        assertEquals("回拨 (number omitted)，房间已经订好", edited.getString("text"));
        assertThrows(IllegalArgumentException.class, () -> store.update(id, 2, "标题", "酒店系统的密码是 hunter2!"));
        JSONObject saved = store.explicitAction("explicitSave", new JSONObject().put("operationId", "1").put("text", "外婆电话 138\u200b1234\u200b5678"), true);
        assertEquals("外婆电话 (number omitted)", store.explicit.get(saved.getString("id"), true, true).getString("body"));
        JSONObject order = store.explicitAction("explicitSave", new JSONObject().put("operationId", "2").put("text", "订单号 2026122500012345"), true);
        assertEquals("订单号 2026122500012345", store.explicit.get(order.getString("id"), true, true).getString("body"));
        assertThrows(IllegalArgumentException.class, () -> store.explicitAction("explicitSave",
                new JSONObject().put("operationId", "3").put("text", "密码是 hunter2!"), true));
        // The quote is found in the user's own words although the stored text is masked, and a retry is the same entry.
        JSONObject turn = new JSONObject().put("thread", "t").put("turn", "u").put("speaker", "user")
                .put("text", "记住，老周的电话是 13912345678").put("quote", "老周的电话是 13912345678").put("allowUse", true);
        JSONObject first = store.explicitAction("remember", turn, false);
        assertEquals("老周的电话是 (number omitted)", store.explicit.get(first.getString("id"), true, true).getString("body"));
        assertFalse(store.explicitAction("remember", turn, false).getBoolean("created"));
    }

    @Test public void theAgentTimelineFollowsTheSameExclusionsAndNamesItsRecords() throws Exception {
        MemoryStore store = store();
        LibraryControls controls = new LibraryControls(store);
        JSONObject kept = ingest(store, "老周", "酒店今天要报人数了，你们几个人来杭州");
        JSONObject hidden = ingest(store, "老周", "周五的聚餐改到城西的小馆子了");
        store.getWritableDatabase().execSQL("INSERT INTO recall_exclusions(id) VALUES(?)", new Object[]{hidden.getString("id")});
        JSONObject agent = controls.call("timeline", new JSONObject().put("today", true).put("limit", 1), false);
        assertEquals(1, agent.getJSONArray("items").length());
        assertFalse("filtered before paging", agent.getBoolean("more"));
        assertEquals(1, agent.getJSONObject("today").getInt("notification"));
        assertEquals(kept.getString("ref"), agent.getJSONArray("items").getJSONObject(0).getString("sourceRef"));
        assertEquals(2, controls.call("timeline", new JSONObject(), true).getJSONArray("items").length());
    }

    @Test public void profileWritesAnswerOnlyForThemselves() throws Exception {
        MemoryStore store = store();
        LibraryControls controls = new LibraryControls(store);
        controls.call("profileSet", new JSONObject().put("key", "allergy").put("value", "花生").put("allowUse", false), true);
        controls.call("profileSet", new JSONObject().put("key", "diet").put("value", "不吃香菜"), true);
        for (JSONObject write : List.of(new JSONObject().put("key", "city").put("value", "杭州"), new JSONObject().put("key", "city").put("value", "")))
            assertFalse(controls.call("profileSet", write, false).toString().contains("花生"));
        JSONArray shared = controls.call("profileSet", new JSONObject(), false).getJSONArray("items");
        assertEquals("diet", shared.getJSONObject(0).getString("key"));
        assertEquals(1, shared.length());
        store.configure(new JSONObject().put("queryEnabled", false));
        assertEquals(0, controls.call("profileSet", new JSONObject(), false).getJSONArray("items").length());
    }

    @Test public void linesGoWithTheLastStoredRecordThatHoldsThem() throws Exception {
        MemoryStore store = store();
        String shared = "每周三晚上七点在城西羽毛球馆集合";
        JSONObject a = ingest(store, "球友群", shared + "\n老周带球"), b = ingest(store, "球友群", shared + "\n小林带水和毛巾过来");
        long all = count(store, "line_store");
        store.delete(a.getString("id"));
        store.forget(b.getString("id"));
        store.restore(a.getString("id"));
        assertTrue("a deleted record keeps its lines while it can still come back",
                store.fullText(store.read(a.getString("id"), false).getString("lines")).contains(shared));
        assertTrue(count(store, "line_store") < all);
        store.forget(a.getString("id"));
        assertEquals(0, count(store, "line_store"));
    }

    @Test public void clearingCapturesTakesRemindersWithIt() throws Exception {
        MemoryStore store = store();
        ingest(store, "老周", "酒店今天要报人数了，你们几个人来杭州");
        long generation = store.config().getLong("generation"), reminder = store.saveNudge("message", "老周", "回老周人数", "", "上下文", store.now());
        store.nudgeCard(reminder, "memory.nudge." + reminder);
        store.explicitAction("explicitSave", new JSONObject().put("operationId", "1").put("text", "订酒店喜欢安静的房间"), true);
        String job = store.queueGeneration("brief", "输入", null);
        store.clearCaptures();
        assertEquals(0, count(store, "nudges"));
        assertFalse(store.hasNudge(reminder));
        assertThrows(IllegalStateException.class, () -> store.jobInput(job));
        assertNull("a capture already on its way is dropped",
                store.ingest(SOURCE, "notification", "老周", "还是同一家酒店，明天早上九点出发", generation));
        assertEquals(1, store.explicitPage(10).length());
        assertTrue(ProactiveNotice.expiringCards(store).toString().contains("memory.nudge." + reminder));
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

    private static JSONObject fromRecord(JSONObject record, int revision, String quote, String operation) throws Exception {
        return new JSONObject().put("kind", "memory").put("action", "create").put("captureId", record.getString("id"))
                .put("captureRevision", revision).put("text", quote).put("operationId", operation);
    }

    @Test public void anExcerptOfARecordFollowsThatRecord() throws Exception {
        MemoryStore store = store();
        var library = new PersonalLibrary(store);
        JSONObject record = ingest(store, "老周", "酒店今天要报人数了，你们几个人来杭州");
        String id = record.getString("id");
        int revision = store.read(id, false).getInt("revision");
        JSONObject kept = library.excerpt(fromRecord(record, revision, "酒店今天要报人数了", "one"), true);
        assertTrue("the phone's own page allows use unless the user unticks it", kept.getBoolean("allowUse"));
        JSONObject read = store.explicit.get(kept.getString("id"), false, true);
        assertEquals(id, read.getString("captureId"));
        assertEquals("capture", read.getString("source"));
        assertEquals("never the user's own statement", "reference", read.getString("speaker"));
        assertFalse(read.has("noteId") || read.getBoolean("sourceModified") || read.getBoolean("sourceRemoved"));
        assertEquals("NOTE_EXCERPT_REQUIRED", assertThrows(IllegalArgumentException.class,
                () -> library.excerpt(fromRecord(record, revision, "酒店明天要报人数", "two"), true)).getMessage());
        assertEquals("NOTE_CHANGED", assertThrows(IllegalStateException.class,
                () -> library.excerpt(fromRecord(record, revision + 1, "酒店今天要报人数了", "three"), true)).getMessage());

        store.update(id, revision, "老周", "改成下周再报人数");
        read = store.explicit.get(kept.getString("id"), false, true);
        assertEquals("酒店今天要报人数了", read.getString("body"));
        assertTrue(read.getBoolean("sourceModified"));
        store.prune();
        assertTrue("the saved library does not decide about a record", store.explicit.get(kept.getString("id"), false, true).getBoolean("sourceModified"));

        store.delete(id);
        assertThrows(IllegalArgumentException.class, () -> store.explicit.get(kept.getString("id"), false, true));
        assertTrue(store.explicit.get(kept.getString("id"), true, true).getBoolean("sourceRemoved"));
        store.restore(id);
        read = store.explicit.get(kept.getString("id"), true, true);
        assertFalse(read.getBoolean("sourceRemoved"));
        assertFalse("use is not turned back on by itself", read.getBoolean("allowUse"));
    }

    /** A saved screenshot, whose words are in its summary and description. */
    @Test public void aSavedScreenshotCanBeQuotedToo() throws Exception {
        MemoryStore store = store();
        new NotebookStore(context).list();
        String image = "a".repeat(64);
        org.agentos.notebook.NotebookStorageTest.savedScreenshot(context, image, new byte[]{1, 2, 3}, "海边的房间，可以看日出");
        var library = new PersonalLibrary(store);
        JSONObject item = library.saved("", 5, 0).getJSONObject(0);
        assertEquals("screenshot", item.getString("kind"));
        JSONObject kept = library.excerpt(new JSONObject().put("noteId", image).put("noteRevision", item.getInt("revision"))
                .put("text", "可以看日出").put("operationId", "s"), true);
        JSONObject read = store.explicit.get(kept.getString("id"), false, true);
        assertEquals("screenshot|可以看日出", read.getString("noteKind") + "|" + read.getString("body"));
        library.write(new JSONObject().put("kind", "memory").put("action", "edit").put("id", kept.getString("id"))
                .put("revision", 1).put("image", image));
        read = store.explicit.get(kept.getString("id"), false, true);
        assertEquals(image, read.getString("image"));
        assertEquals("describing an excerpt keeps its source", image, read.getString("noteId"));
    }

    @Test public void clearingRecordsKeepsWhatTheUserChoseToRemember() throws Exception {
        MemoryStore store = store();
        JSONObject record = ingest(store, "老周", "酒店今天要报人数了，你们几个人来杭州");
        int revision = store.read(record.getString("id"), false).getInt("revision");
        var library = new PersonalLibrary(store);
        JSONObject kept = library.write(fromRecord(record, revision, "酒店今天要报人数了", "one"));
        store.clearCaptures();
        JSONObject read = store.explicit.get(kept.getString("id"), false, true);
        assertEquals("酒店今天要报人数了", read.getString("body"));
        assertTrue(read.getBoolean("sourceRemoved"));
        assertEquals("agent-capture", read.getString("source"));
        store.configure(new JSONObject().put("queryEnabled", false));
        assertThrows("the Agent cannot quote records it may not read", SecurityException.class,
                () -> library.write(fromRecord(record, revision, "酒店今天要报人数了", "two")));
    }

    @Test public void theAgentDescribesAMemoryWithoutRewritingIt() throws Exception {
        MemoryStore store = store();
        var library = new PersonalLibrary(store);
        JSONObject saved = library.write(new JSONObject().put("kind", "memory").put("action", "create").put("operationId", "d")
                .put("text", "喜欢靠窗的座位").put("category", "travel"));
        String id = saved.getString("id");
        assertEquals("travel", store.explicit.get(id, false, true).getString("category"));
        library.write(new JSONObject().put("kind", "memory").put("action", "edit").put("id", id).put("revision", 1).put("category", "preference"));
        JSONObject read = store.explicit.get(id, false, true);
        assertEquals("preference|喜欢靠窗的座位|2", read.getString("category") + "|" + read.getString("body") + "|" + read.getInt("revision"));
        library.write(new JSONObject().put("kind", "memory").put("action", "edit").put("id", id).put("revision", 2)
                .put("text", "喜欢靠过道的座位").put("category", ""));
        read = store.explicit.get(id, false, true);
        assertEquals("喜欢靠过道的座位|3", read.getString("body") + "|" + read.getInt("revision"));
        assertFalse(read.has("category"));
        JSONObject unknown = new JSONObject().put("kind", "memory").put("text", "早餐不要咖啡").put("image", "c".repeat(64));
        assertEquals("INVALID_MEMORY_IMAGE", assertThrows(IllegalArgumentException.class, () -> library.write(
                new JSONObject(unknown.toString()).put("action", "create").put("operationId", "e"))).getMessage());
        assertEquals("INVALID_MEMORY_IMAGE", assertThrows(IllegalArgumentException.class, () -> library.write(
                new JSONObject(unknown.toString()).put("action", "edit").put("id", id).put("revision", 3))).getMessage());
        assertEquals("nothing of a refused change is kept", 3, store.explicit.get(id, false, true).getInt("revision"));
    }

    @Test public void onlyGrantsTravelTheConfirmedRoute() throws Exception {
        MemoryStore store = store();
        LibraryControls controls = new LibraryControls(store);
        JSONObject detail = new JSONObject().put("key", "diet").put("value", "不吃香菜").put("allowUse", true);
        assertThrows(SecurityException.class, () -> controls.call("profileSet", detail, false));
        assertTrue(controls.confirmed("profileSet", detail).getBoolean("allowed"));
        assertTrue(store.agentProfileFor("你好").getString("text").contains("不吃香菜"));
        assertThrows(SecurityException.class, () -> controls.call("personAllow", new JSONObject().put("name", "老周").put("allowed", true), false));
        assertTrue(controls.confirmed("personAllow", new JSONObject().put("name", "老周").put("allowed", true)).getBoolean("allowed"));
        for (String other : new String[]{"timeline", "clearCaptures", "setup", "planImport"})
            assertThrows(IllegalArgumentException.class, () -> controls.confirmed(other, new JSONObject()));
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

    private static String calendar(String... lines) {
        return "BEGIN:VCALENDAR\r\n" + String.join("\r\n", lines) + "\r\nEND:VCALENDAR";
    }

    private static JSONObject imported(LibraryControls controls, String file) throws Exception {
        return controls.call("planImport", new JSONObject().put("ics", file), true);
    }

    @Test public void aDateThatDoesNotExistIsSkippedNotMoved() throws Exception {
        MemoryStore store = store();
        JSONObject result = imported(new LibraryControls(store), calendar(
                "BEGIN:VEVENT", "SUMMARY:不存在的一天", "DTSTART:20270230T090000", "DTEND:20270230T100000", "END:VEVENT",
                "BEGIN:VEVENT", "SUMMARY:闰日", "DTSTART;TZID=UTC:20280229T090000", "DTEND;TZID=UTC:20280229T100000", "END:VEVENT"));
        assertEquals(1, result.getInt("skipped"));
        assertEquals(1, result.getJSONArray("items").length());
        assertEquals(1, store.explicitPage(10).length());
        JSONObject leapDay = store.explicitPage(10).getJSONObject(0);
        assertEquals("闰日", leapDay.getString("body"));
        assertEquals("2028-02-29T09:00", leapDay.getJSONObject("schedule").getString("start"));
    }

    @Test public void aMovedInstanceOfARecurringEventIsSkippedWithItsSeries() throws Exception {
        MemoryStore store = store();
        JSONObject result = imported(new LibraryControls(store), calendar(
                "BEGIN:VEVENT", "UID:weekly", "SUMMARY:周会", "RRULE:FREQ=WEEKLY", "DTSTART:20270305T090000", "DTEND:20270305T100000", "END:VEVENT",
                "BEGIN:VEVENT", "UID:weekly", "RECURRENCE-ID:20270305T090000", "SUMMARY:周会", "DTSTART:20270305T100000", "DTEND:20270305T110000", "END:VEVENT"));
        assertEquals(2, result.getInt("skipped"));
        assertEquals(0, result.getJSONArray("items").length());
        assertEquals(0, store.explicitPage(10).length());
    }

    @Test public void aCalendarWithNothingToImportSaysHowMuchItSkipped() throws Exception {
        LibraryControls controls = new LibraryControls(store());
        String birthday = calendar("BEGIN:VEVENT", "SUMMARY:生日", "DTSTART;VALUE=DATE:20270307", "END:VEVENT");
        JSONObject result = imported(controls, birthday);
        assertEquals(0, result.getJSONArray("items").length());
        assertEquals(1, result.getInt("skipped"));
        assertThrows("a grant is still refused", SecurityException.class, () -> controls.call("planImport",
                new JSONObject().put("ics", birthday).put("allowUse", true), false));
        String[] tooMany = new String[51];
        java.util.Arrays.fill(tooMany, String.join("\r\n", "BEGIN:VEVENT", "SUMMARY:x", "DTSTART:20270305T090000", "DTEND:20270305T100000", "END:VEVENT"));
        for (String file : List.of("", "not a calendar", calendar(), "BEGIN:VCALENDAR\r\nBEGIN:VEVENT\r\nSUMMARY:x", calendar(tooMany)))
            assertEquals("INVALID_PLAN_IMPORT", assertThrows(file, IllegalArgumentException.class, () -> imported(controls, file)).getMessage());
        assertThrows(IllegalArgumentException.class, () -> controls.call("planImport", new JSONObject().put("events", new JSONArray()), true));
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
        JSONObject before = controls.configure(new JSONObject().put("retentionDays", 7)
                .put("library", new JSONObject().put("appearance", "light")));
        Shadows.shadowOf(context.getSystemService(android.app.NotificationManager.class)).setNotificationsEnabled(false);
        for (String refused : List.of("{'retentionDays':31,'library':{'appearance':'dark'}}", "{'retentionDays':5,'library':{'appearance':'neon'}}",
                "{'retentionDays':5,'library':{'appearance':'dark','placeReminders':true}}")) {
            assertThrows(refused, Exception.class, () -> controls.configure(new JSONObject(refused)));
            JSONObject after = controls.configure(new JSONObject());
            assertEquals(refused, 7, after.getInt("retentionDays"));
            assertEquals(refused, before.getJSONObject("library").toString(), after.getJSONObject("library").toString());
        }
        assertEquals(0, controls.call("reminders", new JSONObject(), false).getJSONArray("nearby").length());
    }

    private void locked(boolean locked) {
        Shadows.shadowOf(context.getSystemService(KeyguardManager.class)).setKeyguardLocked(locked);
        if (locked) return;
        context.sendBroadcast(new android.content.Intent(android.content.Intent.ACTION_USER_PRESENT));
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
    }

    private static void drain() throws Exception {
        for (int i = 0; i < 3; i++) {
            Proactive.io.submit(() -> { }).get();
            ProactiveNotice.FEED.submit(() -> { }).get();
        }
    }

    @Test public void aLockedPhoneTakesOnlySwitches() throws Exception {
        MemoryStore store = store();
        locked(true);
        for (String other : List.of("sources", "retentionDays", "invitationCards", "unknown"))
            assertNull(other, MemoryOpenAccessProvider.whileLocked(store, "configure", new JSONObject().put("queryEnabled", false).put(other, false)));
        assertNull(MemoryOpenAccessProvider.whileLocked(store, "configure", new JSONObject().put("queryEnabled", true)));
        assertNull(MemoryOpenAccessProvider.whileLocked(store, "configure", new JSONObject()));
        assertTrue("a refused request changes nothing", store.prefs.getBoolean("queryEnabled", false));
        for (String key : List.of("agentBoard", "agentProfile")) {
            assertNotNull(MemoryOpenAccessProvider.whileLocked(store, "configure", new JSONObject().put(key, false)));
            assertFalse("off at once: " + key, store.prefs.getBoolean(key, true));
        }
    }

    @Test public void theFirstReadingAfterTheUnlockSettlesTheWithdrawal() throws Exception {
        MemoryStore store = store();
        store.explicitAction("explicitSave", new JSONObject().put("operationId", "1").put("text", "订酒店喜欢安静的房间"), true);
        assertEquals(1, store.agentQuery("search", new JSONObject().put("query", "安静")).getJSONArray("items").length());
        Shadows.shadowOf(context.getSystemService(KeyguardManager.class)).setKeyguardLocked(true);
        store.withdraw(new JSONObject().put("queryEnabled", false));
        Shadows.shadowOf(context.getSystemService(KeyguardManager.class)).setKeyguardLocked(false);
        assertTrue(store.prefs.contains("withdrawn"));
        assertThrows(SecurityException.class, () -> store.agentQuery("search", new JSONObject().put("query", "安静")));
        assertFalse(store.prefs.contains("withdrawn"));
        assertFalse(store.explicit.shared());
        // Switched on again afterwards, it stays on.
        store.withdraw(new JSONObject().put("queryEnabled", false));
        store.configure(new JSONObject().put("queryEnabled", true));
        store.getReadableDatabase();
        assertTrue(store.granted("queryEnabled"));
    }

    @Test public void aWithdrawalThatCannotBeSettledIsKeptAndNothingIsRead() throws Exception {
        MemoryStore store = store();
        store.prefs.edit().putString("withdrawn", "{\"queryEnabled\":false,\"sources\":false}").commit();
        for (int i = 0; i < 2; i++)
            assertEquals("MEMORY_WITHDRAWAL_FAILED", assertThrows(IllegalStateException.class,
                    () -> store.agentQuery("board", new JSONObject())).getMessage());
        assertTrue(store.prefs.contains("withdrawn"));
        store.prefs.edit().putString("withdrawn", "{\"queryEnabled\":false}").commit();
        assertThrows(SecurityException.class, () -> store.agentQuery("board", new JSONObject()));
        assertFalse(store.prefs.contains("withdrawn"));
    }

    @Test public void whatIsReadWhilePermissionIsWithdrawnIsNotReturned() throws Exception {
        MemoryStore store = store();
        assertEquals("read", store.withGrant("queryEnabled", () -> "read"));
        for (String key : List.of("queryEnabled", "agentBoard", "agentProfile")) {
            assertThrows(key, SecurityException.class, () -> store.withGrant("queryEnabled", () -> {
                store.configure(new JSONObject().put(key, false));
                store.configure(new JSONObject().put(key, true));
                return "read";
            }));
        }
        assertThrows(SecurityException.class, () -> store.withCurrentGrants(() -> store.explicitAction("explicitRevokeAll", new JSONObject(), false)));
        assertThrows(LibraryAccess.LockedException.class, () -> store.withGrant("queryEnabled", () -> {
            locked(true);
            return "read";
        }));
    }

    @Test public void leavingOutForAgentOpensNothing() throws Exception {
        MemoryStore store = store();
        store.saveBoard(store.now() - 1000, new JSONObject().put("active", new JSONArray().put(new JSONObject()
                .put("name", "秋季展览").put("state", "布展中"))).put("done", new JSONArray()));
        store.saveProfile(store.now() - 1000, new JSONObject().put("people", new JSONArray()).put("me", new JSONArray()
                .put(new JSONObject().put("item", "不吃香菜").put("kind", "habit"))));
        MemoryStore.instance = store;
        assertTrue(store.query("board", new JSONObject(), false).toString().contains("秋季展览"));
        assertTrue(store.agentQuery("board", new JSONObject()).toString().contains("秋季展览"));
        store.configure(new JSONObject().put("agentBoard", false).put("agentProfile", false));
        var open = Robolectric.buildContentProvider(MemoryOpenAccessProvider.class).create().get();
        for (JSONObject request : List.of(new JSONObject(), new JSONObject().put("forAgent", false), new JSONObject().put("forAgent", true)))
            for (String method : List.of("board", "profile")) {
                assertEquals("", store.agentQuery(method, request).getString("text"));
                JSONObject answer = new JSONObject(open.call(method, request.toString(), null).getString("result"));
                assertTrue(answer.toString(), answer.getBoolean("ok"));
                assertEquals(method, "", answer.getJSONObject("result").getString("text"));
            }
        assertTrue("the phone's own page still shows it", store.query("board", new JSONObject(), false).toString().contains("秋季展览"));
    }

    @Test public void aSourceDeletedAndRestoredAtOnceStillTakesPermissionWithIt() throws Exception {
        MemoryStore store = store();
        NotebookStore notes = new NotebookStore(context);
        var note = notes.saveNote(new JSONObject().put("title", "酒店").put("summary", "远离电梯的安静房间"));
        var library = new PersonalLibrary(store);
        JSONObject request = new JSONObject().put("noteId", note.id).put("noteRevision", 1).put("text", "远离电梯");
        String id = library.excerpt(request.put("operationId", "one"), true).getString("id");
        assertEquals(1, store.agentQuery("search", new JSONObject().put("query", "电梯")).getJSONArray("items").length());
        notes.removeEntries(List.of(note.id));
        notes.restoreEntries(List.of(note.id));
        assertEquals(0, store.agentQuery("search", new JSONObject().put("query", "电梯")).getJSONArray("items").length());
        JSONObject kept = store.explicit.get(id, true, true);
        assertFalse(kept.getBoolean("allowUse"));
        assertFalse("the source itself is back", kept.getBoolean("sourceRemoved"));
        // Allowed again by the user, and an excerpt taken only now: both count from the deletions so far.
        store.explicitAction("explicitManage", new JSONObject().put("id", id).put("revision", kept.getInt("revision"))
                .put("action", "use").put("allowUse", true), true);
        String later = library.excerpt(request.put("operationId", "two"), true).getString("id");
        notes.saveNote(new JSONObject().put("title", "别的变化"));
        store.agentQuery("search", new JSONObject().put("query", "电梯"));
        for (String current : List.of(id, later)) assertTrue(store.explicit.get(current, true, true).getBoolean("allowUse"));
    }

    /** A request during which the source goes: after the excerpts were settled with it, before anything is returned. */
    private static JSONObject citing(String action, String id, int revision, Runnable meanwhile) throws Exception {
        JSONObject ref = new JSONObject().put("id", id).put("revision", revision);
        JSONObject request = new JSONObject() {
            @Override public JSONArray getJSONArray(String name) throws org.json.JSONException {
                meanwhile.run();
                return super.getJSONArray(name);
            }
        };
        return action.equals("checkMany") ? request.put("action", action).put("groups", new JSONArray().put(new JSONArray().put(ref)))
                : request.put("action", action).put("refs", new JSONArray().put(ref));
    }

    private static int cited(MemoryStore store, JSONObject request) throws Exception {
        JSONObject answer = store.citation(request);
        return answer.has("counts") ? answer.getJSONArray("counts").getInt(0) : answer.getJSONArray("items").length();
    }

    @Test public void aSourceDeletedWhileItsExcerptIsCitedIsNotReturned() throws Exception {
        MemoryStore store = store();
        NotebookStore notes = new NotebookStore(context);
        var library = new PersonalLibrary(store);
        for (String action : List.of("read", "check", "checkMany")) {
            var note = notes.saveNote(new JSONObject().put("title", "酒店 " + action).put("summary", "远离电梯的安静房间"));
            String id = library.excerpt(new JSONObject().put("noteId", note.id).put("noteRevision", 1).put("text", "远离电梯")
                    .put("operationId", action), true).getString("id");
            int revision = store.explicit.get(id, false, true).getInt("revision");
            assertEquals(action, 1, cited(store, citing(action, id, revision, () -> { })));
            var reads = new java.util.concurrent.atomic.AtomicInteger();
            assertEquals(action, 0, cited(store, citing(action, id, revision, () -> {
                if (reads.getAndIncrement() > 0) return;
                try { notes.removeEntries(List.of(note.id)); } catch (java.io.IOException failure) { throw new AssertionError(failure); }
            })));
            assertEquals("read again after the deletion", 2, reads.get());
        }
        // A library that never stops changing is an error, not an old answer.
        assertEquals("MEMORY_SOURCES_CHANGING", assertThrows(IllegalStateException.class,
                () -> cited(store, citing("read", "m-none", 1, () -> {
                    try { notes.saveNote(new JSONObject().put("title", "又一条")); } catch (Exception failure) { throw new AssertionError(failure); }
                }))).getMessage());
    }

    @Test public void clearingWhileABriefIsWrittenCancelsIt() throws Exception {
        MemoryStore store = store();
        store.configure(new JSONObject().put("nudges", true));
        OutgoingGate before = OutgoingGate.reminder(store, "evening", null);
        store.clearCaptures();
        assertEquals(OutgoingGate.Verdict.CANCELLED, before.check());
        assertEquals(-1, ProactiveNotice.deliver(context, store, "evening", "明天", "交房租", "", "", store.now(), null, before));
        assertEquals(0, count(store, "nudges"));
        long id = ProactiveNotice.deliver(context, store, "evening", "明天", "交房租", "", "", store.now(), null,
                OutgoingGate.reminder(store, "evening", null));
        drain();
        var shown = Shadows.shadowOf(context.getSystemService(android.app.NotificationManager.class));
        assertEquals(1, shown.size());
        assertTrue(store.hasNudge(id));
    }

    @Test public void theGateAnswersEachReasonAndNeverThrowsForALock() throws Exception {
        MemoryStore store = store();
        store.configure(new JSONObject().put("nudges", true).put("feedCards", true));
        long id = store.saveNudge("evening", "明天", "交房租", "", "", store.now());
        OutgoingGate gate = OutgoingGate.reminder(store, "evening", null).saved(id);
        assertEquals(OutgoingGate.Verdict.SEND, gate.onHome().check());
        store.configure(new JSONObject().put("feedCards", false));
        assertEquals(OutgoingGate.Verdict.CANCELLED, gate.onHome().check());
        assertEquals(OutgoingGate.Verdict.SEND, gate.check());
        locked(true);
        assertEquals(OutgoingGate.Verdict.LOCKED, gate.check());
        assertEquals("a raw event does not wait", OutgoingGate.Verdict.CANCELLED, OutgoingGate.event(store).check());
        locked(false);
        for (String key : List.of("nudges", "enabled")) {
            store.configure(new JSONObject().put(key, false));
            assertEquals(key, OutgoingGate.Verdict.CANCELLED, gate.check());
            assertEquals("an event needs no reminder switch", OutgoingGate.Verdict.SEND, OutgoingGate.event(store).check());
            store.configure(new JSONObject().put(key, true));
        }
        yesterday(gate);
        assertEquals("a brief about tomorrow is not sent the day after", OutgoingGate.Verdict.CANCELLED, gate.check());
        assertEquals("one already shown stays", OutgoingGate.Verdict.SEND, gate.standing());
        store.discardNudge(id);
        assertEquals(OutgoingGate.Verdict.CANCELLED, gate.standing());
    }

    private static void yesterday(OutgoingGate gate) throws Exception {
        var evening = OutgoingGate.class.getDeclaredField("evening");
        evening.setAccessible(true);
        evening.set(gate, java.time.LocalDate.now().minusDays(1));
    }

    @Test public void aReminderWaitsForTheUnlockAndIsShownOnce() throws Exception {
        MemoryStore store = store();
        store.configure(new JSONObject().put("nudges", true));
        var shown = Shadows.shadowOf(context.getSystemService(android.app.NotificationManager.class));
        long id = store.saveNudge("message", "老周", "回老周人数", "", "", store.now());
        var sends = new java.util.concurrent.atomic.AtomicInteger();
        var display = new ProactiveNotice.Display(context, store, id, OutgoingGate.reminder(store, "message", null).saved(id));
        locked(true);
        Proactive.io.submit(() -> display.publish(Proactive.io, sends::incrementAndGet)).get();
        assertEquals(0, sends.get());
        // Written while locked: nothing is saved yet, and nothing is lost.
        assertEquals(-1, ProactiveNotice.deliver(context, store, "message", "小林", "带羽毛球", "", "", 1, null,
                OutgoingGate.reminder(store, "message", null)));
        locked(false);
        drain();
        assertEquals(1, sends.get());
        assertTrue(store.hasNudge(id));
        assertEquals(2, count(store, "nudges"));
        locked(true);
        locked(false);
        drain();
        assertEquals(1, sends.get());
        assertEquals(1, shown.size());
    }

    /** Home, which can have the phone locked while it takes a card. */
    public static final class Home extends android.content.ContentProvider {
        static final List<String> CALLS = new java.util.concurrent.CopyOnWriteArrayList<>();
        static Runnable onPublish = () -> { };
        @Override public boolean onCreate() { return true; }
        @Override public Bundle call(String method, String arg, Bundle extras) {
            CALLS.add(method);
            if (method.equals("feed/publish") || method.equals("publish")) onPublish.run();
            Bundle answer = new Bundle();
            answer.putString("result", "{\"ok\":true,\"result\":{}}");
            return answer;
        }
        @Override public Cursor query(android.net.Uri u, String[] p, String s, String[] a, String o) { return null; }
        @Override public String getType(android.net.Uri u) { return null; }
        @Override public android.net.Uri insert(android.net.Uri u, ContentValues v) { return null; }
        @Override public int delete(android.net.Uri u, String s, String[] a) { return 0; }
        @Override public int update(android.net.Uri u, ContentValues v, String s, String[] a) { return 0; }
    }

    private static void answering(String authority, Runnable onPublish) {
        Home.CALLS.clear();
        Home.onPublish = onPublish;
        org.robolectric.shadows.ShadowContentResolver.registerProviderInternal(authority, new Home());
    }

    private void feed(MemoryStore store, long id, OutgoingGate gate) throws Exception {
        ProactiveNotice.FEED.submit(() -> LibraryAccess.attempt(context, ProactiveNotice.FEED, () -> ProactiveNotice.feed(
                context, store, id, "evening", "明天", "交房租", store.now(), null, gate))).get();
    }

    @Test public void aCardIsSentOnceHoweverTheLockFalls() throws Exception {
        MemoryStore store = store();
        store.configure(new JSONObject().put("nudges", true).put("feedCards", true));
        long id = store.saveNudge("evening", "明天", "交房租", "", "", store.now());
        OutgoingGate gate = OutgoingGate.reminder(store, "evening", null).saved(id).onHome();
        answering(FeedCards.AUTHORITY, () -> Shadows.shadowOf(context.getSystemService(KeyguardManager.class)).setKeyguardLocked(true));
        locked(true);
        feed(store, id, gate);
        assertEquals("nothing leaves a locked phone", List.of(), Home.CALLS);
        locked(false);
        ProactiveNotice.FEED.submit(() -> { }).get();
        assertEquals(List.of("feed/publish"), Home.CALLS);
        locked(false);
        drain();
        assertEquals("locked during the call: settled after the unlock, never sent again", List.of("feed/publish"), Home.CALLS);
        assertEquals("memory.brief." + id, store.nudge(id).getString("card"));
        assertTrue(ProactiveNotice.expiringCards(store).has("memory.brief." + id));
    }

    @Test public void aCardPublishedWhileItsReminderIsClearedComesDown() throws Exception {
        MemoryStore store = store();
        store.configure(new JSONObject().put("nudges", true).put("feedCards", true));
        long id = store.saveNudge("evening", "明天", "交房租", "", "", store.now());
        answering(FeedCards.AUTHORITY, () -> {
            try { store.clearCaptures(); } catch (Exception failure) { throw new AssertionError(failure); }
        });
        feed(store, id, OutgoingGate.reminder(store, "evening", null).saved(id).onHome());
        drain();
        assertEquals("feed/publish", Home.CALLS.get(0));
        assertTrue(Home.CALLS.toString(), Home.CALLS.contains("feed/retract"));
        assertEquals(1, Home.CALLS.stream().filter("feed/publish"::equals).count());
        assertEquals(0, ProactiveNotice.expiringCards(store).length());
    }

    private static void events() throws Exception {
        var queue = EventSourceClient.class.getDeclaredField("IO");
        queue.setAccessible(true);
        for (int i = 0; i < 2; i++) ((java.util.concurrent.ExecutorService) queue.get(null)).submit(() -> { }).get();
    }

    @Test public void aCancelledNotificationEndsItsTicket() throws Exception {
        MemoryStore store = store();
        answering(EventSourceClient.PROVIDER.getAuthority(), () -> { });
        var ticket = store.invitations.posted("key", SOURCE, store.now(), false);
        OutgoingGate gate = OutgoingGate.event(store);
        store.clearCaptures();
        EventSourceClient.publish(context, "notification", new JSONObject(), gate,
                answer -> store.invitations.accepted(ticket, answer, "x"), () -> store.invitations.cancelled(ticket));
        events();
        assertEquals(List.of(), Home.CALLS);
        assertEquals("never an ordinary reminder", InvitationConflicts.Route.STALE, ticket.outcome.get());
        assertFalse(ticket.mayRemind());
    }

    @Test public void aNotificationEventNotSentBeforeTheLockIsDroppedWithItsTicket() throws Exception {
        MemoryStore store = store();
        LibraryAccess.onLock(context, () -> { });
        answering(EventSourceClient.PROVIDER.getAuthority(), () -> { });
        var queue = EventSourceClient.class.getDeclaredField("IO");
        queue.setAccessible(true);
        // Once the queue reaches the event while the phone is locked, once only after it has been unlocked again.
        for (boolean unlockedAgain : new boolean[]{false, true}) {
            var ticket = store.invitations.posted("key" + unlockedAgain, SOURCE, store.now(), false);
            var busy = new java.util.concurrent.CountDownLatch(1);
            ((java.util.concurrent.ExecutorService) queue.get(null)).submit(() -> { busy.await(); return null; });
            EventSourceClient.publish(context, "notification", new JSONObject().put("text", "原文"), OutgoingGate.event(store),
                    answer -> store.invitations.accepted(ticket, answer, "原文"), () -> store.invitations.cancelled(ticket));
            locked(true);
            context.sendBroadcast(new android.content.Intent(android.content.Intent.ACTION_SCREEN_OFF));
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
            if (unlockedAgain) locked(false);
            busy.countDown();
            events();
            assertEquals("never an ordinary reminder", InvitationConflicts.Route.STALE, ticket.outcome.get(5, java.util.concurrent.TimeUnit.SECONDS));
            assertFalse(ticket.mayRemind());
            locked(false);
            events();
            assertEquals("nothing is sent after the unlock", List.of(), Home.CALLS);
        }
        EventSourceClient.publish(context, "notification", new JSONObject(), OutgoingGate.event(store), null, null);
        events();
        assertEquals("the next notification is passed on as usual", List.of("publish"), Home.CALLS);
    }

    @Test public void aReminderEventHeldBackByTheLockIsSentOnceAfterIt() throws Exception {
        MemoryStore store = store();
        store.configure(new JSONObject().put("nudges", true));
        answering(EventSourceClient.PROVIDER.getAuthority(), () -> { });
        var answers = new java.util.concurrent.LinkedBlockingQueue<JSONObject>();
        OutgoingGate gate = OutgoingGate.reminder(store, "message", null);
        locked(true);
        EventSourceClient.publish(context, "memory_nudge", new JSONObject(), gate, answers::add, null);
        events();
        assertEquals(0, Home.CALLS.size() + answers.size());
        locked(false);
        events();
        assertEquals(List.of("publish"), Home.CALLS);
        assertTrue(answers.take().getBoolean("ok"));
        // The phone locks during the call: the outcome is known or not, but the event is not repeated.
        Home.onPublish = () -> { throw new IllegalStateException(LibraryAccess.LOCKED); };
        EventSourceClient.publish(context, "memory_nudge", new JSONObject(), gate, answers::add, null);
        events();
        locked(true);
        locked(false);
        events();
        assertEquals(List.of("publish", "publish"), Home.CALLS);
        assertEquals(0, answers.take().length());
    }
}
