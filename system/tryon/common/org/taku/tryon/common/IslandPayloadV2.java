// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.common;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Data only. SystemUI uses the notification's small icon and resolves the action IDs in its extras. */
public final class IslandPayloadV2 {
    public static final String EXTRA = "taku.island.v2";
    public static final String ACTIONS = "taku.island.actions";
    public static final int TIMEOUT_SECONDS = 120;

    private IslandPayloadV2() {}

    public static String build(String compact, String title, String body, List<String> actionIds, boolean alert) {
        String primary = actionIds == null || actionIds.isEmpty() ? null : actionIds.get(0);
        return build(compact, title, body, actionIds, primary, alert);
    }

    public static String build(String compact, String title, String body, List<String> actionIds,
            String primaryActionId, boolean alert) {
        return build(compact, title, body, actionIds, primaryActionId, alert, TIMEOUT_SECONDS);
    }

    public static String build(String compact, String title, String body, List<String> actionIds,
            String primaryActionId, boolean alert, int timeoutSeconds) {
        return build(compact, title, body, actionIds, primaryActionId, alert, timeoutSeconds, false);
    }

    static String build(String compact, String title, String body, List<String> actionIds,
            String primaryActionId, boolean alert, int timeoutSeconds, boolean inProgress) {
        if (timeoutSeconds < 1 || timeoutSeconds > TIMEOUT_SECONDS)
            throw new IllegalArgumentException("invalid_island_timeout");
        validateActions(actionIds, primaryActionId);
        try {
            JSONObject text = new JSONObject().put("type", "text").put("text", bounded(compact, 16, "Try-on"));
            JSONObject card = new JSONObject().put("template", inProgress ? "progress" : "basic")
                    .put("title", bounded(title, 80, "Try-on")).put("body", bounded(body, 1000, ""))
                    .put("actions", new JSONArray(actionIds));
            if (inProgress) card.put("progress", new JSONObject()); // No invented percentage.
            if (primaryActionId != null && !primaryActionId.isEmpty()) card.put("primaryAction", primaryActionId);
            // Highlighting a button never makes a tap on the capsule or the card body invoke it.
            String wire = new JSONObject().put("version", 2).put("compact", new JSONObject().put("b", text))
                    .put("expanded", card).put("tap", "expand").put("alert", alert)
                    .put("timeoutS", timeoutSeconds).toString();
            if (wire.getBytes(StandardCharsets.UTF_8).length > 8192)
                throw new IllegalArgumentException("island_payload_too_large");
            return wire;
        } catch (JSONException invalid) {
            throw new IllegalArgumentException("invalid_island_payload", invalid);
        }
    }

    static void validateActions(List<String> actionIds, String primaryActionId) {
        if (actionIds == null || actionIds.size() > 4) throw new IllegalArgumentException("invalid_notification");
        Set<String> seen = new HashSet<>();
        for (String id : actionIds) {
            if (id == null || !id.matches("[a-z][a-z0-9_]{0,31}"))
                throw new IllegalArgumentException("invalid_notification_action");
            if (!seen.add(id)) throw new IllegalArgumentException("duplicate_notification_action");
        }
        if (primaryActionId != null && !primaryActionId.isEmpty() && !seen.contains(primaryActionId))
            throw new IllegalArgumentException("missing_primary_action");
    }

    static String bounded(String text, int maximum, String fallback) {
        if (text == null || text.isBlank()) return fallback;
        return text.codePointCount(0, text.length()) <= maximum
                ? text : text.substring(0, text.offsetByCodePoints(0, maximum));
    }
}
