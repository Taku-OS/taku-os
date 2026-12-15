package org.agentos.assistant;

import android.graphics.Rect;
import android.view.accessibility.AccessibilityNodeInfo;

import java.io.IOException;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Finds an existing booking using only the OpenTable account, list and reservation detail views. */
final class DiningBookingRecoveryNavigation {
    private static final String PACKAGE = "com.opentable";
    private static final String RESOURCE = PACKAGE + ":id/";
    private static final int CLICK = AccessibilityNodeInfo.ACTION_CLICK;
    private static final int FORWARD = AccessibilityNodeInfo.ACTION_SCROLL_FORWARD;
    private static final int BACKWARD = AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD;
    private static final Set<String> LIST = Set.of("upcoming_reso_root", "history_root", "history_fragment");
    private static final Set<String> LIST_TITLE = Set.of(
            "upcoming", "upcoming reservations", "my reservations", "reservations", "即将到来的预订", "我的预订");
    private static final Pattern UPCOMING_COUNT = Pattern.compile("^upcoming \\(([0-9]{1,3})\\)$");
    private static final Set<String> LIST_LINK = Set.of(
            "view reservations", "view all reservations", "reservations", "my reservations",
            "upcoming reservations", "查看预订", "查看预约", "我的预订");
    private static final Set<String> LINK_IDS = Set.of(
            "", "user_profile_reservations", "reservation_headers", "reservation_header",
            "header_label", "upcoming_reso_title");
    private static final Set<String> PROFILE_IDS = Set.of("action_profile");
    private static final Set<String> BOTTOM_NAVIGATION = Set.of("bottom_navigation");
    private static final Set<String> NAVIGATION_LABEL_IDS = Set.of(
            "navigation_bar_item_small_label_view", "navigation_bar_item_large_label_view");
    private static final Set<String> BACK_IDS = Set.of("", "back", "up", "action_back", "action_bar_back");
    private static final Set<String> BACK_LABELS = Set.of("navigate up", "back", "返回");
    private static final Set<String> EMPTY = Set.of(
            "no upcoming reservations", "you have no upcoming reservations",
            "you don't have any upcoming reservations", "暂无即将到来的预订", "没有即将到来的预订");
    private static final Set<String> SIGNED_IN = Set.of("sign out", "log out", "退出登录", "登出");
    private static final Set<String> GENERIC_TITLE = Set.of(
            "upcoming", "upcoming reservation", "reservation", "reservations", "即将到来的预订", "预约", "预订");
    private static final Set<String> PROFILE_LABELS = Set.of("", "profile", "account", "个人资料", "我的");
    private static final Set<String> CONFIRMED = Set.of("reservation confirmed", "预订已确认");
    private static final Pattern MUTATING_LABEL = Pattern.compile(
            "(?iu)^(?:modify|change|edit|cancel|confirm|complete|reserve|book|rebook)(?:\\b|$)"
                    + "|^(?:修改|取消|确认|完成|立即预订|重新预订)");
    private static final Set<String> BLOCKED = Set.of(
            "sign in", "log in", "sign in to view reservations", "sign in to see your reservations",
            "loading", "loading reservations", "try again", "something went wrong", "no internet connection",
            "登录", "正在加载", "重试", "网络连接失败");
    private static final Set<String> UNSAFE_PAGE = Set.of(
            "confirmation_continue_btn", "confirmation_payment_details", "confirmation_gpay_btn",
            "checkout_app_bar", "confirm_reservation_details", "confirm_reservation_scroll_view",
            "confirmation_container", "confirmation_fragment", "modify_detail_info", "no_changes_btn");
    private static final Set<String> TITLE = Set.of(
            "history_item_name", "upcoming_reso_title", "upcoming_reso_restaurant_name", "restaurant_name");
    private static final Set<String> ADDRESS = Set.of(
            "upcoming_reso_address", "restaurant_address", "dining_mode_location_address");
    private static final Set<String> PARTY = Set.of(
            "history_status_party", "upcoming_reso_party", "upcoming_reso_party_size", "party_size_count");
    private static final Pattern PARTY_TEXT = Pattern.compile(
            "(?iu)^(?:party of |table for )([1-9][0-9]?)$"
                    + "|^([1-9][0-9]?)\\s*(?:people|person|guests?|人)$");
    private static final Pattern TIME_TEXT = Pattern.compile(
            "(?iu)^(?:上午|下午)?\\s*[0-9]{1,2}:[0-9]{2}(?:\\s*(?:AM|PM))?$");

    record Target(String restaurant, String address, LocalDate date, LocalTime time, int people) {}

    /** A selected row can provide a full date only when that very row established it. */
    record Result(boolean found, LocalDate provenDate) {}

    record Node(String id, String text, String description, String className, int rows, int columns,
            int row, boolean scrollable, boolean selected, Set<Integer> actions, List<Node> children) {
        String label() {
            return text.isEmpty() ? description : text;
        }

        boolean action(int action) {
            return actions.contains(action);
        }
    }

    interface Screen {
        Node snapshot() throws Exception;
        void perform(Node node, int action) throws Exception;
        void pause(long millis) throws InterruptedException;
    }

    private record Facts(String restaurant, String address, DiningPollReceipt.DateTime date,
            DiningPollReceipt.Relative weekday, Integer party) {
        boolean ruledOut(Target target) {
            if (!restaurant.isEmpty() && !DiningRestaurantIdentity.sameName(restaurant, target.restaurant())
                    || party != null && party != target.people()
                    || date != null && (!date.time().equals(target.time())
                            || date.day() != target.date().getDayOfMonth()
                            || date.month() != target.date().getMonthValue()
                            || date.year() != null && date.year() != target.date().getYear())
                    || weekday != null && (weekday.day() != target.date().getDayOfWeek()
                            || !weekday.time().equals(target.time()))) return true;
            if (!address.isEmpty()) {
                try {
                    DiningPollReceiptTarget.verifyAddress(target.address(), address);
                } catch (IOException differentOrUnverifiedBranch) {
                    return "RECEIPT_TARGET_CHANGED".equals(differentOrUnverifiedBranch.getMessage());
                }
            }
            return false;
        }

        boolean selectable(Target target) {
            if (ruledOut(target) || restaurant.isEmpty() || party == null
                    || date == null && weekday == null) return false;
            if (address.isEmpty()) return true; // The exact branch must still be verified on the detail page.
            try {
                DiningPollReceiptTarget.verifyAddress(target.address(), address);
                return true;
            } catch (IOException differentOrUnverifiedBranch) {
                return false;
            }
        }

        LocalDate provenDate(Target target) {
            if (date == null || date.year() == null || address.isEmpty() || !selectable(target))
                return null;
            return LocalDate.of(date.year(), date.month(), date.day());
        }
    }

    private record Row(Node node, int index, Facts facts) {}

    private enum Entry { PROFILE, RESERVATIONS }

    private record EntryAction(Entry entry, Node node) {}

    private record ListPage(Node scope, Node collection, List<Row> rows, boolean upcomingComplete) {
        Node scroll() {
            return !upcomingComplete && collection != null && collection.scrollable() ? collection : null;
        }
    }

    private static final class Scan {
        final Map<Integer, Facts> seen = new HashMap<>();
        int total = -1;
        int selected = -1;
        boolean complete;
        boolean signedIn;
    }

    private DiningBookingRecoveryNavigation() {}

    static Result open(Screen screen, Target target) throws Exception {
        long deadline = System.nanoTime() + 17_000_000_000L;
        Scan scan = new Scan();
        Node clickedRow = null;
        Node lastActionPage = null;
        Entry lastEntry = null;
        LocalDate rowDate = null;
        int actions = 0;
        for (int attempt = 0; attempt < 56 && System.nanoTime() < deadline; attempt++) {
            Node first = screen.snapshot();
            screen.pause(140);
            Node page = screen.snapshot();
            if (first == null || page == null) continue;
            List<Node> elements = elements(page);
            Node details = unique(elements, Set.of("reservation_details_container"));
            if (clickedRow != null) {
                if (details != null && first.equals(page) && !blocked(elements)
                        && elements(details).stream().anyMatch(n -> CONFIRMED.contains(label(n))))
                    return new Result(true, rowDate);
                continue;
            }
            if (unsafe(elements)) continue;
            if (details == null && listRoots(elements).isEmpty()) {
                EntryAction entry = entryAction(elements);
                if (entry != null && entry.entry() != lastEntry && entry.equals(entryAction(elements(first)))) {
                    if (++actions > 14 || !approved(entry.node(), CLICK)) throw unverified();
                    if (entry.entry() == Entry.RESERVATIONS)
                        scan.signedIn |= signedIn(elements) && signedIn(elements(first));
                    screen.perform(entry.node(), CLICK);
                    lastEntry = entry.entry();
                    screen.pause(300);
                }
                continue;
            }
            if (!first.equals(page) || blocked(elements) || page.equals(lastActionPage)) continue;
            scan.signedIn |= signedIn(elements);
            Node action = null;
            int operation = CLICK;
            if (details != null) {
                action = uniqueAction(elements, BACK_IDS, BACK_LABELS);
            } else {
                ListPage list = listPage(elements, target);
                if (list.rows().isEmpty()) {
                    if (scan.signedIn && scan.seen.isEmpty()
                            && elements(list.scope()).stream().anyMatch(n -> EMPTY.contains(label(n)))
                            && absenceStable(screen, page)) return new Result(false, null);
                    continue;
                }
                if (list.scroll() == null) {
                    List<Row> candidates = list.rows().stream()
                            .filter(row -> !row.facts().ruledOut(target)).toList();
                    if (candidates.isEmpty()) {
                        if (scan.signedIn && (list.upcomingComplete() || list.collection() != null
                                && list.collection().rows() == list.rows().size())
                                && absenceStable(screen, page)) return new Result(false, null);
                        continue;
                    }
                    if (candidates.size() != 1 || !candidates.get(0).facts().selectable(target))
                        throw unverified();
                    Row candidate = candidates.get(0);
                    action = candidate.node();
                    rowDate = candidate.facts().provenDate(target);
                } else {
                    collect(scan, list);
                    if (!scan.complete) {
                        if (list.scroll().action(FORWARD)) {
                            action = list.scroll();
                            operation = FORWARD;
                        } else {
                            if (scan.seen.size() != scan.total) throw unverified();
                            var matches = scan.seen.entrySet().stream()
                                    .filter(item -> !item.getValue().ruledOut(target)).toList();
                            if (matches.isEmpty() && scan.signedIn) {
                                if (absenceStable(screen, page)) return new Result(false, null);
                                continue;
                            }
                            if (matches.size() != 1 || !matches.get(0).getValue().selectable(target))
                                throw unverified();
                            scan.selected = matches.get(0).getKey();
                            scan.complete = true;
                        }
                    }
                    if (scan.complete) {
                        Row candidate = list.rows().stream()
                                .filter(row -> row.index() == scan.selected).findFirst().orElse(null);
                        if (candidate != null) {
                            action = candidate.node();
                            rowDate = candidate.facts().provenDate(target);
                        } else {
                            action = list.scroll();
                            operation = BACKWARD;
                        }
                    }
                }
                if (operation == CLICK && action != null && action.action(CLICK)) clickedRow = action;
            }
            if (action == null || !action.action(operation)) continue;
            if (++actions > 14 || !approved(action, operation)) throw unverified();
            screen.perform(action, operation);
            lastActionPage = page;
            screen.pause(300);
        }
        throw new IOException("OPENTABLE_RECOVERY_TIMEOUT");
    }

    private static EntryAction entryAction(List<Node> nodes) throws IOException {
        if (unsafe(nodes) || nodes.stream().anyMatch(n -> n.id().equals("reservation_details_container"))
                || !listRoots(nodes).isEmpty())
            return null;
        Node bottomNavigation = unique(nodes, BOTTOM_NAVIGATION);
        Node profile = unique(nodes, Set.of("user_profile_root"));
        if (profile == null) profile = unique(nodes, Set.of("profile_fragment_container"));
        // The map and restaurant cards may change between reads. Compare the scoped control only.
        if (profile != null) {
            List<Node> contents = elements(profile);
            Node section = unique(contents, Set.of("user_profile_reservations"));
            Node link = uniqueAction(section == null ? contents : elements(section), LINK_IDS, LIST_LINK);
            return link == null ? null : new EntryAction(Entry.RESERVATIONS, link);
        }
        Node compose = composeProfile(nodes, bottomNavigation);
        if (compose != null) {
            List<Node> links = compose.children().stream().filter(DiningBookingRecoveryNavigation::composeReservationRow)
                    .toList();
            if (links.size() > 1) throw unverified();
            return links.isEmpty() ? null : new EntryAction(Entry.RESERVATIONS, links.get(0));
        }
        Node tab = bottomNavigation == null ? uniqueAction(nodes, PROFILE_IDS, PROFILE_LABELS)
                : profileTab(bottomNavigation);
        return tab == null ? null : new EntryAction(Entry.PROFILE, tab);
    }

    private static Node composeProfile(List<Node> nodes, Node bottomNavigation) throws IOException {
        if (bottomNavigation == null) return null;
        Node tab = unique(elements(bottomNavigation), PROFILE_IDS);
        if (tab == null || !matchesProfileTab(tab)) return null;
        if (!tab.selected() && (tab.action(CLICK) || elements(tab).stream().noneMatch(n ->
                n.id().equals("navigation_bar_item_large_label_view") && label(n).equals("profile"))))
            return null;
        Node main = unique(nodes, Set.of("main_fragment"));
        if (main == null) return null;
        List<Node> panels = elements(main).stream()
                .filter(n -> n.className().equals("androidx.compose.ui.platform.ComposeView"))
                .flatMap(view -> elements(view).stream())
                .filter(n -> n.className().equals("android.widget.ScrollView"))
                .filter(n -> elements(n).stream().anyMatch(node -> label(node).equals("account settings")))
                .filter(n -> n.children().stream().anyMatch(node -> label(node).startsWith("member since ")))
                .toList();
        if (panels.size() > 1) throw unverified();
        return panels.isEmpty() ? null : panels.get(0);
    }

    private static boolean composeReservationRow(Node row) {
        if (!row.id().isEmpty() || !row.className().equals("android.view.View") || !row.action(CLICK)
                || !row.text().isEmpty() || !row.description().isEmpty() && !LIST_LINK.contains(label(row)))
            return false;
        List<Node> titles = row.children().stream().filter(n -> n.className().equals("android.widget.TextView")
                && LIST_LINK.contains(label(n))).toList();
        return titles.size() == 1 && row.children().stream().allMatch(n -> n == titles.get(0) || n.text().isEmpty())
                && elements(row).stream().skip(1).noneMatch(n -> n.action(CLICK)
                        || MUTATING_LABEL.matcher(label(n)).find()
                        || MUTATING_LABEL.matcher(n.description()).find());
    }

    private static Node profileTab(Node bottomNavigation) throws IOException {
        List<Node> tabs = elements(bottomNavigation).stream()
                .filter(n -> n.action(CLICK) && matchesProfileTab(n)).toList();
        if (tabs.size() > 1) throw unverified();
        return tabs.isEmpty() ? null : tabs.get(0);
    }

    private static boolean matchesProfileTab(Node tab) {
        if (!PROFILE_IDS.contains(tab.id())) return false;
        if (matchesControl(tab, PROFILE_LABELS)) return true;
        // Recent OpenTable attaches the account description to the clickable item, while the
        // actual tab name is exposed on Material's non-clickable label below it.
        if (!tab.text().isEmpty() || !tab.className().equals("android.widget.FrameLayout")) return false;
        List<Node> contents = elements(tab);
        return contents.stream().skip(1).noneMatch(child -> child.action(CLICK)
                        || MUTATING_LABEL.matcher(label(child)).find())
                && contents.stream().anyMatch(child -> NAVIGATION_LABEL_IDS.contains(child.id())
                        && !label(child).isEmpty() && PROFILE_LABELS.contains(label(child)));
    }

    private static boolean absenceStable(Screen screen, Node observed) throws Exception {
        screen.pause(1_000);
        return observed.equals(screen.snapshot());
    }

    private static boolean approved(Node target, int operation) {
        if (operation == FORWARD || operation == BACKWARD)
            return target.scrollable() && target.columns() == 1 && target.rows() > 0;
        if (operation != CLICK || MUTATING_LABEL.matcher(label(target)).find()
                || MUTATING_LABEL.matcher(target.description().toLowerCase(Locale.ROOT)).find()
                || DiningBookingNavigation.rejectsTap(target.id(), label(target))) return false;
        return target.id().equals("upcoming_reso_card")
                || target.id().equals("upcoming_reso_root") && singleCard(target)
                || historyCard(target)
                || matchesProfileTab(target)
                || composeReservationRow(target)
                || LINK_IDS.contains(target.id()) && matchesControl(target, LIST_LINK)
                || BACK_IDS.contains(target.id()) && matchesControl(target, BACK_LABELS);
    }

    private static void collect(Scan scan, ListPage page) throws IOException {
        Node list = page.scroll();
        if (list.rows() < 1 || list.rows() > 200 || list.columns() != 1
                || scan.total != -1 && scan.total != list.rows()
                || scan.seen.isEmpty() && list.action(BACKWARD)) throw unverified();
        scan.total = list.rows();
        Set<Integer> indices = new java.util.HashSet<>();
        for (Row row : page.rows()) {
            int index = row.index();
            if (index < 0 || index >= scan.total || !indices.add(index)) throw unverified();
            Facts previous = scan.seen.putIfAbsent(index, row.facts());
            if (previous != null && !previous.equals(row.facts())) throw unverified();
        }
    }

    private static List<Node> listRoots(List<Node> nodes) {
        return nodes.stream().filter(n -> LIST.contains(n.id()))
                .filter(n -> elements(n).stream().anyMatch(child -> LIST_TITLE.contains(label(child))
                        || child.id().equals("header_label") && UPCOMING_COUNT.matcher(label(child)).matches()))
                .toList();
    }

    private static ListPage listPage(List<Node> all, Target target) throws IOException {
        List<Node> roots = listRoots(all);
        // Multiple nested native containers can wrap the same list. The outermost one owns it.
        Node scope = roots.get(0);
        List<Node> items = elements(scope);
        if (roots.stream().anyMatch(root -> items.stream().noneMatch(item -> item == root)))
            throw unverified();
        Node history = unique(items, Set.of("history_list"));
        if (history != null) return historyPage(scope, history, target);
        List<Row> rows = new ArrayList<>();
        appendRows(scope, -1, null, rows, target);
        List<Node> scrollers = items.stream().filter(Node::scrollable)
                .filter(n -> elements(n).stream().anyMatch(node -> node.id().equals("upcoming_reso_card")))
                .toList();
        if (scrollers.size() > 1) throw unverified();
        Node collection = scrollers.isEmpty() ? null : scrollers.get(0);
        if (collection == null) {
            List<Node> counted = items.stream().filter(n -> n.rows() >= 0 && n.columns() == 1)
                    .filter(n -> allRowsUnder(n, rows)).toList();
            if (!counted.isEmpty()) {
                collection = counted.get(0);
                for (Node candidate : counted)
                    if (candidate.rows() != collection.rows()) throw unverified();
            }
        } else if (!allRowsUnder(collection, rows)) throw unverified();
        return new ListPage(scope, collection, rows, false);
    }

    private static ListPage historyPage(Node scope, Node history, Target target) throws IOException {
        int count = -1;
        boolean upcoming = false;
        List<Row> rows = new ArrayList<>();
        for (Node child : history.children()) {
            if (child.id().equals("header_label")) {
                var heading = UPCOMING_COUNT.matcher(label(child));
                upcoming = heading.matches();
                if (upcoming) {
                    if (count >= 0) throw unverified();
                    count = Integer.parseInt(heading.group(1));
                }
            } else if (upcoming) {
                if (!child.action(CLICK) || !historyCard(child)) throw unverified();
                rows.add(new Row(child, child.row(), facts(child, target)));
            }
        }
        if (count < 0 || count != rows.size()) throw unverified();
        return new ListPage(scope, history, rows, true);
    }

    private static boolean historyCard(Node row) {
        if (!row.id().equals("cardview")) return false;
        List<Node> nodes = elements(row);
        return nodes.stream().anyMatch(n -> n.id().equals("history_item_name"))
                && nodes.stream().anyMatch(n -> n.id().equals("history_status_date"))
                && nodes.stream().anyMatch(n -> n.id().equals("history_status_party"))
                && nodes.stream().filter(n -> n.id().equals("history_status")).anyMatch(status ->
                        elements(status).stream().anyMatch(n -> CONFIRMED.contains(label(n))));
    }

    private static boolean allRowsUnder(Node node, List<Row> rows) {
        List<Node> children = elements(node);
        return rows.stream().allMatch(row -> children.stream().anyMatch(child -> child == row.node()));
    }

    private static void appendRows(Node node, int inherited, Node cardLink, List<Row> rows, Target target)
            throws IOException {
        int index = node.row() >= 0 ? node.row() : inherited;
        if (node.id().equals("upcoming_reso_card")) {
            Node action = node.action(CLICK) ? node : cardLink;
            if (action == null || !approved(action, CLICK)) throw unverified();
            rows.add(new Row(action, index, facts(node, target)));
            return;
        }
        Node enclosing = node.id().equals("upcoming_reso_root") && node.action(CLICK)
                && singleCard(node) ? node : cardLink;
        for (Node child : node.children()) appendRows(child, index, enclosing, rows, target);
    }

    private static boolean singleCard(Node node) {
        return elements(node).stream().filter(n -> n.id().equals("upcoming_reso_card")).count() == 1;
    }

    private static Facts facts(Node card, Target target) {
        List<Node> nodes = elements(card);
        String restaurant = value(nodes, TITLE);
        if (GENERIC_TITLE.contains(restaurant.toLowerCase(Locale.ROOT))) restaurant = "";
        if (restaurant.isEmpty())
            restaurant = nodes.stream().map(Node::label)
                    .filter(label -> DiningRestaurantIdentity.sameName(label, target.restaurant()))
                    .findFirst().orElse("");
        String address = value(nodes, ADDRESS);
        List<String> labels = nodes.stream()
                .flatMap(node -> java.util.stream.Stream.of(node.text(), node.description()))
                .filter(s -> !s.isEmpty())
                .flatMap(s -> java.util.Arrays.stream(s.split("\\s*[•·|]\\s*|\\R")))
                .map(String::strip).distinct().toList();
        List<String> times = labels.stream().filter(s -> TIME_TEXT.matcher(s).matches()).toList();
        String timeLabel = times.size() == 1 ? times.get(0) : null;
        var time = timeLabel == null ? null : DiningPollReceipt.relative(
                (timeLabel.matches("^(?:上午|下午).*") ? "周一" : "Mon at ") + timeLabel);
        List<DiningPollReceipt.DateTime> dates = new ArrayList<>();
        List<DiningPollReceipt.Relative> weekdays = new ArrayList<>();
        for (String label : labels) {
            var date = dateTime(label);
            if (date != null) dates.add(date);
            var weekday = DiningPollReceipt.relative(label);
            if (weekday != null) weekdays.add(weekday);
            if (time != null) {
                var separate = DiningPollDateProof.selectedDate(label);
                if (separate != null)
                    dates.add(new DiningPollReceipt.DateTime(separate.getYear(),
                            separate.getMonthValue(), separate.getDayOfMonth(), time.time()));
                var combined = dateTime(label + " " + timeLabel);
                if (combined != null) dates.add(combined);
            }
        }
        DiningPollReceipt.DateTime date = consistentDate(dates);
        var relative = weekdays.stream().distinct().toList();
        DiningPollReceipt.Relative weekday = relative.size() == 1 ? relative.get(0) : null;
        if (date != null && !relative.isEmpty() && (weekday == null || !date.time().equals(weekday.time())
                || date.year() != null && LocalDate.of(date.year(), date.month(), date.day()).getDayOfWeek()
                        != weekday.day())) date = null;
        if (!dates.isEmpty()) weekday = null;
        List<Integer> counts = labels.stream().map(DiningBookingRecoveryNavigation::party)
                .filter(java.util.Objects::nonNull).distinct().toList();
        Integer count = counts.size() == 1 ? counts.get(0) : null;
        if (counts.isEmpty()) {
            List<String> numbers = nodes.stream().filter(n -> PARTY.contains(n.id()))
                    .flatMap(n -> elements(n).stream()).map(Node::label)
                    .filter(s -> s.matches("[1-9][0-9]?")).distinct().toList();
            if (numbers.size() == 1) count = Integer.valueOf(numbers.get(0));
        }
        return new Facts(restaurant, address, date, weekday, count);
    }

    private static DiningPollReceipt.DateTime dateTime(String value) {
        var parsed = DiningPollReceipt.dateTime(value);
        if (parsed != null) return parsed;
        try {
            var iso = java.time.LocalDateTime.parse(value);
            return new DiningPollReceipt.DateTime(
                    iso.getYear(), iso.getMonthValue(), iso.getDayOfMonth(), iso.toLocalTime());
        } catch (DateTimeParseException unrecognized) {
            return null;
        }
    }

    private static DiningPollReceipt.DateTime consistentDate(List<DiningPollReceipt.DateTime> dates) {
        DiningPollReceipt.DateTime result = null;
        for (var date : dates) {
            if (result != null && (result.month() != date.month() || result.day() != date.day()
                    || !result.time().equals(date.time())
                    || result.year() != null && date.year() != null && !result.year().equals(date.year())))
                return null;
            if (result == null || result.year() == null) result = date;
        }
        return result;
    }

    private static Integer party(String label) {
        var match = PARTY_TEXT.matcher(label);
        return match.matches() ? Integer.valueOf(match.group(1) == null ? match.group(2) : match.group(1))
                : null;
    }

    private static String value(List<Node> nodes, Set<String> ids) {
        List<String> matches = nodes.stream().filter(n -> ids.contains(n.id())).map(Node::label)
                .filter(s -> !s.isBlank()).distinct().toList();
        return matches.size() == 1 ? matches.get(0) : "";
    }

    private static boolean blocked(List<Node> nodes) {
        return unsafe(nodes) || nodes.stream().anyMatch(node -> node.className().equals("android.widget.ProgressBar")
                || BLOCKED.contains(label(node)));
    }

    private static boolean unsafe(List<Node> nodes) {
        return nodes.stream().anyMatch(node -> UNSAFE_PAGE.contains(node.id()));
    }

    private static boolean signedIn(List<Node> nodes) throws IOException {
        if (nodes.stream().anyMatch(node -> SIGNED_IN.contains(label(node)))) return true;
        if (composeProfile(nodes, unique(nodes, BOTTOM_NAVIGATION)) != null) return true;
        return nodes.stream().filter(node -> node.id().equals("user_profile_header")).map(
                DiningBookingRecoveryNavigation::elements).anyMatch(header -> header.stream().anyMatch(
                        node -> node.id().equals("diner_name") && !label(node).isBlank())
                        && header.stream().anyMatch(node -> node.id().equals("diner_member_since")
                                && label(node).startsWith("member since ")));
    }

    private static Node unique(List<Node> elements, Set<String> ids) throws IOException {
        List<Node> nodes = elements.stream().filter(n -> ids.contains(n.id())).toList();
        if (nodes.size() > 1) throw unverified();
        return nodes.isEmpty() ? null : nodes.get(0);
    }

    private static Node uniqueAction(List<Node> elements, Set<String> ids, Set<String> labels)
            throws IOException {
        List<Node> matches = elements.stream().filter(n -> n.action(CLICK) && ids.contains(n.id())
                && matchesControl(n, labels)).toList();
        if (matches.size() > 1) throw unverified();
        return matches.isEmpty() ? null : matches.get(0);
    }

    private static boolean matchesControl(Node node, Set<String> labels) {
        String own = label(node);
        if (!own.isEmpty()) return labels.contains(own);
        if (labels.contains("")) return true;
        List<Node> children = elements(node).stream().filter(child -> child != node).toList();
        return children.stream().noneMatch(child -> child.action(CLICK)
                        || MUTATING_LABEL.matcher(label(child)).find()
                        || SIGNED_IN.contains(label(child)))
                && children.stream().map(DiningBookingRecoveryNavigation::label)
                        .filter(value -> !value.isEmpty()).distinct().count() == 1
                && children.stream().anyMatch(child -> labels.contains(label(child)));
    }

    private static String label(Node node) {
        return node.label().toLowerCase(Locale.ROOT);
    }

    private static List<Node> elements(Node root) {
        List<Node> nodes = new ArrayList<>();
        nodes.add(root);
        for (int i = 0; i < nodes.size(); i++) nodes.addAll(nodes.get(i).children());
        return nodes;
    }

    static Screen nativeScreen(DiningBookingNavigation.Root root, DiningBookingNavigation.Guard guard) {
        return new NativeScreen(root, guard);
    }

    private record Handle(AccessibilityNodeInfo node, Rect bounds) {}

    private static final class NativeScreen implements Screen {
        private final DiningBookingNavigation.Root root;
        private final DiningBookingNavigation.Guard guard;
        private final Map<Node, Handle> handles = new IdentityHashMap<>();
        private int window;

        NativeScreen(DiningBookingNavigation.Root root, DiningBookingNavigation.Guard guard) {
            this.root = root;
            this.guard = guard;
        }

        @Override public Node snapshot() throws Exception {
            guard.check();
            AccessibilityNodeInfo current;
            try {
                current = root.get();
            } catch (IOException loading) {
                if ("POLL_SOURCE_NOT_VISIBLE".equals(loading.getMessage())) return null;
                throw loading;
            }
            handles.clear();
            window = current.getWindowId();
            Handle top = handle(current);
            if (top == null) throw unverified();
            return collect(top, 0, new int[1], handles);
        }

        private Node collect(Handle current, int depth, int[] count, Map<Node, Handle> catalog)
                throws IOException {
            if (depth > 40 || ++count[0] > 2_000) throw unverified();
            AccessibilityNodeInfo nativeNode = current.node();
            List<Node> children = new ArrayList<>();
            for (int i = 0; i < nativeNode.getChildCount(); i++) {
                Handle child = handle(nativeNode.getChild(i));
                if (child != null) children.add(collect(child, depth + 1, count, catalog));
            }
            Node data = describe(nativeNode, List.copyOf(children));
            if (catalog != null) catalog.put(data, current);
            return data;
        }

        private Handle handle(AccessibilityNodeInfo node) throws IOException {
            if (node == null || !node.isVisibleToUser()) return null;
            if (node.getWindowId() != window || !PACKAGE.contentEquals(DiningPollUi.value(node.getPackageName())))
                throw unverified();
            Rect bounds = new Rect();
            node.getBoundsInScreen(bounds);
            return new Handle(node, bounds);
        }

        @Override public void perform(Node target, int action) throws Exception {
            guard.check();
            Handle prior = handles.get(target);
            if (prior == null || prior.bounds().isEmpty() || !prior.node().refresh()) throw unverified();
            Handle current = handle(prior.node());
            if (!prior.equals(current) || !target.equals(collect(current, 0, new int[1], null))
                    || !target.action(action) || !approved(target, action)) throw unverified();
            guard.check();
            if (!prior.node().performAction(action)) throw unverified();
        }

        @Override public void pause(long millis) throws InterruptedException {
            Thread.sleep(millis);
        }
    }

    private static Node describe(AccessibilityNodeInfo node, List<Node> children) throws IOException {
        String resource = node.getViewIdResourceName();
        if (resource != null && !resource.startsWith(RESOURCE)
                && !resource.startsWith("android:id/")) throw unverified();
        String id = resource != null && resource.startsWith(RESOURCE) ? resource.substring(RESOURCE.length()) : "";
        Set<Integer> actions = Collections.emptySet();
        if (node.isEnabled() && !node.isEditable() && !node.isPassword())
            actions = node.getActionList().stream().map(AccessibilityNodeInfo.AccessibilityAction::getId)
                    .filter(action -> action == CLICK && node.isClickable()
                            || (action == FORWARD || action == BACKWARD) && node.isScrollable())
                    .collect(java.util.stream.Collectors.toUnmodifiableSet());
        var list = node.getCollectionInfo();
        var row = node.getCollectionItemInfo();
        return new Node(id, DiningPollUi.value(node.getText()), DiningPollUi.value(node.getContentDescription()),
                DiningPollUi.value(node.getClassName()), list == null ? -1 : list.getRowCount(),
                list == null ? -1 : list.getColumnCount(), row == null ? -1 : row.getRowIndex(),
                node.isScrollable(), node.isSelected(), actions, children);
    }

    private static IOException unverified() {
        return new IOException("OPENTABLE_RECOVERY_UNVERIFIED");
    }
}
