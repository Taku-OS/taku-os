package org.agentos.memory;

import android.graphics.Rect;
import android.os.Handler;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import android.view.Display;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicLong;
import org.agentos.ai.NotebookSocialSource;
import org.agentos.notebook.BrowserAddress;
import org.agentos.notebook.LibraryAccess;
import org.agentos.notebook.NotebookStore;

/**
 * Keeps what the user saves in another app, for the apps they switched on. Independent of page capture: neither needs the
 * other to be on.
 *
 * <p>One click is followed at a time, through the steps of {@link Phase}. Chrome closes its menu before the click on the star
 * in it is reported, so there the bookmark panel that opens stands in for the click. Nothing of a window is looked at before
 * it is known not to be protected against capture, save for the one control an event itself reports: as the clicked button, as
 * the app's notice, or as the frame that changed, which may be that notice. No title, address or web document is fetched
 * before the save is proven, a window's title included. Whatever the user does next moves {@link #interactionEpoch} on, and
 * {@link #refusal} is the one check that every step, the library's own included, has to pass.
 */
final class SaveSync {
    /** How long a save may take to be proven, and how long its notice may still turn up after the next click. */
    static final long CONFIRM_MS = 2_000;
    static final long LOOK_MS = 250;
    /** The platform refuses a second check of the same window within a third of a second; keep comfortable margin after IPC returns. */
    static final long CHECK_GAP_MS = 450;
    /** Scrolling is reported up to a tenth of a second late, so what was read waits this long for it. */
    static final long SETTLE_MS = 150;
    /** How soon after the focus moved in its window a browser's page reports that. Recorded: up to 11 ms, from the same dispatch. */
    static final long REFOCUS_MS = 250;
    private static final int MAX_TITLE = 200;
    /** What a browser keeps its page in: Chromium's and Jelly's. */
    private static final Set<String> PAGE_HOLDERS = Set.of("compositor_view_holder", "webView");
    /** What a page's host view calls itself: Jelly's and Chromium's, whose {@code ContentView} is a plain frame. */
    private static final String WEB_VIEW = "android.webkit.WebView", FRAME = "android.widget.FrameLayout";
    /** Chromium names the role of every node that comes from a page, and of no other. */
    private static final String WEB_ROLE = "AccessibilityNodeInfo.chromeRole", DOCUMENT = "rootWebArea";

    /** Chromium's panel for a new bookmark, and the line in it that says where the bookmark went. */
    private static final String PANEL = "bottom_sheet", PANEL_FOLDER = "bookmark_title";
    private static final int PANE_SHOWN = AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_APPEARED | AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_TITLE;

    /** What the accessibility service can see and check. Every node comes alone, without any the platform would fetch ahead. */
    interface Screen {
        int NO_WINDOW = -1;
        /** The window in front on the main display. A menu or popup counts as the window it belongs to. */
        int front();
        /** The window this one belongs to, or itself; {@link #NO_WINDOW} once it is gone. */
        int owner(int window);
        AccessibilityNodeInfo root(int window);
        AccessibilityNodeInfo source(AccessibilityEvent event);
        AccessibilityNodeInfo child(AccessibilityNodeInfo node, int index);
        /** The same node as it is now; null once it is gone. */
        AccessibilityNodeInfo now(AccessibilityNodeInfo node);
        /** The app's own views with this id, given without the package. */
        List<AccessibilityNodeInfo> byId(AccessibilityNodeInfo root, String id);
        /** What the window is called, empty if it has no name or is gone. A browser names it after its page. */
        String windowTitle(int window);
        /** The node with the input focus, or null. */
        AccessibilityNodeInfo focused(AccessibilityNodeInfo root);
        /** Runs {@code then} only if the window is not protected against capture. */
        void unlessSecure(int window, Runnable then);
    }

    /** From the click, or the panel in its place, to the library. */
    private enum Phase {
        /** Waiting to hear that the window is not protected. */
        PROBING,
        /** Looking for the proof of the save. */
        WAITING,
        /** Proven. Waiting to hear the same of the window once more: an app can protect it at any time. */
        REPROBING,
        /** Read. Waiting for news of a scroll that had already begun. */
        SETTLING,
        /** With the library. */
        WRITING;

        boolean untilConfirmed() { return compareTo(REPROBING) <= 0; }
        boolean proven() { return compareTo(REPROBING) >= 0; }
    }

    /** Why a save is followed no further. All that is ever said about it: nothing here may come from the screen. */
    enum Reason {
        NEXT_CLICK, TIMED_OUT, TITLE_CHANGED, WINDOW_SWITCHED, SCROLLED, NAVIGATED, NOTHING_READ, LOCKED, POLICY_CHANGED, STOPPED,
        SUPERSEDED, UNAVAILABLE, NOT_IN_FRONT, CONTENT_GONE, ANOTHER_PAGE, NOT_SAVED, BUTTON_GONE
    }

    private enum Button { GONE, OFFERED, SAVED }
    private record Item(String title, String author, String link) {}
    private record Notice(AccessibilityNodeInfo control, String text) {}
    /**
     * A browser's page as it was read.
     * @param address as the address field words it, empty while the field is out of sight or in use
     * @param link the same, if it is complete enough to be a link, or empty
     */
    private record Page(AccessibilityNodeInfo document, String windowTitle, String address, String link) {
        /** An address that has scrolled out of sight says nothing. One that reads differently does. */
        boolean same(Page now) {
            return now != null && document.equals(now.document) && windowTitle.equals(now.windowTitle)
                    && (address.isEmpty() || now.address.isEmpty() || address.equals(now.address));
        }
    }

    private final class Click {
        final SaveApp app;
        final String source, label;
        /** Null when it went with its menu. */
        final AccessibilityNodeInfo button;
        final Rect place = new Rect();
        final int window;
        final long at, epoch = interactionEpoch.get(), locks = LibraryAccess.locks(), generation = generation();
        /** False right after another save: its notice may still be on the way and would name neither. */
        final boolean noticeCounts;
        /** The menu the save was made in hands the window back once as it closes. That is not the user leaving. */
        boolean menuCloses;
        Phase phase = Phase.PROBING;
        /** The views that may hold the page, as first seen. Another tab brings its own. */
        List<AccessibilityNodeInfo> hosts = List.of();
        /** The page that was read. Null until then: each part of it can tell the title. */
        Page page;
        /** The notice shown at the first look. Unless it announced itself it was there before, and proves nothing until it changes. */
        Notice earlier;
        /** The notices that announced themselves since the click. */
        final Set<AccessibilityNodeInfo> announced = new HashSet<>();
        /** No click was reported, only the panel. What was clicked is not known then. */
        boolean byPanel;
        boolean offered;
        long checked;

        Click(SaveApp app, String source, String label, AccessibilityNodeInfo button, int window, boolean menu, long at,
                boolean noticeCounts) {
            this.app = app;
            this.source = source;
            this.label = label;
            this.button = button;
            if (button != null) button.getBoundsInScreen(place);
            this.window = window;
            menuCloses = menu;
            this.at = at;
            this.noticeCounts = noticeCounts;
        }

        /** A new label makes a button wider and a press makes it swell. Neither moves it up or down. */
        boolean inPlace(AccessibilityNodeInfo now) {
            Rect bounds = new Rect();
            now.getBoundsInScreen(bounds);
            return Math.abs(bounds.top + bounds.bottom - place.top - place.bottom) <= 4
                    && bounds.left <= place.right && place.left <= bounds.right;
        }
    }

    private final MemoryStore store;
    private final Screen screen;
    private final Handler main;
    private final Executor writes;
    /** Only ever grows. What was begun under an earlier value is void, wherever it is waiting. */
    private final AtomicLong interactionEpoch = new AtomicLong();
    /** Main thread only, like everything here except {@link #keep} and what it asks. */
    private Click click;
    /** When each app's save button was last clicked, or its panel opened without a click. Outlives the click, whatever became of it. */
    private final Map<SaveApp, Long> saveClicks = new EnumMap<>(SaveApp.class);
    /** The window in which the focus last moved, until its page has reported the same, and when that was. */
    private int focusedWindow = Screen.NO_WINDOW;
    private long focusedAt;

    SaveSync(MemoryStore store, Screen screen, Handler main, Executor writes) {
        this.store = store;
        this.screen = screen;
        this.main = new Handler(main.getLooper());   // Its own queue, so advance can empty it.
        this.writes = writes;
    }

    /** The user moved on, or the grounds for following them are gone: a proof still to come may belong to another item. */
    void advance(Reason reason) {
        if (click != null) trace("dropped", click, reason);
        interactionEpoch.incrementAndGet();
        main.removeCallbacksAndMessages(null);
        click = null;
    }

    /** Takes from an event only what it says about itself. Its node is asked for only when it may be the save button or the notice. */
    void follow(AccessibilityEvent event) {
        if (event.getDisplayId() != Display.DEFAULT_DISPLAY) return;
        switch (event.getEventType()) {
            case AccessibilityEvent.TYPE_VIEW_CLICKED -> clicked(event);
            case AccessibilityEvent.TYPE_WINDOWS_CHANGED -> windowsChanged(event);
            case AccessibilityEvent.TYPE_VIEW_SCROLLED -> scrolled(event);
            case AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                if (focusMoved(event)) {
                    focusedWindow = event.getWindowId();
                    focusedAt = event.getEventTime();
                }
                if (click == null) panelOpened(event);
                else changed(event);
            }
            default -> { }
        }
    }

    private void clicked(AccessibilityEvent event) {
        advance(Reason.NEXT_CLICK);
        if (event.isPassword() || event.isAccessibilityDataSensitive() || inputField(event.getClassName())) return;
        String source = String.valueOf(event.getPackageName());
        SaveApp app = SaveApp.of(source);
        if (app == null || !allowed(app)) return;
        String label = label(event);
        if (!app.offers(label) && !(app.toggles && app.saved(label))) return;
        int window = screen.owner(event.getWindowId());
        if (window == Screen.NO_WINDOW) return;
        AccessibilityNodeInfo button = screen.source(event);
        // A browser's menu is gone with the click and its window shows one page. Elsewhere only the button tells which item.
        if (button == null && !app.readsWebPage()) return;
        // A page may have a "Bookmark" button of its own.
        if (button != null && (button.isPassword() || button.isAccessibilityDataSensitive() || button.isEditable() || fromPage(button))) return;
        long at = Math.min(event.getEventTime(), SystemClock.uptimeMillis());
        Long before = saveClicks.put(app, at);
        Click next = new Click(app, source, label, button, window, event.getWindowId() != window, at,
                before == null || at - before >= CONFIRM_MS);
        begin(next);
    }

    /**
     * Only the browser's own panel, only as it opens, and not right after another save, whose panel it may be. Chrome's
     * appears under the title it had when it last closed and takes its new one once it is in sight, so either event may be
     * the one that says it. The event brings the words, so the panel is asked for only once they match. The second of them
     * names no app, so which one it is from is taken from the panel itself.
     */
    private void panelOpened(AccessibilityEvent event) {
        if (event.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                || (event.getContentChangeTypes() & PANE_SHOWN) == 0
                || event.isPassword() || event.isAccessibilityDataSensitive()) return;
        SaveApp app = SaveApp.BROWSER;
        if (event.getPackageName() != null && SaveApp.of(event.getPackageName().toString()) != app) return;
        if (!allowed(app) || !confirms(app, event)) return;
        long at = Math.min(event.getEventTime(), SystemClock.uptimeMillis());
        Long before = saveClicks.get(app);
        if (before != null && at - before < CONFIRM_MS) return;
        int window = screen.owner(event.getWindowId());
        if (window == Screen.NO_WINDOW) return;
        AccessibilityNodeInfo panel = screen.source(event);
        // Chrome sets the panel's paneTitle while the sheet is still sliding in (visible=false for ~15 ms).
        // Confirmation still waits in look() until the panel and its folder row are actually visible to the user.
        if (panel == null || panel.isPassword() || panel.isAccessibilityDataSensitive() || fromPage(panel) || !PANEL.equals(id(panel))) return;
        String source = String.valueOf(panel.getPackageName());
        if (SaveApp.of(source) != app) return;
        saveClicks.put(app, at);
        Click next = new Click(app, source, "", null, window, true, at, true);
        next.byPanel = true;
        next.announced.add(panel);
        begin(next);
    }

    private void begin(Click next) {
        click = next;
        trace("begun", next, null);
        main.postAtTime(() -> { if (click == next && next.phase.untilConfirmed()) advance(Reason.TIMED_OUT); }, next.at + CONFIRM_MS);
        probe(next, () -> firstLook(next));
    }

    private void windowsChanged(AccessibilityEvent event) {
        if (click == null) return;
        if (click.app.readsWebPage() && event.getWindowId() == click.window
                && (event.getWindowChanges() & AccessibilityEvent.WINDOWS_CHANGE_TITLE) != 0) {
            advance(Reason.TITLE_CHANGED);   // Another page. Known at any step without reading either title.
            return;
        }
        if ((event.getWindowChanges() & AccessibilityEvent.WINDOWS_CHANGE_ACTIVE) == 0) return;
        boolean menuClosed = click.menuCloses && event.getWindowId() == click.window && screen.front() == click.window;
        if (menuClosed) click.menuCloses = false;
        else advance(Reason.WINDOW_SWITCHED);
    }

    /** A page scrolls by itself and stays the same page. Anywhere else the next item may be in place of the clicked one. */
    private void scrolled(AccessibilityEvent event) {
        if (click != null && !click.app.readsWebPage() && event.getWindowId() == click.window) advance(Reason.SCROLLED);
    }

    private void changed(AccessibilityEvent event) {
        if (click == null || event.getWindowId() != click.window || event.getEventTime() < click.at) return;
        if ((event.getContentChangeTypes() & PANE_SHOWN) != 0) announced(event);
        else if (click.app.readsWebPage() && hostChanged(event) && !focusReported(event)) advance(Reason.NAVIGATED);
    }

    /**
     * Chromium reports a new document as a change of its host view's content, without saying which kind. Any other frame
     * reports what changed below it, the notice being added included, so a frame counts only without a kind. Chromium's
     * bookmark panel is such a frame too and reports itself the same way as it opens. A frame whose state changed is never
     * the page: that is how the browser's own banners and panels come and go over it, like the offer to translate.
     */
    private boolean hostChanged(AccessibilityEvent event) {
        if (event.getEventType() != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) return false;
        String type = String.valueOf(event.getClassName());
        if (!FRAME.equals(type)) return WEB_VIEW.equals(type);
        if (event.getContentChangeTypes() != AccessibilityEvent.CONTENT_CHANGE_TYPE_UNDEFINED) return false;
        return !isNotice(screen.source(event));
    }

    /**
     * A window that gets the focus reports itself under its activity's name. A banner or panel of the browser that takes the
     * focus or gives it up is a plain frame. What a page opens has neither name.
     */
    private static boolean focusMoved(AccessibilityEvent event) {
        if (event.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || event.getClassName() == null
                || event.getContentChangeTypes() != AccessibilityEvent.CONTENT_CHANGE_TYPE_UNDEFINED) return false;
        String type = event.getClassName().toString();
        return FRAME.equals(type) || !type.startsWith("android.");
    }

    /**
     * Chromium's host view reports that the focus moved, as when the menu closes or a banner makes way for the bookmark
     * panel, just as it reports a new document. Only the first report right after each move is taken for that, so a
     * navigation at the same moment is one too many. It proves nothing about the page: {@link #refusal} compares that at the
     * next step as at any other.
     */
    private boolean focusReported(AccessibilityEvent event) {
        long since = event.getEventTime() - focusedAt;
        boolean reported = FRAME.contentEquals(event.getClassName()) && event.getWindowId() == focusedWindow && since >= 0 && since <= REFOCUS_MS;
        if (reported) focusedWindow = Screen.NO_WINDOW;
        return reported;
    }

    private boolean samePage(Click since, AccessibilityNodeInfo root) {
        return since.hosts.equals(hosts(root)) && (since.page == null || since.page.same(page(since, root)));
    }

    private static boolean confirms(SaveApp app, AccessibilityEvent event) {
        return event.getText().stream().anyMatch(text -> app.confirms(String.valueOf(text)));
    }

    private boolean isNotice(AccessibilityNodeInfo control) {
        return control != null && click.app.notices.contains(id(control)) && !fromPage(control);
    }

    /**
     * The words come with the event, so a control is asked for only if it says what the notice would say. An event may name
     * no app; the control always does.
     */
    private void announced(AccessibilityEvent event) {
        if (event.getPackageName() != null && !click.source.contentEquals(event.getPackageName()) || !confirms(click.app, event)) return;
        AccessibilityNodeInfo control = screen.source(event);
        if (isNotice(control) && click.source.contentEquals(String.valueOf(control.getPackageName()))) click.announced.add(control);
    }

    /** The answer may come late or never, so it is taken only while the click still stands. */
    private void probe(Click current, Runnable then) {
        screen.unlessSecure(current.window, () -> {
            current.checked = SystemClock.uptimeMillis();
            if (proceeds(current)) then.run();
        });
    }

    private void firstLook(Click current) {
        AccessibilityNodeInfo root = screen.root(current.window);
        if (current.app.readsWebPage()) current.hosts = hosts(root);
        current.earlier = notice(current, root);
        current.phase = Phase.WAITING;
        trace("first look", current, null);
        look(current);
    }

    private void look(Click current) {
        if (!proceeds(current)) return;
        if (!confirmed(current)) {
            main.postDelayed(() -> look(current), LOOK_MS);
            return;
        }
        current.phase = Phase.REPROBING;
        trace("confirmed", current, null);
        main.postAtTime(() -> { if (proceeds(current)) probe(current, () -> read(current)); }, current.checked + CHECK_GAP_MS);
    }

    private boolean confirmed(Click current) {
        AccessibilityNodeInfo button = now(current);
        Button state = state(current.app, button);
        // The click reports the button as it was or as it is now. Only a button seen on offer proves the change; without
        // that it takes the app's own notice, which appears on saving and not on removing.
        if (state == Button.OFFERED || current.app.offers(current.label)
                && (state == Button.GONE || current.app.saved(label(button)))) current.offered = true;
        if (state == Button.SAVED && current.offered) return true;
        return newNotice(current) && state != Button.OFFERED && (!current.byPanel || keepsShownPage(current));
    }

    /** The panel does not say which page it is for, only where that went. Until it says so nothing is certain. */
    private boolean keepsShownPage(Click current) {
        AccessibilityNodeInfo root = screen.root(current.window);
        String folder = root == null ? "" : only(controls(root, Set.of(PANEL_FOLDER)));
        return !folder.isEmpty() && !SaveApp.readingList(folder);
    }

    /**
     * A whitelisted control that appeared or changed its words since the click. One that announced itself since then is this
     * save's own even when it was faster than the first answer.
     */
    private boolean newNotice(Click current) {
        if (!current.noticeCounts) return false;
        Notice shown = notice(current, screen.root(current.window));
        if (shown != null && shown.equals(current.earlier) && !current.announced.contains(shown.control)) return false;
        current.earlier = null;
        return shown != null;
    }

    private Notice notice(Click current, AccessibilityNodeInfo root) {
        if (root == null) return null;
        for (AccessibilityNodeInfo control : controls(root, current.app.notices))
            if (current.app.confirms(words(control))) return new Notice(control, words(control));
        return null;
    }

    private void read(Click current) {
        Item item = item(current);
        if (item == null) {
            advance(Reason.NOTHING_READ);
            return;
        }
        if (!proceeds(current)) return;
        current.phase = Phase.SETTLING;
        main.postDelayed(() -> {
            if (!proceeds(current)) return;
            current.phase = Phase.WRITING;
            writes.execute(() -> keep(current, item));
        }, SETTLE_MS);
    }

    /** The click stays current while the write waits its turn, so whatever the user does next still voids it. */
    private void keep(Click written, Item item) {
        try {
            boolean kept = stands(written) && new NotebookStore(store.context).saveFound(written.source, sourceLabel(written.source),
                    item.title, item.author, item.link, () -> stands(written)) != null;
            trace(kept ? "kept" : "not kept", written, null);
        } catch (Exception refused) {
            trace("write failed", written, null);
            store.failed("Saved item", refused);
        } finally {
            main.post(() -> { if (click == written) click = null; });
        }
    }

    private boolean proceeds(Click current) {
        Reason refusal = refusal(current, current.phase);
        if (refusal == null) return true;
        if (click == current) advance(refusal);   // An answer to an earlier click must not take the present one with it.
        return false;
    }

    /** What the library asks before it changes. */
    private boolean stands(Click written) {
        Reason refusal = refusal(written, Phase.WRITING);
        if (refusal != null) trace("refused", written, refusal);
        return refusal == null;
    }

    /**
     * The one guard: null while the click still stands. Time first: after the deadline nothing counts as a proof any more,
     * whatever the screen shows. Looking at the screen takes a while, so what can change meanwhile is asked again at the end.
     */
    private Reason refusal(Click since, Phase phase) {
        if (phase.untilConfirmed() && SystemClock.uptimeMillis() >= since.at + CONFIRM_MS) return Reason.TIMED_OUT;
        Reason refusal = disturbed(since);
        if (refusal == null) refusal = offScreen(since, phase);
        return refusal == null ? disturbed(since) : refusal;
    }

    /** Null if nothing was done since, still switched on without a break, and not locked since, even if the phone is unlocked again. */
    private Reason disturbed(Click since) {
        if (since.epoch != interactionEpoch.get()) return Reason.SUPERSEDED;
        if (since.generation != generation()) return Reason.POLICY_CHANGED;
        if (!allowed(since.app)) return Reason.UNAVAILABLE;
        return since.locks == LibraryAccess.locks() ? null : Reason.LOCKED;
    }

    /** The window comes before its content, so the library never waits for an app other than the one clicked. */
    private Reason offScreen(Click since, Phase phase) {
        if (screen.front() != since.window) return Reason.NOT_IN_FRONT;
        AccessibilityNodeInfo root = screen.root(since.window);
        if (root == null || !since.source.contentEquals(String.valueOf(root.getPackageName()))) return Reason.CONTENT_GONE;
        if (phase == Phase.PROBING) return null;
        AccessibilityNodeInfo button = now(since);
        Button state = state(since.app, button);
        if (since.app.readsWebPage()) {
            if (!samePage(since, root)) return Reason.ANOTHER_PAGE;
            return phase.proven() && state == Button.OFFERED ? Reason.NOT_SAVED : null;
        }
        // Here only the button tells which item was saved. Once it is gone no notice can say so in its place.
        if (state == Button.GONE) return Reason.BUTTON_GONE;
        return !phase.proven() || state == Button.SAVED && since.inPlace(button) ? null : Reason.NOT_SAVED;
    }

    /** For finding out on a phone why a save was not kept. Says how far it came and why it ended, never what was on the screen. */
    private static void trace(String step, Click of, Reason reason) {
        if (Log.isLoggable("TakuMemory", Log.DEBUG))
            Log.d("TakuMemory", "Save " + step + " app=" + of.app + " phase=" + of.phase + " window=" + of.window + " byPanel=" + of.byPanel
                    + (reason == null ? "" : " reason=" + reason));
    }

    private AccessibilityNodeInfo now(Click click) { return click.button == null ? null : screen.now(click.button); }

    private long generation() { return store.prefs.getLong("generation", 0); }

    private boolean allowed(SaveApp app) {
        return store.prefs.getBoolean(app.key, false) && LibraryAccess.readable(store.context)
                && store.context.getSystemService(PowerManager.class).isInteractive();
    }

    private static Button state(SaveApp app, AccessibilityNodeInfo button) {
        if (button == null || !button.isVisibleToUser()) return Button.GONE;
        // A tab or chip with the same word can be selected too, so that counts only on a button known by its id.
        boolean known = app.ids.contains(id(button));
        if (known && (button.isSelected() || button.isChecked()) || app.saved(label(button))) return Button.SAVED;
        return known || app.offers(label(button)) ? Button.OFFERED : Button.GONE;
    }

    /** Read from the clicked window as it is now. Null when the title is missing or not the only one. */
    private Item item(Click click) {
        AccessibilityNodeInfo root = screen.root(click.window);
        if (root == null) return null;
        AccessibilityNodeInfo focused = screen.focused(root);
        if (focused != null && (focused.isPassword() || focused.isAccessibilityDataSensitive())) return null;
        String title, author = "", link = "";
        if (click.app.readsWebPage()) {
            click.page = page(click, root);
            if (click.page == null) return null;
            title = text(click.page.document);
            // Chrome 159 leaves its document without a title and has it in the window's.
            if (title.isEmpty()) title = line(SaveApp.pageTitle(click.page.windowTitle, sourceLabel(click.source)));
            link = click.page.link;
        } else if (click.app.feed) {
            AccessibilityNodeInfo button = now(click);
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

    /** Only for a proven save. Null unless the document is certain. */
    private Page page(Click click, AccessibilityNodeInfo root) {
        AccessibilityNodeInfo document = document(root);
        if (document == null) return null;
        List<AccessibilityNodeInfo> bars = controls(root, Set.of(BrowserAddress.viewId(click.source)));
        String address = bars.stream().filter(bar -> !bar.isFocused() && bar.getText() != null)
                .map(bar -> bar.getText().toString().strip()).findFirst().orElse("");
        String link = BrowserAddress.committed(bars);
        return new Page(document, screen.windowTitle(click.window), address, link == null ? "" : link);
    }

    private List<AccessibilityNodeInfo> controls(AccessibilityNodeInfo root, Collection<String> ids) {
        List<AccessibilityNodeInfo> controls = new ArrayList<>();
        for (String id : ids)
            for (AccessibilityNodeInfo node : screen.byId(root, id)) if (readable(node) && !fromPage(node)) controls.add(node);
        return controls;
    }

    /**
     * The page's topmost node, which carries its title, so only for a proven save. Null unless it is certain: it is its
     * host's only child, and nothing below it is ever asked for.
     */
    private AccessibilityNodeInfo document(AccessibilityNodeInfo root) {
        for (AccessibilityNodeInfo host : hosts(root)) {
            AccessibilityNodeInfo document = host.getChildCount() == 1 ? screen.child(host, 0) : null;
            if (document != null && readable(document) && DOCUMENT.contentEquals(webRole(document))) return document;
        }
        return null;
    }

    /** The browser's own views that may hold the page. Which one does is known only from the document in it. */
    private List<AccessibilityNodeInfo> hosts(AccessibilityNodeInfo root) {
        List<AccessibilityNodeInfo> hosts = new ArrayList<>();
        if (root == null) return hosts;
        for (String id : PAGE_HOLDERS)
            for (AccessibilityNodeInfo holder : screen.byId(root, id)) {
                if (!holder.isVisibleToUser()) continue;
                if (WEB_VIEW.equals(type(holder))) {
                    hosts.add(holder);
                    continue;
                }
                for (int i = 0; i < holder.getChildCount(); i++) {
                    AccessibilityNodeInfo view = screen.child(holder, i);
                    if (view != null && view.isVisibleToUser() && Set.of(WEB_VIEW, FRAME).contains(type(view))) hosts.add(view);
                }
            }
        return hosts;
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

    private static String type(AccessibilityNodeInfo node) { return String.valueOf(node.getClassName()); }

    private static CharSequence webRole(AccessibilityNodeInfo node) { return node.getExtras().getCharSequence(WEB_ROLE, ""); }

    private static boolean fromPage(AccessibilityNodeInfo node) { return webRole(node).length() > 0; }

    private static boolean inputField(CharSequence type) {
        String name = String.valueOf(type);
        return name.endsWith("EditText") || name.endsWith("AutoCompleteTextView");
    }

    private static String id(AccessibilityNodeInfo node) {
        String id = node.getViewIdResourceName();
        return id == null ? "" : id.substring(id.lastIndexOf('/') + 1);
    }

    private static String label(AccessibilityNodeInfo node) {
        CharSequence label = node.getContentDescription() == null ? node.getText() : node.getContentDescription();
        return label == null ? "" : label.toString();
    }

    /** What a notice says. A panel has no text of its own, only the title it is announced with. */
    private static String words(AccessibilityNodeInfo notice) {
        String label = label(notice);
        return label.isEmpty() && notice.getPaneTitle() != null ? notice.getPaneTitle().toString() : label;
    }

    private static String label(AccessibilityEvent event) {
        if (event.getContentDescription() != null) return event.getContentDescription().toString();
        return event.getText().size() == 1 ? String.valueOf(event.getText().get(0)) : "";
    }

    /** The first line. A caption's remaining lines are the post itself. */
    private static String text(AccessibilityNodeInfo node) { return node.getText() == null ? "" : line(node.getText().toString()); }

    private static String line(String text) {
        String line = text.strip().lines().findFirst().orElse("").strip();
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
