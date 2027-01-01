package org.agentos.memory;

import static org.junit.Assert.*;

import android.app.KeyguardManager;
import android.content.Context;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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
    /** The page's window, and the menu that belongs to it. */
    private static final int PAGE = 7, MENU = 8, OTHER = 9;
    private final Map<Integer, AccessibilityNodeInfo> windows = new HashMap<>();
    /** Every look at the screen that can return content, in order. */
    private final List<String> reads = new ArrayList<>();
    private AccessibilityNodeInfo active, pressed, focused;
    private int front = PAGE;
    private boolean secure, slow;
    private Runnable lateAnswer;
    private Runnable beforeWrite = () -> { };
    private MemoryStore store;
    private SaveSync.Screen screen;
    private SaveSync saves;

    @Before public void newPhone() throws Exception {
        HostKeystore.reset();
        MemoryStore.instance = null;
        context.getDatabasePath("memories.db").getParentFile().mkdirs();
        store = new MemoryStore(context, () -> { });
        screen = new SaveSync.Screen() {
            @Override public int front() { return front; }
            @Override public int owner(int window) { return window == MENU ? PAGE : windows.containsKey(window) ? window : NO_WINDOW; }
            @Override public AccessibilityNodeInfo root(int window) { return windows.get(window); }
            // An event hands out a copy of its node, and only the platform can refresh one that is still shown.
            @Override public AccessibilityNodeInfo now(AccessibilityNodeInfo node) {
                return node.equals(pressed) && all(active).contains(pressed) ? pressed : null;
            }
            @Override public List<AccessibilityNodeInfo> find(AccessibilityNodeInfo root, String words) {
                reads.add("find " + words);
                return all(root).stream().filter(node -> (node.getText() + "\n" + node.getContentDescription())
                        .toLowerCase(java.util.Locale.ROOT).contains(words)).toList();
            }
            @Override public List<AccessibilityNodeInfo> byId(AccessibilityNodeInfo root, String id) {
                reads.add("byId " + id);
                return all(root).stream().filter(node -> (root.getPackageName() + ":id/" + id).equals(node.getViewIdResourceName())).toList();
            }
            @Override public AccessibilityNodeInfo focused(AccessibilityNodeInfo root) { return focused; }
            @Override public void unlessSecure(int window, Runnable then) {
                assertEquals("only the clicked window is checked", PAGE, window);
                if (slow) lateAnswer = then;
                else if (!secure) then.run();
            }
        };
        saves = new SaveSync(store, screen, new Handler(Looper.getMainLooper()), work -> {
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

    private static List<AccessibilityNodeInfo> all(AccessibilityNodeInfo root) {
        List<AccessibilityNodeInfo> nodes = new ArrayList<>(List.of(root));
        for (int i = 0; i < root.getChildCount(); i++) nodes.addAll(all(root.getChild(i)));
        return nodes;
    }

    private static AccessibilityNodeInfo button(String source, String id, String label) {
        AccessibilityNodeInfo button = node(source, id, "android.widget.Button", null);
        button.setContentDescription(label);
        return button;
    }

    private AccessibilityNodeInfo show(String source, AccessibilityNodeInfo... content) {
        active = add(node(source, null, "android.widget.FrameLayout", null), content);
        focused = null;
        front = PAGE;
        windows.clear();
        windows.put(PAGE, active);
        return active;
    }

    private void message(String source, String text) { add(active, node(source, "snackbar_text", "android.widget.TextView", text)); }

    private static AccessibilityNodeInfo page(String source, String title, AccessibilityNodeInfo... content) {
        return add(node(source, source.equals(JELLY) ? "webView" : "compositor_view_holder", "android.widget.FrameLayout", null),
                add(node(source, null, "android.webkit.WebView", title), content));
    }

    private AccessibilityEvent clicked(String source, AccessibilityNodeInfo button, String label) {
        AccessibilityEvent event = new AccessibilityEvent(AccessibilityEvent.TYPE_VIEW_CLICKED);
        event.setPackageName(source);
        event.setContentDescription(label);
        event.setEventTime(SystemClock.uptimeMillis());
        ReflectionHelpers.callInstanceMethod(event, "setDisplayId", ReflectionHelpers.ClassParameter.from(int.class, 0));
        pressed = button;
        if (button != null) Shadows.shadowOf(event).setSourceNode(button);
        // A browser's menu is a window of its own.
        ReflectionHelpers.setField(android.view.accessibility.AccessibilityRecord.class, event, "mSourceWindowId", button == null ? MENU : PAGE);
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
        AccessibilityNodeInfo item = web ? page(stage.source, title, node(stage.source, null, "android.view.View", "正文第一段不该被读取"))
                : at(node(stage.source, stage.titleId, "android.widget.TextView", title), 600);
        AccessibilityNodeInfo editor = node(stage.source, web ? "url_bar" : "comment_input", "android.widget.EditText", "https://typed.example/draft");
        editor.setEditable(true);
        editor.setFocused(true);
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
        focused = password;
        click(stage.source, button, stage.offer);
        button.setContentDescription(stage.done);
        nothingSaved("a password is being entered");

        var keyguard = Shadows.shadowOf(context.getSystemService(KeyguardManager.class));
        keyguard.setKeyguardLocked(true);
        save(stage, TITLE);
        keyguard.setKeyguardLocked(false);
        nothingSaved("locked");
        for (Runnable change : List.<Runnable>of(() -> keyguard.setKeyguardLocked(true), () -> configure(stage.app.key, false),
                () -> front = OTHER,
                () -> windows.put(PAGE, node("com.example.other", null, "android.widget.FrameLayout", null)),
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
        show(source, page(source, TITLE));
        if (address != null) add(active, node(source, "url_bar", "android.widget.TextView", address));
        click(source, null, offer);
        if (message != null) message(source, message);
        pass(SaveSync.LOOK_MS * 3);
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
        AccessibilityNodeInfo notice = node(CHROME, "snackbar_text", "android.view.View", null);
        show(CHROME, page(CHROME, TITLE, fake, address, notice));
        click(CHROME, fake, "Bookmark");
        fake.setContentDescription("Bookmarked");
        nothingSaved("a button of the page");
        click(CHROME, null, "Bookmark");
        notice.setText("Bookmark saved");
        nothingSaved("a message of the page");
        click(CHROME, null, "Bookmark");
        message(CHROME, "Bookmark saved");
        pass(SaveSync.LOOK_MS * 3);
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
            pass(SaveSync.LOOK_MS * 3);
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
        assertNull(library.saveFound(XHS, "小红书", TITLE, "", "", () -> false));
        assertEquals(0, saved().size());
        assertNotNull(library.saveFound(XHS, "小红书", TITLE, "", "", () -> true));
        assertNull("the same save again", library.saveFound(XHS, "小红书", TITLE, "", "", () -> true));
        assertNotNull("another app's item of the same name", library.saveFound(INSTAGRAM, "Instagram", TITLE, "", "", () -> true));
    }

    @Test public void nothingIsReadFromAProtectedWindow() throws Exception {
        on(SaveApp.values());
        secure = true;
        for (Stage stage : List.of(BROWSER, RED, INSTA, TUBE)) {
            save(stage, TITLE);
            message(stage.source, stage.message);
            nothingSaved("protected " + stage.source);
        }
        assertEquals(List.of(), reads);
        // Protected only after the click: what would be kept is still not read.
        secure = false;
        AccessibilityNodeInfo button = open(RED, RED.offer, TITLE);
        click(XHS, button, RED.offer);
        secure = true;
        button.setContentDescription(RED.done);
        nothingSaved("protected before the proof");
        assertFalse(reads.toString(), reads.stream().anyMatch(read -> read.startsWith("byId")));
    }

    @Test public void noItemIsReadBeforeItsSaveIsProven() throws Exception {
        on(SaveApp.values());
        for (Stage stage : List.of(BROWSER, RED, INSTA, TUBE)) {
            AccessibilityNodeInfo button = open(stage, stage.offer, TITLE);
            click(stage.source, button, stage.offer);
            nothingSaved("never confirmed");
            button = open(stage, stage.done, TITLE);
            click(stage.source, button, stage.done);
            button.setContentDescription(stage.undone);
            nothingSaved("removed");
        }
        assertFalse(reads.toString(), reads.stream().anyMatch(read -> read.startsWith("byId")));
    }

    @Test public void onlyANoticeThatAppearsAfterTheClickIsAProof() throws Exception {
        on(SaveApp.BROWSER, SaveApp.YOUTUBE);
        show(CHROME, page(CHROME, TITLE));
        message(CHROME, "Bookmark saved");
        click(CHROME, null, "Bookmark this page");
        nothingSaved("the notice of an earlier bookmark");
        click(CHROME, null, "Bookmark this page");
        add(active, node(CHROME, "body", "android.widget.TextView", "Bookmark added"));
        nothingSaved("the same words outside a notice");

        AccessibilityNodeInfo button = open(TUBE, TUBE.offer, TITLE);
        message(YOUTUBE, "Saved to Watch later");
        click(YOUTUBE, button, TUBE.offer);
        button.setContentDescription("More");
        nothingSaved("the notice of an earlier video");

        click(CHROME, null, "Bookmark this page");
        show(CHROME, page(CHROME, TITLE));
        message(CHROME, "Bookmark saved");
        click(CHROME, null, "Bookmark this page");
        AccessibilityNodeInfo status = node(CHROME, "status", "android.widget.TextView", "Bookmark added");
        status.setLiveRegion(android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE);
        add(active, status);
        nothingSavedBut(TITLE);
    }

    @Test public void theClickedWindowHasToStayInFront() throws Exception {
        on(SaveApp.XIAOHONGSHU);
        AccessibilityNodeInfo button = open(RED, RED.offer, TITLE);
        click(XHS, button, RED.offer);
        windows.put(OTHER, active);
        front = OTHER;
        button.setContentDescription(RED.done);
        nothingSaved("another window of the same app");

        button = open(RED, RED.offer, TITLE);
        click(XHS, button, RED.offer);
        button.setContentDescription(RED.done);
        pass(SaveSync.LOOK_MS);
        active = show(XHS, button);
        nothingSaved("the title is gone by the time it is read");

        button = open(RED, RED.offer, TITLE);
        click(XHS, button, RED.offer);
        button.setContentDescription(RED.done);
        click(XHS, button(XHS, null, "评论"), "评论");
        nothingSaved("the user has gone on to something else");
        button = open(RED, RED.offer, TITLE);
        windows.remove(PAGE);
        click(XHS, button, RED.offer);
        nothingSaved("the clicked window is already gone");
    }

    @Test public void theGuardGivenToTheLibraryAsksForTheWindowToo() throws Exception {
        on(SaveApp.XIAOHONGSHU);
        NotebookStore library = new NotebookStore(context);
        // Held by a reader, so the write has passed its first check and waits inside the library.
        NotebookStore.Entry note = library.saveNote(new JSONObject().put("title", "笔记").put("summary", "x"));
        Thread[] writer = new Thread[1];
        AccessibilityNodeInfo button = open(RED, RED.offer, TITLE);
        SaveSync waiting = new SaveSync(store, screen, new Handler(Looper.getMainLooper()), work -> (writer[0] = new Thread(work)).start());
        library.withCurrentNote(note.id, note.revision, (current, removals) -> {
            waiting.clicked(clicked(XHS, button, RED.offer));
            button.setContentDescription(RED.done);
            pass(SaveSync.LOOK_MS * 3);
            assertNotNull("proven", writer[0]);
            long patience = System.nanoTime() + 5_000_000_000L;
            while (writer[0].getState() != Thread.State.BLOCKED && System.nanoTime() < patience) Thread.onSpinWait();
            assertEquals(Thread.State.BLOCKED, writer[0].getState());
            front = OTHER;
            return null;
        });
        writer[0].join(5_000);
        assertEquals(List.of("笔记"), saved().stream().map(entry -> entry.title).toList());
    }

    @Test public void aLateAnswerProvesNothing() throws Exception {
        on(SaveApp.XIAOHONGSHU);
        slow = true;
        AccessibilityNodeInfo button = open(RED, RED.offer, TITLE);
        click(XHS, button, RED.offer);
        button.setContentDescription(RED.done);
        SystemClock.setCurrentTimeMillis(SystemClock.uptimeMillis() + SaveSync.CONFIRM_MS);   // The deadline's own message has not run yet.
        lateAnswer.run();
        assertEquals("the first check", List.of(), reads);
        slow = false;
        nothingSaved("the first check");

        button = open(RED, RED.offer, TITLE);
        click(XHS, button, RED.offer);
        slow = true;
        lateAnswer = null;
        button.setContentDescription(RED.done);
        pass(SaveSync.LOOK_MS * 2);
        assertNotNull("proven and checked again", lateAnswer);
        SystemClock.setCurrentTimeMillis(SystemClock.uptimeMillis() + SaveSync.CONFIRM_MS);
        lateAnswer.run();
        nothingSaved("the second check");
        assertFalse(reads.toString(), reads.stream().anyMatch(read -> read.startsWith("byId")));
    }

    @Test public void theAddressFieldGivesALinkOnlyForThePageItShows() throws Exception {
        on(SaveApp.BROWSER);
        for (String source : SaveApp.BROWSER.packages) assertNotNull(source, org.agentos.notebook.BrowserAddress.viewId(source));
        for (String draft : List.of("京都 旅行", "a.example/p", "https://a.example/very-long…", "https://a.example/ 攻略", "ftp://a.example/p", "https://"))
            assertNull(draft, org.agentos.notebook.BrowserAddress.committed(List.of(node(CHROME, "url_bar", "android.widget.EditText", draft))));
        for (java.util.function.Consumer<AccessibilityNodeInfo> change : List.<java.util.function.Consumer<AccessibilityNodeInfo>>of(
                bar -> bar.setFocused(true), bar -> bar.setPassword(true), bar -> bar.setVisibleToUser(false), bar -> bar.setShowingHintText(true))) {
            AccessibilityNodeInfo bar = node(CHROME, "url_bar", "android.widget.EditText", "https://a.example/p");
            change.accept(bar);
            assertNull(org.agentos.notebook.BrowserAddress.committed(List.of(bar)));
        }
        // The field is an input field in every browser. Out of focus it shows the page, and the page is what was bookmarked.
        for (String address : List.of("https://a.example/1", "https://a.example/2", "http://a.example/1")) {
            AccessibilityNodeInfo bar = node(CHROME, "url_bar", "android.widget.EditText", address);
            bar.setEditable(true);
            show(CHROME, page(CHROME, TITLE), bar);
            for (int times = 0; times < 2; times++) {
                click(CHROME, null, "Bookmark this page");
                AccessibilityNodeInfo notice = node(CHROME, "snackbar_text", "android.widget.TextView", "Bookmark saved to " + times);
                add(active, notice);
                pass(SaveSync.LOOK_MS * 3);
            }
        }
        assertEquals("one title, three pages", java.util.Set.of("https://a.example/1", "https://a.example/2", "http://a.example/1"),
                saved().stream().map(entry -> entry.sourceUrl).collect(java.util.stream.Collectors.toSet()));
        assertEquals(3, saved().size());
    }

    @Test public void aLockedPhoneNeverEndsUpWithASwitchOn() throws Exception {
        var keyguard = Shadows.shadowOf(context.getSystemService(KeyguardManager.class));
        long generation = store.prefs.getLong("generation", 0);
        for (String key : SaveApp.keys()) {
            // Locked after the change was accepted and before it is written.
            JSONObject change = new JSONObject() {
                @Override public boolean getBoolean(String name) throws org.json.JSONException {
                    keyguard.setKeyguardLocked(true);
                    return super.getBoolean(name);
                }
            };
            change.put(key, true);
            Exception refused = assertThrows(IllegalStateException.class, () -> store.configure(change));
            assertEquals("DEVICE_LOCKED", refused.getMessage());
            assertFalse(key, store.prefs.getBoolean(key, false));
            keyguard.setKeyguardLocked(false);
        }
        assertEquals("nothing was written at all", generation, store.prefs.getLong("generation", 0));
        on(SaveApp.YOUTUBE);
        keyguard.setKeyguardLocked(true);
        assertThrows(IllegalStateException.class, () -> store.configure(new JSONObject().put("saveSyncYoutube", false).put("saveSyncBrowser", true)));
        assertTrue("a mixed change is refused as a whole", store.prefs.getBoolean("saveSyncYoutube", false));
        store.configure(new JSONObject().put("saveSyncYoutube", false));
        assertFalse(store.prefs.getBoolean("saveSyncYoutube", true));
        keyguard.setKeyguardLocked(false);
        assertFalse(store.config().getBoolean("saveSyncYoutube"));
    }

    @Test public void movingOnBeforeTheProofDropsTheItem() throws Exception {
        on(SaveApp.YOUTUBE);
        AccessibilityNodeInfo button = open(TUBE, TUBE.offer, TITLE);
        click(YOUTUBE, button, TUBE.offer);
        open(TUBE, TUBE.offer, "下一个视频");
        message(YOUTUBE, TUBE.message);
        button.setContentDescription(TUBE.done);
        nothingSaved("the proof may belong to the next video");
        button = open(TUBE, TUBE.offer, TITLE);
        add(active, node(YOUTUBE, TUBE.titleId, "android.widget.TextView", "另一个标题"));
        click(YOUTUBE, button, TUBE.offer);
        button.setContentDescription(TUBE.done);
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
