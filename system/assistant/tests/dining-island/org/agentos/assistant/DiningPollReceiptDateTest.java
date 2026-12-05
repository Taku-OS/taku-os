package org.agentos.assistant;

import static org.agentos.assistant.DiningPollIslandTest.*;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;

public final class DiningPollReceiptDateTest {
    private static final LocalDate DATE = LocalDate.of(2026, 12, 1);
    private static final LocalTime TIME = LocalTime.of(19, 15);
    private static final ZonedDateTime TARGET =
            ZonedDateTime.of(DATE, TIME, ZoneId.of("America/New_York"));

    private static List<String> details(String label) {
        return List.of(
                "Harbor Cafe",
                "Reservation confirmed",
                "23 King St, New York, NY 10001",
                "Party of 3",
                label,
                "Manage booking");
    }

    public static void main(String[] args) throws Exception {
        List<String> yearless = details("Dec 1 at 7:15 PM");
        rejects("RECEIPT_FULL_DATE_REQUIRED", () -> DiningPollReceipt.parse(yearless));
        check(
                DiningPollReceipt.matchesDate(DiningPollReceipt.parse(yearless, DATE), TARGET),
                "A matching native calendar proof supplies the missing year");
        check(
                DiningPollReceipt.timeForDate("Dec 1 at 7:15 PM", DATE).equals(TIME),
                "The Modify booking summary may also omit the year");
        rejects(
                "RESERVATION_DATE_CONTEXT_CHANGED",
                () -> DiningPollReceipt.parse(yearless, DATE.plusDays(1)));
        rejects(
                "RESERVATION_DATE_CONTEXT_CHANGED",
                () -> DiningPollReceipt.parse(yearless, DATE.plusMonths(1)));
        check(
                !DiningPollReceipt.matchesDate(
                        DiningPollReceipt.parse(details("Dec 1 at 7:45 PM"), DATE), TARGET),
                "Missing year does not waive the receipt's own time");

        List<String> weekday = details("Tue at 7:15 PM");
        rejects("RECEIPT_FULL_DATE_REQUIRED", () -> DiningPollReceipt.parse(weekday));
        check(
                DiningPollReceipt.matchesDate(DiningPollReceipt.parse(weekday, DATE), TARGET),
                "A matching weekday and native calendar proof remain supported");
        rejects(
                "RESERVATION_DATE_CONTEXT_CHANGED",
                () -> DiningPollReceipt.parse(weekday, DATE.plusDays(1)));

        List<String> explicit = details("Dec 1, 2026 at 7:15 PM");
        check(
                DiningPollReceipt.matchesDate(DiningPollReceipt.parse(explicit), TARGET),
                "A full date from the confirmed receipt needs no secondary proof");
        rejects(
                "RESERVATION_DATE_CONTEXT_CHANGED",
                () -> DiningPollReceipt.parse(explicit, DATE.plusYears(1)));
        check(
                !DiningPollReceipt.matchesDate(
                        new DiningPollReceipt.Receipt(
                                "Harbor Cafe", "Dec 1 at 7:15 PM", 3, "", null, 12, 1, TIME),
                        TARGET),
                "Yearless model cannot bypass the parser's requirement");
        verifiedWeekdayFormatting();
        System.out.println("Dining receipt dates: " + checks + " checks passed");
    }

    private static void verifiedWeekdayFormatting() throws Exception {
        LocalDate renderedOn = LocalDate.of(2026, 12, 4);
        ZonedDateTime recovered =
                LocalDate.of(2026, 12, 8).atTime(19, 0).atZone(ZoneId.of("America/Los_Angeles"));
        List<String> weekdayOnly = details("星期二 at 下午7:00");
        rejects("RECEIPT_FULL_DATE_REQUIRED", () -> DiningPollReceipt.parse(weekdayOnly));
        var receipt = DiningPollReceipt.parse(weekdayOnly, null, renderedOn);
        check(DiningPollReceipt.matchesDate(receipt, recovered),
                "Attested weekday formatting fixes the date independently of the requested time");
        check(!DiningPollReceipt.matchesDate(receipt, recovered.plusWeeks(1)),
                "Same weekday in a different week is refused");
        check(!DiningPollReceipt.matchesDate(receipt, recovered.plusMinutes(30)),
                "Same date with a different receipt time is refused");

        check(DiningPollReceipt.parse(details("Sun at 7:15 PM"), null, renderedOn).day() == 6,
                "Two future days is the start of the attested range");
        check(DiningPollReceipt.parse(details("Thu at 7:15 PM"), null, renderedOn).day() == 10,
                "Six future days is the end of the attested range");
        rejects("RECEIPT_FULL_DATE_REQUIRED",
                () -> DiningPollReceipt.parse(details("Sat at 7:15 PM"), null, renderedOn));
        rejects("RECEIPT_FULL_DATE_REQUIRED",
                () -> DiningPollReceipt.parse(details("Fri at 7:15 PM"), null, renderedOn));
        rejects("RECEIPT_FULL_DATE_REQUIRED",
                () -> DiningPollReceipt.parse(details("Dec 8 at 7:00 PM"), null, renderedOn));

        LocalDate december = LocalDate.of(2026, 12, 29);
        var nextYear = DiningPollReceipt.parse(details("Mon at 7:15 PM"), null, december);
        check(nextYear.year() == 2027 && nextYear.month() == 1 && nextYear.day() == 4,
                "A matching weekday is assigned to the correct month and year");
    }
}
