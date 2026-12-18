package org.agentos.assistant;

import com.android.systemui.taku.island.IslandPayload;
import org.json.JSONObject;

/** Exercise the notification's exact JSON with the current SystemUI parser. */
public final class AppBudgetNotificationTest {
    public static void main(String[] args) throws Exception {
        check("Instagram", 30, true, "Instagram");
        check("YouTube", 1, false, "YouTube");
        check("✨📚".repeat(100), 1440, false, "✨📚");
        check("\n\u202e\t", 1440, true, "test.app");
        System.out.println("AppBudgetNotificationTest passed");
    }

    private static void check(String label, int minutes, boolean zh, String expected) throws Exception {
        JSONObject payload = AppBudgetNotification.payload(label, "test.app", minutes, zh);
        var publisher = new IslandPayload.Publisher("org.agentos.assistant", true);
        var result = IslandPayload.parse(payload.toString(), publisher);
        if (!result.isValid()) throw new AssertionError(result.error);
        JSONObject card = result.payload.getJSONObject("expanded");
        String pill = result.payload.getJSONObject("compact").getJSONObject("b").getString("text");
        if (!pill.contains(expected) || !pill.contains(Integer.toString(minutes))
                || !result.payload.getBoolean("alert") || result.payload.getInt("timeoutS") != 60
                || !card.getString("title").contains(expected)
                || !card.getString("body").contains(Integer.toString(minutes))
                || card.has("actions") || card.has("tapAction")) {
            throw new AssertionError(result.payload);
        }
    }
}
