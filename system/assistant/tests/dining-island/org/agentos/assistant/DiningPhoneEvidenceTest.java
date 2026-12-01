package org.agentos.assistant;

import static org.agentos.assistant.DiningPollBookingFlow.*;
import static org.agentos.assistant.DiningPollIslandTest.*;

import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.List;
import org.json.JSONObject;

/** Tests the production branches used by the native display and call adapters. */
public final class DiningPhoneEvidenceTest {
    private static final Instant NOW = Instant.parse("2026-11-25T01:00:00Z");
    private static final String PLACE = "Harbor Cafe";
    private static final String STREET = "23 King Street, New York, NY 10001";
    private static final String PHONE = "+12125550131";
    private static final Meal MEAL = new Meal("meal:test", "thread:test", "group:test", "Dinner",
            "poll:test", "Where should we eat?", ZonedDateTime.parse("2026-11-29T19:15-05:00[America/New_York]"),
            3, List.of(new Restaurant("one", PLACE), new Restaurant("two", "Second Cafe")));
    private static final String CONFIRMED = "Your reservation is confirmed for November 29, 2026 "
            + "at 7:15 p.m. for a party of three. Your confirmation code is TEST-213.";

    public static void main(String[] args) throws Exception {
        branchPhone();
        affirmativeReceipt();
        negativeAndAmbiguousSpeech();
        receiptTransition();
        System.out.println("Dining phone evidence: " + checks + " checks passed");
    }

    private static void branchPhone() throws Exception {
        check(PHONE.equals(DiningPhoneEvidence.branchNumber(PLACE, STREET,
                List.of(PLACE, "23 King St., New York, NY 10001-4023", "Call: (212) 555-0131", "+1 212 555 0131"))),
                "Native Yelp detail identifies one normalized number for this branch");
        check(PHONE.equals(DiningPhoneEvidence.branchNumber(PLACE, STREET,
                List.of(PLACE, "23 King St", "New York, NY 10001", "Telephone: 212-555-0131"))),
                "Split UI address labels still identify the same complete street address");
        rejects("DINING_YELP_PHONE_UNVERIFIED", () -> DiningPhoneEvidence.branchNumber(PLACE, STREET,
                List.of(PLACE, "23 King Street, Brooklyn, NY 10001", "Call: (212) 555-0131")));
        rejects("DINING_YELP_PHONE_UNVERIFIED", () -> DiningPhoneEvidence.branchNumber(PLACE, STREET,
                List.of("Another Cafe", STREET, "Call: (212) 555-0131")));
        rejects("DINING_YELP_PHONE_UNVERIFIED", () -> DiningPhoneEvidence.branchNumber(PLACE, STREET,
                List.of(PLACE, STREET, "Call: (212) 555-0131", "Call: (212) 555-0132")));
        rejects("DINING_YELP_PHONE_UNVERIFIED", () -> DiningPhoneEvidence.branchNumber(PLACE, STREET,
                List.of(PLACE, STREET, "25 King Street, New York, NY 10001", "Call: (212) 555-0131")));
        rejects("DINING_YELP_PHONE_UNVERIFIED", () -> DiningPhoneEvidence.branchNumber(PLACE, STREET,
                List.of(PLACE, STREET, "(212) 555-0131")));
        rejects("DINING_YELP_PHONE_UNVERIFIED", () -> DiningPhoneEvidence.branchNumber(PLACE, STREET,
                List.of(PLACE, STREET, "Call: 911")));
        rejects("DINING_YELP_PHONE_UNVERIFIED", () -> DiningPhoneEvidence.branchNumber(PLACE, STREET,
                List.of(PLACE, STREET, "Other listing", "765 East Road, New York, NY 10012", "Call: (212) 555-0132")));
        rejects("DINING_YELP_PHONE_UNVERIFIED", () -> DiningPhoneEvidence.branchNumber(PLACE, STREET,
                List.of(PLACE, STREET, "212-555-0131")));
        check("+17182303030".equals(DiningPhoneEvidence.branchNumber("Amorina Cucina Rustica",
                "624 Vanderbilt Ave, Brooklyn, NY 11238",
                List.of("Amorina Cucina Rustica", "打電話", "+1 718-230-3030",
                        "624 Vanderbilt Ave\nProspect Heights\nBrooklyn, NY 11238\nUSA"))),
                "Localized Yelp Info page with Traditional Chinese label and neighborhood line verifies branch");
        check("+17182303030".equals(DiningPhoneEvidence.branchNumber("Amorina Cucina Rustica",
                "624 Vanderbilt Ave, Brooklyn, NY 11238",
                List.of("Amorina Cucina Rustica", "打電話\n\u202A+1 718-230-3030\u202C",
                        "624 Vanderbilt Ave", "Prospect Heights", "Brooklyn, NY 11238", "USA"))),
                "Split Yelp address with neighborhood line and bidi-wrapped phone verifies branch");
        rejects("DINING_YELP_PHONE_UNVERIFIED", () -> DiningPhoneEvidence.branchNumber("Amorina Cucina Rustica",
                "624 Vanderbilt Ave, Brooklyn, NY 11238",
                List.of("Amorina Cucina Rustica", "打電話", "+1 718-230-3030",
                        "625 Vanderbilt Ave\nProspect Heights\nBrooklyn, NY 11238\nUSA")));
    }

    private static void affirmativeReceipt() throws Exception {
        JSONObject report = report("confirmed", CONFIRMED).put("confirmationCode", "TEST-213");
        check(DiningPhoneEvidence.confirms(MEAL, report, "Harbor Cafe.\n" + CONFIRMED),
                "Explicit remote confirmation names the booked date, local minute and exact guest count");
        check(DiningPhoneEvidence.confirmationCode(report, CONFIRMED).equals("TEST-213"),
                "Reservation code is retained when the remote transcript contains it");
        check(DiningPhoneEvidence.confirmationCode(report, "The reservation is confirmed.").isEmpty(),
                "Report cannot add a code absent from the remote transcript");
        String spoken = "We have booked your table for three on November the twenty-ninth at seven fifteen p.m.";
        check(DiningPhoneEvidence.confirms(MEAL, report("confirmed", spoken), spoken),
                "A conversationally worded date and time can verify the same reservation");
        check(!DiningPhoneEvidence.confirms(MEAL, report, "Yes, let me look at that."),
                "A model report alone cannot publish a reservation");
        check(!DiningPhoneEvidence.confirms(MEAL, report("confirmed", CONFIRMED).put("people", "3"), CONFIRMED),
                "Tool report's guest count must be numeric");
        check(!DiningPhoneEvidence.confirms(MEAL, report("confirmed", CONFIRMED).put("time", "19:45"), CONFIRMED),
                "Tool report's local minute must match the meal");
        check(!DiningPhoneEvidence.confirms(MEAL, report("confirmed", CONFIRMED).put("date", "2026-11-30"), CONFIRMED),
                "Tool report's date must match the meal");
    }

    private static void negativeAndAmbiguousSpeech() throws Exception {
        String wrongParty = CONFIRMED.replace("party of three", "party of four");
        String wrongMinute = CONFIRMED.replace("7:15", "7:45");
        String wrongPeriod = CONFIRMED.replace("p.m.", "a.m.");
        String wrongDate = CONFIRMED.replace("November 29", "November 30");
        String wrongYear = CONFIRMED.replace("2026", "2027");
        String conditional = "Your reservation is confirmed for November 29 at 7:15 p.m. for a party of three if you pay a deposit.";
        String ambiguous = "Your reservation is confirmed for November 29 at 7:15 p.m. or 8:15 p.m. for a party of three.";
        String question = "Your reservation is confirmed for November 29 at 7:15 p.m. for a party of three?";
        for (String words : List.of(wrongParty, wrongMinute, wrongPeriod, wrongDate, wrongYear,
                conditional, ambiguous, question)) {
            check(!DiningPhoneEvidence.confirms(MEAL, report("confirmed", words), words),
                    "Inexact, conditional or ambiguous speech cannot attest this booking: " + words);
        }
        check(!DiningPhoneEvidence.confirms(MEAL, report("confirmed", CONFIRMED),
                CONFIRMED + "\nThat reservation is canceled."), "Later restaurant correction invalidates the confirmation");
        String declined = "We are fully booked on November 29, 2026 at 7:15 p.m. for a party of three.";
        check(DiningPhoneEvidence.declines(report("unavailable", declined), declined),
                "Explicit same-meal remote refusal can report unavailable");
        check(!DiningPhoneEvidence.declines(report("unavailable", declined), "I can check the calendar for you."),
                "An unavailable report without remote evidence stays unknown");
        check(!DiningPhoneEvidence.confirms(MEAL, report("confirmed", declined), declined),
                "An explicit refusal can never become a confirmed booking");
    }

    private static void receiptTransition() throws Exception {
        Votes votes = new Votes(MEAL.groupId(), MEAL.pollId(), MEAL.pollQuestion(), List.of("one", "two"),
                List.of(1, 0), null, true, 1, new Evidence(Source.WHATSAPP_POLL_UI, "poll:observed", NOW));
        State offered = observe(State.start(MEAL), votes, NOW).state();
        State starting = respond(offered, offered.offer().key(), true, NOW).state();
        String booking = starting.booking().key();
        Receipt phone = new Receipt(ReceiptStatus.CONFIRMED, booking, "one", PLACE, MEAL.when(), MEAL.people(),
                "", "", "", "", new Evidence(Source.PHONE_CALL, "call:observed", NOW));
        rejectsFlow("INVALID_STATE", () -> confirmed(starting, phone, NOW));
        State working = started(starting, booking, "1700000000000").state();
        rejectsFlow("INVALID_STATE", () -> confirmed(submissionUnknown(working, booking).state(), phone, NOW));
        Change verified = confirmed(working, phone, NOW);
        check(verified.effects().size() == 1 && verified.effects().get(0).kind() == Kind.PUBLISH_RECEIPT,
                "The phone adapter publishes through the original booking receipt outbox");
        check(confirmed(verified.state(), phone, NOW).effects().isEmpty(),
                "Repeating the same phone receipt leaves the outbox unchanged");
        Receipt openTable = new Receipt(ReceiptStatus.CONFIRMED, booking, "one", PLACE, MEAL.when(), MEAL.people(),
                "", "", "", "", new Evidence(Source.OPENTABLE_RECEIPT_UI, "page:observed", NOW));
        rejectsFlow("RECEIPT_CHANGED", () -> confirmed(verified.state(), openTable, NOW));
    }

    private static void rejectsFlow(String code, Work work) throws Exception {
        try {
            work.run();
            throw new AssertionError("Accepted " + code);
        } catch (Invalid failure) {
            check(code.equals(failure.code), failure.code);
        }
    }

    private static JSONObject report(String status, String response) {
        return new JSONObject().put("status", status).put("restaurantResponse", response)
                .put("date", "2026-11-29").put("time", "19:15").put("people", 3);
    }
}
