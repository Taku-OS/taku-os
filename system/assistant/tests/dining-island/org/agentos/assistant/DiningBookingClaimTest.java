package org.agentos.assistant;

import static org.agentos.assistant.DiningPollBookingFlow.*;
import static org.agentos.assistant.DiningPollIslandTest.*;

import org.json.JSONObject;

import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Set;

public final class DiningBookingClaimTest {
    private static final Instant NOW = Instant.parse("2026-11-20T17:00:00Z");
    private static final ZonedDateTime MEAL =
            ZonedDateTime.parse("2026-11-29T19:15-05:00[America/New_York]");
    private static final String OLD_NAME = "Harbor Café — Union Square",
            NEW_NAME = "harbor café - union square";
    private static final String OLD_ADDRESS = "1 Main Street, New York, NY",
            NEW_ADDRESS = "1 Main St, New York, NY";

    public static void main(String[] args) throws Exception {
        State first = working("poll-a", OLD_NAME, MEAL, 3),
                second = working("poll-b", NEW_NAME, MEAL, 3);
        JSONObject one = watch("watch-a", first, OLD_ADDRESS, 0),
                two = watch("watch-b", second, NEW_ADDRESS, 0);
        JSONObject ledger = new JSONObject().put("watch-a", one).put("watch-b", two);
        JSONObject attempt = new JSONObject().put("userId", 0).put("outcome", "unknown");
        DiningBookingClaim.reserve(ledger, "watch-a", first.booking(), attempt, 0);
        check(!two.has("openTableSubmission"), "claim changes only the owning watch");
        JSONObject recovered = new JSONObject(ledger.toString());
        rejects(
                "BOOKING_SUBMISSION_UNAVAILABLE",
                () ->
                        DiningBookingClaim.reserve(
                                recovered, "watch-a", first.booking(), attempt, 0));
        rejects(
                "BOOKING_EQUIVALENT_OUTCOME_UNKNOWN",
                () ->
                        DiningBookingClaim.reserve(
                                recovered, "watch-b", second.booking(), attempt, 0));

        String oldCard = "dining.reservation." + "a".repeat(24);
        JSONObject original =
                watch("receipt-a", confirmed(first), OLD_ADDRESS, 0)
                        .put("restaurantAddress", OLD_ADDRESS)
                        .put("feedCardId", oldCard)
                        .put("feedPublishedAt", NOW.toEpochMilli())
                        .put("active", false);
        recovered.put("receipt-a", original);
        rejects(
                "BOOKING_RESERVATION_ALREADY_CONFIRMED",
                () ->
                        DiningBookingClaim.reserve(
                                recovered, "watch-b", second.booking(), attempt, 0));
        JSONObject anotherReading =
                watch("receipt-b", confirmed(second), NEW_ADDRESS, 0)
                        .put("restaurantAddress", NEW_ADDRESS);
        var linked = DiningBookingClaim.publishedReceipt(recovered, anotherReading, 0);
        check(
                linked != null
                        && oldCard.equals(linked.cardId())
                        && "receipt-a".equals(linked.ownerWatchId())
                        && linked.publishedAt() == NOW.toEpochMilli(),
                "equivalent latest receipt keeps legacy Feed identity and owner");
        check(!original.has("feedReceiptOwnerWatchId"), "legacy author row stays unchanged");
        check(
                DiningBookingClaim.publishedReceipt(
                                recovered,
                                watch("receipt-c", confirmed(second), NEW_ADDRESS, 12)
                                        .put("restaurantAddress", NEW_ADDRESS),
                                12)
                        == null,
                "Android scope is part of Feed reuse");

        State otherDay = working("other-day", OLD_NAME, MEAL.plusDays(1), 3);
        State otherParty = working("other-party", OLD_NAME, MEAL, 4);
        for (JSONObject independent :
                List.of(
                        watch("date", otherDay, OLD_ADDRESS, 0),
                        watch("party", otherParty, OLD_ADDRESS, 0),
                        watch("branch", first, "2 Main St, New York, NY", 0),
                        watch("user", first, OLD_ADDRESS, 12))) {
            String id = independent.getString("id");
            recovered.put(id, independent);
            State candidate = DiningPollBookingCodec.state(independent.getJSONObject("state"));
            int user = independent.getJSONObject("pollExecutionScreen").getInt("userId");
            DiningBookingClaim.reserve(
                    recovered,
                    id,
                    candidate.booking(),
                    new JSONObject(attempt.toString()).put("userId", user),
                    user);
            check(
                    independent.has("openTableSubmission"),
                    "independent reservation targets retain normal checkout");
        }
        State unpublishedOutcome =
                submissionUnknown(
                                working("poll-c", OLD_NAME, MEAL, 3),
                                working("poll-c", OLD_NAME, MEAL, 3).booking().key())
                        .state();
        JSONObject unknown =
                new JSONObject()
                        .put("watch-b", two)
                        .put(
                                "legacy-unknown",
                                watch("legacy-unknown", unpublishedOutcome, OLD_ADDRESS, 0));
        rejects(
                "BOOKING_EQUIVALENT_OUTCOME_UNKNOWN",
                () -> DiningBookingClaim.reserve(unknown, "watch-b", second.booking(), attempt, 0));
        check(
                DiningBookingNavigation.rejectsTap("confirmation_continue_btn", "search"),
                "final native control ID is never generic navigation");
        check(
                DiningBookingNavigation.rejectsTap("unrecognized", "complete reservation"),
                "generic label cannot hide final action");
        check(
                DiningBookingNavigation.rejectsTap("unrecognized", "cancel reservation"),
                "generic navigation cannot cancel an existing booking");
        check(
                !DiningBookingNavigation.rejectsTap("search_edit", "search"),
                "known navigation can continue to exact-node verification");
        check(
                DiningBookingNavigation.rejectsSubtree(
                        "", "", Set.of(), Set.of("complete reservation")),
                "nested final submit text inside a clickable container is still blocked");
        check(
                DiningBookingNavigation.rejectsSubtree(
                        "", "", Set.of(), Set.of("cancel reservation")),
                "nested cancel text inside a clickable container is still blocked");
        check(
                DiningBookingNavigation.rejectsSubtree(
                        "", "", Set.of(), Set.of("$25 deposit required")),
                "nested deposit/payment text inside a clickable container is still blocked");
        check(
                !DiningBookingNavigation.rejectsSubtree(
                        "", "", Set.of(), Set.of("reservations")),
                "ordinary Profile Reservations row with child text is allowed");
        check(
                !DiningBookingNavigation.rejectsSubtree(
                        "",
                        "",
                        Set.of(),
                        Set.of("trattoria trecolori", "italian · $31 to $50 · theater district")),
                "restaurant search card showing a price range is allowed");
        verifyProfileTabScope();
        verifyProfileRetrySurfaces();
        legacyBranchExtensionReceiptMustNotBlockUnrelatedBookings(attempt);
        feedResponseLossMustNotResurfaceRemovedCard(confirmed(first));
        System.out.println("Dining booking claim: " + checks + " checks passed");
    }

    private static void legacyBranchExtensionReceiptMustNotBlockUnrelatedBookings(
            JSONObject attempt) throws Exception {
        State olioWorking = working("poll-olio", "Olio e Più", MEAL, 3);
        JSONObject legacyState = DiningPollBookingCodec.state(confirmed(olioWorking));
        legacyState.getJSONObject("receipt")
                .put("restaurantName", "Olio e Più – Greenwich Village");
        JSONObject legacyOlio =
                new JSONObject()
                        .put("id", "meal:legacy-olio")
                        .put("state", legacyState)
                        .put("restaurantAddress", "3 Greenwich Ave, New York, NY 10014")
                        .put("active", true);
        State unrelated = working("poll-trattoria", "Trattoria Trecolori", MEAL.plusDays(2), 3);
        JSONObject trattoria =
                watch("watch:trattoria", unrelated, "254 West 47th St, New York, NY 10036", 0);
        State dupOlio = working("poll-olio-dup", "Olio e Più - Greenwich Village", MEAL, 3);
        JSONObject dupOlioWatch =
                watch("watch:olio-dup", dupOlio, "3 Greenwich Ave, New York, NY 10014", 0);
        JSONObject ledger =
                new JSONObject()
                        .put("meal:legacy-olio", legacyOlio)
                        .put("watch:trattoria", trattoria)
                        .put("watch:olio-dup", dupOlioWatch);
        DiningBookingClaim.reserve(
                ledger,
                "watch:trattoria",
                unrelated.booking(),
                new JSONObject(attempt.toString()),
                0);
        check(
                trattoria.has("openTableSubmission"),
                "legacy branch-extended receipt must not block unrelated reservations");
        rejects(
                "BOOKING_RESERVATION_ALREADY_CONFIRMED",
                () ->
                        DiningBookingClaim.reserve(
                                ledger,
                                "watch:olio-dup",
                                dupOlio.booking(),
                                new JSONObject(attempt.toString()),
                                0));
    }

    private static void verifyProfileTabScope() {
        Set<String> profileScope =
                Set.of("action_profile", "drawer_layout", "bottom_navigation", "action_bar_root");
        check(
                DiningBookingNavigation.hasNavigationScope(true, "action_profile", profileScope),
                "Profile tab is a sibling of the verified search content");
        check(
                !DiningBookingNavigation.hasNavigationScope(false, "action_profile", profileScope),
                "Profile scope still requires an allowed page");
        check(
                !DiningBookingNavigation.hasNavigationScope(
                        true, "action_profile", Set.of("action_profile", "drawer_layout")),
                "A Profile ID outside both its navigation bar and known content is denied");
        check(
                !DiningBookingNavigation.hasNavigationScope(
                        true, "action_search", Set.of("bottom_navigation", "action_search")),
                "Other bottom navigation controls still need known content scope");
        check(
                !DiningBookingNavigation.hasNavigationScope(
                        true, "", Set.of("bottom_navigation", "navigation_bar_item_icon_view")),
                "An unidentified bottom navigation child cannot stand in for Profile");
        check(
                DiningBookingNavigation.hasNavigationScope(
                        true, "search_edit", Set.of("search_results_fragment", "search_edit")),
                "Search retains its existing content-scope rule");
    }

    private static void verifyProfileRetrySurfaces() {
        var search = Set.of("search_fragment_container", "bottom_navigation", "action_profile");
        check(DiningBookingNavigation.profileSurface(search, Set.of(), false)
                        == DiningBookingNavigation.ProfileSurface.ENTRY,
                "fresh OpenTable search allows the exact Profile tab");
        check(DiningBookingNavigation.profileSurface(Set.of("profile_fragment_container"), Set.of(), false)
                        == DiningBookingNavigation.ProfileSurface.ACCOUNT,
                "current Profile can be read without a click");
        check(DiningBookingNavigation.profileSurface(Set.of("action_profile"), Set.of(), true)
                        == DiningBookingNavigation.ProfileSurface.ACCOUNT,
                "OpenTable versions without a Profile root ID expose the selected exact tab");
        check(DiningBookingNavigation.profileSurface(Set.of("main_fragment"), Set.of(), false)
                        == DiningBookingNavigation.ProfileSurface.UNAVAILABLE,
                "loading OpenTable is eligible on a later observation");
        for (String draft : Set.of("checkout_app_bar", "modify_detail_info", "date_picker",
                "reservation_details_container", "rest_profile_root")) {
            var ids = new java.util.HashSet<>(search);
            ids.add(draft);
            check(DiningBookingNavigation.profileSurface(ids, Set.of(), false)
                            == DiningBookingNavigation.ProfileSurface.PRESERVE,
                    "active checkout, receipt, or draft retains its page: " + draft);
        }
        check(DiningBookingNavigation.profileSurface(search, Set.of("confirm reservation"), true)
                        == DiningBookingNavigation.ProfileSurface.PRESERVE,
                "a final checkout label also prevents automatic navigation");
    }

    private static void feedResponseLossMustNotResurfaceRemovedCard(State confirmed)
            throws Exception {
        JSONObject expected =
                new JSONObject(
                        DiningReservationFeedCard.create(
                                confirmed,
                                java.util.Map.of("type", "open-app", "package", "com.opentable"),
                                DiningReservationFeedCard.whatsappShareIntent(confirmed)));
        JSONObject existing = new JSONObject(expected.toString());
        JSONObject removed = new JSONObject().put("card", existing).put("removed", true);
        DiningBookingClaim.verifyPublishedCard(expected, removed);
        check(removed.getBoolean("removed"), "verified read-back does not reset removal");
        existing.put("createdAt", existing.getLong("createdAt") + 1);
        rejects(
                "DINING_RECEIPT_FEED_CARD_CHANGED",
                () -> DiningBookingClaim.verifyPublishedCard(expected, removed));
        existing.put("createdAt", expected.getLong("createdAt"));
        existing.getJSONObject("actions")
                .getJSONObject("share")
                .getJSONObject("intent")
                .put("text", "different reservation");
        rejects(
                "DINING_RECEIPT_FEED_CARD_CHANGED",
                () -> DiningBookingClaim.verifyPublishedCard(expected, removed));
        JSONObject otherSource = new JSONObject(expected.toString());
        otherSource.getJSONObject("source").put("package", "other.app");
        JSONObject changed = new JSONObject().put("card", otherSource).put("removed", false);
        rejects(
                "DINING_RECEIPT_FEED_CARD_CHANGED",
                () -> DiningBookingClaim.verifyPublishedCard(expected, changed));
    }

    private static JSONObject watch(String id, State state, String address, int user)
            throws Exception {
        return new JSONObject()
                .put("id", id)
                .put("state", DiningPollBookingCodec.state(state))
                .put("bookingAddress", address)
                .put("pollExecutionScreen", new JSONObject().put("userId", user));
    }

    private static State working(String poll, String restaurant, ZonedDateTime time, int people) {
        Meal meal =
                new Meal(
                        "meal:" + poll,
                        "thread:" + poll,
                        "group:" + poll,
                        "Dinner",
                        poll,
                        "Where should we eat?",
                        time,
                        people,
                        List.of(
                                new Restaurant("first", restaurant),
                                new Restaurant("second", "Other")));
        Votes votes =
                new Votes(
                        meal.groupId(),
                        meal.pollId(),
                        meal.pollQuestion(),
                        List.of("first", "second"),
                        List.of(1, 0),
                        null,
                        true,
                        1,
                        new Evidence(Source.WHATSAPP_POLL_UI, "proof:" + poll, NOW));
        State offered = observe(State.start(meal), votes, NOW).state();
        State starting = respond(offered, offered.offer().key(), true, NOW).state();
        return started(starting, starting.booking().key(), "1700000000000").state();
    }

    private static State confirmed(State working) {
        Booking booking = working.booking();
        var receipt =
                new Receipt(
                        ReceiptStatus.CONFIRMED,
                        booking.key(),
                        booking.restaurant().id(),
                        booking.restaurant().name(),
                        booking.meal().when(),
                        booking.meal().people(),
                        "",
                        "",
                        "",
                        "",
                        new Evidence(
                                Source.OPENTABLE_RECEIPT_UI,
                                "receipt:" + working.meal().id(),
                                NOW));
        return DiningPollBookingFlow.confirmed(working, receipt, NOW).state();
    }
}
