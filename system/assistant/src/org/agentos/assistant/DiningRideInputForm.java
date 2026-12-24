package org.agentos.assistant;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;

/** Pure exit-action and restaurant-zone picker seeding logic for {@link DiningRideInputActivity}. */
final class DiningRideInputForm {
    private DiningRideInputForm() {}

    enum ExitTrigger {
        HEADER_BACK,
        SYSTEM_BACK,
        CANCEL_BUTTON
    }

    enum ExitAction {
        IGNORE,
        FINISH,
        SAVE_AND_FINISH,
        SAVE_AND_CANCEL
    }

    static ExitAction exitAction(
            ExitTrigger trigger, boolean busy, boolean finished, boolean inputCommitted) {
        if (finished || inputCommitted) return ExitAction.FINISH;
        if (busy) return ExitAction.IGNORE;
        return trigger == ExitTrigger.CANCEL_BUTTON
                ? ExitAction.SAVE_AND_CANCEL
                : ExitAction.SAVE_AND_FINISH;
    }

    static ZoneId parseZone(String zoneId) {
        if (zoneId != null && !zoneId.isBlank()) {
            try {
                return ZoneId.of(zoneId.trim());
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    static LocalDateTime pickerSeed(String departureText, ZoneId restaurantZone, Instant now) {
        if (departureText != null && !departureText.isBlank()) {
            try {
                return LocalDateTime.parse(departureText.trim());
            } catch (Exception ignored) {
            }
        }
        ZoneId zone = restaurantZone != null ? restaurantZone : ZoneId.systemDefault();
        ZonedDateTime fallback = now.plus(45, ChronoUnit.MINUTES).atZone(zone);
        if (fallback.getSecond() != 0 || fallback.getNano() != 0) {
            fallback = fallback.plusMinutes(1);
        }
        fallback = fallback.withSecond(0).withNano(0);
        int rem = fallback.getMinute() % 5;
        if (rem != 0) fallback = fallback.plusMinutes(5 - rem);
        return fallback.toLocalDateTime();
    }
}
