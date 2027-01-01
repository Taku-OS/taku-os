package org.agentos.memory;

import android.graphics.Rect;
import android.os.Handler;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.Display;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;
import org.agentos.ai.NotebookSocialSource;
import org.agentos.notebook.LibraryAccess;
import org.agentos.notebook.NotebookStore;

/**
 * Keeps what the user saves in another app, for the apps they switched on. Nothing is looked at until the app's own save
 * button is clicked. For two seconds after that it waits for proof that the item went from not saved to saved, and drops
 * the click without it. Kept are the title and, where the app shows one outside an input field, the link. Independent of
 * page capture: neither needs the other to be on.
 */
final class SaveSync {
    static final long CONFIRM_MS = 2_000, LOOK_MS = 250;
    private static final int MAX_NODES = 600, MAX_TITLE = 200;
    /** Every wording in {@link SaveApp} holds one of these. */
    private static final List<String> MESSAGE_WORDS = List.of("saved", "added", "bookmarked", "已", "收藏成功");
    private static final String WEB_VIEW = "android.webkit.WebView";

    /** What the accessibility service can see and check. */
    interface Screen {
        AccessibilityNodeInfo active();
        /** Roots of every window on the main display. */
        List<AccessibilityNodeInfo> windows();
        /** The same node as it is now; null once it is gone. */
        AccessibilityNodeInfo now(AccessibilityNodeInfo node);
        /** The nodes of a window whose text or description contains these words, whatever their case. */
        List<AccessibilityNodeInfo> find(AccessibilityNodeInfo root, String words);
        /** Runs {@code then} only if the window is not protected against capture. */
        void unlessSecure(int window, Runnable then);
    }

    private enum Button { GONE, OFFERED, SAVED }
    private record Item(String title, String link, int window) {
        boolean same(Item other) { return title.equals(other.title) && link.equals(other.link); }
    }

    private static final class Click {
        final SaveApp app;
        final String source, label;
        final AccessibilityNodeInfo button;
        final long locks = LibraryAccess.locks(), until = SystemClock.uptimeMillis() + CONFIRM_MS;
        boolean offered;
        Item item;

        Click(SaveApp app, String source, String label, AccessibilityNodeInfo button) {
            this.app = app;
            this.source = source;
            this.label = label;
            this.button = button;
        }
    }

    private static final class PrivateScreen extends Exception {
        PrivateScreen() { super(null, null, false, false); }
    }

    private final MemoryStore store;
    private final Screen screen;
    private final Handler main;
    private final Executor writes;
    private final Runnable look = this::look;
    private Click click;   // Main thread only, like everything here except keep.

    SaveSync(MemoryStore store, Screen screen, Handler main, Executor writes) {
        this.store = store;
        this.screen = screen;
        this.main = main;
        this.writes = writes;
    }

    void stop() {
        main.removeCallbacks(look);
        click = null;
    }

    void clicked(AccessibilityEvent event) {
        String source = String.valueOf(event.getPackageName());
        SaveApp app = SaveApp.of(source);
        if (app == null || !allowed(app) || event.getDisplayId() != Display.DEFAULT_DISPLAY || event.isPassword()) return;
        AccessibilityNodeInfo button = event.getSource();
        String label = label(event);
        boolean known = button != null && app.button(id(button)), offers = app.offers(label), saved = app.saved(label);
        if (!known && !offers && !saved || saved && !app.toggles) return;
        // A page may have a "Bookmark" button of its own.
        if (button != null && (button.isPassword() || button.isEditable() || inWebPage(button))) return;
        stop();
        click = new Click(app, source, label, button);
        look();
    }

    private void look() {
        Click current = click;
        if (current == null) return;
        if (!current(current)) {
            stop();
            return;
        }
        AccessibilityNodeInfo button = current.button == null ? null : screen.now(current.button);
        Button state = state(current.app, button);
        // The click reports the button as it was or as it is now. Only a button seen on offer proves the change; without
        // that it takes the app's own message, which appears on saving and not on removing.
        if (state == Button.OFFERED || current.app.offers(current.label)
                && (state == Button.GONE || current.app.saved(label(button)))) current.offered = true;
        boolean confirmed = state == Button.SAVED && current.offered || state != Button.OFFERED && messageShown(current);
        try {
            if (current.item == null || confirmed) {
                Item now = item(current);
                // The user has moved on, so the proof may belong to another item.
                if (now != null && current.item != null && !now.same(current.item)) {
                    stop();
                    return;
                }
                if (current.item == null) current.item = now;
            }
        } catch (PrivateScreen refused) {
            stop();
            return;
        }
        if (confirmed && current.item != null) {
            stop();
            screen.unlessSecure(current.item.window, () -> writes.execute(() -> keep(current)));
        } else if (SystemClock.uptimeMillis() >= current.until) stop();
        else main.postDelayed(look, LOOK_MS);
    }

    private void keep(Click confirmed) {
        try {
            if (!current(confirmed)) return;
            new NotebookStore(store.context).saveFound(confirmed.source, sourceLabel(confirmed.source),
                    confirmed.item.title, confirmed.item.link, () -> permitted(confirmed));
        } catch (Exception refused) {
            store.failed("Saved item", refused);
        }
    }

    private boolean allowed(SaveApp app) {
        return store.prefs.getBoolean(app.key, false) && LibraryAccess.readable(store.context)
                && store.context.getSystemService(PowerManager.class).isInteractive();
    }

    /** Still switched on, and not locked since the click even if the phone is unlocked again. */
    private boolean permitted(Click since) { return allowed(since.app) && since.locks == LibraryAccess.locks(); }

    private boolean current(Click since) {
        if (!permitted(since)) return false;
        AccessibilityNodeInfo active = screen.active();
        return active != null && since.source.contentEquals(String.valueOf(active.getPackageName()));
    }

    private static Button state(SaveApp app, AccessibilityNodeInfo button) {
        if (button == null || !button.isVisibleToUser()) return Button.GONE;
        // A tab or chip with the same word can be selected too, so that counts only on a button known by its id.
        boolean marked = app.button(id(button)) && (button.isSelected() || button.isChecked());
        if (marked || app.saved(label(button))) return Button.SAVED;
        return app.button(id(button)) || app.offers(label(button)) ? Button.OFFERED : Button.GONE;
    }

    /** Asks each window for the few nodes that hold the wording of a confirmation, never for the page. */
    private boolean messageShown(Click click) {
        for (AccessibilityNodeInfo root : screen.windows()) {
            if (root == null || !click.source.contentEquals(String.valueOf(root.getPackageName()))) continue;
            for (String word : MESSAGE_WORDS)
                for (AccessibilityNodeInfo found : screen.find(root, word))
                    if (found.isVisibleToUser() && !found.isEditable() && !found.isPassword() && !found.equals(click.button)
                            && click.app.confirms(label(found)) && !inWebPage(found)) return true;
        }
        return false;
    }

    /**
     * Walks the active window by view id and class. Text is read only from the title and a non-editable address, and a
     * screen with a password or protected field is refused as a whole. Null when the title is missing or not the only one.
     */
    private Item item(Click click) throws PrivateScreen {
        AccessibilityNodeInfo root = screen.active();
        if (root == null) return null;
        String title = "", link = "";
        List<AccessibilityNodeInfo> titles = new ArrayList<>(), buttons = new ArrayList<>();
        var left = new ArrayDeque<AccessibilityNodeInfo>();
        left.push(root);
        for (int seen = 0; !left.isEmpty() && seen < MAX_NODES; seen++) {
            AccessibilityNodeInfo node = left.pop();
            if (!node.isVisibleToUser()) continue;
            if (node.isPassword() || node.isAccessibilityDataSensitive()) throw new PrivateScreen();
            if (node.isEditable()) continue;
            String id = id(node);
            if (click.app.readsWebPage()) {
                if (title.isEmpty() && webPage(node)) title = text(node);
                if (link.isEmpty() && id.equals("url_bar") && !inWebPage(node)) link = text(node);
            } else if (click.app.title(id)) titles.add(node);
            else if (click.app.button(id)) buttons.add(node);
            for (int i = node.getChildCount() - 1; i >= 0; i--) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) left.push(child);
            }
        }
        if (!click.app.readsWebPage()) title = click.app.feed ? below(click.button, buttons, titles) : only(titles);
        return title.isEmpty() ? null : new Item(title, link, root.getWindowId());
    }

    private static String only(List<AccessibilityNodeInfo> titles) {
        List<String> shown = titles.stream().map(SaveSync::text).filter(text -> !text.isEmpty()).distinct().toList();
        return shown.size() == 1 ? shown.get(0) : "";
    }

    /** The first title under this button, unless another item's button comes before it. */
    private static String below(AccessibilityNodeInfo button, List<AccessibilityNodeInfo> buttons, List<AccessibilityNodeInfo> titles) {
        if (button == null) return only(titles);
        int from = top(button), to = Integer.MAX_VALUE, nearest = Integer.MAX_VALUE;
        for (AccessibilityNodeInfo other : buttons) if (top(other) > from) to = Math.min(to, top(other));
        String title = "";
        for (AccessibilityNodeInfo candidate : titles) {
            int at = top(candidate);
            if (at < from || at >= to || at >= nearest) continue;
            nearest = at;
            title = text(candidate);
        }
        return title;
    }

    private static int top(AccessibilityNodeInfo node) {
        Rect bounds = new Rect();
        node.getBoundsInScreen(bounds);
        return bounds.top;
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
