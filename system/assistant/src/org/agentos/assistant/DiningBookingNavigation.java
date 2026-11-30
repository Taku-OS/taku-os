package org.agentos.assistant;

import android.app.UiAutomation;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.MotionEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import org.json.JSONObject;

import java.io.IOException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Turns requested OpenTable navigation into a verified native action, without relaying raw input.
 */
final class DiningBookingNavigation {
    private static final String PACKAGE = "com.opentable";
    private static final String RESOURCE = PACKAGE + ":id/";
    private static final int CLICK = AccessibilityNodeInfo.ACTION_CLICK;
    private static final int WRITE = AccessibilityNodeInfo.ACTION_SET_TEXT;
    private static final int FORWARD = AccessibilityNodeInfo.ACTION_SCROLL_FORWARD;
    private static final int BACKWARD = AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD;
    private static final String PROFILE_TAB = "action_profile";
    private static final Set<String> PROFILE_PAGES =
            Set.of("profile_fragment_container", "history_fragment", "history_root");
    private static final Set<String> PROFILE_ENTRY_PAGES =
            Set.of("search_fragment_container", "home_container", "home_feed_recycler");
    private static final Set<String> PROFILE_PRESERVED_PAGES =
            Set.of("rest_profile_root", "full_availability_root", "bottom_sheet_dtp",
                    "autocomplete_container", "autocomplete_fragment_container");
    private static final Set<String> CHECKOUT =
            Set.of(
                    "confirm_reservation_details",
                    "confirm_reservation_scroll_view",
                    "confirmation_container",
                    "confirmation_fragment",
                    "confirmation_continue_btn",
                    "confirmation_gpay_btn",
                    "confirmation_payment_details",
                    "checkout_app_bar");
    private static final Set<String> SAFE_PAGE =
            Set.of(
                    "rest_profile_root",
                    "search_results_fragment",
                    "combined_search_list_fragment",
                    "combined_search_header",
                    "profile_fragment_container",
                    "home_container",
                    "home_feed_recycler",
                    "history_fragment",
                    "history_root",
                    "autocomplete_container",
                    "autocomplete_fragment_container",
                    "search_fragment_container",
                    "main_fragment",
                    "full_availability_root",
                    "full_availability_party_size_scroll_view",
                    "bottom_sheet_dtp",
                    "calendar_picker",
                    "calendar_view",
                    "date_picker");
    private static final Set<String> SEARCH_EDITORS =
            Set.of(
                    "search_edit",
                    "search_edit_text",
                    "search_input",
                    "search_src_text",
                    "autocomplete_search");
    private static final Set<String> NAV_TAP =
            Set.of(
                    "search_edit",
                    "search_edit_text",
                    "search_input",
                    "search_cell_restaurant_name",
                    "search_results_term_and_location",
                    "rest_profile_dtp",
                    "dtp_button",
                    "bottom_sheet_date",
                    "bottom_sheet_time",
                    "bottom_sheet_party_size",
                    "reservation_headers",
                    "header_label",
                    "autocomplete_item",
                    PROFILE_TAB,
                    "upcoming_reso_root",
                    "upcoming_reso_card",
                    "upcoming_reso_title",
                    "rest_profile_date_button",
                    "bottom_sheet_done",
                    "action_search");
    private static final Set<String> NAV_LABELS =
            Set.of(
                    "search",
                    "search restaurants",
                    "profile",
                    "account",
                    "reservations",
                    "my reservations",
                    "view reservations",
                    "find a table",
                    "see all times",
                    "apply",
                    "done",
                    "搜索",
                    "查找餐厅",
                    "预约",
                    "查看预约",
                    "完成",
                    "应用");
    private static final Set<String> BACK = Set.of("navigate up", "back", "close", "返回", "关闭");
    private static final Set<String> BACK_IDS =
            Set.of("", "back", "up", "action_back", "action_bar_back");
    private static final Set<String> EDIT_DATE = Set.of("date", "choose date", "日期", "选择日期");
    private static final Set<String> EDIT_DATE_IDS =
            Set.of("modify_detail_info_date", "bottom_sheet_date", "date_picker");
    private static final Set<String> CALENDAR =
            Set.of("calendar_picker", "calendar_view", "date_picker");
    private static final Set<String> PARTY =
            Set.of(
                    "party_size_radio_group",
                    "party_size_horizontal_scroll_view",
                    "full_availability_party_size_scroll_view",
                    "bottom_sheet_party_size");
    private static final String RECEIPT = "reservation_details_container";
    private static final Set<String> CONFIRMED = Set.of("reservation confirmed", "预订已确认");
    private static final Set<String> MANAGE = Set.of("manage booking", "管理预订");
    private static final Set<String> MODIFY = Set.of("modify booking", "修改预订");
    private static final Set<String> FINAL_LABELS =
            Set.of(
                    "reserve",
                    "confirm reservation",
                    "complete reservation",
                    "confirm booking",
                    "complete booking",
                    "book now",
                    "reserve now",
                    "book with commitment to pay",
                    "预订",
                    "立即预订",
                    "确认预订",
                    "完成预订");
    private static final Set<String> CANCEL_LABELS =
            Set.of(
                    "cancel reservation",
                    "cancel booking",
                    "cancel this reservation",
                    "yes, cancel",
                    "取消预订",
                    "确认取消");

    private DiningBookingNavigation() {}

    interface Root {
        AccessibilityNodeInfo get() throws Exception;
    }

    interface Guard {
        void check() throws Exception;
    }

    private record Row(
            AccessibilityNodeInfo node,
            String id,
            String label,
            Set<String> scopes,
            Set<String> subtreeIds,
            Set<String> subtreeLabels,
            int depth,
            Rect bounds,
            boolean enabled,
            boolean editable,
            boolean password,
            boolean focused,
            boolean selected,
            Set<Integer> actions) {}

    private record Page(
            AccessibilityNodeInfo root, List<Row> rows, Set<String> ids, Set<String> labels) {}

    private record Plan(AccessibilityNodeInfo root, Row row, int action) {}

    private static final int GESTURE_NONE = 0, GESTURE_TAP = 1, GESTURE_SWIPE = 2;

    private record Dispatch(
            Plan accessibility,
            int gesture,
            int windowId,
            int x,
            int y,
            int toX,
            int toY,
            int durationMs) {}

    private static volatile Method setDisplayIdMethod;

    private static Method setDisplayId() throws Exception {
        Method cached = setDisplayIdMethod;
        if (cached == null) {
            cached = InputEvent.class.getMethod("setDisplayId", int.class);
            setDisplayIdMethod = cached;
        }
        return cached;
    }

    static void apply(UiAutomation ui, int display, Root root, Guard guard, JSONObject input)
            throws Exception {
        Dispatch verified = stable(root, guard, page -> plan(page, input));
        switch (verified.gesture()) {
            case GESTURE_NONE -> perform(verified.accessibility(), guard, input);
            case GESTURE_TAP -> injectTap(ui, display, guard, verified.x(), verified.y());
            case GESTURE_SWIPE ->
                    injectSwipe(
                            ui,
                            display,
                            guard,
                            verified.x(),
                            verified.y(),
                            verified.toX(),
                            verified.toY(),
                            verified.durationMs());
            default -> throw denied();
        }
    }

    enum ProfileSurface { ACCOUNT, ENTRY, PRESERVE, UNAVAILABLE }

    private record ProfilePlan(ProfileSurface surface, Plan click) {}

    private interface Planner<T> {
        T plan(Page page) throws Exception;
    }

    static String openProfile(Root root, Guard guard) throws Exception {
        ProfilePlan verified = stable(root, guard, DiningBookingNavigation::profilePlan);
        if (verified.surface() == ProfileSurface.ACCOUNT) return "already_open";
        if (verified.surface() == ProfileSurface.PRESERVE) return "preserved";
        perform(verified.click(), guard, null);
        for (int i = 0; i < 3; i++) {
            Thread.sleep(100);
            guard.check();
            try {
                Page current = snapshot(root.get());
                if (profileSurface(current) == ProfileSurface.ACCOUNT)
                    return "opened";
            } catch (IOException settling) {
                // The click was dispatched. The app may still be restoring its account view.
            }
        }
        return "opening";
    }

    private static ProfilePlan profilePlan(Page page) throws IOException {
        ProfileSurface surface = profileSurface(page);
        if (surface == ProfileSurface.UNAVAILABLE) throw denied();
        if (surface != ProfileSurface.ENTRY) return new ProfilePlan(surface, null);
        List<Row> tabs = page.rows().stream()
                .filter(row -> profileTab(row) && row.actions().contains(CLICK))
                .toList();
        if (tabs.size() != 1 || !tabs.get(0).enabled()
                || !safeTap(page, tabs.get(0), true, false, false)) throw denied();
        return new ProfilePlan(surface, new Plan(page.root(), tabs.get(0), CLICK));
    }

    private static boolean profileTab(Row row) {
        return PROFILE_TAB.equals(row.id()) && row.scopes().contains("bottom_navigation");
    }

    private static ProfileSurface profileSurface(Page page) {
        return profileSurface(page.ids(), page.labels(), page.rows().stream()
                .anyMatch(row -> profileTab(row) && row.selected()));
    }

    static ProfileSurface profileSurface(Set<String> ids, Set<String> labels, boolean selected) {
        if (ids.contains(RECEIPT) || ids.contains("modify_detail_info")
                || !Collections.disjoint(ids, CHECKOUT)
                || !Collections.disjoint(labels, FINAL_LABELS)) return ProfileSurface.PRESERVE;
        if (selected || !Collections.disjoint(ids, PROFILE_PAGES)) return ProfileSurface.ACCOUNT;
        if (!Collections.disjoint(ids, PROFILE_PRESERVED_PAGES)
                || !Collections.disjoint(ids, CALENDAR)) return ProfileSurface.PRESERVE;
        if (!Collections.disjoint(ids, PROFILE_ENTRY_PAGES)) return ProfileSurface.ENTRY;
        return ProfileSurface.UNAVAILABLE;
    }

    private static <T> T stable(Root root, Guard guard, Planner<T> planner) throws Exception {
        guard.check();
        T first = planner.plan(snapshot(root.get()));
        Thread.sleep(80);
        guard.check();
        T verified = planner.plan(snapshot(root.get()));
        if (!first.equals(verified)) throw denied();
        return verified;
    }

    private static void perform(Plan verified, Guard guard, JSONObject input) throws Exception {
        Row row = verified.row();
        if (!row.node().refresh()
                || !row.equals(
                        row(row.node(), row.scopes(), verified.root().getWindowId(), row.depth())))
            throw denied();
        guard.check();
        boolean applied;
        if (verified.action() == WRITE) {
            Bundle text = new Bundle();
            text.putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    input.getString("text"));
            applied = row.node().performAction(WRITE, text);
        } else applied = row.node().performAction(verified.action());
        if (!applied) throw new IOException("OPENTABLE_NAVIGATION_UNCONFIRMED");
    }

    private static void injectEvent(
            UiAutomation ui,
            int display,
            long downTime,
            long eventTime,
            int action,
            float x,
            float y,
            float pressure)
            throws Exception {
        MotionEvent event =
                MotionEvent.obtain(downTime, eventTime, action, x, y, pressure, 1f, 0, 1f, 1f, 0, 0);
        try {
            event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
            setDisplayId().invoke(event, display);
            if (!ui.injectInputEvent(event, true))
                throw new IOException("OPENTABLE_NAVIGATION_UNCONFIRMED");
        } finally {
            event.recycle();
        }
    }

    private static void injectTap(UiAutomation ui, int display, Guard guard, int x, int y)
            throws Exception {
        guard.check();
        long down = SystemClock.uptimeMillis();
        injectEvent(ui, display, down, down, MotionEvent.ACTION_DOWN, x, y, 1f);
        boolean released = false;
        try {
            Thread.sleep(40);
            injectEvent(
                    ui, display, down, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y, 0f);
            released = true;
        } finally {
            if (!released) {
                try {
                    injectEvent(
                            ui,
                            display,
                            down,
                            SystemClock.uptimeMillis(),
                            MotionEvent.ACTION_CANCEL,
                            x,
                            y,
                            0f);
                } catch (Exception ignored) {
                }
            }
        }
    }

    private static void injectSwipe(
            UiAutomation ui,
            int display,
            Guard guard,
            int x,
            int y,
            int toX,
            int toY,
            int durationMs)
            throws Exception {
        guard.check();
        int clamped = Math.max(100, Math.min(5_000, durationMs));
        int steps = Math.max(8, Math.min(40, clamped / 16));
        long down = SystemClock.uptimeMillis();
        injectEvent(ui, display, down, down, MotionEvent.ACTION_DOWN, x, y, 1f);
        boolean released = false;
        float curX = x, curY = y;
        try {
            for (int i = 1; i <= steps; i++) {
                long targetTime = down + (long) clamped * i / steps;
                long wait = targetTime - SystemClock.uptimeMillis();
                if (wait > 0) Thread.sleep(wait);
                float frac = (float) i / steps;
                curX = x + (toX - x) * frac;
                curY = y + (toY - y) * frac;
                injectEvent(
                        ui,
                        display,
                        down,
                        SystemClock.uptimeMillis(),
                        MotionEvent.ACTION_MOVE,
                        curX,
                        curY,
                        1f);
            }
            injectEvent(
                    ui,
                    display,
                    down,
                    SystemClock.uptimeMillis(),
                    MotionEvent.ACTION_UP,
                    toX,
                    toY,
                    0f);
            released = true;
        } finally {
            if (!released) {
                try {
                    injectEvent(
                            ui,
                            display,
                            down,
                            SystemClock.uptimeMillis(),
                            MotionEvent.ACTION_CANCEL,
                            curX,
                            curY,
                            0f);
                } catch (Exception ignored) {
                }
            }
        }
    }

    private static Dispatch plan(Page page, JSONObject input) throws Exception {
        String tool = input.getString("tool");
        boolean editing = page.ids().contains("modify_detail_info");
        boolean checkout =
                !Collections.disjoint(page.ids(), CHECKOUT)
                        || !Collections.disjoint(page.labels(), FINAL_LABELS);
        int windowId = page.root().getWindowId();
        switch (tool) {
            case "tap" -> {
                int x = coordinate(input, "x", 720), y = coordinate(input, "y", 1280);
                if (input.length() != 3) throw denied();
                List<Row> clickable =
                        page.rows().stream()
                                .filter(
                                        row ->
                                                row.actions().contains(CLICK)
                                                        && row.bounds().contains(x, y))
                                .toList();
                if (checkout || editing) {
                    Row chosen = innermost(clickable);
                    if (!chosen.enabled()
                            || !safeTap(page, chosen, false, checkout, editing))
                        throw denied();
                    return new Dispatch(
                            new Plan(page.root(), chosen, CLICK),
                            GESTURE_NONE,
                            windowId,
                            x,
                            y,
                            x,
                            y,
                            0);
                }
                if (!clickable.isEmpty()) {
                    Row chosen = innermost(clickable);
                    if (!chosen.enabled() || !safeTap(page, chosen, true, false, false))
                        throw denied();
                }
                // Also inspect every visible node under (x, y), including non-clickable leaves
                // (e.g. custom Compose buttons or wheel rows), so high-risk controls never slip by.
                for (Row row : page.rows()) {
                    if (!row.bounds().contains(x, y)) continue;
                    if (row.password() || rejectsTarget(row)) throw denied();
                }
                return new Dispatch(null, GESTURE_TAP, windowId, x, y, x, y, 0);
            }
            case "type_text" -> {
                Object value = input.opt("text");
                if (checkout
                        || editing
                        || input.length() != 2
                        || !(value instanceof String text)
                        || text.isBlank()
                        || text.length() > 180
                        || text.codePoints().anyMatch(Character::isISOControl)) throw denied();
                List<Row> focused =
                        page.rows().stream()
                                .filter(
                                        row ->
                                                row.editable()
                                                        && row.focused()
                                                        && !row.password()
                                                        && row.actions().contains(WRITE)
                                                        && !rejectsTarget(row))
                                .toList();
                List<Row> candidates =
                        !focused.isEmpty()
                                ? focused
                                : page.rows().stream()
                                        .filter(
                                                row ->
                                                        SEARCH_EDITORS.contains(row.id())
                                                                && row.editable()
                                                                && !row.password()
                                                                && row.actions().contains(WRITE)
                                                                && !rejectsTarget(row))
                                        .toList();
                if (candidates.size() != 1 || !candidates.get(0).enabled()) throw denied();
                return new Dispatch(
                        new Plan(page.root(), candidates.get(0), WRITE),
                        GESTURE_NONE,
                        windowId,
                        0,
                        0,
                        0,
                        0,
                        0);
            }
            case "swipe" -> {
                int x = coordinate(input, "fromX", 720), y = coordinate(input, "fromY", 1280);
                int toX = coordinate(input, "toX", 720), toY = coordinate(input, "toY", 1280);
                int durationMs = coordinate(input, "durationMs", 5_001);
                if (editing || input.length() != 6 || durationMs < 100) throw denied();
                int dx = toX - x, dy = toY - y;
                if (Math.max(Math.abs(dx), Math.abs(dy)) < 24) throw denied();
                return new Dispatch(null, GESTURE_SWIPE, windowId, x, y, toX, toY, durationMs);
            }
            default -> throw denied();
        }
    }

    private static Row innermost(List<Row> candidates) throws IOException {
        if (candidates.isEmpty()) throw denied();
        if (candidates.size() == 1) return candidates.get(0);
        // Prefer the tightest visible target (e.g. a search bar over a full-screen MapView),
        // breaking equal-area ties by deeper hierarchy and later draw order (topmost sibling).
        Row best = null;
        long bestArea = Long.MAX_VALUE;
        for (Row row : candidates) {
            long area =
                    Math.max(0L, (long) row.bounds().width())
                            * Math.max(0L, (long) row.bounds().height());
            if (best == null
                    || area < bestArea
                    || (area == bestArea && row.depth() >= best.depth())) {
                best = row;
                bestArea = area;
            }
        }
        return best;
    }

    private static boolean safeTap(
            Page page, Row row, boolean safePage, boolean checkout, boolean editing) {
        if (row.password() || rejectsTarget(row)) return false;
        String id = row.id(), label = row.label();
        Set<String> scopes = row.scopes();
        if (BACK_IDS.contains(id)
                && (BACK.contains(label) || !Collections.disjoint(row.subtreeLabels(), BACK)))
            return true;
        if (checkout || !Collections.disjoint(scopes, CHECKOUT)) return false;
        if (editing) {
            boolean unchanged =
                    page.rows().stream()
                                    .anyMatch(n -> n.id().equals("continue_btn") && !n.enabled())
                            && page.rows().stream()
                                    .anyMatch(n -> n.id().equals("no_changes_btn") && n.enabled());
            return unchanged
                    && (id.equals("no_changes_btn")
                            || Collections.disjoint(page.ids(), CALENDAR)
                                    && (EDIT_DATE_IDS.contains(id)
                                            || EDIT_DATE.contains(label)
                                            || !Collections.disjoint(
                                                    row.subtreeLabels(), EDIT_DATE)));
        }
        // Outside checkout and booking edits, allow ordinary OpenTable browsing/selection taps
        // once the target and its full visible subtree have cleared the high-risk denylist.
        return safePage;
    }

    private static boolean rejectsTarget(Row row) {
        return rejectsSubtree(row.id(), row.label(), row.subtreeIds(), row.subtreeLabels());
    }

    private static final java.util.regex.Pattern CHILD_PAYMENT_TERMS =
            java.util.regex.Pattern.compile(
                    "(?iu)\\b(deposits?|prepay(?:ment)?|credit card|payment|pay now|commitment to"
                            + " pay)\\b|订金|定金|押金|付款|支付");

    static boolean rejectsSubtree(
            String id, String label, Set<String> subtreeIds, Set<String> subtreeLabels) {
        if (rejectsNavigationLabel(id, label)) return true;
        for (String childId : subtreeIds) if (rejectsNavigationLabel(childId, "")) return true;
        for (String childLabel : subtreeLabels) {
            if (rejectsNavigationLabel("", childLabel)) return true;
        }
        return false;
    }

    private static boolean rejectsNavigationLabel(String id, String label) {
        return FINAL_LABELS.contains(label)
                || CANCEL_LABELS.contains(label)
                || CHECKOUT.contains(id)
                || id.equals("continue_btn")
                || CHILD_PAYMENT_TERMS.matcher(label).find();
    }

    static boolean hasNavigationScope(boolean safePage, String id, Set<String> scopes) {
        // OpenTable puts the global Profile tab alongside the search content container.
        return safePage
                && (!Collections.disjoint(scopes, SAFE_PAGE)
                        || (PROFILE_TAB.equals(id) && scopes.contains("bottom_navigation")));
    }

    static boolean rejectsTap(String id, String label) {
        return FINAL_LABELS.contains(label)
                || CANCEL_LABELS.contains(label)
                || CHECKOUT.contains(id)
                || id.equals("continue_btn")
                || DiningBookingCheckout.requiresReview("", label, "");
    }

    private static Page snapshot(AccessibilityNodeInfo root) throws IOException {
        List<Row> rows = new ArrayList<>();
        collect(root, root.getWindowId(), Set.of(), rows, 0);
        Set<String> ids = new HashSet<>(), labels = new HashSet<>();
        for (Row row : rows) {
            ids.add(row.id());
            labels.add(row.label());
        }
        return new Page(root, rows, ids, labels);
    }

    private static void collect(
            AccessibilityNodeInfo node, int window, Set<String> parents, List<Row> rows, int depth)
            throws IOException {
        if (node == null || !node.isVisibleToUser()) return;
        if (depth > 40 || rows.size() >= 2_000) throw denied();
        Set<String> scopes = new HashSet<>(parents);
        String id = id(node);
        if (!id.isEmpty()) scopes.add(id);
        Set<String> frozen = Set.copyOf(scopes);
        rows.add(row(node, frozen, window, depth));
        for (int i = 0; i < node.getChildCount(); i++)
            collect(node.getChild(i), window, frozen, rows, depth + 1);
    }

    private static Row row(AccessibilityNodeInfo node, Set<String> scopes, int window, int depth)
            throws IOException {
        if (!node.isVisibleToUser()
                || node.getWindowId() != window
                || !PACKAGE.contentEquals(node.getPackageName())) throw denied();
        Rect bounds = new Rect();
        node.getBoundsInScreen(bounds);
        String label = DiningPollUi.value(node.getText());
        if (label.isEmpty()) label = DiningPollUi.value(node.getContentDescription());
        Set<Integer> actions = new HashSet<>();
        for (var action : node.getActionList()) {
            if (action.getId() != CLICK || node.isClickable()) actions.add(action.getId());
        }
        Set<String> subtreeIds = new HashSet<>();
        Set<String> subtreeLabels = new HashSet<>();
        if (actions.contains(CLICK) || node.isEditable()) {
            collectSubtree(node, window, subtreeIds, subtreeLabels, 0, new int[1]);
        }
        return new Row(
                node,
                id(node),
                label.toLowerCase(Locale.ROOT),
                scopes,
                Set.copyOf(subtreeIds),
                Set.copyOf(subtreeLabels),
                depth,
                bounds,
                node.isEnabled(),
                node.isEditable(),
                node.isPassword(),
                node.isFocused(),
                node.isSelected(),
                Set.copyOf(actions));
    }

    private static void collectSubtree(
            AccessibilityNodeInfo node,
            int window,
            Set<String> ids,
            Set<String> labels,
            int depth,
            int[] seen)
            throws IOException {
        if (node == null || !node.isVisibleToUser()) return;
        if (depth > 20 || ++seen[0] > 200) return;
        if (node.getWindowId() != window || !PACKAGE.contentEquals(node.getPackageName()))
            throw denied();
        String viewId = id(node);
        if (!viewId.isEmpty()) ids.add(viewId);
        String text = DiningPollUi.value(node.getText());
        if (!text.isEmpty()) labels.add(text.toLowerCase(Locale.ROOT));
        String desc = DiningPollUi.value(node.getContentDescription());
        if (!desc.isEmpty()) labels.add(desc.toLowerCase(Locale.ROOT));
        for (int i = 0; i < node.getChildCount(); i++)
            collectSubtree(node.getChild(i), window, ids, labels, depth + 1, seen);
    }

    private static String id(AccessibilityNodeInfo node) {
        String id = node.getViewIdResourceName();
        return id != null && id.startsWith(RESOURCE) ? id.substring(RESOURCE.length()) : "";
    }

    private static int coordinate(JSONObject input, String field, int limit) throws IOException {
        Object value = input.opt(field);
        if (!(value instanceof Integer number) || number < 0 || number >= limit) throw denied();
        return number;
    }

    private static IOException denied() {
        return new IOException("OPENTABLE_NAVIGATION_NOT_VERIFIED");
    }
}
