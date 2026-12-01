package org.agentos.assistant;

import java.io.IOException;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.json.JSONObject;
import static org.agentos.assistant.DiningOpenTableAvailability.*;

public final class DiningOpenTableAvailabilityTest {
    private static final Target TARGET = new Target("Harbor Kitchen", "102 Water St, New York, NY 10038",
            LocalDate.parse("2030-05-20"), LocalTime.parse("19:15"), 3);

    public static void main(String[] args) throws Exception {
        profilePartySheet();
        Label unsupported = label("rest_profile_closed_message",
                "Harbor Kitchen is not available to reserve on OpenTable. For reservation availability, contact the restaurant.");
        if (checkUnavailable(profile(unsupported), TARGET) != Reason.UNSUPPORTED) throw new AssertionError("unsupported");

        Label full = label("listing_availability_message", "Sorry, reservations are full. Try a different date or time.");
        if (checkUnavailable(profile(full, label("rest_profile_dtp", "3 people, May 20, 2030 at 7:15 PM")),
                TARGET) != Reason.NO_AVAILABILITY) throw new AssertionError("no exact availability");
        var shortDate = profile(full, label("rest_profile_dtp", "3 people, May 20 at 7:15 PM"));
        rejects("OPENTABLE_UNAVAILABILITY_UNVERIFIED", () -> checkUnavailable(shortDate, TARGET));
        if (unavailable(shortDate, TARGET, true) != Reason.NO_AVAILABILITY)
            throw new AssertionError("abbreviated date with native selected-calendar proof");
        rejects("OPENTABLE_UNAVAILABILITY_UNVERIFIED",
                () -> unavailable(profile(full, label("rest_profile_dtp", "3 people, May 21 at 7:15 PM")), TARGET, true));
        rejects("OPENTABLE_UNAVAILABILITY_UNVERIFIED",
                () -> unavailable(profile(full, label("rest_profile_dtp", "3 people, May 20, 2031 at 7:15 PM")),
                        TARGET, true));
        rejects("OPENTABLE_UNAVAILABILITY_UNVERIFIED",
                () -> checkUnavailable(profile(full, label("rest_profile_dtp", "3 people, May 20, 2030 at 7:15 AM")), TARGET));
        rejects("OPENTABLE_UNAVAILABILITY_UNVERIFIED",
                () -> checkUnavailable(profile(full, label("rest_profile_dtp", "13 people, May 20, 2030 at 7:15 PM")), TARGET));
        rejects("OPENTABLE_UNAVAILABILITY_UNVERIFIED",
                () -> checkUnavailable(view(Set.of("rest_profile_root"), false, 0, label("rest_profile_name", TARGET.name()),
                        label("rest_profile_address", "99 Water St, New York, NY 10038"), unsupported), TARGET));

        Set<String> search = Set.of("search_results_fragment", "search_results_empty");
        Label query = label("search_results_term_and_location", TARGET.name() + " in " + TARGET.address());
        Label empty = label("empty_screen_message_title", "No results");
        if (checkUnavailable(view(search, false, 0, query, empty), TARGET) != Reason.VENUE_NOT_FOUND)
            throw new AssertionError("exact venue search");
        rejects("OPENTABLE_UNAVAILABILITY_UNVERIFIED",
                () -> checkUnavailable(view(search, true, 0, query, empty), TARGET));
        rejects("OPENTABLE_UNAVAILABILITY_UNVERIFIED",
                () -> checkUnavailable(view(search, false, 0, query, new Label(empty.id(), empty.text(), 0, true)), TARGET));
        rejects("OPENTABLE_UNAVAILABILITY_UNVERIFIED",
                () -> checkUnavailable(view(search, false, 0,
                        label("search_results_term_and_location", TARGET.name() + " in New York"), empty), TARGET));
        rejects("OPENTABLE_UNAVAILABILITY_UNVERIFIED",
                () -> checkUnavailable(view(search, false, 0, query, label("", "We couldn't load restaurants. Please try again.")), TARGET));
        rejects("OPENTABLE_UNAVAILABILITY_UNVERIFIED",
                () -> checkUnavailable(view(Set.of("search_results_fragment", "search_results_empty", "search_results_applied_filters"),
                        false, 0, query, empty), TARGET));

        Label reservations = label("action_bar_title", "Reservations");
        verifyNoReservation(view(Set.of("history_root"), false, 0, reservations, label("reservation_headers", "Upcoming (0)")), TARGET);
        verifyNoReservation(view(Set.of("history_root"), false, 0, reservations,
                label("title", "No history just yet"), label("message", "Book a table or place an order to see it here.")), TARGET);
        Label oneUpcoming = label("reservation_headers", "Upcoming (1)");
        verifyNoReservation(view(Set.of("history_root"), false, 1, reservations, oneUpcoming,
                new Label("upcoming_reso_title", "Different Restaurant", 1, false),
                new Label("upcoming_reso_status", "Reservation Confirmed", 1, false)), TARGET);
        rejects("OPENTABLE_RESERVATION_STATUS_UNKNOWN",
                () -> verifyNoReservation(view(Set.of("history_root"), false, 0, reservations, oneUpcoming), TARGET));
        rejects("OPENTABLE_RESERVATION_STATUS_UNKNOWN",
                () -> verifyNoReservation(view(Set.of("history_root"), false, 0, reservations,
                        label("reservation_headers", "Past (0)")), TARGET));
        rejects("OPENTABLE_RESERVATION_STATUS_UNKNOWN",
                () -> verifyNoReservation(view(Set.of("history_root"), false, 1, reservations, oneUpcoming,
                        new Label("upcoming_reso_title", "Harbor Kitchen – Downtown", 1, false)), TARGET));
        rejects("OPENTABLE_RESERVATION_STATUS_UNKNOWN",
                () -> verifyNoReservation(view(Set.of("history_root"), false, 1, reservations, oneUpcoming,
                        new Label("upcoming_reso_title", TARGET.name(), 1, false),
                        new Label("upcoming_reso_status", "Pending", 1, false)), TARGET));
        rejects("OPENTABLE_RESERVATION_STATUS_UNKNOWN",
                () -> verifyNoReservation(view(Set.of("history_root"), true, 0, reservations,
                        label("reservation_headers", "Upcoming (0)")), TARGET));

        if (!safeToNavigate(view(Set.of("home_container"), false, 0))
                || !safeToNavigate(view(Set.of("autocomplete_fragment_container"), false, 0,
                        new Label("search_edit", "Harbor Kitchen", 0, true)))
                || !safeToNavigate(profile(full)) || safeToNavigate(view(Set.of("unknown_root"), false, 0))
                || safeToNavigate(view(Set.of("rest_profile_root", "confirmation_continue_btn"), false, 0))
                || safeToNavigate(view(Set.of("rest_profile_root"), false, 0, label("", "Complete reservation"))))
            throw new AssertionError("pre-submit navigation boundary");
        inputClassification();
        receiptNavigation();
        pixelLayout();
        System.out.println("Dining OpenTable availability and reconciliation tests passed");
    }

    private static void profilePartySheet() throws Exception {
        Set<String> ids = Set.of("party_size_radio_group", "party_size_horizontal_scroll_view",
                "party_size_textview", "bottom_sheet_dtp", "bottom_sheet_done");
        View sheet = view(ids, false, 0);
        Bounds surface = new Bounds(0, 546, 720, 1280);
        Control group = new Control("party_size_radio_group", "", new Bounds(0, 650, 720, 735),
                true, false, false, false, false, Set.of("party_size_radio_group"), Set.of());
        Control three = control("", "3", new Bounds(185, 655, 260, 730), Set.of("party_size_radio_group"));
        Control done = control("bottom_sheet_done", "Done", new Bounds(24, 1140, 696, 1220), Set.of());
        InputView picker = new InputView(sheet, surface, List.of(), List.of(group, three, done));
        assertInput(InputClass.NAVIGATION, picker, tap(222, 692));
        assertInput(InputClass.NAVIGATION, picker, tap(360, 1181));
        if (!partyHelpTap(picker, 222, 692) || partyHelpTap(picker, 360, 1181))
            throw new AssertionError("Assisted input must stay inside the verified party-size row");
        InputView missing = new InputView(view(Set.of("rest_profile_root", "party_size_radio_group"),
                false, 0), surface, List.of(), List.of(group, three));
        assertInput(InputClass.UNVERIFIED, missing, tap(222, 692));
        if (partyHelpTap(missing, 222, 692)) throw new AssertionError("An unrecognized sheet cannot borrow input");
        var obstructed = new InputView(sheet, surface, List.of(three.bounds()), List.of(group, three, done));
        assertInput(InputClass.UNVERIFIED, obstructed, tap(222, 692));
        if (partyHelpTap(obstructed, 222, 692)) throw new AssertionError("An obstruction cannot take assisted input");
        var checkout = new HashSet<>(ids);
        checkout.add("confirm_reservation_details");
        var unsafe = new InputView(view(checkout, false, 0), surface, List.of(), List.of(group, three, done));
        assertInput(InputClass.UNVERIFIED, unsafe, tap(222, 692));
        if (partyHelpTap(unsafe, 222, 692)) throw new AssertionError("Checkout cannot borrow assisted input");
    }

    private static void pixelLayout() throws Exception {
        Target unsupportedVenue = new Target("Al Di La Trattoria", "248 5th Ave, Brooklyn, NY 11215",
                TARGET.date(), TARGET.time(), TARGET.people());
        Label name = label("rest_profile_toolbar", "Al di la Trattoria");
        Label address = label("rest_profile_address", "248 5th Ave, Brooklyn, NY, 11215");
        Label unsupported = label("rest_profile_closed_message",
                "Unfortunately, this restaurant is not on the OpenTable reservation network. "
                + "You can give them a call to make a reservation. If you like, we’ll notify you by email if this restaurant joins.");
        Set<String> venuePage = Set.of("rest_profile_root", "rest_profile_toolbar", "rest_profile_address");
        if (checkUnavailable(view(venuePage, false, 0, name, address, unsupported), unsupportedVenue)
                != Reason.UNSUPPORTED) throw new AssertionError("Pixel venue details");
        rejects("OPENTABLE_UNAVAILABILITY_UNVERIFIED",
                () -> checkUnavailable(view(venuePage, false, 0, name, label("tvwi_textview", address.text()),
                        unsupported), unsupportedVenue));

        Set<String> history = Set.of("history_root", "history_list", "cardview");
        Label header = label("header_label", "Upcoming (1)");
        Label other = new Label("upcoming_reso_title", "Allora Fifth Ave", 1, false);
        Label confirmed = new Label("upcoming_reso_status", "Reservation Confirmed", 1, false);
        verifyNoReservation(view(history, false, 1, header, other, confirmed), unsupportedVenue);
        rejects("OPENTABLE_RESERVATION_STATUS_UNKNOWN",
                () -> verifyNoReservation(view(history, false, 1, header, header, other, confirmed), unsupportedVenue));
        rejects("OPENTABLE_RESERVATION_STATUS_UNKNOWN",
                () -> verifyNoReservation(view(history, false, 1, header, other, confirmed), new Target(other.text(),
                        TARGET.address(), TARGET.date(), TARGET.time(), TARGET.people())));

        Set<String> profile = Set.of("main_fragment", "bottom_navigation", "action_profile");
        Bounds surface = new Bounds(0, 0, 720, 1280), row = new Bounds(0, 330, 720, 400);
        Control profileReservations = control("", "Reservations", row, Set.of("main_fragment"));
        View diner = view(profile, false, 0, label("", "Your stats"), label("", "Reservations"));
        InputView actual = new InputView(diner, surface, List.of(), List.of(profileReservations));
        assertInput(InputClass.NAVIGATION, actual, tap(400, 360));
        InputView unknown = new InputView(view(profile, false, 0, label("", "Reservations")), surface,
                List.of(), List.of(profileReservations));
        assertInput(InputClass.UNVERIFIED, unknown, tap(400, 360));
    }

    private static void receiptNavigation() throws Exception {
        Bounds surface = new Bounds(0, 0, 720, 1280);
        Bounds row = new Bounds(100, 200, 620, 260);
        JSONObject hit = tap(400, 230);
        Set<String> history = Set.of("history_root", "upcoming_reso_root");
        Control card = control("upcoming_reso_root", "Harbor Kitchen", row, history);
        Control title = control("upcoming_reso_title", "Harbor Kitchen", row, history);
        Control arbitrary = control("other_card", "Harbor Kitchen", row, history);
        View historyView = view(history, false, 1);
        assertInput(InputClass.NAVIGATION, new InputView(historyView, surface, List.of(), List.of(card)), hit);
        assertInput(InputClass.NAVIGATION, new InputView(historyView, surface, List.of(), List.of(title)), hit);
        assertInput(InputClass.UNVERIFIED, new InputView(historyView, surface, List.of(), List.of(arbitrary)), hit);

        Set<String> receipt = Set.of("reservation_details_container");
        Control manage = control("", "Manage booking", row, receipt);
        Control cancel = control("", "Cancel booking", row, receipt);
        View receiptView = view(receipt, false, 0, label("", "Reservation confirmed"));
        assertInput(InputClass.NAVIGATION, new InputView(receiptView, surface, List.of(), List.of(manage)), hit);
        assertInput(InputClass.UNVERIFIED, new InputView(receiptView, surface, List.of(), List.of(cancel)), hit);
        assertInput(InputClass.UNVERIFIED, new InputView(view(receipt, false, 0), surface, List.of(), List.of(manage)), hit);

        Control modify = control("", "Modify booking", row, Set.of());
        View menu = view(Set.of(), false, 0, label("", "Manage booking"), label("", "Cancel booking"));
        assertInput(InputClass.NAVIGATION, new InputView(menu, surface, List.of(), List.of(modify)), hit);
        assertInput(InputClass.UNVERIFIED, new InputView(menu, surface, List.of(), List.of(cancel)), hit);
        assertInput(InputClass.UNVERIFIED, new InputView(view(Set.of(), false, 0, label("", "Modify booking")),
                surface, List.of(), List.of(modify)), hit);

        Set<String> modifyScope = Set.of("modify_reservation_sub_title", "modify_detail_info", "modify_detail_title");
        View modifyView = view(modifyScope, false, 0);
        Control openDate = control("modify_detail_info_date", "Sunday at 7:15 PM", row, modifyScope);
        Control editParty = control("party_size_count", "3 people", row, modifyScope);
        Control noChanges = control("no_changes_btn", "No changes", new Bounds(100, 300, 620, 350), modifyScope);
        Control disabledContinue = new Control("continue_btn", "Continue", new Bounds(100, 360, 620, 420),
                false, false, false, false, false, modifyScope, Set.of());
        assertInput(InputClass.NAVIGATION,
                new InputView(modifyView, surface, List.of(), List.of(openDate, noChanges, disabledContinue)), hit);
        assertInput(InputClass.UNVERIFIED, new InputView(modifyView, surface, List.of(), List.of(openDate, noChanges)), hit);
        assertInput(InputClass.UNVERIFIED,
                new InputView(modifyView, surface, List.of(), List.of(editParty, noChanges, disabledContinue)), hit);
        Set<String> openCalendar = new HashSet<>(modifyScope);
        openCalendar.add("calendar_picker");
        View calendar = view(openCalendar, false, 0);
        Control dateChoice = control("", "29", row, openCalendar);
        InputView unchanged = new InputView(calendar, surface, List.of(), List.of(dateChoice, noChanges, disabledContinue));
        assertInput(InputClass.UNVERIFIED, unchanged, hit);
        assertInput(InputClass.NAVIGATION, unchanged, tap(400, 320));
        assertInput(InputClass.UNVERIFIED, unchanged, tap(400, 390));
        Control nextMonth = control("", "Next month", row, openCalendar);
        Control scroll = new Control("calendar_picker", "", surface, true, false, false, true, false, openCalendar, Set.of());
        JSONObject swipe = tool("swipe").put("x1", 100).put("y1", 400).put("x2", 100).put("y2", 600);
        for (Set<String> markers : List.of(openCalendar, Set.of("calendar_picker", "modify_detail_info"),
                Set.of("calendar_picker", "no_changes_btn"))) {
            InputView editCalendar = new InputView(view(markers, false, 0), surface, List.of(),
                    List.of(nextMonth, scroll, noChanges, disabledContinue));
            assertInput(InputClass.UNVERIFIED, editCalendar, hit);
            assertInput(InputClass.UNVERIFIED, editCalendar, swipe);
        }
        Set<String> savedCheckout = Set.of("reservation_details_container", "confirmation_container", "confirmation_continue_btn");
        InputView mixed = new InputView(view(savedCheckout, false, 0, label("", "Reservation confirmed")), surface,
                List.of(), List.of(control("confirmation_continue_btn", "Complete reservation", row, savedCheckout)));
        if (hasSubmitControl(mixed)) throw new AssertionError("confirmed receipt armed checkout");
        assertInput(InputClass.UNVERIFIED, mixed, hit);
    }

    private static void inputClassification() throws Exception {
        Bounds surface = new Bounds(0, 0, 720, 1280);
        Bounds controlBounds = new Bounds(100, 200, 620, 260);
        Set<String> searchScope = Set.of("search_results_fragment");
        Control search = control("search_edit", "Search", controlBounds, searchScope);
        Control edit = new Control(search.id(), search.label(), search.bounds(), true, true,
                true, false, true, searchScope, Set.of());
        Control unknown = control("unknown_action", "Continue", controlBounds, searchScope);
        Control cardParent = new Control("", "Harbor Kitchen", controlBounds, true, true, true,
                false, false, searchScope, Set.of("search_cell_restaurant_name"));
        View searchView = view(searchScope, false, 0);
        InputView known = new InputView(searchView, surface, List.of(), List.of(edit));
        JSONObject hit = tap(400, 230);
        assertInput(InputClass.NAVIGATION, known, hit);
        assertInput(InputClass.NAVIGATION, known, tool("type_text"));
        assertInput(InputClass.UNVERIFIED, known, tool("type_text").put("text", "ignored"));
        assertInput(InputClass.UNVERIFIED, known, tap(400, 260));
        assertInput(InputClass.UNVERIFIED, known, tool("tap").put("x", "400").put("y", 230));
        assertInput(InputClass.UNVERIFIED, new InputView(searchView, surface, List.of(), List.of(unknown)), hit);
        assertInput(InputClass.UNVERIFIED, new InputView(searchView, surface, List.of(), List.of(search)), tool("type_text"));
        assertInput(InputClass.NAVIGATION, new InputView(searchView, surface, List.of(), List.of(cardParent)), hit);
        assertInput(InputClass.UNVERIFIED, new InputView(searchView, surface, List.of(), List.of(edit, unknown)), hit);
        assertInput(InputClass.UNVERIFIED, new InputView(searchView, surface, List.of(controlBounds), List.of(edit)), hit);

        Set<String> history = Set.of("history_root");
        View reservations = view(history, false, 0);
        Control reservationsTab = control("", "Reservations", controlBounds, history);
        Control scroll = new Control("history_root", "", surface, true, false,
                false, true, false, history, Set.of());
        InputView historyInput = new InputView(reservations, surface, List.of(), List.of(reservationsTab, scroll));
        assertInput(InputClass.NAVIGATION, historyInput, hit);
        JSONObject swipe = tool("swipe").put("x1", 100).put("y1", 400).put("x2", 100).put("y2", 600);
        assertInput(InputClass.NAVIGATION, historyInput, swipe);
        assertInput(InputClass.UNVERIFIED, historyInput, tool("touch").put("phase", "UP").put("x", 100).put("y", 200));
        assertInput(InputClass.UNVERIFIED, historyInput, tool("swipe").put("x1", 100).put("y1", 400).put("x2", 100).put("y2", 405));
        assertInput(InputClass.UNVERIFIED, new InputView(reservations, surface, List.of(), List.of(reservationsTab)), swipe);
        assertInput(InputClass.UNVERIFIED, new InputView(reservations, surface, List.of(new Bounds(50, 490, 300, 510)),
                List.of(reservationsTab, scroll)), swipe);

        Set<String> checkoutScope = Set.of("confirmation_container", "confirmation_continue_btn");
        View checkout = view(checkoutScope, false, 0);
        Control submit = control("confirmation_continue_btn", "Complete reservation", controlBounds, checkoutScope);
        InputView ready = new InputView(checkout, surface, List.of(), List.of(submit));
        if (!hasSubmitControl(ready)) throw new AssertionError("unique exact checkout control is armable");
        assertInput(InputClass.SUBMIT, ready, hit);
        assertInput(InputClass.UNVERIFIED, ready, tap(50, 230));
        assertInput(InputClass.UNVERIFIED, ready, swipe);
        assertInput(InputClass.UNVERIFIED, ready, tool("touch").put("phase", "DOWN").put("x", 400).put("y", 230));
        Control disabled = new Control(submit.id(), submit.label(), submit.bounds(), false, true,
                true, false, false, checkoutScope, Set.of());
        Control noClick = new Control(submit.id(), submit.label(), submit.bounds(), true, true,
                false, false, false, checkoutScope, Set.of());
        Control generic = control(submit.id(), "Continue", controlBounds, checkoutScope);
        Control wrongId = control("confirmation_gpay_btn", submit.label(), controlBounds, checkoutScope);
        Control unrelated = control(submit.id(), submit.label(), controlBounds, searchScope);
        List<InputView> unverified = List.of(
                new InputView(checkout, surface, List.of(controlBounds), List.of(submit)),
                new InputView(checkout, surface, List.of(), List.of(disabled)),
                new InputView(checkout, surface, List.of(), List.of(noClick)),
                new InputView(checkout, surface, List.of(), List.of(generic)),
                new InputView(checkout, surface, List.of(), List.of(wrongId)),
                new InputView(checkout, surface, List.of(), List.of(unrelated)),
                new InputView(checkout, surface, List.of(), List.of(submit, disabled)),
                new InputView(view(checkoutScope, true, 0), surface, List.of(), List.of(submit)),
                new InputView(view(checkoutScope, false, 0, label("confirmation_gpay_btn", "Google Pay")),
                        surface, List.of(), List.of(submit)),
                new InputView(view(checkoutScope, false, 0, label("payment", "Book with commitment to pay")),
                        surface, List.of(), List.of(submit)));
        for (InputView unsafe : unverified) {
            if (hasSubmitControl(unsafe)) throw new AssertionError("unverified checkout was armable");
            assertInput(InputClass.UNVERIFIED, unsafe, hit);
        }
    }

    private static Control control(String id, String label, Bounds bounds, Set<String> scope) {
        return new Control(id, label, bounds, true, true, true, false, false, scope, Set.of());
    }

    private static JSONObject tool(String tool) throws Exception { return new JSONObject().put("tool", tool); }

    private static JSONObject tap(int x, int y) throws Exception { return tool("tap").put("x", x).put("y", y); }

    private static void assertInput(InputClass expected, InputView input, JSONObject request) {
        var actual = classifyInput(input, request);
        if (expected != actual) throw new AssertionError(expected + " != " + actual + " for " + request);
    }

    private static Reason checkUnavailable(View view, Target target) throws IOException {
        return unavailable(view, target, false);
    }

    private static View profile(Label... labels) {
        List<Label> profile = new ArrayList<>(List.of(labels));
        profile.add(label("rest_profile_name", TARGET.name()));
        profile.add(label("rest_profile_address", "102 Water Street, New York, NY 10038"));
        return view(Set.of("rest_profile_root"), false, 0, profile.toArray(Label[]::new));
    }

    private static Label label(String id, String text) {
        return new Label(id, text, 0, false);
    }

    private static View view(Set<String> ids, boolean loading, int cards, Label... labels) {
        Set<String> all = new HashSet<>(ids);
        for (Label label : labels) all.add(label.id());
        return new View(List.of(labels), Set.copyOf(all), loading, cards);
    }

    interface Read { void run() throws Exception; }

    private static void rejects(String code, Read read) throws Exception {
        try {
            read.run();
        } catch (IOException refused) {
            if (code.equals(refused.getMessage())) return;
            throw refused;
        }
        throw new AssertionError("Expected " + code);
    }
}
