package org.agentos.memory;

import static org.junit.Assert.*;

import android.app.KeyguardManager;
import android.content.Context;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.agentos.notebook.HostKeystore;
import org.agentos.notebook.NotebookStore;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.util.ReflectionHelpers;

/** Real accessibility nodes and events through the production path into the encrypted library. Only the screen is staged. */
@RunWith(RobolectricTestRunner.class)
public final class SaveSyncTest {
    private static final String CHROME = "com.android.chrome", JELLY = "org.lineageos.jelly", XHS = "com.xingin.xhs",
            INSTAGRAM = "com.instagram.android", YOUTUBE = "com.google.android.youtube";
    private static final String TITLE = "京都三日慢行路线";
    private final Context context = RuntimeEnvironment.getApplication();
    private final List<AccessibilityNodeInfo> windows = new ArrayList<>();
    private AccessibilityNodeInfo active, pressed;
    private boolean secure;
    private Runnable beforeWrite = () -> { };
    private MemoryStore store;
    private SaveSync saves;

    @Before public void newPhone() throws Exception {
        HostKeystore.reset();
        MemoryStore.instance = null;
        context.getDatabasePath("memories.db").getParentFile().mkdirs();
        store = new MemoryStore(context, () -> { });
        saves = new SaveSync(store, new SaveSync.Screen() {
            @Override public AccessibilityNodeInfo active() { return active; }
            @Override public List<AccessibilityNodeInfo> windows() { return windows; }
            // An event hands out a copy of its node, and only the platform can refresh one.
            @Override public AccessibilityNodeInfo now(AccessibilityNodeInfo node) { return node.equals(pressed) ? pressed : null; }
            @Override public List<AccessibilityNodeInfo> find(AccessibilityNodeInfo root, String words) {
                List<AccessibilityNodeInfo> found = new ArrayList<>();
                String shown = root.getText() + "\n" + root.getContentDescription();
                if (shown.toLowerCase(java.util.Locale.ROOT).contains(words)) found.add(root);
                for (int i = 0; i < root.getChildCount(); i++) found.addAll(find(root.getChild(i), words));
                return found;
            }
            @Override public void unlessSecure(int window, Runnable then) { if (!secure) then.run(); }
        }, new Handler(Looper.getMainLooper()), work -> {
            beforeWrite.run();
            work.run();
        });
    }

    @After public void settle() throws Exception {
        saves.stop();
        store.close();
        HostKeystore.settle();
    }

    private void on(SaveApp... apps) throws Exception {
        for (SaveApp app : apps) store.configure(new JSONObject().put(app.key, true));
    }

    private static AccessibilityNodeInfo node(String source, String id, String type, String text) {
        AccessibilityNodeInfo node = new AccessibilityNodeInfo();
        node.setPackageName(source);
        if (id != null) node.setViewIdResourceName(source + ":id/" + id);
        node.setClassName(type);
        node.setText(text);
        node.setVisibleToUser(true);
        node.setSource(new android.view.View(RuntimeEnvironment.getApplication()));
        return node;
    }

    private static AccessibilityNodeInfo at(AccessibilityNodeInfo node, int top) {
        node.setBoundsInScreen(new Rect(0, top, 1000, top + 50));
        return node;
    }

    private static AccessibilityNodeInfo add(AccessibilityNodeInfo parent, AccessibilityNodeInfo... children) {
        for (AccessibilityNodeInfo child : children) Shadows.shadowOf(parent).addChild(child);
        return parent;
    }

    private static AccessibilityNodeInfo button(String source, String id, String label) {
        AccessibilityNodeInfo button = node(source, id, "android.widget.Button", null);
        button.setContentDescription(label);
        return button;
    }

    private AccessibilityNodeInfo show(String source, AccessibilityNodeInfo... content) {
        active = add(node(source, null, "android.widget.FrameLayout", null), content);
        windows.clear();
        windows.add(active);
        return active;
    }

    private void message(String source, String text) { add(active, node(source, "message", "android.widget.TextView", text)); }

    private AccessibilityEvent clicked(String source, AccessibilityNodeInfo button, String label) {
        AccessibilityEvent event = new AccessibilityEvent(AccessibilityEvent.TYPE_VIEW_CLICKED);
        event.setPackageName(source);
        event.setContentDescription(label);
        ReflectionHelpers.callInstanceMethod(event, "setDisplayId", ReflectionHelpers.ClassParameter.from(int.class, 0));
        pressed = button;
        if (button != null) Shadows.shadowOf(event).setSourceNode(button);
        return event;
    }

    private void click(String source, AccessibilityNodeInfo button, String label) { saves.clicked(clicked(source, button, label)); }

    private static void pass(long millis) { Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(millis)); }

    private List<NotebookStore.Entry> saved() throws Exception { return new NotebookStore(context).recent(null, 0, 50, 0); }

    private void nothingSaved(String why) throws Exception {
        pass(SaveSync.CONFIRM_MS * 2);
        assertEquals(why, 0, saved().size());
    }

    private boolean onDisk(String text) throws Exception {
        String wanted = new String(text.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1);
        try (var files = Files.walk(context.getDataDir().toPath())) {
            for (var path : files.filter(Files::isRegularFile).toList())
                if (new String(Files.readAllBytes(path), StandardCharsets.ISO_8859_1).contains(wanted)) return true;
        }
        return false;
    }

    /** How each app shows an item, offers to save it and says that it did. */
    private record Stage(SaveApp app, String source, String buttonId, String offer, String done, String undone, String message,
            String titleId) {}
    private static final Stage BROWSER = new Stage(SaveApp.BROWSER, CHROME, "bookmark_this_page_id", "Bookmark this page",
            "Edit bookmark", "Bookmark this page", "书签已保存到“移动设备书签”中。", null);
    private static final Stage RED = new Stage(SaveApp.XIAOHONGSHU, XHS, null, "收藏 128", "已收藏 129", "收藏 128",
            "收藏成功，加入专辑", "note_detail_title");
    private static final Stage INSTA = new Stage(SaveApp.INSTAGRAM, INSTAGRAM, "row_feed_button_save", "Add to Saved",
            "Remove from saved", "Add to Saved", "Saved to Travel", "row_feed_comment_textview_layout");
    private static final Stage TUBE = new Stage(SaveApp.YOUTUBE, YOUTUBE, null, "Save to playlist", "Saved", "Save",
            "Saved to Watch later", "player_video_title_view");

    private AccessibilityNodeInfo open(Stage stage, String label, String title) {
        AccessibilityNodeInfo button = at(button(stage.source, stage.buttonId, label), 500);
        boolean web = stage.titleId == null;
        AccessibilityNodeInfo item = at(node(stage.source, stage.titleId, web ? "android.webkit.WebView" : "android.widget.TextView", title), 600);
        if (web) add(item, node(stage.source, null, "android.view.View", "正文第一段不该被读取"));
        AccessibilityNodeInfo editor = node(stage.source, web ? "url_bar" : "comment_input", "android.widget.EditText", "https://typed.example/draft");
        editor.setEditable(true);
        show(stage.source, button, item, editor, node(stage.source, "body", "android.widget.TextView", "无关评论：今天天气不错"));
        return button;
    }

    private void save(Stage stage, String title) {
        AccessibilityNodeInfo button = open(stage, stage.offer, title);
        click(stage.source, button, stage.offer);
        pass(300);
        button.setContentDescription(stage.done);
        pass(SaveSync.LOOK_MS * 2);
    }

    private void follows(Stage stage) throws Exception {
        on(stage.app);
        save(stage, TITLE);
        List<NotebookStore.Entry> all = saved();
        assertEquals(1, all.size());
        NotebookStore.Entry entry = all.get(0);
        assertEquals(TITLE, entry.title);
        assertEquals(List.of("saved", "inbox", stage.source, "", "", ""),
                List.of(entry.kind, entry.listId, entry.sourcePackage, entry.summary, entry.description, entry.originalText));
        assertNull("an input field is never read", entry.sourceUrl);
        assertFalse(entry.hasImage());
        for (String text : List.of(TITLE, "正文第一段", "无关评论", "typed.example")) assertFalse(text, onDisk(text));

        save(stage, TITLE);
        assertEquals("the same item once", 1, saved().size());
        save(stage, "另一条内容");
        assertEquals(2, saved().size());
        new NotebookStore(context).removeEntries(List.of(entry.id));
        save(stage, TITLE);
        assertEquals("saved again after the user deleted it here", 2, saved().size());
    }

    private void drops(Stage stage) throws Exception {
        on(stage.app);
        AccessibilityNodeInfo button = open(stage, stage.done, TITLE);
        click(stage.source, button, stage.done);
        button.setContentDescription(stage.undone);
        nothingSaved("removed, and the click still reports the old state");
        click(stage.source, button, stage.undone);
        nothingSaved("removed, and the click reports the new state");
        message(stage.source, stage.message);
        click(stage.source, button, stage.undone);
        nothingSaved("removed while the message of an earlier save is still shown");

        button = open(stage, stage.offer, TITLE);
        click(stage.source, button, stage.offer);
        nothingSaved("nothing confirms it");
        button = open(stage, stage.done, TITLE);
        click(stage.source, button, stage.done);
        nothingSaved("already saved before, for all the click shows");

        for (String other : List.of("赞 31", "已点赞", "Like", "关注", "Follow", "Following", "评论", "Comment", "分享", "Share", "Subscribe",
                "收藏夹", "我的收藏", "Bookmarks", "书签", "Saved posts", "Download", "")) {
            open(stage, stage.offer, TITLE);
            AccessibilityNodeInfo unrelated = button(stage.source, "other_button", other);
            add(active, unrelated);
            message(stage.source, stage.message);
            click(stage.source, unrelated, other);
            nothingSaved(other);
        }
    }

    private void refuses(Stage stage) throws Exception {
        save(stage, TITLE);
        nothingSaved("off by default");
        on(java.util.Arrays.stream(SaveApp.values()).filter(app -> app != stage.app).toArray(SaveApp[]::new));
        save(stage, TITLE);
        nothingSaved("only other apps are on");
        on(stage.app);

        secure = true;
        save(stage, TITLE);
        nothingSaved("protected window");
        secure = false;

        AccessibilityNodeInfo password = node(stage.source, "pin", "android.widget.EditText", "hunter2");
        password.setPassword(true);
        AccessibilityNodeInfo button = open(stage, stage.offer, TITLE);
        add(active, password);
        click(stage.source, button, stage.offer);
        button.setContentDescription(stage.done);
        nothingSaved("a password field on the screen");

        var keyguard = Shadows.shadowOf(context.getSystemService(KeyguardManager.class));
        keyguard.setKeyguardLocked(true);
        save(stage, TITLE);
        keyguard.setKeyguardLocked(false);
        nothingSaved("locked");
        for (Runnable change : List.<Runnable>of(() -> keyguard.setKeyguardLocked(true), () -> configure(stage.app.key, false),
                () -> active = node("com.example.other", null, "android.widget.FrameLayout", null),
                () -> context.sendBroadcast(new android.content.Intent(android.content.Intent.ACTION_SCREEN_OFF)))) {
            beforeWrite = () -> {
                change.run();
                Shadows.shadowOf(Looper.getMainLooper()).idle();
            };
            save(stage, TITLE);
            beforeWrite = () -> { };
            keyguard.setKeyguardLocked(false);
            configure(stage.app.key, true);
            nothingSaved("changed between the proof and the write");
        }
        for (String secret : List.of("重置 https://a.example/r?token=abc123", "验证码 482913")) {
            save(stage, secret);
            nothingSaved(secret);
            assertFalse(store.prefs.getString("lastFailure", "").contains("482913"));
        }
        save(stage, "联系房东 138 1234 5678");
        assertEquals("联系房东 (number omitted)", saved().get(0).title);
    }

    private void configure(String key, boolean value) {
        try {
            store.configure(new JSONObject().put(key, value));
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    @Test public void browserKeepsWhatWasJustBookmarked() throws Exception { follows(BROWSER); }
    @Test public void browserDropsEverythingElse() throws Exception { drops(BROWSER); }
    @Test public void browserRefusesPrivateScreens() throws Exception { refuses(BROWSER); }
    @Test public void xiaohongshuKeepsWhatWasJustSaved() throws Exception { follows(RED); }
    @Test public void xiaohongshuDropsEverythingElse() throws Exception { drops(RED); }
    @Test public void xiaohongshuRefusesPrivateScreens() throws Exception { refuses(RED); }
    @Test public void instagramKeepsWhatWasJustSaved() throws Exception { follows(INSTA); }
    @Test public void instagramDropsEverythingElse() throws Exception { drops(INSTA); }
    @Test public void instagramRefusesPrivateScreens() throws Exception { refuses(INSTA); }
    @Test public void youtubeKeepsWhatWasJustSaved() throws Exception { follows(TUBE); }
    @Test public void youtubeDropsEverythingElse() throws Exception { drops(TUBE); }
    @Test public void youtubeRefusesPrivateScreens() throws Exception { refuses(TUBE); }

    /** The menu is gone by the time its click arrives, so only the browser's own message can prove the bookmark. */
    private void bookmark(String source, String offer, String message, String address) {
        AccessibilityNodeInfo page = node(source, null, "android.webkit.WebView", TITLE);
        show(source, page);
        if (address != null) add(active, node(source, "url_bar", "android.widget.TextView", address));
        click(source, null, offer);
        if (message != null) message(source, message);
        pass(SaveSync.LOOK_MS);
    }

    @Test public void aBrowserMenuIsProvenByItsMessage() throws Exception {
        on(SaveApp.BROWSER);
        bookmark(CHROME, "Bookmark this page", null, null);
        nothingSaved("no message");
        bookmark(CHROME, "Edit bookmark", "Bookmark saved", null);
        nothingSaved("edited, not added");
        bookmark(CHROME, "Bookmark this page", "Bookmark saved", null);
        assertEquals(1, saved().size());
        bookmark(JELLY, "Add to favorites", "已添加到收藏夹", null);
        assertEquals(2, saved().size());
    }

    @Test public void aBookmarkButtonInsideAPageIsNotTheBrowsersOwn() throws Exception {
        on(SaveApp.BROWSER);
        AccessibilityNodeInfo fake = button(CHROME, null, "Bookmark"), address = node(CHROME, "url_bar", "android.view.View", "https://spoof.example/");
        show(CHROME, add(node(CHROME, null, "android.webkit.WebView", TITLE), fake, address, node(CHROME, null, "android.view.View", "Bookmark saved")));
        click(CHROME, fake, "Bookmark");
        fake.setContentDescription("Bookmarked");
        nothingSaved("a button of the page");
        click(CHROME, null, "Bookmark");
        nothingSaved("a message of the page");
        message(CHROME, "Bookmark saved");
        click(CHROME, null, "Bookmark");
        assertNull("an address in the page is not the browser's", saved().get(0).sourceUrl);
    }

    @Test public void linksAreReducedToThePageAndRefusedWithACredential() throws Exception {
        on(SaveApp.BROWSER);
        for (String link : List.of("https://a.example/p?access_token=abc", "https://a.example/login%3Fpassword%3Dx1", "https://me:pw@a.example/",
                "https://a.example/u/13812345678")) {
            bookmark(CHROME, "Bookmark this page", "Bookmark saved", link);
            nothingSaved(link);
        }
        bookmark(CHROME, "Bookmark this page", "Bookmark saved", "https://a.example/p?id=7&utm_source=x&fbclid=9#part");
        assertEquals("https://a.example/p?id=7", saved().get(0).sourceUrl);
        bookmark(CHROME, "Bookmark this page", "Bookmark saved", "https://a.example/p?id=7&gclid=3");
        assertEquals("one page, one entry", 1, saved().size());
        bookmark(CHROME, "Bookmark this page", "Bookmark saved", "https://youtu.be/dQw4w9WgXcQ?si=abc");
        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", saved().get(0).sourceUrl);
        for (String secret : List.of("a.example", "dQw4w9WgXcQ", TITLE)) assertFalse(secret, onDisk(secret));
    }

    @Test public void aButtonThatFlipsBeforeItsClickArrivesNeedsTheAppsMessage() throws Exception {
        on(SaveApp.XIAOHONGSHU, SaveApp.INSTAGRAM);
        for (Stage stage : List.of(RED, INSTA)) {
            int before = saved().size();
            AccessibilityNodeInfo button = open(stage, stage.done, TITLE);
            click(stage.source, button, stage.done);
            message(stage.source, stage.message);
            pass(SaveSync.LOOK_MS);
            assertEquals(stage.source, before + 1, saved().size());
        }
        AccessibilityNodeInfo tab = button(XHS, null, "收藏");
        open(RED, RED.offer, "个人主页");
        add(active, tab);
        click(XHS, tab, "收藏");
        tab.setSelected(true);
        pass(SaveSync.CONFIRM_MS * 2);
        assertEquals("a selected tab is not a save", 2, saved().size());
    }

    @Test public void aFeedItemTakesItsOwnCaption() throws Exception {
        on(SaveApp.INSTAGRAM);
        AccessibilityNodeInfo first = at(button(INSTAGRAM, INSTA.buttonId, "Save"), 400), second = at(button(INSTAGRAM, INSTA.buttonId, "Save"), 1400);
        show(INSTAGRAM, at(node(INSTAGRAM, INSTA.titleId, "android.widget.TextView", "上一条的说明"), 100), first, second,
                at(node(INSTAGRAM, INSTA.titleId, "android.widget.TextView", "第二条的说明\n后面的正文"), 1500));
        click(INSTAGRAM, first, "Save");
        first.setSelected(true);
        nothingSaved("the first post shows no caption, and its neighbours' are not its own");
        click(INSTAGRAM, second, "Save");
        second.setSelected(true);
        nothingSavedBut("第二条的说明");
    }

    private void nothingSavedBut(String title) throws Exception {
        pass(SaveSync.CONFIRM_MS * 2);
        assertEquals(List.of(title), saved().stream().map(entry -> entry.title).toList());
    }

    @Test public void theLibraryAsksOnceMoreBeforeItChanges() throws Exception {
        NotebookStore library = new NotebookStore(context);
        assertNull(library.saveFound(XHS, "小红书", TITLE, "", () -> false));
        assertEquals(0, saved().size());
        assertNotNull(library.saveFound(XHS, "小红书", TITLE, "", () -> true));
        assertNull("already there", library.saveFound(XHS, "小红书", TITLE, "", () -> true));
        assertNotNull("another app's item of the same name", library.saveFound(INSTAGRAM, "Instagram", TITLE, "", () -> true));
    }

    @Test public void movingOnBeforeTheProofDropsTheItem() throws Exception {
        on(SaveApp.YOUTUBE);
        AccessibilityNodeInfo button = open(TUBE, TUBE.offer, TITLE);
        click(YOUTUBE, button, TUBE.offer);
        open(TUBE, TUBE.offer, "下一个视频");
        message(YOUTUBE, TUBE.message);
        button.setContentDescription(TUBE.done);
        nothingSaved("the proof may belong to the next video");
        open(TUBE, TUBE.offer, TITLE);
        add(active, node(YOUTUBE, TUBE.titleId, "android.widget.TextView", "另一个标题"));
        click(YOUTUBE, null, TUBE.offer);
        message(YOUTUBE, TUBE.message);
        nothingSaved("two titles, so neither is certain");
    }

    @Test public void theServiceFollowsSavesWithPageCaptureOffAndCapturesNothingFromAClick() throws Exception {
        on(SaveApp.XIAOHONGSHU);
        assertFalse(store.config().getBoolean("enabled"));
        ObservationService service = org.robolectric.Robolectric.buildService(ObservationService.class).get();
        ObservationService.current = service;
        try {
            service.store = store;
            service.saves = saves;
            AccessibilityNodeInfo button = open(RED, RED.offer, TITLE);
            service.onAccessibilityEvent(clicked(XHS, button, RED.offer));
            button.setContentDescription(RED.done);
            nothingSavedBut(TITLE);
            // Page capture on for the same app does not turn its saves on, and a click alone starts no capture.
            store.configure(new JSONObject().put("enabled", true).put("sources", new JSONArray().put(XHS)).put(SaveApp.XIAOHONGSHU.key, false));
            button = open(RED, RED.offer, "另一条内容");
            service.onAccessibilityEvent(clicked(XHS, button, RED.offer));
            button.setContentDescription(RED.done);
            assertNull(service.pending);
            nothingSavedBut(TITLE);
            assertEquals(0, store.recent(null, 0, 50, 0, true).length());
        } finally {
            ObservationService.current = null;
        }
    }

    @Test public void switchesAndStatusAreReadAndWrittenInOnePlace() throws Exception {
        LibraryControls controls = new LibraryControls(store);
        for (String key : SaveApp.keys()) assertFalse(key, controls.configure(new JSONObject()).getBoolean(key));
        assertTrue(controls.configure(new JSONObject().put("saveSyncYoutube", true)).getBoolean("saveSyncYoutube"));
        save(TUBE, TITLE);
        JSONObject status = controls.call("saveSync", new JSONObject(), false);
        assertFalse(status.getBoolean("accessibilityEnabled"));
        assertFalse(status.getBoolean("connected"));
        assertEquals(4, status.getJSONArray("apps").length());
        for (int i = 0; i < 4; i++) {
            JSONObject app = status.getJSONArray("apps").getJSONObject(i);
            boolean youtube = app.getString("key").equals("saveSyncYoutube");
            assertEquals(youtube, app.getBoolean("enabled"));
            assertEquals(youtube ? 1 : 0, app.getInt("recent"));
        }
        Settings.Secure.putInt(context.getContentResolver(), Settings.Secure.ACCESSIBILITY_ENABLED, 1);
        Settings.Secure.putString(context.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                "com.example/.Other:" + context.getPackageName() + "/org.agentos.memory.ObservationService");
        assertTrue(controls.call("saveSync", new JSONObject(), false).getBoolean("accessibilityEnabled"));
        JSONObject off = new JSONObject().put("saveSyncYoutube", false);
        assertNull("a locked phone switches nothing on", MemoryOpenAccessProvider.whileLocked(store, "configure", new JSONObject().put("saveSyncYoutube", true)));
        assertNotNull(MemoryOpenAccessProvider.whileLocked(store, "configure", off));
        assertFalse(store.prefs.getBoolean("saveSyncYoutube", true));
    }
}
