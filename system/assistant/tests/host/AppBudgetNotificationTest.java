package org.agentos.assistant;

import com.android.systemui.taku.island.IslandPayload;
import org.json.JSONObject;

/** Exercise the notification's exact JSON with the current SystemUI parser. */
public final class AppBudgetNotificationTest {
    public static void main(String[] args) throws Exception {
        check("Instagram", 1, false, "Instagram");
        check("Instagram", 30, true, "Instagram");
        check("X", 1440, false, "X");
        check("微信", 120, true, "微信");
        check("WWWWWWWWWWWWWWWWWWWW", 999, false, "WWWW");
        check("非常非常长的应用名称和后缀", 1440, true, "非常非常");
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
        String prefix = minutes + (zh ? "分钟 " : "m ");
        if (!pill.startsWith(prefix + expected) || pill.codePointCount(0, pill.length()) > 16
                || !result.payload.getBoolean("alert") || result.payload.getInt("timeoutS") != 60
                || !card.getString("title").contains(expected)
                || (!label.isBlank() && label.length() < 48 && label.indexOf('\n') == -1
                    && !card.getString("title").startsWith(label + " · "))
                || !card.getString("body").contains(Integer.toString(minutes))
                || card.has("actions") || card.has("tapAction")) {
            throw new AssertionError(result.payload);
        }
    }
}
