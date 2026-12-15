package org.agentos.assistant;

import static org.agentos.assistant.DiningBookingRecoveryNavigation.*;
import static org.agentos.assistant.DiningPollIslandTest.*;

import android.view.accessibility.AccessibilityNodeInfo;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class DiningBookingRecoveryNavigationTest {
    private static final int CLICK = AccessibilityNodeInfo.ACTION_CLICK;
    private static final int FORWARD = AccessibilityNodeInfo.ACTION_SCROLL_FORWARD;
    private static final int BACKWARD = AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD;
    private static final LocalDate DATE = LocalDate.of(2026, 12, 1);
    private static final LocalTime TIME = LocalTime.of(19, 15);
    private static final String NAME = "Harbor Cafe";
    private static final String ADDRESS = "23 King St, New York, NY 10001";
    private static final Target TARGET = new Target(NAME, ADDRESS, DATE, TIME, 3);
    private static final Node HOME = node("home_container", "", click("action_profile", "Profile"),
            click("action_search", "Search"));
    private static final Node PROFILE = node(
            "profile_fragment_container", "", click("reservation_headers", "My reservations"),
            click("sign_out", "Sign out"));
    private static final Node DETAILS = node("reservation_details_container", "Reservation confirmed",
            click("modify", "Modify booking"), click("cancel", "Cancel reservation"));

    public static void main(String[] args) throws Exception {
        lostPageIsRecoveredThroughOnlyReadNavigation();
        liveSearchAndProfileOnlyRequireStableNavigationControls();
        selectedProfileTabScopesComposeMenu();
        nativeHistoryRowOpensWithoutGuessingTheDate();
        changingTabAndUnstableAbsenceRemainUnverified();
        fullDateAccessibilityEvidenceMustAgree();
        scrollableListIsScannedBeforeOpeningAnyRow();
        incompleteListAndTimeoutDoNotBecomeAbsence();
        duplicatesAndOpaqueRowsAreNotSelected();
        checkedEmptyAccountIsNotAConfirmedBooking();
        unsafeScreensAndControlsAreNotClicked();
        System.out.println("OpenTable recovery navigation: " + checks + " checks passed");
    }

    private static void lostPageIsRecoveredThroughOnlyReadNavigation() throws Exception {
        Node list = list(2, card(0, NAME, "90 Market St, Brooklyn, NY 11201", fullDate()),
                card(1, NAME, ADDRESS, fullDate()));
        Fixture screen = fixture(list, Map.of("upcoming_reso_card:" + ADDRESS, DETAILS));
        Result result = open(screen, TARGET);
        check(result.found() && DATE.equals(result.provenDate()),
                "A stable matching full-date reservation row opens its details");
        check(screen.trace.equals(List.of("action_profile", "reservation_headers", "upcoming_reso_card:" + ADDRESS)),
                "Only profile, reservations and matching reservation details are opened");
        List<String> receipt = List.of(NAME, "Reservation confirmed", ADDRESS, "Party of 3",
                "Dec 1 at 7:15 PM", "Manage booking");
        check(DiningPollReceipt.matchesDate(DiningPollReceipt.parse(receipt, result.provenDate()),
                ZonedDateTime.of(DATE, TIME, ZoneId.of("America/New_York"))),
                "The same exact row supplies the year for the standard receipt parser");
        rejects("RESERVATION_DATE_CONTEXT_CHANGED", () -> DiningPollReceipt.parse(List.of(
                NAME, "Reservation confirmed", ADDRESS, "Party of 3", "Dec 1, 2027 at 7:15 PM",
                "Manage booking"), result.provenDate()));
    }

    private static void liveSearchAndProfileOnlyRequireStableNavigationControls() throws Exception {
        Node search = node("search_fragment_container", "",
                node("bottom_navigation", "", profileTab("Profile tab, 4 of 4"), click("action_search", "Search")),
                click("action_profile", "Profile"), progress());
        Node profile = node("profile_fragment_container", "",
                node("user_profile_root", "",
                        node("user_profile_header", "", node("diner_name", "Example Diner"),
                                node("diner_member_since", "Member since March 2024")),
                        new Node("user_profile_reservations", "", "", "com.opentable.otkit.widget.ListSection",
                                -1, -1, -1, false, false, Set.of(CLICK), List.of(node("header_label", "Reservations"))),
                        click("header_label", "Reservations"), progress()));
        Node empty = list(0, node("empty_notice", "No upcoming reservations"));
        Fixture screen = new Fixture(search, Map.of("action_profile", profile, "user_profile_reservations", empty));
        screen.movingPages = Set.of("search_fragment_container", "profile_fragment_container");
        check(!open(screen, TARGET).found(), "A typed Profile tab and Reservations link survive changing content and unrelated progress");
        check(screen.trace.equals(List.of("action_profile", "user_profile_reservations")),
                "Navigation stays inside the bottom tab bar and the selected Profile panel");

        Fixture fake = new Fixture(node("home_container", "", profileTab("Profile tab, 4 of 4")), Map.of());
        rejects("OPENTABLE_RECOVERY_TIMEOUT", () -> open(fake, TARGET));
        check(fake.trace.isEmpty(), "The descendant label can only establish a Profile tab inside the native tab bar");
        Fixture edit = new Fixture(node("bottom_navigation", "", profileTab("Edit booking")), Map.of());
        rejects("OPENTABLE_RECOVERY_UNVERIFIED", () -> open(edit, TARGET));
        check(edit.trace.isEmpty(), "A descendant Profile label never overrides a mutating action description");
    }

    private static void changingTabAndUnstableAbsenceRemainUnverified() throws Exception {
        Node home = node("search_fragment_container", "",
                node("bottom_navigation", "", click("action_profile", "Profile")));
        Fixture screen = new Fixture(home, Map.of()) {
            private int samples;

            @Override public Node snapshot() {
                return ++samples % 2 == 0 ? home : node("search_fragment_container", "",
                        node("bottom_navigation", "", click("action_profile", "Book now")));
            }
        };
        rejects("OPENTABLE_RECOVERY_TIMEOUT", () -> open(screen, TARGET));
        check(screen.trace.isEmpty(), "A tab changing its action between snapshots is never clicked");
        Fixture empty = fixture(list(0, node("empty_notice", "No upcoming reservations")), Map.of());
        empty.movingPages = Set.of("history_root");
        rejects("OPENTABLE_RECOVERY_TIMEOUT", () -> open(empty, TARGET));
        check(empty.trace.equals(List.of("action_profile", "reservation_headers")),
                "An unstable reservation list never becomes a negative result");
    }

    private static void selectedProfileTabScopesComposeMenu() throws Exception {
        Node scroll = composeNode("android.widget.ScrollView", "", false,
                composeNode("android.widget.TextView", "Member since March 2024", false),
                composeNode("android.widget.TextView", "Reservations", false),
                composeNode("android.view.View", "", true,
                        composeNode("android.widget.TextView", "0", false),
                        composeNode("android.widget.TextView", "Reservations", false)),
                composeNode("android.view.View", "", true,
                        composeNode("android.widget.TextView", "Reservations", false),
                        new Node("", "", "Chevron right", "android.widget.ImageView", -1, -1, -1,
                                false, false, Set.of(), List.of())),
                composeNode("android.view.View", "", true,
                        composeNode("android.widget.TextView", "Account settings", false)));
        Node profile = node("drawer_layout", "", node("bottom_navigation", "", profileTab("Current tab", true)),
                node("main_fragment", "", composeNode("androidx.compose.ui.platform.ComposeView", "", false,
                        composeNode("android.view.View", "", false, scroll))));
        Fixture screen = new Fixture(profile, Map.of("", list(0, node("empty_notice", "No upcoming reservations"))));
        check(!open(screen, TARGET).found(), "The currently selected Profile tab scopes the untyped Reservations menu");
        check(screen.trace.equals(List.of("")), "Only the menu row with the exact Reservations label is clicked");
        Fixture wrongContext = new Fixture(node("drawer_layout", "", node("bottom_navigation", ""),
                profile.children().get(1)), Map.of());
        rejects("OPENTABLE_RECOVERY_TIMEOUT", () -> open(wrongContext, TARGET));
        check(wrongContext.trace.isEmpty(), "Untyped Reservations outside the selected Profile tab is never clicked");
    }

    private static void nativeHistoryRowOpensWithoutGuessingTheDate() throws Exception {
        Node card = new Node("cardview", "", "", "android.widget.FrameLayout", -1, -1, 1,
                false, false, Set.of(CLICK), List.of(node("history_item_name", NAME),
                        node("history_status", "", node("tvwi_textview", "Reservation Confirmed")),
                        node("history_dtp_container", "",
                                node("history_status_party", "", node("tvwi_textview", "3")),
                                node("history_status_date", "", node("tvwi_textview", "星期二 at 下午7:15"))),
                        click("history_save_button", "Save restaurant")));
        Fixture screen = fixture(history(1, card), Map.of("cardview", DETAILS));
        Result found = open(screen, TARGET);
        check(found.found() && found.provenDate() == null,
                "A confirmed History row matches a localized weekday without manufacturing its full date");
        check(screen.trace.equals(List.of("action_profile", "reservation_headers", "cardview")),
                "Only the native reservation row is opened; its nested bookmark never runs");
        Fixture incomplete = fixture(history(2, card), Map.of());
        rejects("OPENTABLE_RECOVERY_UNVERIFIED", () -> open(incomplete, TARGET));
        check(incomplete.trace.size() == 2, "A hidden upcoming row could be a duplicate; no record is opened");
    }

    private static void fullDateAccessibilityEvidenceMustAgree() throws Exception {
        Node shortAndFull = new Node("date", "Dec 1 at 7:15 PM", fullDate(), "", -1, -1, -1,
                false, false, Set.of(), List.of());
        Node matching = new Node("upcoming_reso_card", "", "", "", -1, -1, -1, false, false, Set.of(CLICK),
                List.of(node("upcoming_reso_title", NAME), node("upcoming_reso_address", ADDRESS),
                        shortAndFull, node("upcoming_reso_party_size", "Party of 3")));
        Fixture accessible = fixture(list(1, matching), Map.of("upcoming_reso_card:" + ADDRESS, DETAILS));
        check(DATE.equals(open(accessible, TARGET).provenDate()),
                "Consistent accessibility text supplies a year absent from the visible text");
        Node conflicting = new Node("upcoming_reso_card", "", "", "", -1, -1, -1, false, false, Set.of(CLICK),
                List.of(node("upcoming_reso_title", NAME), node("upcoming_reso_address", ADDRESS),
                        new Node("date", "Dec 1 at 7:15 PM", "2026-12-01T18:30", "", -1, -1, -1,
                                false, false, Set.of(), List.of()), node("upcoming_reso_party_size", "Party of 3")));
        Fixture mismatch = fixture(list(1, conflicting), Map.of());
        rejects("OPENTABLE_RECOVERY_UNVERIFIED", () -> open(mismatch, TARGET));
        check(mismatch.trace.size() == 2, "Conflicting row dates are never selected");
    }

    private static void scrollableListIsScannedBeforeOpeningAnyRow() throws Exception {
        Node matching = card(0, NAME, ADDRESS, fullDate());
        Node other = card(1, "Orchard Grill", "90 Market St, Brooklyn, NY 11201", fullDate());
        Node first = node("history_root", "", node("header_label", "Upcoming reservations"),
                scroll("upcoming_reso_root", 2, Set.of(FORWARD), matching));
        Node last = node("history_root", "", node("header_label", "Upcoming reservations"),
                scroll("upcoming_reso_root", 2, Set.of(BACKWARD), other));
        Fixture screen = fixture(first, Map.of("forward", last, "backward", first,
                "upcoming_reso_card:" + ADDRESS, DETAILS));
        check(open(screen, TARGET).found(), "A unique match can be recovered from a virtualized list");
        check(screen.trace.equals(List.of("action_profile", "reservation_headers", "forward",
                "backward", "upcoming_reso_card:" + ADDRESS)),
                "The list is scanned to the end and returned to the verified row before clicking");
    }

    private static void incompleteListAndTimeoutDoNotBecomeAbsence() throws Exception {
        Fixture cropped = fixture(node("history_root", "", node("header_label", "Upcoming reservations"),
                scroll("upcoming_reso_root", 2, Set.of(),
                        card(0, "Other Cafe", "100 Main St, New York, NY", fullDate()))), Map.of());
        rejects("OPENTABLE_RECOVERY_UNVERIFIED", () -> open(cropped, TARGET));
        Fixture loading = fixture(list(-1, node("loading", "Loading reservations")), Map.of());
        rejects("OPENTABLE_RECOVERY_TIMEOUT", () -> open(loading, TARGET));
        Fixture noReceipt = fixture(list(1, card(0, NAME, ADDRESS, fullDate())),
                Map.of("upcoming_reso_card:" + ADDRESS, node("summary", "Something went wrong")));
        rejects("OPENTABLE_RECOVERY_TIMEOUT", () -> open(noReceipt, TARGET));
    }

    private static void duplicatesAndOpaqueRowsAreNotSelected() throws Exception {
        Fixture duplicates = fixture(list(2, card(0, NAME, ADDRESS, fullDate()),
                card(1, NAME, ADDRESS, fullDate())), Map.of());
        rejects("OPENTABLE_RECOVERY_UNVERIFIED", () -> open(duplicates, TARGET));
        check(duplicates.trace.size() == 2, "Two matching records are never clicked");
        Fixture opaque = fixture(list(2, card(0, NAME, ADDRESS, fullDate()),
                click("upcoming_reso_card", "Upcoming reservation")), Map.of());
        rejects("OPENTABLE_RECOVERY_UNVERIFIED", () -> open(opaque, TARGET));
        check(opaque.trace.size() == 2, "An unreadable second entry prevents choosing the visible match");
        Fixture yearless = fixture(list(1, card(0, NAME, ADDRESS, "Dec 1 at 7:15 PM")),
                Map.of("upcoming_reso_card:" + ADDRESS, DETAILS));
        Result candidate = open(yearless, TARGET);
        check(candidate.found() && candidate.provenDate() == null,
                "A yearless list label cannot manufacture full-date proof");
    }

    private static void checkedEmptyAccountIsNotAConfirmedBooking() throws Exception {
        Node empty = list(0, node("empty_notice", "No upcoming reservations"));
        Fixture signedIn = fixture(empty, Map.of());
        check(!open(signedIn, TARGET).found(), "A loaded explicit empty list under a signed-in account is absence");
        Fixture signedOut = new Fixture(HOME, Map.of("action_profile", empty));
        rejects("OPENTABLE_RECOVERY_TIMEOUT", () -> open(signedOut, TARGET));
        Fixture wrongBranch = fixture(list(1,
                card(0, NAME, "90 Market St, Brooklyn, NY 11201", fullDate())), Map.of());
        check(!open(wrongBranch, TARGET).found(), "A proven different branch in a completely read list is not a match");
    }

    private static void unsafeScreensAndControlsAreNotClicked() throws Exception {
        Node checkout = node("confirm_reservation_details", "", click("action_profile", "Profile"),
                click("confirmation_continue_btn", "Confirm reservation"));
        Fixture screen = new Fixture(checkout, Map.of());
        rejects("OPENTABLE_RECOVERY_TIMEOUT", () -> open(screen, TARGET));
        check(screen.trace.isEmpty(), "Checkout controls stay untouched even with a visible Profile label");
        Node modify = node("modify_detail_info", "", click("header_label", "My reservations"));
        Fixture edit = new Fixture(modify, Map.of());
        rejects("OPENTABLE_RECOVERY_TIMEOUT", () -> open(edit, TARGET));
        check(edit.trace.isEmpty(), "The recovery flow never enters or submits the modification UI");
        Node fake = new Node("upcoming_reso_card", "Book again", "", "", -1, -1, -1, false, false,
                Set.of(CLICK), card(0, NAME, ADDRESS, fullDate()).children());
        Fixture rebook = fixture(list(1, fake), Map.of());
        rejects("OPENTABLE_RECOVERY_UNVERIFIED", () -> open(rebook, TARGET));
        check(rebook.trace.size() == 2, "Even a matching reschedule/rebook control in a native card stays untouched");
    }

    private static String fullDate() {
        return "Tue, Dec 1, 2026 at 7:15 PM";
    }

    private static Node list(int total, Node... children) {
        List<Node> nodes = new ArrayList<>();
        nodes.add(node("header_label", "Upcoming reservations"));
        nodes.addAll(List.of(children));
        return new Node("history_root", "", "", "", total, 1, -1, false, false, Set.of(), nodes);
    }

    private static Node history(int upcoming, Node card) {
        return node("history_root", "", node("toolbar_layout", "Reservations"),
                node("history_swiperefresh", "", new Node("history_list", "", "",
                        "androidx.recyclerview.widget.RecyclerView", 2, 1, -1, false, false, Set.of(),
                        List.of(node("header_label", "Upcoming (" + upcoming + ")"), card))));
    }

    private static Node card(int index, String name, String address, String date) {
        return new Node("upcoming_reso_card", "", "", "", -1, -1, index, false, false, Set.of(CLICK),
                List.of(node("upcoming_reso_title", name), node("upcoming_reso_address", address),
                        node("upcoming_reso_date", date), node("upcoming_reso_party_size", "Party of 3")));
    }

    private static Node scroll(String id, int total, Set<Integer> actions, Node... children) {
        return new Node(id, "", "", "", total, 1, -1, true, false, actions, List.of(children));
    }

    private static Node click(String id, String label) {
        return new Node(id, label, "", "", -1, -1, -1, false, false, Set.of(CLICK), List.of());
    }

    private static Node node(String id, String label, Node... children) {
        return new Node(id, label, "", "", -1, -1, -1, false, false, Set.of(), List.of(children));
    }

    private static Node progress() {
        return new Node("progress", "", "", "android.widget.ProgressBar", -1, -1, -1,
                false, false, Set.of(), List.of());
    }

    private static Node composeNode(String className, String text, boolean clickable, Node... children) {
        return new Node("", text, "", className, -1, -1, -1, className.equals("android.widget.ScrollView"),
                false, clickable ? Set.of(CLICK) : Set.of(), List.of(children));
    }

    private static Node profileTab(String description) {
        return profileTab(description, false);
    }

    private static Node profileTab(String description, boolean selected) {
        String labelId = selected ? "navigation_bar_item_large_label_view" : "navigation_bar_item_small_label_view";
        return new Node("action_profile", "", description, "android.widget.FrameLayout", -1, -1, -1,
                false, selected, selected ? Set.of() : Set.of(CLICK),
                List.of(node("navigation_bar_item_labels_group", "", node(labelId, "Profile"))));
    }

    private static Fixture fixture(Node list, Map<String, Node> additional) {
        var transitions = new java.util.HashMap<>(additional);
        transitions.put("action_profile", PROFILE);
        transitions.put("reservation_headers", list);
        return new Fixture(HOME, transitions);
    }

    private static class Fixture implements Screen {
        private final List<String> trace = new ArrayList<>();
        private final Map<String, Node> transitions;
        private Node page;
        private Set<String> movingPages = Set.of();
        private int samples;

        Fixture(Node first, Map<String, Node> transitions) {
            page = first;
            this.transitions = transitions;
        }

        @Override public Node snapshot() {
            if (!movingPages.contains(page.id())) return page;
            List<Node> children = new ArrayList<>(page.children());
            children.add(node("live_content", Integer.toString(++samples)));
            return new Node(page.id(), page.text(), page.description(), page.className(), page.rows(), page.columns(),
                    page.row(), page.scrollable(), page.selected(), page.actions(), children);
        }

        @Override public void perform(Node node, int action) {
            String transition = switch (action) {
                case FORWARD -> "forward";
                case BACKWARD -> "backward";
                case CLICK -> node.id().equals("upcoming_reso_card")
                        ? node.id() + ":" + node.children().get(1).label() : node.id();
                default -> throw new AssertionError("Unapproved action " + action);
            };
            trace.add(transition);
            page = transitions.get(transition);
            if (page == null) throw new AssertionError("Unexpected transition " + transition);
        }

        @Override public void pause(long millis) {}
    }
}
