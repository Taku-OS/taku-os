package org.agentos.lab;

import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/** Evidence contracts shared by social apps. Evaluation proposes routes; it never acts on an app. */
public final class ContentSignals {
    static final long DAY = 86_400_000L;
    static String text(JSONObject in, String key, int max) {
        Object raw = in.opt(key);
        if (!(raw instanceof String s) || s.isBlank() || s.length() > max || s.chars().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("CONTENT_FIELD_INVALID:" + key);
        return s;
    }
    static long number(JSONObject in, String key, long min, long max) {
        Object raw = in.opt(key);
        if (!(raw instanceof Number n) || !Double.isFinite(n.doubleValue()) || n.doubleValue() != n.longValue()
                || n.longValue() < min || n.longValue() > max) throw new IllegalArgumentException("CONTENT_FIELD_INVALID:" + key);
        return n.longValue();
    }
    /** Only usage accounting accepts arbitrary app IDs. Post evidence stays Instagram-only. */
    public static String usagePackage(JSONObject in) {
        String value = text(in, "packageName", 120);
        if (!value.matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+"))
            throw new IllegalArgumentException("INVALID_APP_PACKAGE");
        return value;
    }
    static String pkg(JSONObject in) {
        String value = text(in, "packageName", 120);
        if (!"com.instagram.android".equals(value)) throw new IllegalArgumentException("INVALID_APP_PACKAGE");
        return value;
    }
    static JSONObject evidence(JSONObject in, long now, long maxAge) throws Exception {
        String ref = text(in, "ref", 180);
        if (!ref.matches("[A-Za-z0-9_.:/-]+")) throw new IllegalArgumentException("CONTENT_EVIDENCE_REF_INVALID");
        long at = number(in, "observedAt", Math.max(1, now - maxAge), now);
        String quote = text(in, "quote", 400);
        return new JSONObject().put("ref", ref).put("observedAt", at).put("quote", quote)
                .put("provenance", "caller_observation_not_independently_verified");
    }
    static JSONObject entities(JSONObject in, long now) throws Exception {
        String pkg = pkg(in); JSONArray entities = in.getJSONArray("entities"), out = new JSONArray();
        if (entities.length() > 20) throw new IllegalArgumentException("CONTENT_TOO_MANY_ENTITIES");
        for (int i = 0; i < entities.length(); i++) {
            JSONObject e = entities.getJSONObject(i); String type = text(e, "type", 30), label = text(e, "label", 120);
            JSONObject proof = evidence(e.getJSONObject("evidence"), now, 7 * DAY);
            if (!proof.getString("quote").contains(label)) throw new IllegalArgumentException("CONTENT_ENTITY_UNSUPPORTED_BY_QUOTE");
            String route = switch (type) {
                case "product" -> "search_compare";
                case "place", "restaurant" -> "maps_search";
                case "music" -> "music_search";
                case "knowledge" -> "notebook";
                default -> throw new IllegalArgumentException("CONTENT_ENTITY_TYPE_INVALID");
            };
            out.put(new JSONObject().put("type", type).put("label", label).put("route", route).put("evidence", proof)
                    .put("classification", "caller_inference").put("saveRoute", "notebook_lists_then_user_rule"));
        }
        return new JSONObject().put("packageName", pkg).put("entities", out).put("actionsPerformed", false);
    }
    public static JSONObject budget(JSONObject in, long now) throws Exception {
        String pkg = usagePackage(in); JSONObject usage = in.getJSONObject("usage"), policy = in.getJSONObject("policy");
        if (!pkg.equals(usage.optString("packageName"))) throw new IllegalArgumentException("CONTENT_USAGE_PACKAGE_MISMATCH");
        String policyRef = text(policy, "userRuleRef", 180);
        long from = number(usage, "from", 1, now), to = number(usage, "to", from + 1, now);
        if (to < now - 60_000 || to - from > 31 * DAY) throw new IllegalArgumentException("CONTENT_USAGE_STALE");
        long used = number(usage, "foregroundMs", 0, to - from), session = number(usage, "sessionMs", 0, 32 * DAY);
        String coverage = text(usage, "coverage", 30);
        if (!Set.of("complete", "lower_bound").contains(coverage)) throw new IllegalArgumentException("CONTENT_USAGE_UNAVAILABLE");
        JSONArray reasons = new JSONArray(), contentEvidence = new JSONArray();
        if (policy.has("windowBudgetMs") && used >= number(policy, "windowBudgetMs", 1, 31 * DAY)) reasons.put("window_budget");
        return new JSONObject().put("packageName", pkg).put("userRuleRef", policyRef).put("from", from).put("to", to)
                .put("foregroundMs", used).put("sessionMs", session).put("coverage", coverage).put("reasons", reasons).put("contentEvidence", contentEvidence)
                .put("usageProvenance", "caller_supplied_app_usage; trusted producer must use actual query result")
                .put("status", reasons.length() > 0 ? "remind" : coverage.equals("complete") ? "within_budget" : "incomplete_observation")
                .put("suggestion", reasons.length() > 0 ? "Offer a break or a user-approved change of content; do not alter recommendations automatically." : "none")
                .put("actionsPerformed", false);
    }
}
