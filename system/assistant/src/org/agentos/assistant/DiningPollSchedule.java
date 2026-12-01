package org.agentos.assistant;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;

/** Independently known reservation details. An omitted field stays available for user input. */
record DiningPollSchedule(LocalDate date, LocalTime time, ZoneId zone, Integer people) {
    static final DiningPollSchedule EMPTY = new DiningPollSchedule(null, null, null, null);

    private static final Pattern SUMMARY =
            Pattern.compile(
                    "^Booking details: ([0-9]{4}-[0-9]{2}-[0-9]{2}) · ([0-9]{2}:[0-9]{2}) ·"
                        + " ([A-Za-z0-9_+/-]+) · ([1-9][0-9]?) guests$",
                    Pattern.MULTILINE);
    private static final Pattern LEGACY_PARTY =
            Pattern.compile(
                    "(?<![0-9.])([1-9][0-9]?)\\s*人\\s*(?:早餐|午餐|晚餐|聚餐|用餐)"
                            + "|\\bparty of ([1-9][0-9]?)\\b"
                            + "|(?<![0-9.])([1-9][0-9]?)\\s+(?:people|guests)\\b",
                    Pattern.CASE_INSENSITIVE);
    private static final Pattern UNCERTAIN_PARTY =
            Pattern.compile(
                    "(?:[~～]|[0-9]\\s*(?:[-–—]|\\bto|\\bor|至|到|或)|\\b(?:about|approximately|"
                            + "around|at least|at most|more than|less than|up to)|约|至少|最多|至多|多于|少于|"
                            + "超过|不到|大概|将近)\\s*$",
                    Pattern.CASE_INSENSITIVE);
    private static final Pattern NEW_YORK_ADDRESS =
            Pattern.compile(
                    ",\\s*(?:NY|New York)(?:\\s+[0-9]{5}(?:-[0-9]{4})?)?"
                            + "(?:,\\s*(?:USA|United States))?\\s*$",
                    Pattern.CASE_INSENSITIVE);
    private static final Set<String> SCHEDULE_FIELDS = Set.of("date", "time", "zone", "people");

    /** The completed, exact source reply has already been verified by DiningPollSendSource. */
    static DiningPollSchedule fromCard(JSONObject card, Instant now) throws Exception {
        JSONArray blocks = card.getJSONArray("blocks");
        String primaryOption = firstCandidateId(blocks);
        if (primaryOption != null) {
            JSONObject fields = new JSONObject();
            Set<String> seen = new HashSet<>();
            boolean companionSeen = false;
            for (int i = 0; i < blocks.length(); i++) {
                JSONObject block = blocks.getJSONObject(i);
                JSONObject config = block.optJSONObject("config");
                if (!"collection".equals(block.optString("kind"))
                        || config == null || !primaryOption.equals(config.optString("group")))
                    continue;
                if (companionSeen || !"list".equals(config.optString("layout"))) return EMPTY;
                companionSeen = true;
                JSONArray rows = block.getJSONArray("items");
                for (int j = 0; j < rows.length(); j++) {
                    JSONObject row = rows.getJSONObject(j);
                    String id = row.optString("id");
                    if (!id.startsWith("booking-")) continue;
                    String field = id.substring("booking-".length());
                    if (!SCHEDULE_FIELDS.contains(field)) continue;
                    if (!seen.add(field)) fields.remove(field);
                    else {
                        Object value = bookingValue(field, row.optJSONObject("value"));
                        if (value != null) fields.put(field, value);
                    }
                }
            }
            if (!seen.isEmpty()) return read(fields);
        }
        String summary = card.optString("summary");
        DiningPollSchedule legacy = prefill(summary, now);
        if (legacy.complete() || summary.length() > 4_000 || SUMMARY.matcher(summary).find())
            return legacy;
        return new DiningPollSchedule(null, null, null, legacyParty(summary));
    }

    private static String firstCandidateId(JSONArray blocks) throws Exception {
        Set<String> rowIds = new HashSet<>();
        for (int i = 0; i < blocks.length(); i++) {
            JSONObject block = blocks.getJSONObject(i);
            JSONArray rows = block.optJSONArray("items");
            if (!"collection".equals(block.optString("kind")) || rows == null) continue;
            for (int j = 0; j < rows.length(); j++) rowIds.add(rows.getJSONObject(j).optString("id"));
        }
        JSONArray primary = null;
        for (int i = 0; i < blocks.length(); i++) {
            JSONObject block = blocks.getJSONObject(i);
            JSONObject config = block.optJSONObject("config");
            if (!"collection".equals(block.optString("kind"))
                    || (config != null && rowIds.contains(config.optString("group")))) continue;
            if (primary != null) return null;
            primary = block.optJSONArray("items");
        }
        if (primary == null || primary.length() == 0) return null;
        String id = primary.getJSONObject(0).optString("id");
        if (!id.matches("[a-z0-9-]{1,64}")) return null;
        for (int i = 1; i < primary.length(); i++) {
            if (id.equals(primary.getJSONObject(i).optString("id"))) return null;
        }
        return id;
    }

    private static Object bookingValue(String field, JSONObject tagged) {
        if (tagged == null) return null;
        Object value = tagged.opt("value");
        if (field.equals("people")) {
            if ("number".equals(tagged.optString("type"))
                    && value instanceof Number count
                    && count.doubleValue() == count.intValue()
                    && count.intValue() >= 1 && count.intValue() <= 99) return count.intValue();
            return null;
        }
        if (!(value instanceof String text) || !"text".equals(tagged.optString("type"))) return null;
        return switch (field) {
            case "date" -> text.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}") ? text : null;
            case "time" -> text.matches("[0-9]{2}:[0-9]{2}") ? text : null;
            case "zone" -> text;
            default -> null;
        };
    }

    private static Integer legacyParty(String summary) {
        var matches = LEGACY_PARTY.matcher(summary);
        Integer people = null;
        while (matches.find()) {
            if (UNCERTAIN_PARTY.matcher(summary.substring(0, matches.start())).find()) return null;
            String value = matches.group(1);
            if (value == null) value = matches.group(2);
            if (value == null) value = matches.group(3);
            int count = Integer.parseInt(value);
            if (people != null && people != count) return null;
            people = count;
        }
        return people;
    }

    static DiningPollSchedule prefill(String summary, Instant now) {
        if (summary.length() > 4_000) return EMPTY;
        var match = SUMMARY.matcher(summary);
        if (!match.find()) return EMPTY;
        try {
            String zone = match.group(3);
            if (!ZoneId.getAvailableZoneIds().contains(zone)) return EMPTY;
            DiningPollSchedule schedule =
                    new DiningPollSchedule(
                            LocalDate.parse(match.group(1)),
                            LocalTime.parse(match.group(2)),
                            ZoneId.of(zone),
                            Integer.parseInt(match.group(4)));
            if (match.find() || !schedule.when().toInstant().isAfter(now)) return EMPTY;
            return schedule;
        } catch (DateTimeException invalid) {
            return EMPTY;
        }
    }

    static DiningPollSchedule from(ZonedDateTime when, int people) {
        return new DiningPollSchedule(
                when.toLocalDate(), when.toLocalTime(), when.getZone(), people);
    }

    static DiningPollSchedule forWatch(JSONObject watch, String address) {
        DiningPollSchedule known = read(watch.optJSONObject("bookingSchedule"));
        // Older watches stored a complete schedule directly in the meal.
        JSONObject state = watch.optJSONObject("state");
        JSONObject meal = state == null ? null : state.optJSONObject("meal");
        if (meal != null && meal.has("when") && meal.has("people")) {
            try {
                known = from(ZonedDateTime.parse(meal.getString("when")), meal.getInt("people"));
            } catch (Exception ignored) {
                // Keep independently known fields if the legacy meal is unreadable.
            }
        }
        return known.forAddress(address);
    }

    static DiningPollSchedule read(JSONObject fields) {
        if (fields == null) return EMPTY;
        LocalDate date = null;
        LocalTime time = null;
        ZoneId zone = null;
        Integer people = null;
        try {
            date = LocalDate.parse(fields.getString("date"));
        } catch (Exception missing) {
        }
        try {
            time = LocalTime.parse(fields.getString("time"));
        } catch (Exception missing) {
        }
        try {
            String id = fields.getString("zone");
            if (ZoneId.getAvailableZoneIds().contains(id)) zone = ZoneId.of(id);
        } catch (Exception missing) {
        }
        if (fields.opt("people") instanceof Integer count && count >= 1 && count <= 99)
            people = count;
        return new DiningPollSchedule(date, time, zone, people);
    }

    JSONObject fields() throws Exception {
        return new JSONObject()
                .put("date", date == null ? null : date.toString())
                .put("time", time == null ? null : time.toString())
                .put("zone", zone == null ? null : zone.getId())
                .put("people", people);
    }

    boolean complete() {
        return date != null && time != null && zone != null && people != null;
    }

    DiningPollSchedule forAddress(String address) {
        // Use only a verified street address with an unambiguous New York state suffix.
        // Other locations continue to require a known IANA zone or user selection.
        if (!NEW_YORK_ADDRESS.matcher(address).find()) return this;
        ZoneId local = ZoneId.of("America/New_York");
        if (zone == null) return new DiningPollSchedule(date, time, local, people);
        if (zone.getRules().equals(local.getRules())) return this;
        // A date and time stated in a conflicting zone cannot authorize a local booking.
        return new DiningPollSchedule(null, null, local, people);
    }

    ZonedDateTime when() {
        if (date == null || time == null || zone == null)
            throw new DateTimeException("Booking time is incomplete");
        LocalDateTime local = LocalDateTime.of(date, time);
        var offsets = zone.getRules().getValidOffsets(local);
        if (offsets.size() != 1) throw new DateTimeException("Booking time is ambiguous");
        return ZonedDateTime.ofStrict(local, offsets.get(0), zone);
    }

    DiningPollSchedule availableAt(Instant now) {
        if (date == null) return this;
        ZoneId todayZone = zone == null ? ZoneId.of("UTC") : zone;
        LocalDate today = LocalDate.ofInstant(now, todayZone);
        if (date.isBefore(zone == null ? today.minusDays(1) : today))
            return new DiningPollSchedule(null, time, zone, people);
        if (time != null && zone != null) {
            try {
                if (!when().toInstant().isAfter(now))
                    return new DiningPollSchedule(null, time, zone, people);
            } catch (DateTimeException invalid) {
                return new DiningPollSchedule(date, null, zone, people);
            }
        }
        return this;
    }

    DiningPollSchedule merge(DiningPollSchedule source) {
        return new DiningPollSchedule(
                date == null ? source.date : date,
                time == null ? source.time : time,
                zone == null ? source.zone : zone,
                people == null ? source.people : people);
    }

    boolean agreesWith(ZonedDateTime when, int party) {
        return (date == null || date.equals(when.toLocalDate()))
                && (time == null || time.equals(when.toLocalTime()))
                && (zone == null || zone.equals(when.getZone()))
                && (people == null || people == party);
    }
}
