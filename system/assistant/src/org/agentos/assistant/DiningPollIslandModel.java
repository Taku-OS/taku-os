package org.agentos.assistant;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;

/** Data for the public SystemUI v2 basic card; owns only booking copy and actions. */
final class DiningPollIslandModel {
    static JSONObject presentation(JSONObject watch, boolean failed) throws Exception {
        JSONObject state = watch.getJSONObject("state"), meal = state.getJSONObject("meal");
        String key = DiningPollConfirmationState.offer(watch);
        if (key.isEmpty() || !watch.optBoolean("active", true))
            throw new IOException("REQUEST_EXPIRED");
        String option = state.getJSONObject("offer").getString("restaurant");
        JSONObject addresses = watch.optJSONObject("bookingAddresses");
        String address = addresses == null ? "" : addresses.optString(option);
        DiningPollSchedule known = DiningPollSchedule.forWatch(watch, address);
        JSONObject actions = new JSONObject();
        String title, revision = "";
        if (failed) {
            JSONObject record = watch.getJSONObject("confirmation");
            if (!key.equals(record.optString("key"))
                    || !"failed".equals(record.optString("status"))
                    || record.optBoolean("dismissed")) throw new IOException("REQUEST_EXPIRED");
            revision = DiningPollConfirmationState.uiRevision(record);
            title = record.optString("message", "The reservation has not started.");
            if (record.optBoolean("retryable") && !DiningPollConfirmationState.submitted(watch))
                actions.put("details", "Review booking");
            actions.put("dismiss", "Dismiss");
        } else {
            if (!DiningPollConfirmationState.mayOffer(watch, key))
                throw new IOException("REQUEST_EXPIRED");
            String name = null;
            JSONArray options = meal.getJSONArray("restaurants");
            for (int i = 0; i < options.length(); i++)
                if (option.equals(options.getJSONObject(i).getString("id")))
                    name = options.getJSONObject(i).getString("name");
            if (name == null) throw new IOException("INVALID_STORED_TARGET");
            title = "Book " + name + "?";
            actions.put(
                            "details", known.complete() ? "Review booking" : "Enter booking details")
                    .put("decline", "Not now");
        }
        String schedule = summary(known, address);
        String token =
                "dining:"
                        + watch.getString("id")
                        + ":"
                        + key
                        + ":"
                        + (failed ? "failed:" + revision : "offer");
        JSONArray ids = new JSONArray();
        for (String id : new String[] {"book", "details", "decline", "retry", "dismiss"})
            if (actions.has(id)) ids.put(id);
        int titleEnd = Math.min(80, title.length());
        if (titleEnd > 0 && Character.isHighSurrogate(title.charAt(titleEnd - 1))) titleEnd--;
        JSONObject expanded =
                new JSONObject()
                        .put("template", "basic")
                        .put("title", title.substring(0, titleEnd))
                        .put("body", title + "\n" + schedule)
                        .put("actions", ids.put("open"))
                        .put("primaryAction", ids.getString(0))
                        .put("tapAction", "open");
        JSONObject payload =
                new JSONObject()
                        .put("version", 2)
                        .put("expanded", expanded)
                        .put("timeoutS", 28_800);
        return new JSONObject()
                .put("watchId", watch.getString("id"))
                .put("key", key)
                .put("failed", failed)
                .put("revision", revision)
                .put("threadId", meal.getString("sourceThreadId"))
                .put("token", token)
                .put("actions", actions)
                .put("payload", payload);
    }

    private static String summary(DiningPollSchedule known, String address) {
        if (known.complete()) {
            return (address.isBlank() ? "" : address + "\n")
                    + known.date() + " " + known.time() + " " + known.zone()
                    + " · " + known.people() + " guests";
        }
        var details = new ArrayList<String>(4);
        if (known.date() != null) details.add(known.date().toString());
        if (known.time() != null) details.add(known.time().toString());
        if (known.zone() != null) details.add(known.zone().toString());
        if (known.people() != null) details.add(known.people() + " guests");
        String fields = details.isEmpty() ? "" : String.join(" · ", details) + "\n";
        return fields + missingDetails(known);
    }

    private static String missingDetails(DiningPollSchedule known) {
        var missing =
                DiningPollBookingForm.missing(known).stream()
                        .map(field -> field.label.toLowerCase(java.util.Locale.ROOT))
                        .toList();
        return missing.isEmpty()
                ? "Review booking details."
                : "To book, add " + String.join(", ", missing) + ".";
    }

    static void validateAction(JSONObject watch, String key, String action, String revision)
            throws Exception {
        if (key == null
                || action == null
                || !key.equals(DiningPollConfirmationState.offer(watch))
                || !watch.optBoolean("active", true)) throw new IOException("REQUEST_EXPIRED");
        if (action.equals("details")) {
            if (revision == null) throw new IOException("REQUEST_EXPIRED");
            if (!revision.isEmpty()) {
                JSONObject record = watch.optJSONObject("confirmation");
                if (record == null
                        || !DiningPollConfirmationState.uiRevision(record).equals(revision))
                    throw new IOException("REQUEST_EXPIRED");
            }
            DiningPollConfirmationState.validate(watch, key, !revision.isEmpty());
            return;
        }
        if (action.equals("book") || action.equals("decline")) {
            DiningPollConfirmationState.validate(watch, key, false);
            return;
        }
        if (!action.equals("retry") && !action.equals("dismiss"))
            throw new IOException("INVALID_DINING_ACTION");
        JSONObject record = watch.getJSONObject("confirmation");
        if (!key.equals(record.optString("key"))
                || !"failed".equals(record.optString("status"))
                || record.optBoolean("dismissed")
                || !DiningPollConfirmationState.uiRevision(record).equals(revision))
            throw new IOException("REQUEST_EXPIRED");
        if (action.equals("retry")) {
            if (!record.optBoolean("retryable"))
                throw new IOException("CONFIRMATION_RETRY_UNAVAILABLE");
            DiningPollConfirmationState.validate(watch, key, true);
        }
    }
}
