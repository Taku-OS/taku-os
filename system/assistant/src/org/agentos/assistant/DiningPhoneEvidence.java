package org.agentos.assistant;

import java.io.IOException;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONObject;

/** Branch identity and a conservative check on the restaurant's own speech. */
final class DiningPhoneEvidence {
    private static final Pattern PHONE = Pattern.compile(
            "(?i)^(?:(?:call|phone(?: number)?|telephone|致电|致電|电话|電話|打电话|打電話|拨打电话|撥打電話)[:：,\\s]+)?(?:\\+?1[ .-]?)?"
                    + "\\(?([2-9][0-9]{2})\\)?[ .-]?([2-9][0-9]{2})[ .-]?([0-9]{4})$");
    private static final Pattern PHONE_LABEL = Pattern.compile(
            "(?i)^(?:call|phone(?: number)?|telephone|致电|致電|电话|電話|打电话|打電話|拨打电话|撥打電話)(?:[:：,\\s]+.*)?$");
    private static final Pattern NEIGHBORHOOD_LINE = Pattern.compile("^[\\p{L} .&'’/-]{2,48}$");
    private static final Pattern COMPLETE_ADDRESS = Pattern.compile(
            "(?is)^[0-9]+[a-z]?(?:-[0-9]+)?\\s+[^,]+,\\s*[^,]+,\\s*[a-z]{2}\\s+[0-9]{5}(?:-[0-9]{4})?(?:,.*)?$");
    private static final Pattern YEAR = Pattern.compile("\\b(?:19|20)[0-9]{2}\\b");
    private static final Pattern CONFIRMED = Pattern.compile(
            "\\b(?:(?:you(?:\\s+are|'re)|your (?:booking|reservation|table)) (?:are |is )?"
                    + "(?:booked|confirmed|reserved)|(?:i|we)(?:'ve| have) (?:booked|confirmed|reserved)"
                    + "|(?:your )?(?:booking|reservation) (?:is )?confirmed)\\b");
    private static final Pattern UNCERTAIN = Pattern.compile(
            "\\b(?:not|never|cannot|can't|couldn't|unable|maybe|pending|waitlist(?:ed)?|if|deposit|credit card"
                    + "|or|either|instead|actually|original(?:ly)?|rather|fee|voicemail|message|cancelled|canceled)\\b");
    private static final List<String> SMALL_NUMBERS = List.of(
            "zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten",
            "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen", "seventeen", "eighteen", "nineteen");
    private static final List<String> TENS = List.of("", "", "twenty", "thirty", "forty", "fifty");

    private DiningPhoneEvidence() {}

    static String branchNumber(String expectedName, String expectedAddress, List<String> labels)
            throws IOException {
        boolean name = labels.stream().anyMatch(label -> DiningRestaurantIdentity.sameName(expectedName, label));
        boolean address = false;
        boolean otherAddress = false;
        boolean contactLabel = false;
        Set<String> numbers = new LinkedHashSet<>();
        for (int i = 0; i < labels.size(); i++) {
            String label = clean(labels.get(i));
            String observed = label;
            if (i + 1 < labels.size() && !label.contains(",") && !sameAddress(expectedAddress, label)) {
                String next = clean(labels.get(i + 1));
                if (i + 2 < labels.size() && NEIGHBORHOOD_LINE.matcher(next).matches()
                        && sameAddress(expectedAddress, label + ", " + clean(labels.get(i + 2)))) {
                    observed = label + ", " + clean(labels.get(i + 2));
                } else {
                    observed = label + ", " + next;
                }
            }
            boolean same = sameAddress(expectedAddress, observed);
            address |= same;
            otherAddress |= !same && COMPLETE_ADDRESS.matcher(observed.replaceAll("\\R", ", ")).matches();
            Matcher phone = PHONE.matcher(label);
            if (phone.matches()) {
                numbers.add("+1" + phone.group(1) + phone.group(2) + phone.group(3));
                contactLabel |= PHONE_LABEL.matcher(label).matches()
                        || i > 0 && PHONE_LABEL.matcher(clean(labels.get(i - 1))).matches();
            }
        }
        if (!name || !address || otherAddress || !contactLabel || numbers.size() != 1) throw new IOException("DINING_YELP_PHONE_UNVERIFIED");
        return numbers.iterator().next();
    }

    private static String clean(String raw) {
        return raw == null ? "" : raw.replaceAll("\\p{Cf}", "").replace('\u00A0', ' ').strip();
    }

    private static boolean sameAddress(String expected, String observed) {
        if (verifyAddress(expected, observed.replaceAll("\\R", ", "))) return true;
        String[] lines = observed.split("\\R");
        if (lines.length >= 3) {
            String street = lines[0].strip();
            String second = lines[1].strip();
            if (!street.isEmpty() && NEIGHBORHOOD_LINE.matcher(second).matches()) {
                StringBuilder withoutNeighborhood = new StringBuilder(street);
                for (int i = 2; i < lines.length; i++) {
                    String part = lines[i].strip();
                    if (!part.isEmpty()) withoutNeighborhood.append(", ").append(part);
                }
                if (verifyAddress(expected, withoutNeighborhood.toString())) return true;
            }
        }
        return false;
    }

    private static boolean verifyAddress(String expected, String candidate) {
        try {
            DiningPollReceiptTarget.verifyAddress(expected, candidate);
            return true;
        } catch (IOException unmatched) {
            return false;
        }
    }

    static boolean confirms(DiningPollBookingFlow.Meal meal, JSONObject report, String remoteTranscript) {
        if (report == null || !meal.when().toLocalDate().toString().equals(report.optString("date"))
                || !meal.when().format(DateTimeFormatter.ofPattern("HH:mm")).equals(report.optString("time"))
                || !(report.opt("people") instanceof Number people)
                || people.doubleValue() != meal.people() || !"confirmed".equals(report.optString("status"))) {
            return false;
        }
        String response = normalize(report.optString("restaurantResponse"));
        if (response.length() < 12 || response.length() > 500 || response.contains("?") || remoteTranscript == null
                || !CONFIRMED.matcher(response).find() || UNCERTAIN.matcher(response).find()
                || !normalize(remoteTranscript).contains(response)) return false;
        String proof = normalize(remoteTranscript);
        if (UNCERTAIN.matcher(proof.substring(proof.lastIndexOf(response))).find()) return false;
        var when = meal.when();
        Matcher years = YEAR.matcher(response);
        while (years.find()) if (Integer.parseInt(years.group()) != when.getYear()) return false;
        String month = when.format(DateTimeFormatter.ofPattern("MMMM", Locale.US)).toLowerCase(Locale.US);
        String date = "(?:"
                + Pattern.quote(when.toLocalDate().toString())
                + "|\\b" + month + " (?:the )?(?:" + when.getDayOfMonth() + "(?:st|nd|rd|th)?|"
                + ordinal(when.getDayOfMonth()) + ")\\b)";
        int hour = when.getHour() % 12 == 0 ? 12 : when.getHour() % 12;
        String amPm = when.getHour() < 12 ? "am" : "pm";
        String minutes = String.format(Locale.US, "%02d", when.getMinute());
        String minuteWords = when.getMinute() == 0 ? "(?: o'clock)?" : " " + spokenNumber(when.getMinute());
        String spokenTime = "\\b(?:" + hour + ":" + minutes + "|" + spokenNumber(hour) + minuteWords
                + ")\\s*" + amPm + "\\b";
        String numericTime = Pattern.quote(when.format(DateTimeFormatter.ofPattern("HH:mm")));
        String time = when.getHour() > 12 ? "(?:" + spokenTime + "|\\b" + numericTime + "\\b)" : spokenTime;
        String count = "(?:" + meal.people() + "|" + spokenNumber(meal.people()) + ")";
        String party = "\\b(?:(?:party of|table for|for) " + count + "\\b|" + count + " (?:people|guests))";
        Pattern datePattern = Pattern.compile(date), timePattern = Pattern.compile(time), partyPattern = Pattern.compile(party);
        String withPeriodsNormalized = response.replaceAll("\\b([ap])\\.\\s?m\\.(?=\\s|$)", "$1m");
        for (String clause : withPeriodsNormalized.split("[.;!?]")) {
            if (CONFIRMED.matcher(clause).find() && datePattern.matcher(clause).find()
                    && timePattern.matcher(clause).find() && partyPattern.matcher(clause).find()) return true;
        }
        return false;
    }

    static boolean declines(JSONObject report, String remoteTranscript) {
        if (report == null || remoteTranscript == null || !"unavailable".equals(report.optString("status"))) return false;
        String response = normalize(report.optString("restaurantResponse"));
        return response.length() >= 12 && response.length() <= 500 && !response.contains("?")
                && !response.contains("not fully booked") && normalize(remoteTranscript).contains(response)
                && Pattern.compile("\\b(?:no tables|fully booked|no availability|cannot (?:book|reserve)"
                        + "|can't (?:book|reserve)|do not take reservations|don't take reservations)\\b")
                        .matcher(response).find();
    }

    static String confirmationCode(JSONObject report, String transcript) {
        String code = report.optString("confirmationCode").strip();
        if (!code.matches("[A-Za-z0-9][A-Za-z0-9-]{2,39}")) return "";
        return Pattern.compile("(?<![a-z0-9])" + Pattern.quote(code.toLowerCase(Locale.US)) + "(?![a-z0-9])")
                .matcher(normalize(transcript)).find() ? code : "";
    }

    private static String normalize(String text) {
        return text.toLowerCase(Locale.US).replace('’', '\'').replaceAll("\\s+", " ").strip();
    }

    private static String spokenNumber(int number) {
        if (number < SMALL_NUMBERS.size()) return SMALL_NUMBERS.get(number);
        int tens = number / 10, units = number % 10;
        if (tens >= TENS.size()) return Integer.toString(number);
        return TENS.get(tens) + (units == 0 ? "" : "[ -]" + SMALL_NUMBERS.get(units));
    }

    private static String ordinal(int day) {
        return switch (day) {
            case 1 -> "first";
            case 2 -> "second";
            case 3 -> "third";
            case 4 -> "fourth";
            case 5 -> "fifth";
            case 6 -> "sixth";
            case 7 -> "seventh";
            case 8 -> "eighth";
            case 9 -> "ninth";
            case 10 -> "tenth";
            case 11 -> "eleventh";
            case 12 -> "twelfth";
            case 13 -> "thirteenth";
            case 14 -> "fourteenth";
            case 15 -> "fifteenth";
            case 16 -> "sixteenth";
            case 17 -> "seventeenth";
            case 18 -> "eighteenth";
            case 19 -> "nineteenth";
            case 20 -> "twentieth";
            case 30 -> "thirtieth";
            default -> (day < 30 ? "twenty" : "thirty") + "[ -]" + ordinal(day % 10);
        };
    }
}
