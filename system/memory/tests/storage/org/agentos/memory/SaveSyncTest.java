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
    private static final String WEB_VIEW = "android.webkit.WebView", FRAME = "android.widget.FrameLayout";
    private static final String TITLE = "京都三日慢行路线";
    private final Context context = RuntimeEnvironment.getApplication();
    /** The page's window, and the menu that belongs to it. */
    private static final int PAGE = 7, MENU = 8, OTHER = 9;
    private final Map<Integer, AccessibilityNodeInfo> windows = new HashMap<>();
    /** Every look at the screen that can return content, in order. */
    private final List<String> reads = new ArrayList<>();
    /** How often an event was asked for its node. */
    private int sources;
    /** How often a web page's document was fetched. Its title comes with it. */
    private int documents;
    /** Pages a browser has replaced in the view that showed them. */
    private final Map<AccessibilityNodeInfo, AccessibilityNodeInfo> replaced = new HashMap<>();
    private AccessibilityNodeInfo active, pressed, focused;
    private int front = PAGE;
    /** What the page's window is called. */
    private String windowTitle = "";
    private boolean secure, slow;
    private Runnable lateAnswer;
    private Runnable beforeWrite = () -> { }, duringLook = () -> { };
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
            @Override public AccessibilityNodeInfo root(int window) {
                duringLook.run();
                return windows.get(window);
            }
            @Override public AccessibilityNodeInfo source(AccessibilityEvent event) {
                sources++;
                return event.getSource();
            }
            @Override public AccessibilityNodeInfo child(AccessibilityNodeInfo node, int index) {
                AccessibilityNodeInfo child = replaced.getOrDefault(node.getChild(index), node.getChild(index));
                if ("rootWebArea".contentEquals(child.getExtras().getCharSequence("AccessibilityNodeInfo.chromeRole", ""))) documents++;
                return child;
            }
            // An event hands out a copy of its node, and only the platform can refresh one that is still shown.
            @Override public AccessibilityNodeInfo now(AccessibilityNodeInfo node) {
                return node.equals(pressed) && all(active).contains(pressed) ? pressed : null;
            }
            @Override public List<AccessibilityNodeInfo> byId(AccessibilityNodeInfo root, String id) {
                reads.add("byId " + id);
                return all(root).stream().filter(node -> (root.getPackageName() + ":id/" + id).equals(node.getViewIdResourceName())).toList();
            }
            @Override public String windowTitle(int window) {
                reads.add("windowTitle");
                return window == PAGE ? windowTitle : "";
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
        saves.advance(SaveSync.Reason.STOPPED);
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

    private AccessibilityNodeInfo message(String source, String text) {
        AccessibilityNodeInfo notice = node(source, "snackbar_text", "android.widget.TextView", text);
        add(active, notice);
        return notice;
    }

    /** What a page shows, as opposed to the browser around it. */
    private static AccessibilityNodeInfo web(AccessibilityNodeInfo node, String role) {
        node.getExtras().putCharSequence("AccessibilityNodeInfo.chromeRole", role);
        return node;
    }

    /** As Chromium builds it: a host view without words of its own, and as its only child the document that carries the title. */
    private static AccessibilityNodeInfo host(String source, String id, String type, String title, AccessibilityNodeInfo... content) {
        for (AccessibilityNodeInfo node : content) web(node, "genericContainer");
        return add(node(source, id, type, null), add(web(node(source, null, WEB_VIEW, title), "rootWebArea"), content));
    }

    /** Jelly's holder is the WebView itself. Chrome's holds its compositor and a ContentView, and both say they are frames. */
    private static AccessibilityNodeInfo page(String source, String title, AccessibilityNodeInfo... content) {
        return source.equals(JELLY) ? host(source, "webView", WEB_VIEW, title, content)
                : add(node(source, "compositor_view_holder", FRAME, null),
                        add(node(source, null, FRAME, null), node(source, null, "android.view.SurfaceView", null)),
                        host(source, null, FRAME, title, content));
    }

    /** The document of a page in Chrome. */
    private static AccessibilityNodeInfo document(AccessibilityNodeInfo page) { return page.getChild(1).getChild(0); }

    private static AccessibilityEvent event(int type, String source, int window) {
        AccessibilityEvent event = new AccessibilityEvent(type);
        event.setPackageName(source);
        event.setEventTime(SystemClock.uptimeMillis());
        ReflectionHelpers.callInstanceMethod(event, "setDisplayId", ReflectionHelpers.ClassParameter.from(int.class, 0));
        ReflectionHelpers.setField(android.view.accessibility.AccessibilityRecord.class, event, "mSourceWindowId", window);
        return event;
    }

    private static AccessibilityEvent changed(String source, String type, int changes) {
        AccessibilityEvent event = event(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, source, PAGE);
        event.setClassName(type);
        event.setContentChangeTypes(changes);
        return event;
    }

    /** How a snackbar makes itself known, next to the changes every screen reports all the time. */
    private static AccessibilityEvent appeared(AccessibilityNodeInfo control) {
        AccessibilityEvent event = changed(String.valueOf(control.getPackageName()), String.valueOf(control.getClassName()),
                AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_APPEARED);
        event.getText().add(control.getText());
        Shadows.shadowOf(event).setSourceNode(control);
        return event;
    }

    /** What Chromium's host view reports when its document is another one. */
    private static AccessibilityEvent navigated(String host) {
        return changed(CHROME, host, AccessibilityEvent.CONTENT_CHANGE_TYPE_UNDEFINED);
    }

    private static AccessibilityEvent activated(int window) {
        AccessibilityEvent event = event(AccessibilityEvent.TYPE_WINDOWS_CHANGED, null, window);
        ReflectionHelpers.setField(event, "mWindowChangeTypes", AccessibilityEvent.WINDOWS_CHANGE_ACTIVE);
        return event;
    }

    /** The saves as they are, with their writes held back until told otherwise. */
    private SaveSync writingTo(List<Runnable> queue) { return new SaveSync(store, screen, new Handler(Looper.getMainLooper()), queue::add); }

    private AccessibilityEvent clicked(String source, AccessibilityNodeInfo button, String label) {
        // A browser's menu is a window of its own.
        AccessibilityEvent event = event(AccessibilityEvent.TYPE_VIEW_CLICKED, source, button == null ? MENU : PAGE);
        event.setContentDescription(label);
        pressed = button;
        if (button != null) Shadows.shadowOf(event).setSourceNode(button);
        return event;
    }

    private void click(String source, AccessibilityNodeInfo button, String label) { saves.follow(clicked(source, button, label)); }

    /** The library sorts by the real clock, which hardly moves here. It ticks at least once, so no two saves share a moment. */
    private static void pass(long millis) {
        long before = System.currentTimeMillis();
        while (System.currentTimeMillis() == before) Thread.onSpinWait();
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(millis));
    }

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
        pass(SaveSync.CONFIRM_MS);   // Long enough after the one before for a notice to be this one's.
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
        AccessibilityNodeInfo notice = node(CHROME, "snackbar_message", "android.view.View", null);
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

    private void noItemRead() {
        List<String> items = new ArrayList<>(List.of("windowTitle", "byId url_bar"));
        for (SaveApp app : SaveApp.values()) {
            for (String id : app.titles) items.add("byId " + id);
            for (String id : app.authors) items.add("byId " + id);
        }
        assertEquals("a document brings its title along", 0, documents);
        assertTrue(reads.toString(), reads.stream().noneMatch(items::contains));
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
        noItemRead();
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
        noItemRead();
    }

    @Test public void onlyANoticeThatAppearsAfterTheClickIsAProof() throws Exception {
        on(SaveApp.BROWSER, SaveApp.YOUTUBE);
        show(CHROME, page(CHROME, TITLE));
        message(CHROME, "Bookmark saved");
        click(CHROME, null, "Bookmark this page");
        nothingSaved("the notice of an earlier bookmark");
        click(CHROME, null, "Bookmark this page");
        add(active, node(CHROME, "body", "android.widget.TextView", "Bookmark added"));
        AccessibilityNodeInfo status = node(CHROME, "status", "android.widget.TextView", "Bookmark added");
        status.setLiveRegion(android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE);
        add(active, status);
        nothingSaved("the same words outside a known notice");

        AccessibilityNodeInfo button = open(TUBE, TUBE.offer, TITLE);
        message(YOUTUBE, "Saved to Watch later");
        click(YOUTUBE, button, TUBE.offer);
        button.setContentDescription("More");
        nothingSaved("the notice of an earlier video");

        click(CHROME, null, "Bookmark this page");
        show(CHROME, page(CHROME, TITLE));
        AccessibilityNodeInfo notice = node(CHROME, "snackbar_message", "android.widget.TextView", "Bookmark saved");
        add(active, notice);
        pass(SaveSync.CONFIRM_MS);
        click(CHROME, null, "Bookmark this page");
        notice.setText("Bookmark saved to Travel");
        nothingSavedBut(TITLE);

        // Outside a browser only the clicked button tells the item, so a notice does not stand in for one that is gone.
        for (java.util.function.Consumer<AccessibilityNodeInfo> gone : List.<java.util.function.Consumer<AccessibilityNodeInfo>>of(
                clicked -> clicked.setContentDescription("More"), clicked -> clicked.setVisibleToUser(false), clicked -> pressed = null)) {
            button = open(TUBE, TUBE.offer, "另一个视频");
            click(YOUTUBE, button, TUBE.offer);
            gone.accept(button);
            AccessibilityNodeInfo shown = message(YOUTUBE, TUBE.message);
            saves.follow(appeared(shown));
            nothingSavedBut(TITLE);
        }
    }

    @Test public void anOldNoticeIsRevivedOnlyByItself() throws Exception {
        on(SaveApp.BROWSER);
        String words = "Bookmark saved";
        AccessibilityNodeInfo foreign = node("com.example.other", "snackbar_text", "android.widget.TextView", words);
        List<AccessibilityNodeInfo> others = List.of(
                node(CHROME, "status", "android.widget.TextView", "Downloading"),
                node(CHROME, "status", "android.widget.TextView", words),
                node(CHROME, null, "android.widget.TextView", words),
                web(node(CHROME, "snackbar_text", "android.widget.TextView", words), "genericContainer"),
                foreign);
        for (boolean answered : new boolean[] {true, false}) {
            for (AccessibilityNodeInfo other : others) {
                pass(SaveSync.CONFIRM_MS);
                show(CHROME, page(CHROME, TITLE));
                message(CHROME, words);
                slow = !answered;
                click(CHROME, null, "Bookmark this page");
                saves.follow(appeared(other));
                if (slow) {
                    slow = false;
                    lateAnswer.run();
                }
                nothingSaved(other.getPackageName() + " " + other.getViewIdResourceName() + " " + answered);
            }
        }
        // The notice itself, as another app's event and then as its own.
        show(CHROME, page(CHROME, TITLE));
        AccessibilityNodeInfo notice = message(CHROME, words);
        click(CHROME, null, "Bookmark this page");
        AccessibilityEvent claimed = appeared(notice);
        claimed.setPackageName("com.example.other");
        saves.follow(claimed);
        nothingSaved("an event of another app");
        click(CHROME, null, "Bookmark this page");
        saves.follow(appeared(notice));
        nothingSavedBut(TITLE);
    }

    @Test public void aPageIsFoundInEveryKindOfHost() throws Exception {
        on(SaveApp.BROWSER);
        for (String type : List.of(FRAME, WEB_VIEW)) {
            String title = "页面 " + type;
            pass(SaveSync.CONFIRM_MS);
            show(CHROME, add(node(CHROME, "compositor_view_holder", FRAME, null), host(CHROME, null, type, title)));
            click(CHROME, null, "Bookmark this page");
            pass(SaveSync.LOOK_MS);
            assertEquals("not before the proof", 0, documents);
            message(CHROME, "Bookmark saved");
            pass(SaveSync.LOOK_MS * 4);
            assertEquals(title, saved().get(0).title);
            documents = 0;
        }
        bookmark(JELLY, "Add to favorites", "已添加到收藏夹", null);
        assertEquals(3, saved().size());
        pass(SaveSync.CONFIRM_MS);
        show(CHROME, host(CHROME, "other_holder", FRAME, "别处的网页"));
        click(CHROME, null, "Bookmark this page");
        message(CHROME, "Bookmark saved");
        pass(SaveSync.CONFIRM_MS * 2);
        assertEquals("a page outside the known holders", 3, saved().size());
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
            waiting.follow(clicked(XHS, button, RED.offer));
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
        noItemRead();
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
                pass(SaveSync.CONFIRM_MS);
                click(CHROME, null, "Bookmark this page");
                AccessibilityNodeInfo notice = node(CHROME, "snackbar_message", "android.widget.TextView", "Bookmark saved to " + times);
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

    @Test public void aNoticeMayComeBeforeTheFirstAnswer() throws Exception {
        on(SaveApp.BROWSER);
        slow = true;
        show(CHROME, page(CHROME, TITLE));
        message(CHROME, "Bookmark saved");
        click(CHROME, null, "Bookmark this page");
        saves.follow(changed(CHROME, "android.widget.TextView", AccessibilityEvent.CONTENT_CHANGE_TYPE_TEXT));
        saves.follow(changed(CHROME, "android.view.ViewGroup", AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_APPEARED));
        slow = false;
        lateAnswer.run();
        nothingSaved("an earlier notice, and something else that changed or appeared");

        slow = true;
        show(CHROME, page(CHROME, TITLE));
        click(CHROME, null, "Bookmark this page");
        reads.clear();
        saves.follow(appeared(message(CHROME, "Bookmark saved")));
        assertEquals("nothing is read before the answer", List.of(), reads);
        slow = false;
        lateAnswer.run();
        nothingSavedBut(TITLE);
    }

    @Test public void eventsAreNeitherAskedForTheirNodesNorKept() throws Exception {
        on(SaveApp.values());
        AccessibilityNodeInfo button = open(BROWSER, BROWSER.offer, TITLE);
        click(CHROME, button, BROWSER.offer);
        assertEquals("the clicked button alone", 1, sources);
        List<String> before = List.copyOf(reads);
        for (int i = 0; i < 20; i++) {
            saves.follow(changed(CHROME, "android.view.View", AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE));
            saves.follow(appeared(node(CHROME, "status", "android.widget.TextView", "Downloading")));
            saves.follow(event(AccessibilityEvent.TYPE_VIEW_SCROLLED, CHROME, PAGE));
        }
        assertEquals(1, sources);
        assertEquals(before, reads);
        for (Class<?> type : List.of(SaveSync.class, Class.forName(SaveSync.class.getName() + "$Click")))
            for (var field : type.getDeclaredFields()) assertNotEquals(field.getName(), AccessibilityEvent.class, field.getType());

        // Labels first, and before them whatever may hold what the user types.
        sources = 0;
        click(CHROME, button, "More options");
        for (java.util.function.Consumer<AccessibilityEvent> secret : List.<java.util.function.Consumer<AccessibilityEvent>>of(
                event -> event.setPassword(true), event -> event.setAccessibilityDataSensitive(true),
                event -> event.setClassName("android.widget.EditText"), event -> event.setClassName("android.widget.AutoCompleteTextView"))) {
            AccessibilityEvent event = clicked(CHROME, button, BROWSER.offer);
            secret.accept(event);
            saves.follow(event);
        }
        assertEquals(0, sources);
    }

    /** The platform fetches neighbours and children along with a node unless it is told not to. */
    @Test @org.robolectric.annotation.Config(shadows = Fetches.class)
    public void theServiceFetchesNoNodeAhead() throws Exception {
        Fetches.ahead.clear();
        ObservationService service = org.robolectric.Robolectric.buildService(ObservationService.class).get();
        long id = ReflectionHelpers.callStaticMethod(AccessibilityNodeInfo.class, "makeNodeId",
                ReflectionHelpers.ClassParameter.from(int.class, 1), ReflectionHelpers.ClassParameter.from(int.class, 2));

        AccessibilityEvent event = event(AccessibilityEvent.TYPE_VIEW_CLICKED, CHROME, PAGE);
        connect(event);
        ReflectionHelpers.setField(android.view.accessibility.AccessibilityRecord.class, event, "mSourceNodeId", id);
        ReflectionHelpers.setField(android.view.accessibility.AccessibilityRecord.class, event, "mSealed", true);
        service.source(event);

        AccessibilityNodeInfo node = new AccessibilityNodeInfo();
        connect(node);
        Object children = ReflectionHelpers.callConstructor(Class.forName("android.util.LongArray"));
        ReflectionHelpers.callInstanceMethod(children, "add", ReflectionHelpers.ClassParameter.from(long.class, id));
        ReflectionHelpers.setField(node, "mChildNodeIds", children);
        ReflectionHelpers.setField(node, "mSourceNodeId", id);
        ReflectionHelpers.setField(node, "mWindowId", PAGE);
        ReflectionHelpers.setField(node, "mSealed", true);
        service.child(node, 0);

        var window = new android.view.accessibility.AccessibilityWindowInfo();
        connect(window);
        ReflectionHelpers.callInstanceMethod(window, "setId", ReflectionHelpers.ClassParameter.from(int.class, PAGE));
        ReflectionHelpers.callInstanceMethod(window, "setDisplayId", ReflectionHelpers.ClassParameter.from(int.class, 0));
        Shadows.shadowOf(service).setWindows(List.of(window));
        service.root(PAGE);
        assertEquals("", service.windowTitle(PAGE));
        ReflectionHelpers.callInstanceMethod(window, "setTitle", ReflectionHelpers.ClassParameter.from(CharSequence.class, "Chrome: Example Domains"));
        assertEquals("Chrome: Example Domains", service.windowTitle(PAGE));
        assertEquals("a window that is gone", "", service.windowTitle(OTHER));
        assertEquals("the button, a child and the root, each alone, and none for a window's title", List.of(0, 0, 0), Fetches.ahead);
    }

    private static void connect(Object source) {
        ReflectionHelpers.callInstanceMethod(source, "setConnectionId", ReflectionHelpers.ClassParameter.from(int.class, 1));
    }

    /** Where every request for a node leaves the process. */
    @org.robolectric.annotation.Implements(className = "android.view.accessibility.AccessibilityInteractionClient")
    public static final class Fetches {
        static final List<Integer> ahead = new ArrayList<>();
        @org.robolectric.annotation.Implementation protected AccessibilityNodeInfo findAccessibilityNodeInfoByAccessibilityId(
                int connection, int window, long node, boolean bypassCache, int prefetch, android.os.Bundle arguments) {
            ahead.add(prefetch);
            return null;
        }
    }

    @Test public void aToastOfTheSameAppIsNoProof() throws Exception {
        on(SaveApp.BROWSER);
        show(CHROME, page(CHROME, TITLE));
        click(CHROME, null, "Bookmark this page");
        AccessibilityEvent toast = event(AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED, CHROME, -1);
        toast.setClassName("android.widget.Toast");
        toast.getText().add("Bookmark saved");
        saves.follow(toast);
        nothingSaved("a toast does not say which window it belongs to");
    }

    @Test public void aNoticeJustAfterAnotherSaveNamesNeither() throws Exception {
        on(SaveApp.BROWSER);
        for (boolean proven : new boolean[] {true, false}) {
            int before = saved().size();
            AccessibilityNodeInfo button = open(BROWSER, BROWSER.offer, "第一页" + proven);
            click(CHROME, button, BROWSER.offer);
            if (proven) button.setContentDescription(BROWSER.done);
            pass(SaveSync.LOOK_MS * 3);
            assertEquals(before + (proven ? 1 : 0), saved().size());
            // Something else in between moves everything on except this.
            click(CHROME, button(CHROME, null, "Back"), "Back");
            show(CHROME, page(CHROME, "第二页"));
            click(CHROME, null, "Bookmark this page");
            saves.follow(appeared(message(CHROME, "Bookmark saved")));
            pass(SaveSync.CONFIRM_MS * 2);
            assertEquals("the notice may be the first page's", before + (proven ? 1 : 0), saved().size());
        }
        AccessibilityNodeInfo button = open(BROWSER, BROWSER.offer, "第三页");
        click(CHROME, button, BROWSER.offer);
        pass(SaveSync.LOOK_MS);
        button = open(BROWSER, BROWSER.offer, "第四页");
        click(CHROME, button, BROWSER.offer);
        button.setContentDescription(BROWSER.done);
        pass(SaveSync.CONFIRM_MS * 2);
        assertEquals("its own button still proves it", "第四页", saved().get(0).title);
    }

    @Test public void leavingTheWindowIsNoticedEvenWhenTheUserIsBack() throws Exception {
        on(SaveApp.XIAOHONGSHU, SaveApp.BROWSER);
        ObservationService service = org.robolectric.Robolectric.buildService(ObservationService.class).get();
        service.store = store;
        service.saves = saves;
        for (int window : new int[] {PAGE, OTHER}) {
            AccessibilityNodeInfo button = open(RED, RED.offer, TITLE);
            click(XHS, button, RED.offer);
            button.setContentDescription(RED.done);
            AccessibilityEvent event = activated(window);
            assertNull(event.getPackageName());
            service.onAccessibilityEvent(event);
            nothingSaved("another window was in front for a moment");
        }
        AccessibilityNodeInfo button = open(RED, RED.offer, TITLE);
        click(XHS, button, RED.offer);
        button.setContentDescription(RED.done);
        service.onAccessibilityEvent(clicked(null, null, null));
        nothingSaved("a click that names no app");

        // A menu that closes hands its window back. Once.
        show(CHROME, page(CHROME, TITLE));
        click(CHROME, null, "Bookmark this page");
        service.onAccessibilityEvent(activated(PAGE));
        service.onAccessibilityEvent(activated(PAGE));
        message(CHROME, "Bookmark saved");
        nothingSaved("left and back after the menu closed");
        click(CHROME, null, "Bookmark this page");
        service.onAccessibilityEvent(activated(PAGE));
        show(CHROME, active.getChild(0));
        message(CHROME, "Bookmark saved to Travel");
        nothingSavedBut(TITLE);
    }

    /** Chromium keeps the host and replaces the document in it, then says so. */
    @Test public void aNavigationVoidsTheSaveAtEveryStep() throws Exception {
        on(SaveApp.BROWSER);
        for (String host : List.of(FRAME, WEB_VIEW)) {
            for (String when : List.of("before the first answer", "before the proof", "before the second answer", "while it settles", "before the write")) {
                pass(SaveSync.CONFIRM_MS);
                show(CHROME, page(CHROME, TITLE));
                // The page looks the same as before, so only the event tells.
                Runnable navigate = () -> saves.follow(navigated(host));
                slow = when.equals("before the first answer");
                click(CHROME, null, "Bookmark this page");
                if (slow) {
                    navigate.run();
                    slow = false;
                    lateAnswer.run();
                }
                if (when.equals("before the proof")) navigate.run();
                message(CHROME, "Bookmark saved");
                slow = when.equals("before the second answer");
                if (slow) {
                    lateAnswer = null;
                    pass(SaveSync.LOOK_MS * 2);
                    assertNotNull("proven and checked again", lateAnswer);
                    navigate.run();
                    slow = false;
                    lateAnswer.run();
                }
                if (when.equals("while it settles")) {
                    documents = 0;
                    pass(SaveSync.CHECK_GAP_MS + SaveSync.SETTLE_MS / 2);
                    assertTrue("read", documents > 0);
                    navigate.run();
                }
                if (when.equals("before the write")) beforeWrite = navigate;
                nothingSaved(host + " " + when);
                beforeWrite = () -> { };
            }
        }
        // What a frame reports when something below it changed, the notice being added included.
        pass(SaveSync.CONFIRM_MS);
        show(CHROME, page(CHROME, TITLE));
        click(CHROME, null, "Bookmark this page");
        message(CHROME, "Bookmark saved");
        saves.follow(changed(CHROME, FRAME, AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE));
        nothingSavedBut(TITLE);
    }

    /** Chrome's bookmark panel. Its title is a pane title: the frame itself has neither text nor description. */
    private static AccessibilityNodeInfo panel(String title, String folder) {
        AccessibilityNodeInfo panel = node(CHROME, "bottom_sheet", FRAME, null);
        panel.setPaneTitle(title);
        return add(panel, node(CHROME, "bookmark_title", "android.widget.TextView", folder),
                node(CHROME, "bookmark_subtitle", "android.widget.TextView", "someone@example.com"));
    }

    private static AccessibilityEvent reported(int type, AccessibilityNodeInfo node, int changes) {
        AccessibilityEvent event = event(type, String.valueOf(node.getPackageName()), PAGE);
        event.setClassName(node.getClassName());
        event.setContentChangeTypes(changes);
        if (node.getPaneTitle() != null && type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) event.getText().add(node.getPaneTitle());
        Shadows.shadowOf(event).setSourceNode(node);
        return event;
    }

    private static AccessibilityEvent opened(AccessibilityNodeInfo panel) {
        return reported(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, panel, AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_APPEARED);
    }

    private static AccessibilityEvent windows(int window, int change) {
        AccessibilityEvent event = event(AccessibilityEvent.TYPE_WINDOWS_CHANGED, null, window);
        ReflectionHelpers.setField(event, "mWindowChangeTypes", change);
        return event;
    }

    /**
     * Every event Chrome 159.0.8154.112 reported on a Pixel 9 after a tap on the star in its menu, in that order and at that
     * pace. No click is among them. The panel still has its last title as it appears and takes the new one once it is in sight.
     */
    private void tapStarInMenu(AccessibilityNodeInfo page, AccessibilityNodeInfo panel, AccessibilityNodeInfo... around) {
        int state = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, content = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED;
        int subtree = AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE, none = AccessibilityEvent.CONTENT_CHANGE_TYPE_UNDEFINED;
        show(CHROME, page);
        add(active, around);
        AccessibilityNodeInfo frame = active;
        saves.follow(windows(MENU, AccessibilityEvent.WINDOWS_CHANGE_REMOVED));
        saves.follow(windows(PAGE, AccessibilityEvent.WINDOWS_CHANGE_ADDED));
        pass(14);
        add(active, panel);
        panel.setVisibleToUser(false);
        AccessibilityEvent appeared = opened(panel);
        appeared.getText().set(0, "书签保存流程已关闭");
        saves.follow(appeared);
        pass(1);
        saves.follow(reported(content, frame, subtree));
        pass(1);
        saves.follow(reported(content, node(CHROME, "bottom_sheet_content", FRAME, null), subtree));
        panel.setVisibleToUser(true);
        saves.follow(reported(state, panel, AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_TITLE));
        pass(19);
        saves.follow(reported(content, frame, subtree));
        saves.follow(focusedActivity());
        saves.follow(event(AccessibilityEvent.TYPE_VIEW_FOCUSED, CHROME, PAGE));
        pass(2);
        saves.follow(reported(content, panel, subtree));
        saves.follow(reported(state, panel, none));
        saves.follow(focusedPage(page));
        saves.follow(reported(AccessibilityEvent.TYPE_VIEW_FOCUSED, panel, none));
        for (int i = 0; i < 4; i++) {
            pass(100);
            saves.follow(reported(content, panel, subtree));
        }
    }

    private AccessibilityEvent focusedActivity() {
        AccessibilityEvent event = reported(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, active, AccessibilityEvent.CONTENT_CHANGE_TYPE_UNDEFINED);
        event.setClassName("org.chromium.chrome.browser.ChromeTabbedActivity");
        event.getText().add(windowTitle);
        return event;
    }

    /** The page's host as it gets the focus back. A new document is reported in the same words. */
    private static AccessibilityEvent focusedPage(AccessibilityNodeInfo page) {
        AccessibilityEvent event = reported(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, page.getChild(1), AccessibilityEvent.CONTENT_CHANGE_TYPE_UNDEFINED);
        event.setContentDescription("网页视图");
        return event;
    }

    private static AccessibilityEvent renamed() { return windows(PAGE, AccessibilityEvent.WINDOWS_CHANGE_TITLE); }

    /** The address as Chrome shows it: without its scheme, so it is no link. */
    private static AccessibilityNodeInfo addressBar(String address) {
        AccessibilityNodeInfo bar = node(CHROME, "url_bar", "android.widget.EditText", address);
        bar.setEditable(true);
        return bar;
    }

    private static AccessibilityNodeInfo savedPanel() { return panel("书签已保存", "已保存至“移动设备书签”"); }

    @Test public void theRecordedStarKeepsTheTitleOfItsWindow() throws Exception {
        on(SaveApp.BROWSER);
        windowTitle = "Chrome: Example Domains";
        secure = true;
        tapStarInMenu(page(CHROME, ""), savedPanel(), addressBar("iana.org/help/example-domains"));
        nothingSaved("a protected window");
        assertEquals(List.of(), reads);
        assertEquals(0, documents);
        secure = false;
        for (String folder : List.of("已保存至“阅读清单”", "Saved in Reading list")) {
            tapStarInMenu(page(CHROME, ""), panel("书签已保存", folder), addressBar("iana.org/help/example-domains"));
            nothingSaved(folder);
        }
        noItemRead();

        reads.clear();
        slow = true;
        tapStarInMenu(page(CHROME, ""), savedPanel(), addressBar("iana.org/help/example-domains"));
        assertEquals("before the first answer", List.of(), reads);
        Runnable first = lateAnswer;
        lateAnswer = null;
        first.run();
        pass(SaveSync.CHECK_GAP_MS);
        assertNotNull("proven and checked again", lateAnswer);
        noItemRead();
        slow = false;
        lateAnswer.run();
        nothingSavedBut("Example Domains");
        assertNull("no scheme is made up", saved().get(0).sourceUrl);

        // The answer is there before the page has its focus back.
        windowTitle = "Chrome: 另一页";
        tapStarInMenu(page(CHROME, ""), savedPanel(), addressBar("iana.org/help"));
        pass(SaveSync.CONFIRM_MS * 2);
        assertEquals("另一页", saved().get(0).title);
        // A document that has a title is asked first.
        tapStarInMenu(page(CHROME, TITLE), savedPanel());
        pass(SaveSync.CONFIRM_MS * 2);
        assertEquals(TITLE, saved().get(0).title);
    }

    @Test public void aPanelThatTitlesBeforeItBecomesVisibleStillSaves() throws Exception {
        on(SaveApp.BROWSER);
        windowTitle = "Chrome: Example Domains";
        AccessibilityNodeInfo page = page(CHROME, ""), bar = addressBar("iana.org/help/example-domains"), panel = savedPanel();
        AccessibilityNodeInfo folder = panel.getChild(0);
        panel.setVisibleToUser(false);
        folder.setVisibleToUser(false);
        show(CHROME, page, panel, bar);
        // Chrome 159 emits PANE_TITLE ("书签已保存") ~14 ms before the bottom sheet becomes visible,
        // and the folder row becomes visible ~170 ms later.
        int state = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, none = AccessibilityEvent.CONTENT_CHANGE_TYPE_UNDEFINED;
        saves.follow(reported(state, panel, AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_TITLE));
        pass(12);
        saves.follow(focusedActivity());
        pass(2);
        panel.setVisibleToUser(true);
        saves.follow(reported(state, panel, none));
        pass(1);
        saves.follow(focusedPage(page));
        pass(170);
        folder.setVisibleToUser(true);
        pass(SaveSync.CONFIRM_MS * 2);
        assertEquals(1, saved().size());
        assertEquals("Example Domains", saved().get(0).title);

        // A panel that stays invisible through the entire window never confirms or reads the page.
        pass(SaveSync.CONFIRM_MS);
        windowTitle = "Chrome: Hidden Panel";
        AccessibilityNodeInfo hidden = savedPanel();
        hidden.setVisibleToUser(false);
        hidden.getChild(0).setVisibleToUser(false);
        show(CHROME, page(CHROME, ""), hidden, bar);
        reads.clear();
        documents = 0;
        saves.follow(reported(state, hidden, AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_TITLE));
        pass(SaveSync.CONFIRM_MS * 2);
        assertEquals("still only the visible save", 1, saved().size());
        assertEquals("page never read without visible confirmation", 0, documents);
    }

    @Test public void aWindowNamedAfterItsBrowserGivesNoTitle() throws Exception {
        for (String title : List.of("Chrome: 标题", "Google Chrome: 标题", "Chromium: 标题", "Chrome：标题", "Chrome ： 标题", "My Browser: 标题", "标题", " 标题 "))
            assertEquals(title, "标题", SaveApp.pageTitle(title, "My Browser"));
        assertEquals("only its own name", "Chrome: 标题", SaveApp.pageTitle("Chrome: Chrome: 标题", "Chrome"));
        for (String title : List.of("Chrome tips: part 1", "Chromebook", "chrome://version", "Jelly: 标题"))
            assertEquals(title, title, SaveApp.pageTitle(title, "Chrome"));
        on(SaveApp.BROWSER);
        for (String title : List.of("", "  ", "Chrome", "Chrome:", "Chrome: ", "Chrome：", "Google Chrome", "Chromium", "Chrome: Chrome", CHROME,
                "New tab", "Chrome: New Tab", "新标签页", "Chrome: 新标签页", "Chrome：新标签页", "Chrome: about:blank")) {
            windowTitle = title;
            pass(SaveSync.CONFIRM_MS);
            tapStarInMenu(page(CHROME, ""), savedPanel());
            nothingSaved("\"" + title + "\"");
        }
        windowTitle = "Chrome: " + TITLE;
        show(CHROME, add(node(CHROME, "compositor_view_holder", FRAME, null), node(CHROME, null, WEB_VIEW, null)), savedPanel());
        saves.follow(opened(active.getChild(1)));
        nothingSaved("a window's title without a document it could belong to");
    }

    @Test public void aPageThatChangesAfterItWasReadIsNotKept() throws Exception {
        on(SaveApp.BROWSER);
        for (String when : List.of("while it settles", "before the write")) {
            for (String what : List.of("window title", "document", "address", "nothing", "address out of sight")) {
                pass(SaveSync.CONFIRM_MS);
                int before = saved().size();
                windowTitle = "Chrome: " + what + " " + when;
                AccessibilityNodeInfo page = page(CHROME, ""), bar = addressBar("iana.org/help/example-domains"), panel = savedPanel();
                show(CHROME, page, bar, panel);
                Runnable change = switch (what) {
                    case "window title" -> () -> windowTitle = "Chrome: 没有收藏的下一页";
                    case "document" -> () -> replaced.put(document(page), web(node(CHROME, null, WEB_VIEW, ""), "rootWebArea"));
                    case "address" -> () -> bar.setText("iana.org/help");
                    case "address out of sight" -> () -> bar.setVisibleToUser(false);
                    default -> () -> { };
                };
                if (when.equals("before the write")) beforeWrite = change;
                documents = 0;
                saves.follow(opened(panel));
                if (when.equals("while it settles")) {
                    pass(SaveSync.CHECK_GAP_MS + SaveSync.SETTLE_MS / 2);
                    assertTrue("read", documents > 0);
                    change.run();
                }
                pass(SaveSync.CONFIRM_MS * 2);
                beforeWrite = () -> { };
                boolean same = what.equals("nothing") || what.equals("address out of sight");
                assertEquals(what + " " + when, before + (same ? 1 : 0), saved().size());
            }
        }
    }

    /** The focus that comes back and a new document are reported in the same words, so one such report is let through, and only then. */
    @Test public void onlyTheReturningFocusIsNotANavigation() throws Exception {
        on(SaveApp.BROWSER);
        for (boolean answered : new boolean[] {true, false}) {
            for (String what : List.of("focus", "focus and a navigation", "another tab", "another title", "too late", "another window")) {
                // Nothing was looked at yet that it could differ from. Its title's event is what tells then.
                if (what.equals("another tab") && !answered) continue;
                pass(SaveSync.CONFIRM_MS);
                int before = saved().size();
                windowTitle = "Chrome: " + what + " " + answered;
                AccessibilityNodeInfo page = page(CHROME, ""), panel = savedPanel();
                show(CHROME, page, panel);
                slow = !answered;
                saves.follow(opened(panel));
                AccessibilityEvent activity = focusedActivity();
                if (what.equals("another window"))
                    ReflectionHelpers.setField(android.view.accessibility.AccessibilityRecord.class, activity, "mSourceWindowId", OTHER);
                saves.follow(activity);
                if (what.equals("too late")) pass(SaveSync.REFOCUS_MS + 1);
                if (what.equals("another tab")) replaced.put(page.getChild(1), host(CHROME, null, FRAME, ""));
                if (what.equals("another title")) saves.follow(renamed());
                saves.follow(focusedPage(page));
                if (what.equals("focus and a navigation")) saves.follow(focusedPage(page));
                if (slow) {
                    slow = false;
                    lateAnswer.run();
                }
                pass(SaveSync.CONFIRM_MS * 2);
                assertEquals(what + " " + answered, before + (what.equals("focus") ? 1 : 0), saved().size());
            }
        }
    }

    /** What a banner of Chrome's reports as it comes or goes. It is out of reach by then, so its node is not to be had. */
    private static AccessibilityEvent banner(int changes) {
        AccessibilityEvent event = event(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, CHROME, PAGE);
        event.setClassName(FRAME);
        event.setContentChangeTypes(changes);
        event.getText().add("翻译网页吗？ 选项位于屏幕顶部附近");
        return event;
    }

    /** As Chrome reports its panel a second time: with its words and its node, but without its app and class. */
    private static AccessibilityEvent nameless(AccessibilityNodeInfo panel) {
        AccessibilityEvent event = opened(panel);
        event.setPackageName(null);
        event.setClassName(null);
        return event;
    }

    @Test public void aBannerOverThePageIsNotANavigation() throws Exception {
        on(SaveApp.BROWSER);
        int none = AccessibilityEvent.CONTENT_CHANGE_TYPE_UNDEFINED, gone = AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_DISAPPEARED;
        for (boolean byPanel : new boolean[] {true, false}) {
            for (String when : List.of("before the first answer", "while it settles", "before the write")) {
                for (String what : List.of("banner", "navigation", "banner and a navigation too many")) {
                    pass(SaveSync.CONFIRM_MS);
                    int before = saved().size();
                    windowTitle = "Chrome: " + what + " " + when + " " + byPanel;
                    AccessibilityNodeInfo page = page(CHROME, ""), panel = savedPanel();
                    show(CHROME, page, panel);
                    Runnable happens = () -> {
                        if (!what.equals("navigation")) {
                            int asked = sources;
                            saves.follow(banner(AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_APPEARED));
                            saves.follow(banner(none));
                            saves.follow(banner(gone));
                            assertEquals("a banner is not asked for", asked, sources);
                        }
                        if (what.equals("banner")) return;
                        saves.follow(focusedPage(page));
                        if (!what.equals("navigation")) saves.follow(focusedPage(page));
                    };
                    slow = when.equals("before the first answer");
                    if (when.equals("before the write")) beforeWrite = happens;
                    documents = 0;
                    if (!byPanel) click(CHROME, null, "Bookmark this page");
                    saves.follow(opened(panel));
                    if (slow) {
                        happens.run();
                        slow = false;
                        lateAnswer.run();
                    } else if (when.equals("while it settles")) {
                        pass(SaveSync.CHECK_GAP_MS + SaveSync.SETTLE_MS / 2);
                        assertTrue("read", documents > 0);
                        happens.run();
                    }
                    pass(SaveSync.CONFIRM_MS * 2);
                    beforeWrite = () -> { };
                    assertEquals(windowTitle, before + (what.equals("banner") ? 1 : 0), saved().size());
                }
            }
        }
    }

    /**
     * Recorded on a Pixel 9 with Chrome 159.0.8154.112: the offer to translate makes way for the bookmark panel. The page
     * reports the focus moving once for each of the two, both times before the activity does.
     */
    @Test public void aBannerThatMakesWayForThePanelStillSaves() throws Exception {
        on(SaveApp.BROWSER);
        windowTitle = "Chrome: Domain Name Services";
        int state = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, content = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED;
        int subtree = AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE, none = AccessibilityEvent.CONTENT_CHANGE_TYPE_UNDEFINED;
        AccessibilityNodeInfo page = page(CHROME, ""), panel = savedPanel();
        show(CHROME, page, panel, addressBar("iana.org/domains"));
        panel.setVisibleToUser(false);
        saves.follow(windows(MENU, AccessibilityEvent.WINDOWS_CHANGE_REMOVED));
        saves.follow(windows(PAGE, AccessibilityEvent.WINDOWS_CHANGE_ADDED));
        pass(12);
        saves.follow(reported(state, panel, AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_TITLE));
        saves.follow(nameless(panel));
        pass(18);
        saves.follow(reported(content, active, subtree));
        saves.follow(banner(none));
        pass(1);
        saves.follow(banner(AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_DISAPPEARED));
        saves.follow(focusedPage(page));
        saves.follow(reported(content, active, subtree));
        panel.setVisibleToUser(true);
        saves.follow(reported(state, panel, none));
        pass(1);
        saves.follow(focusedPage(page));
        saves.follow(reported(AccessibilityEvent.TYPE_VIEW_FOCUSED, panel, none));
        pass(1);
        for (int i = 0; i < 3; i++) saves.follow(windows(PAGE, AccessibilityEvent.WINDOWS_CHANGE_CHILDREN));
        pass(3);
        saves.follow(focusedActivity());
        for (int i = 0; i < 4; i++) {
            pass(100);
            saves.follow(reported(content, panel, subtree));
        }
        saves.follow(nameless(panel));
        nothingSavedBut("Domain Name Services");
    }

    /** The event that names the app may come without its node. The one right after it names no app. */
    @Test public void aPanelThatNamesNoAppIsKnownByItsNode() throws Exception {
        on(SaveApp.BROWSER);
        windowTitle = "Chrome: Domain Name Services";
        AccessibilityNodeInfo panel = savedPanel();
        show(CHROME, page(CHROME, ""), panel);
        AccessibilityNodeInfo foreign = node("com.example.other", "bottom_sheet", FRAME, null), bare = node(CHROME, "status", FRAME, null);
        for (AccessibilityNodeInfo other : List.of(foreign, bare, web(savedPanel(), "dialog"))) {
            other.setPaneTitle("书签已保存");
            saves.follow(nameless(other));
            nothingSaved("not the browser's own panel");
        }
        sources = 0;
        AccessibilityEvent closed = nameless(panel);
        closed.getText().set(0, "书签保存流程已关闭");
        saves.follow(closed);
        configure(SaveApp.BROWSER.key, false);
        saves.follow(nameless(panel));
        configure(SaveApp.BROWSER.key, true);
        assertEquals("other words, then switched off", 0, sources);
        assertEquals(List.of(), reads);

        AccessibilityEvent withoutNode = reported(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, panel, AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_TITLE);
        Shadows.shadowOf(withoutNode).setSourceNode(null);
        saves.follow(withoutNode);
        saves.follow(nameless(panel));
        sources = 0;
        saves.follow(closed);
        assertEquals("other words while a save is followed", 0, sources);
        nothingSavedBut("Domain Name Services");
    }

    /** After a click the panel proves the save only if it announced itself, when it was there before the first look. */
    @Test public void anAnnouncementThatNamesNoAppIsKnownByItsNode() throws Exception {
        on(SaveApp.BROWSER);
        for (boolean own : new boolean[] {false, true}) {
            pass(SaveSync.CONFIRM_MS);
            AccessibilityNodeInfo panel = savedPanel();
            show(CHROME, page(CHROME, TITLE), panel);
            slow = true;
            click(CHROME, null, "Bookmark this page");
            AccessibilityNodeInfo foreign = node("com.example.other", "bottom_sheet", FRAME, null);
            foreign.setPaneTitle("书签已保存");
            saves.follow(nameless(own ? panel : foreign));
            slow = false;
            lateAnswer.run();
            if (own) nothingSavedBut(TITLE);
            else nothingSaved("another app's");
        }
    }

    /** The menu may still hand the window back after its panel has opened. Once, and only to the page's window. */
    @Test public void aMenuThatClosesAfterItsPanelOpenedIsNotTheUserLeaving() throws Exception {
        on(SaveApp.BROWSER);
        for (List<Integer> activated : List.of(List.of(PAGE), List.of(OTHER), List.of(PAGE, PAGE), List.of(PAGE, OTHER), List.of(OTHER, PAGE))) {
            pass(SaveSync.CONFIRM_MS);
            int before = saved().size();
            windowTitle = "Chrome: " + activated;
            AccessibilityNodeInfo panel = savedPanel();
            show(CHROME, page(CHROME, ""), panel);
            saves.follow(opened(panel));
            for (int window : activated) saves.follow(activated(window));
            pass(SaveSync.CONFIRM_MS * 2);
            assertEquals(windowTitle, before + (activated.equals(List.of(PAGE)) ? 1 : 0), saved().size());
        }
    }

    @Test public void theTraceSaysNothingOfThePage() throws Exception {
        on(SaveApp.BROWSER);
        for (boolean debug : new boolean[] {false, true}) {
            pass(SaveSync.CONFIRM_MS);
            org.robolectric.shadows.ShadowLog.clear();
            org.robolectric.shadows.ShadowLog.setLoggable("TakuMemory", debug ? android.util.Log.DEBUG : android.util.Log.INFO);
            windowTitle = "Chrome: 私人标题 " + debug;
            for (boolean leaves : new boolean[] {false, true}) {
                pass(SaveSync.CONFIRM_MS);
                AccessibilityNodeInfo panel = savedPanel();
                show(CHROME, page(CHROME, ""), panel, addressBar("https://example.com/private/" + debug));
                saves.follow(opened(panel));
                if (leaves) saves.follow(activated(OTHER));
                pass(SaveSync.CONFIRM_MS * 2);
            }
            List<String> lines = org.robolectric.shadows.ShadowLog.getLogsForTag("TakuMemory").stream().map(line -> line.msg).toList();
            String about = " window=" + PAGE + " byPanel=true";
            assertEquals(!debug ? List.of() : List.of("Save begun app=BROWSER phase=PROBING" + about,
                    "Save first look app=BROWSER phase=WAITING" + about, "Save confirmed app=BROWSER phase=REPROBING" + about,
                    "Save kept app=BROWSER phase=WRITING" + about, "Save begun app=BROWSER phase=PROBING" + about,
                    "Save first look app=BROWSER phase=WAITING" + about, "Save confirmed app=BROWSER phase=REPROBING" + about,
                    "Save dropped app=BROWSER phase=REPROBING" + about + " reason=WINDOW_SWITCHED"), lines);
        }
    }

    @Test public void aStarInChromesMenuIsFollowedFromItsPanel() throws Exception {
        on(SaveApp.BROWSER);
        int count = 0;
        for (String[] words : new String[][] {{"书签已保存", "已保存至“移动设备书签”"}, {"Bookmark saved", "Saved in Mobile bookmarks"},
                {"Bookmark saved", "Bookmark saved"}}) {
            pass(SaveSync.CONFIRM_MS);
            tapStarInMenu(page(CHROME, TITLE + count), panel(words[0], words[1]));
            pass(SaveSync.CONFIRM_MS * 2);
            assertEquals(words[1], ++count, saved().size());
            assertEquals(TITLE + (count - 1), saved().get(0).title);
        }
        for (String text : List.of(TITLE, "someone@example.com", "移动设备书签")) assertFalse(text, onDisk(text));
        // A star outside the menu reports its click, and the same panel proves it.
        pass(SaveSync.CONFIRM_MS);
        show(CHROME, page(CHROME, "工具栏上的星标"));
        click(CHROME, null, "Bookmark this page");
        AccessibilityNodeInfo panel = panel("书签已保存", "已保存至“移动设备书签”");
        add(active, panel);
        saves.follow(reported(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, panel, AccessibilityEvent.CONTENT_CHANGE_TYPE_UNDEFINED));
        saves.follow(opened(panel));
        pass(SaveSync.CONFIRM_MS * 2);
        assertEquals("工具栏上的星标", saved().get(0).title);
    }

    @Test public void aPanelsWindowIsCheckedBeforeAnythingInItIsRead() throws Exception {
        on(SaveApp.BROWSER);
        slow = true;
        AccessibilityNodeInfo page = page(CHROME, TITLE);
        tapStarInMenu(page, panel("书签已保存", "已保存至“移动设备书签”"));
        assertNotNull(lateAnswer);
        assertEquals("before the first answer", List.of(), reads);
        Runnable first = lateAnswer;
        lateAnswer = null;
        first.run();
        pass(SaveSync.CHECK_GAP_MS);
        assertNotNull("proven and checked again", lateAnswer);
        noItemRead();
        slow = false;
        lateAnswer.run();
        assertTrue("read after the second answer", documents > 0 && reads.contains("byId url_bar"));
        nothingSavedBut(TITLE);

        pass(SaveSync.CONFIRM_MS);
        documents = 0;
        reads.clear();
        secure = true;
        tapStarInMenu(page(CHROME, "受保护的网页"), panel("书签已保存", "已保存至“移动设备书签”"));
        nothingSavedBut(TITLE);
        assertEquals("a protected window", List.of(), reads);
        assertEquals(0, documents);
    }

    /** Whatever is not the browser's own panel opening gets no further than its event. */
    @Test public void nothingElseStandsInForAClick() throws Exception {
        on(SaveApp.values());
        String words = "书签已保存";
        List<AccessibilityNodeInfo> others = new ArrayList<>(List.of(
                web(panel(words, words), "dialog"),
                node(CHROME, "status", FRAME, null), node(CHROME, null, FRAME, null),
                node(CHROME, "snackbar_message", "android.widget.TextView", null), node(CHROME, "snackbar_text", "android.widget.TextView", null),
                node("com.example.other", "bottom_sheet", FRAME, null)));
        for (Stage stage : List.of(RED, INSTA, TUBE)) {
            for (String id : List.of("bottom_sheet", "snackbar_text")) {
                AccessibilityNodeInfo notice = node(stage.source, id, FRAME, null);
                notice.setPaneTitle(stage.message);
                others.add(notice);
            }
        }
        for (java.util.function.Consumer<AccessibilityNodeInfo> secret : List.<java.util.function.Consumer<AccessibilityNodeInfo>>of(
                node -> node.setPassword(true), node -> node.setAccessibilityDataSensitive(true))) {
            AccessibilityNodeInfo panel = panel(words, words);
            secret.accept(panel);
            others.add(panel);
        }
        List<AccessibilityEvent> events = new ArrayList<>();
        for (AccessibilityNodeInfo other : others) {
            if (other.getPaneTitle() == null) other.setPaneTitle(words);
            events.add(opened(other));
            events.add(reported(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, other, AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_TITLE));
        }
        AccessibilityNodeInfo panel = panel(words, "已保存至“移动设备书签”");
        for (int type : new int[] {AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED}) {
            AccessibilityEvent event = reported(type, panel, AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_APPEARED);
            event.getText().add(words);
            events.add(event);
        }
        for (int changes : new int[] {AccessibilityEvent.CONTENT_CHANGE_TYPE_UNDEFINED, AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_DISAPPEARED})
            events.add(reported(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, panel, changes));
        for (java.util.function.Consumer<AccessibilityEvent> change : List.<java.util.function.Consumer<AccessibilityEvent>>of(
                event -> event.setPassword(true), event -> event.setAccessibilityDataSensitive(true),
                event -> event.getText().set(0, "已保存至“移动设备书签”"), event -> event.getText().set(0, "正在跟踪价格"),
                event -> ReflectionHelpers.setField(android.view.accessibility.AccessibilityRecord.class, event, "mSourceWindowId", OTHER),
                event -> Shadows.shadowOf(event).setSourceNode(null))) {
            AccessibilityEvent event = opened(panel);
            change.accept(event);
            events.add(event);
        }
        for (int i = 0; i < events.size(); i++) {
            pass(SaveSync.CONFIRM_MS);
            String source = String.valueOf(events.get(i).getPackageName());
            show(source, page(source, TITLE), panel);
            events.get(i).setEventTime(SystemClock.uptimeMillis());
            saves.follow(events.get(i));
            nothingSaved("event " + i);
        }
        assertEquals(List.of(), reads);
        assertEquals(0, documents);

        configure(SaveApp.BROWSER.key, false);
        tapStarInMenu(page(CHROME, TITLE), panel);
        configure(SaveApp.BROWSER.key, true);
        var keyguard = Shadows.shadowOf(context.getSystemService(KeyguardManager.class));
        keyguard.setKeyguardLocked(true);
        tapStarInMenu(page(CHROME, TITLE), panel);
        keyguard.setKeyguardLocked(false);
        nothingSaved("switched off, then locked");
        assertEquals(List.of(), reads);
    }

    @Test public void aPanelForAnotherPageOrNoneIsNotThisPages() throws Exception {
        on(SaveApp.BROWSER);
        for (String folder : List.of("已保存至“阅读清单”", "Saved in Reading list", "")) {
            tapStarInMenu(page(CHROME, TITLE), panel("书签已保存", folder));
            nothingSaved("a link of the page may have been put there: " + folder);
        }
        noItemRead();
    }

    @Test public void oneSaveIsFollowedOnceHoweverOftenItsPanelOpens() throws Exception {
        on(SaveApp.BROWSER);
        AccessibilityNodeInfo panel = panel("书签已保存", "已保存至“移动设备书签”");
        tapStarInMenu(page(CHROME, TITLE), panel);
        pass(SaveSync.LOOK_MS * 2);
        assertEquals(1, saved().size());
        show(CHROME, page(CHROME, "下一页"), panel);
        saves.follow(opened(panel));
        nothingSavedBut(TITLE);
        // A click that was withdrawn is not taken up again by the panel it opened.
        show(CHROME, page(CHROME, "点了又离开"), panel);
        click(CHROME, null, "Bookmark this page");
        saves.follow(activated(OTHER));
        saves.follow(opened(panel));
        nothingSavedBut(TITLE);
    }

    @Test public void aSaveFollowedFromItsPanelIsWithdrawnLikeAnyOther() throws Exception {
        on(SaveApp.BROWSER);
        for (String when : List.of("before the first answer", "while it settles", "before the write")) {
            AccessibilityNodeInfo page = page(CHROME, TITLE);
            List<Runnable> moves = List.of(
                    // The page's own frame, with and without its node, looks just like the panel's.
                    () -> saves.follow(reported(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, page.getChild(1), AccessibilityEvent.CONTENT_CHANGE_TYPE_UNDEFINED)),
                    () -> saves.follow(navigated(FRAME)),
                    () -> saves.follow(renamed()),
                    () -> saves.follow(reported(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
                            web(node(CHROME, "bottom_sheet", FRAME, null), "genericContainer"), AccessibilityEvent.CONTENT_CHANGE_TYPE_UNDEFINED)),
                    () -> saves.follow(clicked(CHROME, button(CHROME, null, "Back"), "Back")),
                    () -> saves.follow(activated(OTHER)),
                    () -> front = OTHER,
                    () -> {
                        context.sendBroadcast(new android.content.Intent(android.content.Intent.ACTION_SCREEN_OFF));
                        Shadows.shadowOf(Looper.getMainLooper()).idle();
                    },
                    () -> configure(SaveApp.BROWSER.key, true));
            for (int i = 0; i < moves.size(); i++) {
                pass(SaveSync.CONFIRM_MS);
                AccessibilityNodeInfo panel = panel("书签已保存", "已保存至“移动设备书签”");
                show(CHROME, page, panel);
                slow = when.equals("before the first answer");
                if (when.equals("before the write")) beforeWrite = moves.get(i);
                documents = 0;
                saves.follow(opened(panel));
                if (slow) {
                    moves.get(i).run();
                    slow = false;
                    lateAnswer.run();
                } else if (when.equals("while it settles")) {
                    pass(SaveSync.CHECK_GAP_MS + SaveSync.SETTLE_MS / 2);
                    assertTrue("read", documents > 0);
                    moves.get(i).run();
                }
                nothingSaved("move " + i + " " + when);
                beforeWrite = () -> { };
            }
        }
    }

    @Test public void aNavigationReportedAfterTheFirstAnswerStillCounts() throws Exception {
        on(SaveApp.BROWSER);
        slow = true;
        AccessibilityNodeInfo page = page(CHROME, TITLE);
        show(CHROME, page);
        click(CHROME, null, "Bookmark this page");
        replaced.put(document(page), web(node(CHROME, null, WEB_VIEW, "没有收藏的下一页"), "rootWebArea"));
        slow = false;
        lateAnswer.run();
        saves.follow(navigated(FRAME));
        message(CHROME, "Bookmark saved");
        nothingSaved("the next page was already there at the first look");
        noItemRead();
    }

    @Test public void anotherTabOrDocumentIsNoticedWithoutAnEvent() throws Exception {
        on(SaveApp.BROWSER);
        for (String when : List.of("before the proof", "before the second answer", "while it settles", "before the write")) {
            for (boolean tab : new boolean[] {true, false}) {
                // Nothing of the page is fetched before the proof, so until then only another host can show.
                if (!tab && List.of("before the proof", "before the second answer").contains(when)) continue;
                pass(SaveSync.CONFIRM_MS);
                AccessibilityNodeInfo page = page(CHROME, TITLE);
                show(CHROME, page);
                Runnable change = tab ? () -> replaced.put(page.getChild(1), host(CHROME, null, FRAME, "另一个标签页"))
                        : () -> replaced.put(document(page), web(node(CHROME, null, WEB_VIEW, "没有收藏的下一页"), "rootWebArea"));
                click(CHROME, null, "Bookmark this page");
                if (when.equals("before the proof")) change.run();
                message(CHROME, "Bookmark saved");
                slow = when.equals("before the second answer");
                if (slow) {
                    lateAnswer = null;
                    pass(SaveSync.LOOK_MS * 2);
                    change.run();
                    slow = false;
                    lateAnswer.run();
                }
                if (when.equals("while it settles")) {
                    pass(SaveSync.CHECK_GAP_MS + SaveSync.SETTLE_MS / 2);
                    change.run();
                }
                if (when.equals("before the write")) beforeWrite = change;
                nothingSaved((tab ? "tab " : "document ") + when);
                beforeWrite = () -> { };
            }
        }
    }

    @Test public void onlyTheDocumentGivesATitle() throws Exception {
        on(SaveApp.BROWSER);
        show(CHROME, add(node(CHROME, "compositor_view_holder", "android.widget.FrameLayout", null), node(CHROME, null, "android.webkit.WebView", TITLE)));
        click(CHROME, null, "Bookmark this page");
        message(CHROME, "Bookmark saved");
        nothingSaved("a page that does not show its document");
        AccessibilityNodeInfo frame = node(CHROME, null, "android.webkit.WebView", null);
        add(frame, web(node(CHROME, null, "android.webkit.WebView", "页面里的内容"), "iframe"));
        show(CHROME, add(node(CHROME, "compositor_view_holder", "android.widget.FrameLayout", null), frame));
        click(CHROME, null, "Bookmark this page");
        message(CHROME, "Bookmark saved");
        nothingSaved("something of a page that is not its document");
        show(CHROME, page(CHROME, null, node(CHROME, null, "android.webkit.WebView", "页面里的内容")));
        click(CHROME, null, "Bookmark this page");
        message(CHROME, "Bookmark saved");
        nothingSaved("a page without a title");
    }

    @Test public void theNextItemIsNeverTakenForTheSavedOne() throws Exception {
        on(SaveApp.XIAOHONGSHU, SaveApp.YOUTUBE);
        List<java.util.function.Consumer<AccessibilityNodeInfo>> moves = List.of(
                button -> open(RED, RED.offer, "没有收藏的下一条"),
                button -> button.setVisibleToUser(false),
                button -> at(button, 900),
                button -> button.setContentDescription(RED.offer),
                button -> saves.follow(event(AccessibilityEvent.TYPE_VIEW_SCROLLED, XHS, PAGE)));
        for (int i = 0; i < moves.size(); i++) {
            var move = moves.get(i);
            for (String when : List.of("second answer", "settling", "write")) {
                AccessibilityNodeInfo button = open(RED, RED.offer, TITLE);
                click(XHS, button, RED.offer);
                button.setContentDescription(RED.done);
                slow = when.equals("second answer");
                lateAnswer = null;
                if (when.equals("write")) beforeWrite = () -> move.accept(button);
                pass(SaveSync.CHECK_GAP_MS + SaveSync.SETTLE_MS / 2);
                if (!when.equals("write")) move.accept(button);
                if (slow) {
                    slow = false;
                    lateAnswer.run();
                }
                nothingSaved("move " + i + " before the " + when);
                beforeWrite = () -> { };
            }
        }
        // Proven by its notice, and on offer again before it is read.
        AccessibilityNodeInfo undone = open(RED, RED.done, TITLE);
        click(XHS, undone, RED.done);
        message(XHS, RED.message);
        pass(SaveSync.LOOK_MS);
        undone.setContentDescription(RED.offer);
        nothingSaved("not saved after all");
        // Its own scroll in another window moves nothing here, and a press that swells the button is not a move.
        AccessibilityNodeInfo button = open(RED, RED.offer, TITLE);
        click(XHS, button, RED.offer);
        button.setContentDescription(RED.done);
        button.setBoundsInScreen(new Rect(-5, 495, 1040, 555));
        saves.follow(event(AccessibilityEvent.TYPE_VIEW_SCROLLED, XHS, OTHER));
        nothingSavedBut(TITLE);
    }

    @Test public void anAnswerToAnEarlierClickLeavesTheNextOneAlone() throws Exception {
        on(SaveApp.XIAOHONGSHU);
        slow = true;
        click(XHS, open(RED, RED.offer, "第一条"), RED.offer);
        Runnable first = lateAnswer;
        AccessibilityNodeInfo button = open(RED, RED.offer, "第二条");
        click(XHS, button, RED.offer);
        Runnable second = lateAnswer;
        first.run();
        slow = false;
        second.run();
        button.setContentDescription(RED.done);
        pass(SaveSync.CHECK_GAP_MS / 2);
        first.run();
        nothingSavedBut("第二条");
    }

    @Test public void whateverTheUserDoesNextWithdrawsAWaitingWrite() throws Exception {
        on(SaveApp.XIAOHONGSHU);
        List<Runnable> queue = new ArrayList<>();
        SaveSync held = writingTo(queue);
        AccessibilityNodeInfo[] button = new AccessibilityNodeInfo[1];
        for (Runnable next : List.<Runnable>of(
                () -> held.follow(clicked(XHS, button(XHS, null, "评论"), "评论")),
                () -> held.follow(clicked(XHS, button[0], RED.done)),
                () -> held.follow(event(AccessibilityEvent.TYPE_VIEW_SCROLLED, XHS, PAGE)),
                () -> held.follow(activated(PAGE)),
                () -> held.advance(SaveSync.Reason.STOPPED))) {
            button[0] = open(RED, RED.offer, TITLE);
            held.follow(clicked(XHS, button[0], RED.offer));
            button[0].setContentDescription(RED.done);
            pass(SaveSync.LOOK_MS * 4);
            assertEquals("proven and waiting", 1, queue.size());
            next.run();
            pressed = button[0];   // Everything on screen still looks as it did.
            queue.remove(0).run();
            assertEquals(0, saved().size());
            held.advance(SaveSync.Reason.STOPPED);
        }
        button[0] = open(RED, RED.offer, TITLE);
        held.follow(clicked(XHS, button[0], RED.offer));
        button[0].setContentDescription(RED.done);
        pass(SaveSync.CONFIRM_MS * 3);
        queue.remove(0).run();
        nothingSavedBut(TITLE);
    }

    @Test public void theLibraryNoticesALockOrASwitchThatCameAndWentDuringItsCheck() throws Exception {
        on(SaveApp.XIAOHONGSHU);
        List<Runnable> queue = new ArrayList<>();
        SaveSync held = writingTo(queue);
        for (Runnable passing : List.<Runnable>of(
                () -> {
                    context.sendBroadcast(new android.content.Intent(android.content.Intent.ACTION_SCREEN_OFF));
                    Shadows.shadowOf(Looper.getMainLooper()).idle();
                },
                () -> {
                    configure(SaveApp.XIAOHONGSHU.key, false);
                    configure(SaveApp.XIAOHONGSHU.key, true);
                },
                () -> held.advance(SaveSync.Reason.STOPPED))) {
            AccessibilityNodeInfo button = open(RED, RED.offer, TITLE);
            held.follow(clicked(XHS, button, RED.offer));
            button.setContentDescription(RED.done);
            pass(SaveSync.LOOK_MS * 4);
            // The second look at the window is the one inside the library.
            int[] looks = {0};
            duringLook = () -> { if (++looks[0] == 2) passing.run(); };
            queue.remove(0).run();
            duringLook = () -> { };
            assertEquals("asked inside the library", 2, looks[0]);
            assertEquals(0, saved().size());
        }
    }

    @Test public void aLockReachesTheRunningServiceWithoutHoldingOnToIt() throws Exception {
        MemoryStore.instance = store;
        List<Runnable> listeners = ReflectionHelpers.getStaticField(org.agentos.notebook.LibraryAccess.class, "LOCK_LISTENERS");
        ObservationService first = org.robolectric.Robolectric.buildService(ObservationService.class).get();
        ObservationService second = org.robolectric.Robolectric.buildService(ObservationService.class).get();
        try {
            first.onServiceConnected();
            int registered = listeners.size();
            second.onServiceConnected();
            assertEquals("once for the process", registered, listeners.size());
            for (Runnable listener : listeners)
                for (var field : listener.getClass().getDeclaredFields())
                    assertFalse(listener.toString(), android.content.Context.class.isAssignableFrom(field.getType()) && field.getType() != Context.class
                            || field.getType() == SaveSync.class);
            java.util.concurrent.atomic.AtomicLong epoch = ReflectionHelpers.getField(second.saves, "interactionEpoch");
            long before = epoch.get();
            context.sendBroadcast(new android.content.Intent(android.content.Intent.ACTION_SCREEN_OFF));
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertEquals(before + 1, epoch.get());
            ObservationService.policyChanged();
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertEquals(before + 2, epoch.get());
            second.onInterrupt();
            assertEquals(before + 3, epoch.get());
        } finally {
            for (ObservationService service : List.of(second, first)) {
                service.surfaces = null;   // Its connection is staged and has nothing at the other end.
                service.onDestroy();
            }
        }
        assertNull(ObservationService.current);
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
