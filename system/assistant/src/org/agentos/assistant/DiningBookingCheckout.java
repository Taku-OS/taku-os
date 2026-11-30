package org.agentos.assistant;

import android.graphics.Rect;
import android.view.accessibility.AccessibilityNodeInfo;

import java.io.IOException;
import java.time.DateTimeException;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.MonthDay;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Native checkout guard for the one journaled OpenTable submit attempt. */
final class DiningBookingCheckout {
    private static final String PACKAGE = "com.opentable";
    private static final String VIEW = PACKAGE + ":id/";
    private static final String CONFIRM = VIEW + "confirmation_continue_btn";
    private static final Set<String> CHECKOUT =
            Set.of(
                    "confirm_reservation_details",
                    "confirm_reservation_scroll_view",
                    "confirmation_container",
                    "confirmation_fragment",
                    "reservation_details_container");
    private static final Set<String> SUMMARY =
            Set.of("confirm_reservation_details", "reservation_details_container");
    private static final Pattern PARTY =
            Pattern.compile(
                    "(?iu)^(?:table for |party of"
                            + " )?([1-9][0-9]?)\\s*(?:people|person|guests?|人)?$");
    private static final String TIME_TEXT = "(?:上午|下午)?\\s*[0-9]{1,2}:[0-9]{2}(?:\\s*(?:AM|PM))?";
    private static final Pattern TIME =
            Pattern.compile("(?iu)^(?:(上午|下午)\\s*)?([0-9]{1,2}):([0-9]{2})(?:\\s*(AM|PM))?$");
    private static final Pattern DATETIME =
            Pattern.compile("(?iu)^(.+?)(?:[T·,]|\\s+(?:at\\s+)?|(?<=日))(" + TIME_TEXT + ")$");
    private static final Pattern SHORT_CHINESE_DATE =
            Pattern.compile("^([0-9]{1,2})月([0-9]{1,2})日$");
    private static final Pattern WEEKDAY =
            Pattern.compile(
                    "(?iu)^(?:mon(?:day)?|tue(?:sday)?|wed(?:nesday)?|thu(?:rsday)?|fri(?:day)?|sat(?:urday)?|sun(?:day)?),?\\s+");

    record Target(String restaurant, String address, LocalDate date, LocalTime time, int people) {}

    record Control(
            AccessibilityNodeInfo root,
            AccessibilityNodeInfo button,
            Rect bounds,
            String label,
            List<String> summary) {}

    private static final Set<String> CONFIRM_LABELS =
            Set.of(
                    "reserve",
                    "confirm reservation",
                    "complete reservation",
                    "confirm booking",
                    "complete booking",
                    "预订",
                    "立即预订",
                    "确认预订",
                    "完成预订");
    private static final Set<String> BLOCKED_IDS =
            Set.of(
                    "confirmation_gpay_btn",
                    "confirmation_payment_details",
                    "no_changes_btn",
                    "history_root",
                    "upcoming_reso_root");
    private static final Pattern MONEY_TERMS =
            Pattern.compile(
                    "(?iu)\\b(deposits?|fees?|penalt(?:y|ies)|charg(?:e|ed|es|ing)|prepay(?:ment)?|credit"
                        + " card|payment|commitment to pay|non.?refundable|cancellation policy)\\b"
                        + "|(?:USD|EUR|GBP|CAD|AUD|CNY)\\s*\\d|[$€£¥]\\s*\\d|订金|定金|押金|付款|支付|费用|罚金|收费");

    private DiningBookingCheckout() {}

    static Control verify(AccessibilityNodeInfo root, Target target, LocalDate provenDate)
            throws IOException {
        List<AccessibilityNodeInfo> controls =
                root.findAccessibilityNodeInfosByViewId(CONFIRM).stream()
                        .filter(node -> confirmControl(node, root.getWindowId(), true))
                        .toList();
        if (controls.isEmpty()) {
            List<AccessibilityNodeInfo> fallback = new ArrayList<>();
            findConfirmButtons(root, root.getWindowId(), 0, new int[1], fallback);
            controls = fallback;
        }
        if (controls.size() != 1) throw new IOException("OPENTABLE_CHECKOUT_NOT_VISIBLE");
        AccessibilityNodeInfo control = controls.get(0);
        boolean byId = CONFIRM.equals(control.getViewIdResourceName());
        if (!confirmControl(control, root.getWindowId(), byId))
            throw new IOException("OPENTABLE_CHECKOUT_NOT_VISIBLE");
        var summaries = new ArrayList<AccessibilityNodeInfo>();
        inspect(root, root.getWindowId(), 0, new int[1], summaries);
        var leaves =
                summaries.stream()
                        .filter(
                                node ->
                                        summaries.stream()
                                                .noneMatch(
                                                        other ->
                                                                !other.equals(node)
                                                                        && under(other, node)))
                        .toList();
        List<String> fields = new ArrayList<>();
        if (leaves.size() == 1) {
            collectSummary(leaves.get(0), fields, 0);
        } else if (leaves.isEmpty()) {
            collectFallbackSummary(root, fields, 0);
        } else {
            throw unavailable();
        }
        verifySummary(fields, target, provenDate);
        Rect bounds = new Rect();
        control.getBoundsInScreen(bounds);
        if (bounds.isEmpty()) throw unavailable();
        return new Control(root, control, bounds, buttonLabel(control), List.copyOf(fields));
    }

    static boolean click(Control expected) throws IOException {
        AccessibilityNodeInfo button = expected.button();
        boolean byId = CONFIRM.equals(button.getViewIdResourceName());
        if (!confirmControl(button, expected.root().getWindowId(), byId))
            throw new IOException("OPENTABLE_CHECKOUT_CONTROL_CHANGED");
        Rect bounds = new Rect();
        button.getBoundsInScreen(bounds);
        if (!expected.label().equals(buttonLabel(button)) || !expected.bounds().equals(bounds))
            throw new IOException("OPENTABLE_CHECKOUT_CONTROL_CHANGED");
        return button.performAction(AccessibilityNodeInfo.ACTION_CLICK);
    }

    private static boolean confirmControl(
            AccessibilityNodeInfo button, int window, boolean requireIdAndContainer) {
        return button.refresh()
                && button.isVisibleToUser()
                && button.getWindowId() == window
                && (!requireIdAndContainer || CONFIRM.equals(button.getViewIdResourceName()))
                && PACKAGE.contentEquals(button.getPackageName())
                && button.isClickable()
                && button.isEnabled()
                && (!requireIdAndContainer || inCheckout(button))
                && button.getActionList().stream()
                        .anyMatch(action -> action.getId() == AccessibilityNodeInfo.ACTION_CLICK)
                && CONFIRM_LABELS.contains(buttonLabel(button).toLowerCase(Locale.ROOT));
    }

    private static void findConfirmButtons(
            AccessibilityNodeInfo node,
            int window,
            int depth,
            int[] count,
            List<AccessibilityNodeInfo> out) {
        if (node == null || !node.isVisibleToUser() || depth > 40 || ++count[0] > 2_000) return;
        if (confirmControl(node, window, false)) {
            out.add(node);
            return;
        }
        for (int i = 0; i < node.getChildCount(); i++)
            findConfirmButtons(node.getChild(i), window, depth + 1, count, out);
    }

    private static String buttonLabel(AccessibilityNodeInfo node) {
        String own = label(node);
        if (!own.isEmpty()) return own;
        StringBuilder found = new StringBuilder();
        collectButtonText(node, found, 0);
        return found.toString().strip();
    }

    private static void collectButtonText(AccessibilityNodeInfo node, StringBuilder out, int depth) {
        if (node == null || !node.isVisibleToUser() || depth > 6) return;
        String own = label(node);
        if (!own.isEmpty()) {
            if (out.length() > 0) out.append(' ');
            out.append(own);
            return;
        }
        for (int i = 0; i < node.getChildCount(); i++)
            collectButtonText(node.getChild(i), out, depth + 1);
    }

    private static void collectFallbackSummary(
            AccessibilityNodeInfo node, List<String> fields, int depth) throws IOException {
        if (node == null || !node.isVisibleToUser() || depth > 25 || fields.size() >= 4) return;
        if (Set.of("dining_mode_header_seating", "confirmation_continue_btn").contains(id(node)))
            return;
        String text =
                DiningPollUi.value(node.getText()).replace('\u00a0', ' ').replace('\u202f', ' ');
        if (!text.isEmpty()) {
            if (node.isEditable() || text.length() > 350 || text.lines().count() != 1) return;
            String lower = text.toLowerCase(Locale.ROOT);
            if (lower.startsWith("what to know")
                    || lower.startsWith("important dining")
                    || lower.startsWith("any special requests")
                    || CONFIRM_LABELS.contains(lower)) return;
            fields.add(text);
            return;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            collectFallbackSummary(node.getChild(i), fields, depth + 1);
            if (fields.size() >= 4) return;
        }
    }

    private static boolean under(AccessibilityNodeInfo node, AccessibilityNodeInfo parent) {
        for (int i = 0; i < 40 && node != null; i++, node = node.getParent()) {
            if (parent.equals(node)) return true;
        }
        return false;
    }

    private static void collectSummary(AccessibilityNodeInfo node, List<String> fields, int depth)
            throws IOException {
        if (node == null || !node.isVisibleToUser()) return;
        if (depth > 25 || fields.size() >= 12) throw unavailable();
        if (Set.of("dining_mode_header_seating", "confirmation_continue_btn").contains(id(node)))
            return;
        String text =
                DiningPollUi.value(node.getText()).replace('\u00a0', ' ').replace('\u202f', ' ');
        if (!text.isEmpty()) {
            if (node.isEditable() || text.length() > 350 || text.lines().count() != 1)
                throw unavailable();
            fields.add(text);
            return;
        }
        for (int i = 0; i < node.getChildCount(); i++)
            collectSummary(node.getChild(i), fields, depth + 1);
    }

    /**
     * Only one structured summary can authorize the target; incidental or duplicate labels fail.
     */
    static void verifySummary(List<String> fields, Target target, LocalDate proof)
            throws IOException {
        if (fields.size() < 4
                || fields.size() > 5
                || !DiningRestaurantIdentity.sameName(target.restaurant(), fields.get(0)))
            throw unavailable();
        try {
            DiningPollReceiptTarget.verifyAddress(target.address(), fields.get(1));
        } catch (IOException changed) {
            throw unavailable();
        }
        List<String> when = new ArrayList<>();
        Integer party = null;
        for (String field : fields.subList(2, fields.size())) {
            Matcher count = PARTY.matcher(field);
            if (!count.matches()) {
                when.add(field);
                continue;
            }
            if (party != null) throw unavailable();
            party = Integer.parseInt(count.group(1));
        }
        if (party == null || party != target.people()) throw unavailable();
        String dateLabel;
        String timeLabel;
        if (when.size() == 1) {
            var combined = DATETIME.matcher(when.get(0));
            if (!combined.matches()) throw unavailable();
            dateLabel = combined.group(1).strip();
            timeLabel = combined.group(2).strip();
        } else if (when.size() == 2) {
            dateLabel = when.get(0);
            timeLabel = when.get(1);
        } else throw unavailable();
        LocalTime time = time(timeLabel);
        if (!target.time().equals(time)) throw unavailable();
        LocalDate full = fullDate(dateLabel);
        if (full != null) {
            if (!target.date().equals(full)) throw unavailable();
            return;
        }
        MonthDay partial = monthDay(dateLabel);
        if (partial == null) throw unavailable();
        DayOfWeek day = weekday(dateLabel);
        if (proof != null) {
            if (!target.date().equals(proof)
                    || !partial.equals(MonthDay.from(proof))
                    || (day != null && day != proof.getDayOfWeek())) throw unavailable();
            return;
        }
        // OpenTable's checkout header omits the year (e.g. "12月1日周二" or "Tue, Dec 1").
        // When both month/day AND weekday match target.date(), the year is uniquely pinned across
        // OpenTable's booking window; a date without a weekday still requires explicit dateProof.
        if (day == null
                || !partial.equals(MonthDay.from(target.date()))
                || day != target.date().getDayOfWeek()) throw unavailable();
    }

    private static DayOfWeek weekday(String label) {
        String trimmed = label.strip();
        Matcher zh = Pattern.compile("(?:周|星期)([一二三四五六日天])$").matcher(trimmed);
        if (zh.find()) {
            return switch (zh.group(1)) {
                case "一" -> DayOfWeek.MONDAY;
                case "二" -> DayOfWeek.TUESDAY;
                case "三" -> DayOfWeek.WEDNESDAY;
                case "四" -> DayOfWeek.THURSDAY;
                case "五" -> DayOfWeek.FRIDAY;
                case "六" -> DayOfWeek.SATURDAY;
                case "日", "天" -> DayOfWeek.SUNDAY;
                default -> null;
            };
        }
        Matcher en = WEEKDAY.matcher(trimmed);
        if (en.find()) {
            String prefix = en.group(0).strip().toLowerCase(Locale.ROOT);
            if (prefix.startsWith("mon")) return DayOfWeek.MONDAY;
            if (prefix.startsWith("tue")) return DayOfWeek.TUESDAY;
            if (prefix.startsWith("wed")) return DayOfWeek.WEDNESDAY;
            if (prefix.startsWith("thu")) return DayOfWeek.THURSDAY;
            if (prefix.startsWith("fri")) return DayOfWeek.FRIDAY;
            if (prefix.startsWith("sat")) return DayOfWeek.SATURDAY;
            if (prefix.startsWith("sun")) return DayOfWeek.SUNDAY;
        }
        return null;
    }

    private static LocalDate fullDate(String label) {
        LocalDate known = DiningPollDateProof.selectedDate(label);
        if (known != null) return known;
        for (String format : List.of("MMM d, uuuu", "EEE, MMM d, uuuu", "MMMM d uuuu")) {
            try {
                return LocalDate.parse(
                        label,
                        DateTimeFormatter.ofPattern(format, Locale.ENGLISH)
                                .withResolverStyle(java.time.format.ResolverStyle.STRICT));
            } catch (DateTimeException ignored) {
            }
        }
        return null;
    }

    private static MonthDay monthDay(String label) {
        Matcher chinese = SHORT_CHINESE_DATE.matcher(label.replaceFirst("(?:周|星期)[一二三四五六日天]$", ""));
        if (chinese.matches()) {
            try {
                return MonthDay.of(
                        Integer.parseInt(chinese.group(1)), Integer.parseInt(chinese.group(2)));
            } catch (DateTimeException invalid) {
                return null;
            }
        }
        String date = WEEKDAY.matcher(label).replaceFirst("");
        for (String format : List.of("MMM d", "MMMM d")) {
            try {
                return MonthDay.parse(
                        date,
                        DateTimeFormatter.ofPattern(format, Locale.ENGLISH)
                                .withResolverStyle(java.time.format.ResolverStyle.STRICT));
            } catch (DateTimeException ignored) {
            }
        }
        return null;
    }

    private static LocalTime time(String label) {
        Matcher time = TIME.matcher(label);
        if (!time.matches() || time.group(1) != null && time.group(4) != null) return null;
        int hour = Integer.parseInt(time.group(2));
        String period = time.group(1) != null ? time.group(1) : time.group(4);
        if (period != null) {
            if (hour < 1 || hour > 12) return null;
            hour = hour % 12 + ("下午".equals(period) || "PM".equalsIgnoreCase(period) ? 12 : 0);
        }
        try {
            return LocalTime.of(hour, Integer.parseInt(time.group(3)));
        } catch (DateTimeException invalid) {
            return null;
        }
    }

    private static IOException unavailable() {
        return new IOException("OPENTABLE_CHECKOUT_TARGET_UNVERIFIED");
    }

    private static boolean inCheckout(AccessibilityNodeInfo node) {
        for (int i = 0; i < 30 && node != null; i++, node = node.getParent()) {
            if (CHECKOUT.contains(id(node))) return true;
        }
        return false;
    }

    private static void inspect(
            AccessibilityNodeInfo node,
            int window,
            int depth,
            int[] count,
            List<AccessibilityNodeInfo> summaries)
            throws IOException {
        if (node == null || !node.isVisibleToUser()) return;
        if (window != node.getWindowId()
                || !PACKAGE.contentEquals(node.getPackageName())
                || depth > 40
                || ++count[0] > 2_000) throw new IOException("OPENTABLE_CHECKOUT_NOT_VISIBLE");
        if (requiresReview(
                        id(node),
                        DiningPollUi.value(node.getText()),
                        DiningPollUi.value(node.getContentDescription())))
            throw new IOException("OPENTABLE_TERMS_REQUIRE_USER_REVIEW");
        if (SUMMARY.contains(id(node))) summaries.add(node);
        for (int i = 0; i < node.getChildCount(); i++)
            inspect(node.getChild(i), window, depth + 1, count, summaries);
    }

    static boolean requiresReview(String id, String text, String description) {
        return BLOCKED_IDS.contains(id)
                || MONEY_TERMS.matcher(text).find()
                || MONEY_TERMS.matcher(description).find();
    }

    private static String label(AccessibilityNodeInfo node) {
        String text = DiningPollUi.value(node.getText());
        return text.isEmpty() ? DiningPollUi.value(node.getContentDescription()) : text;
    }

    private static String id(AccessibilityNodeInfo node) {
        String id = node.getViewIdResourceName();
        return id != null && id.startsWith(VIEW) ? id.substring(VIEW.length()) : "";
    }
}
