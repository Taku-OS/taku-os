package org.agentos.assistant;

import java.io.IOException;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import org.json.JSONObject;

/** Accepts only a positive OpenTable terminal state scoped to the frozen booking. */
final class DiningOpenTableAvailability {
    enum Reason { VENUE_NOT_FOUND, UNSUPPORTED, NO_AVAILABILITY }

    record Label(String id, String text, int upcomingCard, boolean editable) {}
    record View(List<Label> labels, Set<String> ids, boolean loading, int upcomingCards) {}
    record Target(String name, String address, LocalDate date, LocalTime time, int people) {}
    enum InputClass {
        NAVIGATION("navigation"), SUBMIT("submit"), UNVERIFIED("unverified");
        private final String wireValue;
        InputClass(String wireValue) { this.wireValue = wireValue; }
        String wireValue() { return wireValue; }
    }
    record Bounds(int left, int top, int right, int bottom) {
        boolean contains(int x, int y) { return x >= left && x < right && y >= top && y < bottom; }
        boolean intersects(Bounds other) {
            return left < other.right && other.left < right && top < other.bottom && other.top < bottom;
        }
    }
    record Control(String id, String label, Bounds bounds, boolean enabled, boolean clickable,
            boolean supportsClick, boolean scrollable, boolean focusedEditor, Set<String> scopes, Set<String> childIds) {}
    record InputView(View view, Bounds surface, List<Bounds> obstructions, List<Control> controls) {
        boolean visibleAt(int x, int y) {
            return surface.contains(x, y) && obstructions.stream().noneMatch(bounds -> bounds.contains(x, y));
        }
    }

    private static final Set<String> FAILURE_LABELS = Set.of(
            "sorry, reservations are full. try a different date or time.",
            "we're sorry, reservations are full. please try a different date or time",
            "no tables available.",
            "not available at this time",
            "not available on this day");
    private static final Set<String> UNSUPPORTED_LABELS = Set.of(
            "unfortunately, this restaurant is not on the opentable reservation network. "
                    + "you can give them a call to make a reservation. if you like, we’ll notify you by email if this restaurant joins.",
            "unfortunately, this restaurant is not on the opentable booking network. "
                    + "you can give them a call to make a booking. if you like, we’ll notify you by email if this restaurant joins.",
            "unfortunately, this restaurant is not on the opentable reservation network. "
                    + "to see if they take reservations and have availability, please contact the restaurant directly or visit their website for more information.");
    private static final Pattern DISPLAYED_YEAR = Pattern.compile("(?<![0-9])[0-9]{4}(?![0-9])");
    private static final Pattern UPCOMING = Pattern.compile("(?i)^Upcoming \\(([0-9]{1,3})\\)$");
    private static final Set<String> NAME_IDS = Set.of("rest_profile_name", "rest_profile_title",
            "restaurant_name", "rest_profile_toolbar");
    private static final Set<String> ADDRESS_IDS = Set.of("rest_profile_address", "rest_address_title", "dining_mode_location_address");
    private static final Set<String> STATUS_IDS = Set.of("listing_availability_message", "no_times_message",
            "timeslot_empty", "rest_profile_closed_message", "reservation_disclaimer");
    private static final Set<String> HISTORY_IDS = Set.of("history_root", "history_fragment");
    private static final Set<String> HEADER_IDS = Set.of("header_label", "reservation_headers");
    private static final String RECEIPT_ROOT = "reservation_details_container";
    private static final Set<String> UPCOMING_CARD_IDS = Set.of("upcoming_reso_root", "upcoming_reso_card");
    private static final Set<String> MODIFY_IDS = Set.of("modify_reservation_sub_title", "modify_detail_info", "modify_detail_title");
    private static final Set<String> ORIGINAL_DATE_CONTROLS = Set.of("modify_detail_info_date", "bottom_sheet_date",
            "dtp_button", "date_picker");
    private static final Set<String> RECEIPT_BACK_LABELS = Set.of("navigate up", "back");
    private static final Set<String> MANAGE_LABELS = Set.of("manage booking", "管理预订");
    private static final Set<String> MODIFY_LABELS = Set.of("modify booking", "修改预订");
    private static final Set<String> CONFIRMED_LABELS = Set.of("reservation confirmed", "预订已确认");
    private static final Set<String> CANCEL_LABELS = Set.of("cancel booking", "cancel reservation", "取消预订");
    private static final Set<String> SELECTION_IDS = Set.of("rest_profile_dtp", "dtp_button",
            "bottom_sheet_date", "bottom_sheet_time", "bottom_sheet_party_size");
    static final String PARTY_RADIOS = "party_size_radio_group";
    private static final String PARTY_RADIOS_SCROLL = "party_size_horizontal_scroll_view";
    private static final String SHEET_DATE_TIME = "bottom_sheet_dtp";
    private static final String SHEET_DONE = "bottom_sheet_done";
    private static final Set<String> PROFILE_DTP_SHEET = Set.of(PARTY_RADIOS, PARTY_RADIOS_SCROLL,
            "party_size_textview", SHEET_DATE_TIME, SHEET_DONE);
    private static final Set<String> CHECKOUT_IDS = Set.of("confirm_reservation_details", "confirm_reservation_scroll_view",
            "confirmation_container", "confirmation_fragment", "confirmation_continue_btn", "confirmation_gpay_btn",
            "confirmation_payment_details", "checkout_app_bar", "reservation_details_container");
    private static final Set<String> CHECKOUT_BODY_IDS = Set.of("confirm_reservation_details", "confirm_reservation_scroll_view",
            "confirmation_container", "confirmation_fragment", "reservation_details_container");
    private static final Set<String> FINAL_CONFIRM_LABELS = Set.of("confirm reservation", "complete reservation",
            "confirm booking", "complete booking");
    private static final Set<String> SAFE_INPUT_SCOPES = Set.of("rest_profile_root", "search_results_fragment",
            "search_fragment_container", "combined_search_list_fragment", "combined_search_header",
            "profile_fragment_container", "home_container", "home_feed_recycler",
            "history_fragment", "history_root", "autocomplete_container", "autocomplete_fragment_container",
            "full_availability_party_size_scroll_view", "calendar_picker", "calendar_view", "date_picker");
    private static final Set<String> UNSAFE_LABELS = Set.of("confirming reservation…", "confirm reservation",
            "complete reservation", "confirm booking", "complete booking", "book with commitment to pay", "reservation confirmed",
            "sign in to book", "sign in to reserve", "something went wrong", "we couldn't load restaurants. please try again.",
            "this restaurant is permanently closed.", "this table is no longer available. please try a different time.");
    private static final Set<String> NAV_TAP_IDS = Set.of("search_edit", "search_cell_restaurant_name",
            "search_results_term_and_location", "rest_profile_dtp", "dtp_button", "bottom_sheet_date",
            "bottom_sheet_time", "bottom_sheet_party_size", "reservation_headers", "header_label");
    private static final Set<String> COMBINED_SEARCH_SCOPES = Set.of("combined_search_header",
            "combined_search_list_fragment", "search_results_fragment");
    private static final Set<String> COMBINED_SEARCH_CONTROLS = Set.of("search_results_header_text", "search_results_dtp_pill");
    private static final Set<String> AUTOCOMPLETE_SCOPES = Set.of("autocomplete_container", "autocomplete_fragment_container");
    private static final Set<String> AUTOCOMPLETE_CONTROLS = Set.of("search", "autocomplete_search", "autocomplete_item");
    private static final Set<String> NAV_TAP_LABELS = Set.of("search", "search restaurants", "profile", "account",
            "reservations", "my reservations", "view reservations", "navigate up", "back", "close", "done", "apply",
            "find a table", "see all times");
    private static final Set<String> CALENDAR_SCOPES = Set.of("calendar_picker", "calendar_view", "date_picker");
    private static final Pattern SLOT_TIME = Pattern.compile("(?i)(?:[01]?[0-9]|2[0-3]):[0-5][0-9](?: ?[ap]m)?");

    private DiningOpenTableAvailability() {}

    static Reason unavailable(View view, Target target, boolean selectedDateVerified) throws IOException {
        if (view.loading() || !disjoint(view.ids(), CHECKOUT_IDS)
                || any(view, label -> UNSAFE_LABELS.contains(normalize(label.text())))) throw unverified();
        if (searchEmpty(view, target)) return Reason.VENUE_NOT_FOUND;
        if (!view.ids().contains("rest_profile_root")
                || !any(view, label -> NAME_IDS.contains(label.id())
                        && matchesRestaurantName(target.name(), label.text()))
                || !any(view, label -> ADDRESS_IDS.contains(label.id()) && addressMatches(target.address(), label.text()))) {
            throw unverified();
        }
        if (any(view, label -> !label.editable()
                && unsupported(label.text(), target.name()))) return Reason.UNSUPPORTED;
        if (!any(view, label -> !label.editable() && STATUS_IDS.contains(label.id())
                && FAILURE_LABELS.contains(normalize(label.text())))
                || !selectionMatches(view, target, selectedDateVerified)) throw unverified();
        return Reason.NO_AVAILABILITY;
    }

    private static boolean searchEmpty(View view, Target target) {
        if (!view.ids().contains("search_results_fragment") || !view.ids().contains("search_results_empty")
                || view.ids().contains("search_cell_restaurant_name")
                || view.ids().contains("search_results_applied_filters")) return false;
        String name = normalize(target.name()), address = normalize(target.address());
        // The native results header must retain the whole search target. City-only or filtered
        // results do not exclude an exact branch.
        return any(view, label -> !label.editable() && "search_results_term_and_location".equals(label.id())
                        && Set.of(name + ", " + address, name + " in " + address, name + " · " + address)
                                .contains(normalize(label.text())))
                && any(view, label -> !label.editable()
                        && Set.of("empty_screen_message_title", "search_results_empty").contains(label.id())
                        && "no results".equals(normalize(label.text())));
    }

    private static boolean selectionMatches(View view, Target target, boolean selectedDateVerified) {
        if (target.time().getSecond() != 0 || target.time().getNano() != 0) return false;
        String selection = view.labels().stream().filter(label -> !label.editable() && SELECTION_IDS.contains(label.id()))
                .map(Label::text).map(DiningOpenTableAvailability::normalize).reduce("", (a, b) -> a + " | " + b);
        List<String> dates = List.of(
                normalize(target.date().toString()),
                normalize(DateTimeFormatter.ofLocalizedDate(FormatStyle.LONG).withLocale(Locale.US).format(target.date())),
                normalize(DateTimeFormatter.ofPattern("MMM d, uuuu", Locale.US).format(target.date())),
                normalize(DateTimeFormatter.ofPattern("uuuu年M月d日", Locale.ROOT).format(target.date())));
        Set<String> times = Set.of(
                normalize(DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT).format(target.time())),
                normalize(DateTimeFormatter.ofPattern("h:mm a", Locale.US).format(target.time())));
        boolean dateMatches = dates.stream().anyMatch(date -> containsField(selection, date));
        if (!dateMatches && selectedDateVerified && !DISPLAYED_YEAR.matcher(selection).find()) {
            // The native date picker supplied the year. The results screen must still show this
            // same calendar day, plus the selected time and party.
            dateMatches = List.of("MMM d", "MMMM d", "EEE, MMM d", "EEE MMM d").stream()
                    .map(format -> DateTimeFormatter.ofPattern(format, Locale.US).format(target.date()))
                    .map(DiningOpenTableAvailability::normalize).anyMatch(date -> containsField(selection, date));
            if (!dateMatches) {
                dateMatches = List.of("M月d日", "M月d日EEEE", "M月d日E").stream()
                        .map(format -> DateTimeFormatter.ofPattern(format, Locale.SIMPLIFIED_CHINESE).format(target.date()))
                        .anyMatch(date -> containsField(selection, date));
            }
        }
        return dateMatches && times.stream().anyMatch(time -> containsField(selection, time))
                && (containsField(selection, target.people() + " people")
                    || containsField(selection, target.people() + (target.people() == 1 ? " guest" : " guests"))
                    || containsField(selection, target.people() + "位"));
    }

    /**
     * A visible counted Upcoming group proves completeness only if every native card is present.
     * A matching or ambiguous card requires receipt inspection or user review.
     */
    static void verifyNoReservation(View view, Target target) throws IOException {
        if (view.loading() || any(view, label -> label.editable() || unsafe(label)))
            throw unreconciled();
        if (view.upcomingCards() == 0
                && any(view, label -> Set.of("0 reservations", "0 个预约", "0个预约").contains(normalize(label.text())))
                && (!disjoint(view.ids(), Set.of("profile_fragment_container", "action_profile", "main_fragment"))
                        || any(view, label -> "profile".equals(normalize(label.text()))))) return;
        if (disjoint(view.ids(), HISTORY_IDS)) throw unreconciled();
        boolean nativeHistoryList = view.ids().containsAll(Set.of("history_root", "history_list"));
        if (!nativeHistoryList && !any(view, label -> label.upcomingCard() == 0
                && "reservations".equals(normalize(label.text())))) throw unreconciled();
        List<Integer> counts = view.labels().stream()
                .filter(label -> label.upcomingCard() == 0 && HEADER_IDS.contains(label.id())
                        && (!nativeHistoryList || "header_label".equals(label.id())))
                .map(Label::text).map(UPCOMING::matcher).filter(java.util.regex.Matcher::matches)
                .map(match -> Integer.parseInt(match.group(1))).toList();
        if (counts.isEmpty() && view.upcomingCards() == 0
                && any(view, label -> "title".equals(label.id()) && "no history just yet".equals(normalize(label.text())))
                && any(view, label -> "message".equals(label.id())
                        && "book a table or place an order to see it here.".equals(normalize(label.text())))) return;
        if (counts.size() != 1 || counts.get(0) != view.upcomingCards()) throw unreconciled();
        for (int index = 1; index <= view.upcomingCards(); index++) {
            final int card = index;
            List<String> names = view.labels().stream()
                    .filter(label -> label.upcomingCard() == card && "upcoming_reso_title".equals(label.id()))
                    .map(Label::text).distinct().toList();
            if (names.size() != 1 || names.get(0).isBlank()) throw unreconciled();
            if (DiningRestaurantIdentity.sameName(target.name(), names.get(0))
                    || DiningRestaurantIdentity.branchExtension(target.name(), names.get(0))
                    || DiningRestaurantIdentity.branchExtension(names.get(0), target.name())) throw unreconciled();
        }
    }

    static boolean safeToNavigate(View view) {
        return !view.loading() && (!disjoint(view.ids(), SAFE_INPUT_SCOPES) || dinerProfile(view)
                || profileDateTimePartySheet(view))
                && disjoint(view.ids(), CHECKOUT_IDS)
                && !modifyPage(view)
                && !any(view, DiningOpenTableAvailability::unsafe);
    }

    static boolean hasSubmitControl(InputView input) {
        Control control = submitControl(input);
        return control != null && input.obstructions().stream().noneMatch(control.bounds()::intersects)
                && input.controls().stream().noneMatch(other -> other != control && other.clickable()
                        && control.bounds().intersects(other.bounds()));
    }

    static InputClass classifyInput(InputView input, JSONObject request) {
        if (request == null || input.view().loading()) return InputClass.UNVERIFIED;
        String tool = request.optString("tool");
        boolean navigation = safeToNavigate(input.view());
        return switch (tool) {
            case "tap" -> tap(input, request, navigation);
            case "type_text" -> navigation && request.length() == 1 && searchEditor(input)
                    ? InputClass.NAVIGATION : InputClass.UNVERIFIED;
            case "swipe" -> navigation && swipe(input, request) ? InputClass.NAVIGATION : InputClass.UNVERIFIED;
            default -> InputClass.UNVERIFIED;
        };
    }

    private static InputClass tap(InputView input, JSONObject request, boolean navigation) {
        if (request.length() != 3 || !(request.opt("x") instanceof Integer x) || !(request.opt("y") instanceof Integer y)
                || !input.visibleAt(x, y)) return InputClass.UNVERIFIED;
        List<Control> targets = input.controls().stream()
                .filter(control -> control.clickable() && control.bounds().contains(x, y)).toList();
        boolean singleTarget = targets.size() == 1;
        // The combined results map fills the screen behind the search header and navigation.
        // Ignore its overlapping controls only for a separately verified navigation hit.
        if (!singleTarget && navigation) {
            targets = targets.stream().filter(control -> !control.scopes().contains("combined_map")).toList();
        }
        if (targets.size() != 1 || !targets.get(0).enabled() || !targets.get(0).supportsClick())
            return InputClass.UNVERIFIED;
        Control target = targets.get(0);
        if (singleTarget && target.equals(submitControl(input))) return InputClass.SUBMIT;
        return receiptNavigation(input, target) || navigation && navigationControl(input.view(), target)
                ? InputClass.NAVIGATION : InputClass.UNVERIFIED;
    }

    /** The existing receipt flow can open details and read the original date without editing. */
    private static boolean receiptNavigation(InputView input, Control control) {
        View view = input.view();
        String label = normalize(control.label());
        if (view.ids().stream().anyMatch(id -> CHECKOUT_IDS.contains(id) && !RECEIPT_ROOT.equals(id))) return false;
        if (view.ids().containsAll(MODIFY_IDS)) {
            if (!uniqueControlEnabled(input, "continue_btn", false) || !uniqueControlEnabled(input, "no_changes_btn", true))
                return false;
            if ("no_changes_btn".equals(control.id()) || RECEIPT_BACK_LABELS.contains(label)) return true;
            // Once the calendar is open, the only allowed input exits without changes.
            return !view.ids().contains("calendar_picker") && !view.ids().contains("calendar_view")
                    && (ORIGINAL_DATE_CONTROLS.contains(control.id())
                        || !disjoint(control.childIds(), ORIGINAL_DATE_CONTROLS)
                        || Set.of("date", "choose date", "日期", "选择日期").contains(label));
        }
        boolean confirmed = confirmedReceipt(view);
        if (confirmed && control.scopes().contains(RECEIPT_ROOT)
                && (MANAGE_LABELS.contains(label) || MODIFY_LABELS.contains(label))) return true;
        boolean manageMenu = any(view, value -> !value.editable() && MANAGE_LABELS.contains(normalize(value.text())))
                && any(view, value -> !value.editable() && CANCEL_LABELS.contains(normalize(value.text())));
        if (manageMenu && MODIFY_LABELS.contains(label)) return true;
        if ((confirmed || manageMenu) && RECEIPT_BACK_LABELS.contains(label)) return true;
        return safeToNavigate(view) && !disjoint(control.scopes(), HISTORY_IDS)
                && (UPCOMING_CARD_IDS.contains(control.id())
                    || control.id().equals("upcoming_reso_title") && !disjoint(control.scopes(), UPCOMING_CARD_IDS)
                    || control.childIds().contains("upcoming_reso_title"));
    }

    private static boolean uniqueControlEnabled(InputView input, String id, boolean enabled) {
        List<Control> controls = input.controls().stream().filter(control -> id.equals(control.id())).toList();
        return controls.size() == 1 && controls.get(0).enabled() == enabled;
    }

    private static boolean confirmedReceipt(View view) {
        return view.ids().contains(RECEIPT_ROOT)
                && any(view, label -> !label.editable() && CONFIRMED_LABELS.contains(normalize(label.text())));
    }

    private static boolean modifyPage(View view) {
        return !disjoint(view.ids(), MODIFY_IDS) || view.ids().contains("no_changes_btn");
    }

    private static Control submitControl(InputView input) {
        View view = input.view();
        if (view.loading() || confirmedReceipt(view) || modifyPage(view) || disjoint(view.ids(), CHECKOUT_BODY_IDS)
                || view.ids().contains("confirmation_gpay_btn")
                || any(view, label -> "book with commitment to pay".equals(normalize(label.text())))) return null;
        List<Control> candidates = input.controls().stream()
                .filter(control -> "confirmation_continue_btn".equals(control.id())).toList();
        if (candidates.size() != 1) return null;
        Control candidate = candidates.get(0);
        if (!candidate.enabled() || !candidate.clickable() || !candidate.supportsClick()
                || disjoint(candidate.scopes(), CHECKOUT_BODY_IDS)
                || !FINAL_CONFIRM_LABELS.contains(normalize(candidate.label()))) return null;
        return candidate;
    }

    private static boolean dinerProfile(View view) {
        return view.ids().containsAll(Set.of("main_fragment", "bottom_navigation", "action_profile"))
                && any(view, label -> !label.editable() && "your stats".equals(normalize(label.text())))
                && any(view, label -> !label.editable() && "reservations".equals(normalize(label.text())));
    }

    private static boolean navigationControl(View view, Control control) {
        String label = normalize(control.label());
        if (UNSAFE_LABELS.contains(label) || FINAL_CONFIRM_LABELS.contains(label)
                || !disjoint(control.scopes(), CHECKOUT_IDS)) return false;
        if (control.id().isEmpty() && "reservations".equals(label) && control.scopes().contains("main_fragment"))
            return dinerProfile(view);
        if (profileDateTimePartySheet(view)) {
            if (control.scopes().contains(PARTY_RADIOS)) return label.matches("[1-9][0-9]?");
            if (SHEET_DONE.equals(control.id())) return label.equals("done") || label.equals("完成");
        }
        if (NAV_TAP_IDS.contains(control.id()) || !disjoint(control.childIds(), NAV_TAP_IDS)
                || NAV_TAP_LABELS.contains(label)) return true;
        if (!disjoint(control.scopes(), COMBINED_SEARCH_SCOPES) && hasRole(control, COMBINED_SEARCH_CONTROLS)
                || !disjoint(control.scopes(), AUTOCOMPLETE_SCOPES) && hasRole(control, AUTOCOMPLETE_CONTROLS)
                || "action_profile".equals(control.id()) && "profile, new notification".equals(label)) return true;
        if (!disjoint(control.scopes(), CALENDAR_SCOPES)) return label.matches("[1-9]|[12][0-9]|3[01]")
                || label.equals("previous month") || label.equals("next month");
        return control.scopes().contains("rest_profile_root") && SLOT_TIME.matcher(label).matches()
                || control.scopes().contains("full_availability_party_size_scroll_view")
                        && label.matches("[1-9][0-9]?( people| guests?)?");
    }

    private static boolean searchEditor(InputView input) {
        List<Control> editors = input.controls().stream().filter(Control::focusedEditor).toList();
        if (editors.size() != 1 || !editors.get(0).enabled()) return false;
        Control editor = editors.get(0);
        return "search_edit".equals(editor.id())
                || "search".equals(editor.id()) && !disjoint(editor.scopes(), AUTOCOMPLETE_SCOPES);
    }

    private static boolean hasRole(Control control, Set<String> ids) {
        return ids.contains(control.id()) || !disjoint(control.childIds(), ids);
    }

    private static boolean profileDateTimePartySheet(View view) {
        return view.ids().containsAll(PROFILE_DTP_SHEET);
    }

    static boolean partyHelpReady(InputView input) {
        return safeToNavigate(input.view()) && profileDateTimePartySheet(input.view());
    }

    /** The human input lease covers just the visible radio row, never other screen controls. */
    static boolean partyHelpTap(InputView input, int x, int y) {
        return partyHelpReady(input) && input.visibleAt(x, y)
                && input.controls().stream().filter(control -> PARTY_RADIOS.equals(control.id())
                    && control.enabled() && control.bounds().contains(x, y)).count() == 1
                && input.controls().stream().filter(control -> control.clickable() && control.bounds().contains(x, y))
                    .allMatch(control -> control.scopes().contains(PARTY_RADIOS));
    }

    private static boolean swipe(InputView input, JSONObject request) {
        if (request.length() != 5
                || !(request.opt("x1") instanceof Integer x1) || !(request.opt("y1") instanceof Integer y1)
                || !(request.opt("x2") instanceof Integer x2) || !(request.opt("y2") instanceof Integer y2)
                || !input.visibleAt(x1, y1) || !input.visibleAt(x2, y2)
                || Math.max(Math.abs(x2 - x1), Math.abs(y2 - y1)) < 32) return false;
        Bounds path = new Bounds(Math.min(x1, x2), Math.min(y1, y2), Math.max(x1, x2) + 1, Math.max(y1, y2) + 1);
        return input.obstructions().stream().noneMatch(path::intersects)
                && input.controls().stream().anyMatch(control -> control.enabled() && control.scrollable()
                        && (!disjoint(control.scopes(), SAFE_INPUT_SCOPES)
                            || profileDateTimePartySheet(input.view()) && (control.scopes().contains(SHEET_DATE_TIME)
                                || control.scopes().contains(PARTY_RADIOS_SCROLL)))
                        && control.bounds().contains(x1, y1) && control.bounds().contains(x2, y2));
    }

    private static boolean unsafe(Label label) {
        return !"upcoming_reso_status".equals(label.id()) && UNSAFE_LABELS.contains(normalize(label.text()));
    }

    private static boolean matchesRestaurantName(String expected, String observed) {
        if (DiningRestaurantIdentity.sameName(expected, observed)
                || DiningRestaurantIdentity.branchExtension(expected, observed)
                || DiningRestaurantIdentity.branchExtension(observed, expected)) return true;
        String left = normalize(expected), right = normalize(observed);
        if (left.isEmpty() || right.isEmpty()) return false;
        String shorter = left.length() <= right.length() ? left : right;
        String longer = left.length() <= right.length() ? right : left;
        return shorter.length() >= 4
                && longer.startsWith(shorter)
                && longer.length() > shorter.length()
                && !Character.isLetterOrDigit(longer.charAt(shorter.length()));
    }

    private static boolean unsupported(String value, String name) {
        String text = normalize(value), restaurant = normalize(name);
        return UNSUPPORTED_LABELS.contains(text)
                || text.contains("not on the opentable reservation network")
                || text.contains("not on the opentable booking network")
                || text.contains("not available to reserve on opentable")
                || text.contains("not available to book on opentable")
                || text.contains("不在 opentable 订位网络")
                || text.contains("不在opentable订位网络")
                || text.equals(restaurant + " is not available to reserve on opentable. for reservation availability, contact the restaurant.")
                || text.equals(restaurant + " is not available to book on opentable. for booking availability, contact the restaurant.");
    }

    private static boolean addressMatches(String expected, String observed) {
        try {
            DiningPollReceiptTarget.verifyAddress(expected, observed);
            return true;
        } catch (IOException mismatch) {
            return false;
        }
    }

    private static String normalize(String text) {
        return text.replace('\u00a0', ' ').replace('\u202f', ' ').replaceAll("\\s+", " ").strip().toLowerCase(Locale.ROOT);
    }

    private static boolean containsField(String text, String value) {
        return Pattern.compile("(?<![\\p{L}\\p{N}:])" + Pattern.quote(value) + "(?![\\p{L}\\p{N}:])").matcher(text).find();
    }

    private static boolean any(View view, Predicate<Label> predicate) {
        return view.labels().stream().anyMatch(predicate);
    }

    private static boolean disjoint(Set<String> first, Set<String> second) {
        return java.util.Collections.disjoint(first, second);
    }

    private static IOException unverified() { return new IOException("OPENTABLE_UNAVAILABILITY_UNVERIFIED"); }
    private static IOException unreconciled() { return new IOException("OPENTABLE_RESERVATION_STATUS_UNKNOWN"); }
}
