package org.agentos.memory;

import android.graphics.Rect;
import android.os.Handler;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.Display;
import android.view.View;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.regex.Pattern;
import org.agentos.ai.NotebookSocialSource;
import org.agentos.notebook.BrowserAddress;
import org.agentos.notebook.LibraryAccess;
import org.agentos.notebook.NotebookStore;

/**
 * Keeps what the user saves in another app, for the apps they switched on. Nothing is looked at until the app's own save
 * button is clicked. Then, in this order and within two seconds of the click: the window must not be protected against
 * capture, the item must go from not saved to saved, and only then are its title and, in a browser, the page's address
 * read from the few controls that hold them. Everything stays tied to the window that was clicked. Independent of page
 * capture: neither needs the other to be on.
 */
final class SaveSync {
    static final long CONFIRM_MS = 2_000, LOOK_MS = 250;
    /** The platform refuses a second check of the same window within a third of a second. */
    static final long CHECK_GAP_MS = 350;
    private static final int MAX_TITLE = 200, NOTICE_DEPTH = 4, PAGE_DEPTH = 4;
    /** Every wording in {@link SaveApp} holds one of these. */
    private static final List<String> MESSAGE_WORDS = List.of("saved", "added", "bookmarked", "已", "收藏成功");
    private static final Pattern NOTICE = Pattern.compile("(?i)snack_?bar|toast");
    /** What a browser keeps its page in: Chromium's and Jelly's. */
    private static final Set<String> PAGE_HOLDERS = Set.of("compositor_view_holder", "webView");
    private static final String WEB_VIEW = "android.webkit.WebView";

    /** What the accessibility service can see and check. */
    interface Screen {
        int NO_WINDOW = -1;
        /** The window in front on the main display. A menu or popup counts as the window it belongs to. */
        int front();
        /** The window this one belongs to, or itself; {@link #NO_WINDOW} once it is gone. */
        int owner(int window);
        AccessibilityNodeInfo root(int window);
        /** The same node as it is now; null once it is gone. */
        AccessibilityNodeInfo now(AccessibilityNodeInfo node);
        /** The nodes of a window whose text or description contains these words, whatever their case. */
        List<AccessibilityNodeInfo> find(AccessibilityNodeInfo root, String words);
        /** The app's own views with this id, given without the package. */
        List<AccessibilityNodeInfo> byId(AccessibilityNodeInfo root, String id);
        /** The node with the input focus, or null. */
        AccessibilityNodeInfo focused(AccessibilityNodeInfo root);
        /** Runs {@code then} only if the window is not protected against capture. */
        void unlessSecure(int window, Runnable then);
    }

    private enum Button { GONE, OFFERED, SAVED }
    private record Item(String title, String author, String link) {}

    private static final class Click {
        final SaveApp app;
        final String source, label;
        final AccessibilityNodeInfo button;
        final int window;
        final long locks = LibraryAccess.locks(), until;
        /** Confirmations of an earlier save that were still on screen. They prove nothing about this one. */
        final Set<String> earlier = new HashSet<>();
        boolean offered;
        long checked;

        Click(SaveApp app, String source, String label, AccessibilityNodeInfo button, int window, long at) {
            this.app = app;
            this.source = source;
            this.label = label;
            this.button = button;
            this.window = window;
            until = at + CONFIRM_MS;
            offered = state(app, button) == Button.OFFERED;
        }
    }

    private final MemoryStore store;
    private final Screen screen;
    private final Handler main;
    private final Executor writes;
    private Click click;   // Main thread only, like everything here except keep and what it asks.

    SaveSync(MemoryStore store, Screen screen, Handler main, Executor writes) {
        this.store = store;
        this.screen = screen;
        this.main = new Handler(main.getLooper());   // Its own queue, so stop can empty it.
        this.writes = writes;
    }

    void stop() {
        main.removeCallbacksAndMessages(null);
        click = null;
    }

    void clicked(AccessibilityEvent event) {
        if (event.getDisplayId() != Display.DEFAULT_DISPLAY) return;
        // Whatever this click is, the user has moved on, so a proof still to come may belong to another item.
        stop();
        String source = String.valueOf(event.getPackageName());
        SaveApp app = SaveApp.of(source);
        if (app == null || !allowed(app) || event.isPassword()) return;
        AccessibilityNodeInfo button = event.getSource();
        // A browser's menu is gone with the click and its window shows one page. Elsewhere only the button tells which item.
        if (button == null && !app.readsWebPage()) return;
        String label = label(event);
        boolean known = button != null && app.ids.contains(id(button)), offers = app.offers(label), saved = app.saved(label);
        if (!known && !offers && !saved || saved && !app.toggles) return;
        // A page may have a "Bookmark" button of its own.
        if (button != null && (button.isPassword() || button.isEditable() || inWebPage(button))) return;
        int window = screen.owner(event.getWindowId());
        if (window == Screen.NO_WINDOW) return;
        Click next = new Click(app, source, label, button, window, Math.min(event.getEventTime(), SystemClock.uptimeMillis()));
        click = next;
        main.postAtTime(this::stop, next.until);
        ifSafe(next, () -> {
            next.earlier.addAll(confirmations(next));
            look(next);
        });
    }

    private void look(Click current) {
        if (!waiting(current)) return;
        if (!confirmed(current)) {
            main.postDelayed(() -> look(current), LOOK_MS);
            return;
        }
        // Checked again right before reading: an app can protect a window at any time.
        main.postAtTime(() -> ifSafe(current, () -> take(current)), current.checked + CHECK_GAP_MS);
    }

    /** The answer may come late, so it is accepted only while the click is still waiting for it. */
    private void ifSafe(Click current, Runnable then) {
        if (!waiting(current)) return;
        current.checked = SystemClock.uptimeMillis();
        screen.unlessSecure(current.window, () -> { if (waiting(current)) then.run(); });
    }

    /** Time first: after the deadline nothing counts as a proof any more, whatever the screen shows. */
    private boolean waiting(Click since) {
        if (click != since) return false;
        if (SystemClock.uptimeMillis() < since.until && current(since)) return true;
        stop();
        return false;
    }

    private boolean confirmed(Click current) {
        AccessibilityNodeInfo button = now(current);
        Button state = state(current.app, button);
        // The click reports the button as it was or as it is now. Only a button seen on offer proves the change; without
        // that it takes the app's own message, which appears on saving and not on removing.
        if (state == Button.OFFERED || current.app.offers(current.label)
                && (state == Button.GONE || current.app.saved(label(button)))) current.offered = true;
        if (state == Button.SAVED && current.offered) return true;
        // A message does not name its item. It counts while the clicked button still shows which one that is.
        boolean itemShown = current.app.readsWebPage() || button != null && button.isVisibleToUser();
        return state != Button.OFFERED && itemShown && !current.earlier.containsAll(confirmations(current));
    }

    private void take(Click confirmed) {
        AccessibilityNodeInfo button = now(confirmed);
        boolean undone = state(confirmed.app, button) == Button.OFFERED;
        Item item = undone ? null : item(confirmed, button);
        stop();
        if (item != null) writes.execute(() -> keep(confirmed, item));
    }

    private void keep(Click confirmed, Item item) {
        try {
            if (!current(confirmed)) return;
            new NotebookStore(store.context).saveFound(confirmed.source, sourceLabel(confirmed.source),
                    item.title, item.author, item.link, () -> current(confirmed));
        } catch (Exception refused) {
            store.failed("Saved item", refused);
        }
    }

    private AccessibilityNodeInfo now(Click click) { return click.button == null ? null : screen.now(click.button); }

    private boolean allowed(SaveApp app) {
        return store.prefs.getBoolean(app.key, false) && LibraryAccess.readable(store.context)
                && store.context.getSystemService(PowerManager.class).isInteractive();
    }

    /**
     * Still switched on, not locked since the click even if the phone is unlocked again, and the clicked window still in
     * front. The window comes before its content, so the library never waits for an app other than the one clicked.
     */
    private boolean current(Click since) {
        if (!allowed(since.app) || since.locks != LibraryAccess.locks() || screen.front() != since.window) return false;
        AccessibilityNodeInfo root = screen.root(since.window);
        return root != null && since.source.contentEquals(String.valueOf(root.getPackageName()));
    }

    private static Button state(SaveApp app, AccessibilityNodeInfo button) {
        if (button == null || !button.isVisibleToUser()) return Button.GONE;
        // A tab or chip with the same word can be selected too, so that counts only on a button known by its id.
        boolean known = app.ids.contains(id(button));
        if (known && (button.isSelected() || button.isChecked()) || app.saved(label(button))) return Button.SAVED;
        return known || app.offers(label(button)) ? Button.OFFERED : Button.GONE;
    }

    /** The app's confirmations on screen. Of what the window finds for their wording, only notices have their text read. */
    private Set<String> confirmations(Click click) {
        Set<String> shown = new HashSet<>();
        AccessibilityNodeInfo root = screen.root(click.window);
        if (root == null) return shown;
        for (String word : MESSAGE_WORDS)
            for (AccessibilityNodeInfo found : screen.find(root, word))
                if (!found.equals(click.button) && notice(found) && click.app.confirms(label(found))) shown.add(label(found));
        return shown;
    }

    /** A toast, a snackbar, or what the app itself marks as a status to announce. The same words in a page are not one. */
    private static boolean notice(AccessibilityNodeInfo node) {
        if (!readable(node) || node.isEditable() || inWebPage(node)) return false;
        AccessibilityNodeInfo at = node;
        for (int depth = 0; at != null && depth < NOTICE_DEPTH; at = at.getParent(), depth++)
            if (at.getLiveRegion() != View.ACCESSIBILITY_LIVE_REGION_NONE || NOTICE.matcher(id(at)).find()
                    || NOTICE.matcher(String.valueOf(at.getClassName())).find()) return true;
        return false;
    }

    /** Read from the clicked window as it is now. Null when the title is missing or not the only one. */
    private Item item(Click click, AccessibilityNodeInfo button) {
        AccessibilityNodeInfo root = screen.root(click.window);
        if (root == null) return null;
        AccessibilityNodeInfo focused = screen.focused(root);
        if (focused != null && (focused.isPassword() || focused.isAccessibilityDataSensitive())) return null;
        String title, author = "", link = "";
        if (click.app.readsWebPage()) {
            title = pageTitle(root);
            String address = BrowserAddress.committed(controls(root, Set.of(BrowserAddress.viewId(click.source))));
            if (address != null) link = address;
        } else if (click.app.feed) {
            if (button == null) return null;
            List<AccessibilityNodeInfo> buttons = controls(root, click.app.ids);
            title = nearest(button, buttons, controls(root, click.app.titles), 1);
            author = nearest(button, buttons, controls(root, click.app.authors), -1);
        } else {
            title = only(controls(root, click.app.titles));
            author = only(controls(root, click.app.authors));
        }
        return title.isEmpty() ? null : new Item(title, author, link);
    }

    private List<AccessibilityNodeInfo> controls(AccessibilityNodeInfo root, Collection<String> ids) {
        List<AccessibilityNodeInfo> controls = new ArrayList<>();
        for (String id : ids)
            for (AccessibilityNodeInfo node : screen.byId(root, id)) if (readable(node) && !inWebPage(node)) controls.add(node);
        return controls;
    }

    private String pageTitle(AccessibilityNodeInfo root) {
        for (String id : PAGE_HOLDERS)
            for (AccessibilityNodeInfo holder : screen.byId(root, id)) {
                String title = pageTitle(holder, false, 0);
                if (!title.isEmpty()) return title;
            }
        return "";
    }

    /** Down to the page and no further. A WebView without a title may hold the page as one more WebView. */
    private static String pageTitle(AccessibilityNodeInfo node, boolean inPage, int depth) {
        boolean page = webPage(node);
        if (!readable(node) || inPage && !page) return "";
        String title = page ? text(node) : "";
        if (!title.isEmpty() || inPage || depth == PAGE_DEPTH) return title;
        for (int i = 0; i < node.getChildCount() && title.isEmpty(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) title = pageTitle(child, page, depth + 1);
        }
        return title;
    }

    private static String only(List<AccessibilityNodeInfo> nodes) {
        List<String> shown = nodes.stream().map(SaveSync::text).filter(text -> !text.isEmpty()).distinct().toList();
        return shown.size() == 1 ? shown.get(0) : "";
    }

    /**
     * The first of these below this button, or above it, unless another item's button comes before it.
     * @param down 1 to look below, -1 above
     */
    private static String nearest(AccessibilityNodeInfo button, List<AccessibilityNodeInfo> buttons,
            List<AccessibilityNodeInfo> nodes, int down) {
        int from = top(button), limit = Integer.MAX_VALUE;
        for (AccessibilityNodeInfo other : buttons) if ((top(other) - from) * down > 0) limit = Math.min(limit, (top(other) - from) * down);
        AccessibilityNodeInfo nearest = null;
        for (AccessibilityNodeInfo candidate : nodes) {
            int distance = (top(candidate) - from) * down;
            if (distance < 0 || distance >= limit) continue;
            limit = distance;
            nearest = candidate;
        }
        return nearest == null ? "" : text(nearest);
    }

    private static int top(AccessibilityNodeInfo node) {
        Rect bounds = new Rect();
        node.getBoundsInScreen(bounds);
        return bounds.top;
    }

    private static boolean readable(AccessibilityNodeInfo node) {
        return node.isVisibleToUser() && !node.isPassword() && !node.isAccessibilityDataSensitive();
    }

    private static boolean webPage(AccessibilityNodeInfo node) { return WEB_VIEW.contentEquals(String.valueOf(node.getClassName())); }

    private static boolean inWebPage(AccessibilityNodeInfo node) {
        int depth = 0;
        for (AccessibilityNodeInfo at = node; at != null && depth < 64; at = at.getParent(), depth++) if (webPage(at)) return true;
        return false;
    }

    private static String id(AccessibilityNodeInfo node) {
        String id = node.getViewIdResourceName();
        return id == null ? "" : id.substring(id.lastIndexOf('/') + 1);
    }

    private static String label(AccessibilityNodeInfo node) {
        CharSequence label = node.getContentDescription() == null ? node.getText() : node.getContentDescription();
        return label == null ? "" : label.toString();
    }

    private static String label(AccessibilityEvent event) {
        if (event.getContentDescription() != null) return event.getContentDescription().toString();
        return event.getText().size() == 1 ? String.valueOf(event.getText().get(0)) : "";
    }

    /** The first line. A caption's remaining lines are the post itself. */
    private static String text(AccessibilityNodeInfo node) {
        String line = node.getText() == null ? "" : node.getText().toString().strip().lines().findFirst().orElse("").strip();
        return line.length() <= MAX_TITLE ? line : line.substring(0, line.offsetByCodePoints(0, line.codePointCount(0, MAX_TITLE)));
    }

    private String sourceLabel(String source) {
        NotebookSocialSource platform = NotebookSocialSource.byPackage(source);
        if (platform != null) return platform.displayName();
        var packages = store.context.getPackageManager();
        try {
            return packages.getApplicationLabel(packages.getApplicationInfo(source, 0)).toString();
        } catch (android.content.pm.PackageManager.NameNotFoundException unavailable) {
            return source;
        }
    }
}
