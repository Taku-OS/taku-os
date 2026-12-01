package org.agentos.assistant;

import android.app.UiAutomation;
import android.graphics.Rect;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import java.io.IOException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.json.JSONObject;

import static org.agentos.assistant.DiningOpenTableAvailability.Bounds;
import static org.agentos.assistant.DiningOpenTableAvailability.Control;
import static org.agentos.assistant.DiningOpenTableAvailability.InputClass;
import static org.agentos.assistant.DiningOpenTableAvailability.InputView;
import static org.agentos.assistant.DiningOpenTableAvailability.Label;
import static org.agentos.assistant.DiningOpenTableAvailability.View;

/** Requires two matching reads of the actual OpenTable window on the leased display. */
final class DiningOpenTableView {
    private static final String PACKAGE = "com.opentable";
    private static final String ID_PREFIX = PACKAGE + ":id/";
    private static final Set<String> LOADING_IDS = Set.of("combined_search_loading", "full_availability_progress",
            "rest_profile_loading", "empty_screen_progress", "history_progress");
    private static final Set<String> CALENDAR_IDS = Set.of("calendar_picker", "calendar_view", "date_picker");
    private static final Set<String> CARD_IDS = Set.of("upcoming_reso_root", "upcoming_reso_card");
    private static final Set<String> INPUT_STATE_IDS = Set.of("confirmation_continue_btn", "continue_btn", "no_changes_btn",
            DiningOpenTableAvailability.PARTY_RADIOS);
    private static final Set<String> LOADING_LABELS = Set.of("Loading", "Loading…", "Loading...", "加载中", "載入中");
    private static final Pattern UPCOMING_HEADER = Pattern.compile("(?i)^Upcoming \\([0-9]{1,3}\\)$");
    private record Snapshot(int window, View view, List<LocalDate> selectedDates, List<Integer> checkedParties, InputView input) {}
    record PartyPick(int selected, boolean tapAllowed) {}

    private static final class Tree {
        final List<Label> labels = new ArrayList<>();
        final Set<String> ids = new HashSet<>();
        final List<LocalDate> selectedDates = new ArrayList<>();
        final List<Integer> checkedParties = new ArrayList<>();
        final List<Control> controls = new ArrayList<>();
        final boolean captureInput;
        int nodes, characters, upcomingCards;
        boolean loading;

        Tree(boolean captureInput) { this.captureInput = captureInput; }
    }

    private DiningOpenTableView() {}

    static View read(UiAutomation ui, int display) throws Exception {
        return stableSnapshot(ui, display, false).view();
    }

    static InputClass classifyInput(UiAutomation ui, int display, JSONObject input) throws Exception {
        return DiningOpenTableAvailability.classifyInput(stableSnapshot(ui, display, true).input(), input);
    }

    static PartyPick partyPick(UiAutomation ui, int display, JSONObject tap) throws Exception {
        Snapshot snapshot = stableSnapshot(ui, display, true);
        if (!DiningOpenTableAvailability.partyHelpReady(snapshot.input()))
            throw new IOException("OPENTABLE_PARTY_PICKER_UNVERIFIED");
        int selected = snapshot.checkedParties().size() == 1 ? snapshot.checkedParties().get(0) : 0;
        return new PartyPick(selected, tap != null && tap.opt("x") instanceof Integer x
                && tap.opt("y") instanceof Integer y
                && DiningOpenTableAvailability.partyHelpTap(snapshot.input(), x, y));
    }

    static boolean hasSubmitControl(UiAutomation ui, int display) throws Exception {
        return DiningOpenTableAvailability.hasSubmitControl(stableSnapshot(ui, display, true).input());
    }

    static LocalDate selectedSlotDate(UiAutomation ui, int display) throws Exception {
        Snapshot snapshot = stableSnapshot(ui, display, false);
        if (snapshot.view().loading() || snapshot.selectedDates().size() != 1) {
            throw new IOException("OPENTABLE_SELECTED_DATE_UNVERIFIED");
        }
        return snapshot.selectedDates().get(0);
    }

    private static Snapshot stableSnapshot(UiAutomation ui, int display, boolean captureInput) throws Exception {
        Snapshot previous = snapshot(ui, display, captureInput);
        for (int attempt = 0; attempt < 3; attempt++) {
            Thread.sleep(100);
            Snapshot current = snapshot(ui, display, captureInput);
            if (previous.equals(current)) return current;
            previous = current;
        }
        throw unverified();
    }

    private static Snapshot snapshot(UiAutomation ui, int display, boolean captureInput) throws IOException {
        if (captureInput) ui.clearCache();
        List<AccessibilityWindowInfo> windows = ui.getWindowsOnAllDisplays().get(display);
        AccessibilityWindowInfo top = null;
        boolean ambiguous = false;
        if (windows != null) for (AccessibilityWindowInfo window : windows) {
            if (window.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
            AccessibilityNodeInfo candidate = window.getRoot();
            if (candidate != null && "org.agentos.assistant".contentEquals(value(candidate.getPackageName()))) continue;
            if (top == null || window.getLayer() > top.getLayer()) {
                top = window;
                ambiguous = false;
            } else if (window.getLayer() == top.getLayer()) ambiguous = true;
        }
        AccessibilityNodeInfo root = top == null ? null : top.getRoot();
        if (ambiguous || root == null || !root.refresh() || root.getWindowId() != top.getId()
                || !PACKAGE.contentEquals(value(root.getPackageName()))) throw unverified();

        Rect surface = new Rect();
        top.getBoundsInScreen(surface);
        if (surface.isEmpty()) throw unverified();
        Tree tree = new Tree(captureInput);
        collect(root, surface, top.getId(), 0, 0, false, tree, Set.of(), null);
        View view = new View(List.copyOf(tree.labels), Set.copyOf(tree.ids), tree.loading, tree.upcomingCards);
        InputView input = captureInput ? new InputView(view, bounds(surface),
                obstructions(windows, top, surface), List.copyOf(tree.controls)) : null;
        return new Snapshot(top.getId(), view, List.copyOf(tree.selectedDates), List.copyOf(tree.checkedParties), input);
    }

    private static List<Bounds> obstructions(List<AccessibilityWindowInfo> windows, AccessibilityWindowInfo top,
            Rect surface) {
        List<Bounds> result = new ArrayList<>();
        for (AccessibilityWindowInfo window : windows) {
            if (window.getId() == top.getId() || window.getLayer() < top.getLayer()) continue;
            Rect covered = new Rect();
            window.getBoundsInScreen(covered);
            if (covered.intersect(surface)) result.add(bounds(covered));
        }
        result.sort(Comparator.comparingInt(Bounds::left).thenComparingInt(Bounds::top)
                .thenComparingInt(Bounds::right).thenComparingInt(Bounds::bottom));
        return List.copyOf(result);
    }

    private static void collect(AccessibilityNodeInfo node, Rect surface, int window,
            int depth, int upcomingCard, boolean inCalendar, Tree tree, Set<String> scopes,
            Control parentControl) throws IOException {
        if (node == null || !node.isVisibleToUser()) return;
        if (++tree.nodes > 700 || depth > 36) throw unverified();
        Rect bounds = new Rect();
        node.getBoundsInScreen(bounds);
        if (!visibleOpenTableNode(node, bounds, surface, window)) return;
        if (node.isPassword() || node.isAccessibilityDataSensitive()) return;

        String id = resourceId(node);
        if (!id.isEmpty()) {
            tree.ids.add(id);
            scopes = new HashSet<>(scopes);
            scopes.add(id);
            scopes = Set.copyOf(scopes);
        }
        inCalendar = inCalendar || CALENDAR_IDS.contains(id);
        if (inCalendar && node.isSelected() && "android.widget.CheckedTextView".contentEquals(value(node.getClassName()))) {
            LocalDate selected = DiningPollDateProof.selectedDate(value(node.getContentDescription()));
            if (selected != null) tree.selectedDates.add(selected);
        }
        if (upcomingCard == 0 && CARD_IDS.contains(id))
            upcomingCard = ++tree.upcomingCards;
        if ("android.widget.ProgressBar".contentEquals(value(node.getClassName())) || LOADING_IDS.contains(id))
            tree.loading = true;
        String label = value(node.getText() == null ? node.getContentDescription() : node.getText());
        if (tree.captureInput && scopes.contains(DiningOpenTableAvailability.PARTY_RADIOS)
                && node.isCheckable() && node.isChecked() && label.matches("[1-9][0-9]?"))
            tree.checkedParties.add(Integer.parseInt(label));
        if (!label.isBlank()) {
            tree.characters += label.length();
            if (tree.characters > 24000) throw unverified();
            String labelId = node.isEditable() || node.getText() == null ? id : labelRole(id, scopes, upcomingCard);
            if (label.length() <= 500) tree.labels.add(new Label(labelId, label, upcomingCard, node.isEditable()));
            if (LOADING_LABELS.contains(label)) tree.loading = true;
        }
        if (tree.captureInput) {
            boolean supportsClick = action(node, AccessibilityNodeInfo.ACTION_CLICK)
                    || node.isEditable() && action(node, AccessibilityNodeInfo.ACTION_FOCUS);
            boolean clickable = node.isClickable() || supportsClick;
            boolean focusedEditor = node.isEditable() && node.isFocused()
                    && action(node, AccessibilityNodeInfo.ACTION_SET_TEXT);
            // Preserve disabled/ambiguous controls too. Their visible bounds can block a tap.
            if (clickable || focusedEditor || node.isScrollable() || INPUT_STATE_IDS.contains(id)) {
                Rect visible = new Rect(bounds);
                visible.intersect(surface);
                String controlLabel = label.isBlank() ? value(node.getContentDescription()) : label;
                if (clickable && id.isEmpty() && controlLabel.isBlank() && scopes.contains("main_fragment")) {
                    controlLabel = profileReservationsLabel(node, bounds, surface, window);
                }
                String controlId = upcomingCard > 0 && "cardview".equals(id) && scopes.contains("history_list")
                        ? "upcoming_reso_card" : id;
                Control control = new Control(controlId, controlLabel, bounds(visible), node.isEnabled(), clickable,
                        supportsClick, node.isScrollable(), focusedEditor, scopes, new HashSet<>());
                tree.controls.add(control);
                if (clickable) parentControl = control;
            } else if (parentControl != null && !id.isEmpty()) {
                parentControl.childIds().add(id);
            }
        }
        boolean historyList = "history_list".equals(id) && scopes.contains("history_root");
        boolean upcomingSection = false;
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            int childCard = upcomingCard;
            if (historyList && child != null) {
                String childId = resourceId(child);
                if ("header_label".equals(childId)) {
                    upcomingSection = visibleOpenTableNode(child, surface, window)
                            && UPCOMING_HEADER.matcher(value(child.getText())).matches();
                } else if (upcomingSection && "cardview".equals(childId)
                        && visibleOpenTableNode(child, surface, window)) {
                    childCard = ++tree.upcomingCards;
                }
            }
            collect(child, surface, window, depth + 1, childCard, inCalendar, tree, scopes, parentControl);
        }
    }

    private static String labelRole(String id, Set<String> scopes, int upcomingCard) {
        // The profile's address wrapper contains a shared text view used for other details too.
        if ("tvwi_textview".equals(id) && scopes.contains("rest_profile_root") && scopes.contains("rest_profile_address")) {
            return "rest_profile_address";
        }
        if (scopes.contains("history_root") && scopes.contains("history_list") && scopes.contains("cardview")) {
            if (upcomingCard > 0 && "history_item_name".equals(id)) return "upcoming_reso_title";
            if ("tvwi_textview".equals(id) && scopes.contains("history_status")) return "upcoming_reso_status";
        }
        return id;
    }

    private static String profileReservationsLabel(AccessibilityNodeInfo node, Rect rowBounds, Rect surface, int window) {
        int children = node.getChildCount();
        if (!"android.view.View".contentEquals(value(node.getClassName())) || children < 1 || children > 2) return "";
        boolean hasLabel = false;
        for (int i = 0; i < children; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null || !value(child.getViewIdResourceName()).isEmpty() || child.getChildCount() != 0
                    || child.isEditable() || child.isClickable() || action(child, AccessibilityNodeInfo.ACTION_CLICK)
                    || !child.isVisibleToUser()) return "";
            Rect bounds = new Rect();
            child.getBoundsInScreen(bounds);
            if (!rowBounds.contains(bounds) || !visibleOpenTableNode(child, bounds, surface, window)) return "";
            String childClass = value(child.getClassName()), text = value(child.getText());
            if ("android.widget.TextView".equals(childClass) && "Reservations".equals(text) && !hasLabel) {
                hasLabel = true;
            } else if (!"android.widget.Button".equals(childClass) || !text.isEmpty()
                    || !value(child.getContentDescription()).isEmpty()) {
                return "";
            }
        }
        return hasLabel ? "Reservations" : "";
    }

    private static String resourceId(AccessibilityNodeInfo node) {
        String raw = value(node.getViewIdResourceName());
        return raw.startsWith(ID_PREFIX) ? raw.substring(ID_PREFIX.length()) : "";
    }

    private static boolean visibleOpenTableNode(AccessibilityNodeInfo node, Rect surface, int window) {
        Rect bounds = new Rect();
        node.getBoundsInScreen(bounds);
        return node.isVisibleToUser() && visibleOpenTableNode(node, bounds, surface, window);
    }

    private static boolean visibleOpenTableNode(AccessibilityNodeInfo node, Rect bounds, Rect surface, int window) {
        return node.getWindowId() == window && PACKAGE.contentEquals(value(node.getPackageName()))
                && !bounds.isEmpty() && Rect.intersects(surface, bounds);
    }

    private static boolean action(AccessibilityNodeInfo node, int id) {
        return node.getActionList().stream().anyMatch(action -> action.getId() == id);
    }

    private static Bounds bounds(Rect rect) { return new Bounds(rect.left, rect.top, rect.right, rect.bottom); }
    private static String value(CharSequence value) { return value == null ? "" : value.toString().strip(); }
    private static IOException unverified() { return new IOException("OPENTABLE_WINDOW_UNVERIFIED"); }
}
