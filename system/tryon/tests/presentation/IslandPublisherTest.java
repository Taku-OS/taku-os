// SPDX-License-Identifier: Apache-2.0
import android.app.Notification;
import android.app.PendingIntent;
import android.content.Context;
import android.os.Bundle;
import com.android.systemui.taku.island.IslandPayload;
import java.util.List;
import org.json.JSONObject;
import org.taku.tryon.common.IslandPayloadV2;
import org.taku.tryon.common.IslandPublisher;
import org.taku.tryon.common.IslandPublisher.Action;

public final class IslandPublisherTest {
    private static int checks;
    private static void check(boolean value, String message) {
        checks++;
        if (!value) throw new AssertionError(message);
    }
    private static void rejected(Runnable request) {
        try { request.run(); throw new AssertionError("unsafe action accepted"); }
        catch (IllegalArgumentException expected) { checks++; }
    }
    private static JSONObject parse(String pkg, String json, int timeoutSeconds) {
        IslandPayload.Result result = IslandPayload.parse(json, new IslandPayload.Publisher(pkg, true));
        check(result.isValid(), "SystemUI rejected " + result.error);
        JSONObject root = result.payload;
        check(root.getInt("version") == 2 && root.getInt("timeoutS") == timeoutSeconds, "bounded v2 activity");
        check("expand".equals(root.getString("tap")) && !root.getJSONObject("expanded").has("tapAction"),
                "a tap never accepts consent or retries");
        return root;
    }
    private static JSONObject posted(Notification n, List<Action> actions) {
        check(n.icon == 19, "the observer publishes the Taku small icon");
        check(n.ongoing && n.timeout == 120000 && n.actions.size() == actions.size(), "bounded notification");
        JSONObject root = parse("org.agentos.shopping", (String)n.extras.get("taku.island.v2"), 120);
        JSONObject card = root.getJSONObject("expanded");
        Bundle intents = (Bundle)n.extras.get("taku.island.actions");
        check(intents.size() == actions.size() && card.getJSONArray("actions").length() == actions.size(),
                "all actions have corresponding notification extras");
        for (int i = 0; i < actions.size(); i++) {
            Action a = actions.get(i);
            check(card.getJSONArray("actions").getString(i).equals(a.id())
                    && intents.get(a.id()) == n.actions.get(i) && n.actions.get(i).intent() == a.intent(),
                    "SystemUI and notification share the original ordered action " + a.id());
        }
        return root;
    }
    public static void main(String[] args) {
        Context context = new Context();
        String pkg = context.getPackageName();
        PendingIntent open = new PendingIntent(pkg, context.uid);
        IslandPublisher publisher = new IslandPublisher(context, "live_outfit", "Live outfit recognition");
        Action close = new Action("close", "Close", new PendingIntent(pkg, context.uid));
        Action cancel = new Action("cancel", "Cancel", new PendingIntent(pkg, context.uid));
        Action select = new Action("select", "Select outfit", new PendingIntent(pkg, context.uid));
        Action retry = new Action("retry", "Retry", new PendingIntent(pkg, context.uid));
        check(publisher.post("live", "Matching…", "Matching…", "Checking the top", true, List.of(cancel),
                null, null, false, "cancel"), "publish matching");
        JSONObject matching = posted(context.manager.posted, List.of(cancel));
        check(context.manager.posted.open == null && context.manager.posted.delete == cancel.intent()
                && !matching.getJSONObject("expanded").has("primaryAction"), "cancel only on explicit action or dismissal");
        check(!matching.getBoolean("alert") && matching.getJSONObject("expanded").has("progress"),
                "quiet progress is indeterminate");
        List<Action> choices = List.of(select, retry, close);
        check(publisher.post("live", "Select outfit", "Select outfit", "Choose a top", true, choices,
                "select", null, true, "close"), "publish choice");
        check(context.manager.posted.delete == close.intent(), "swipe closes a choice");
        rejected(() -> publisher.post("live", "x", "x", "x", true, choices, "select", null, true, "retry"));
        rejected(() -> publisher.post("live", "x", "x", "x", true, choices, "select", null, true, "cancel"));
        JSONObject prompt = posted(context.manager.posted, choices);
        check(prompt.getBoolean("alert") && "select".equals(prompt.getJSONObject("expanded").getString("primaryAction")),
                "action required");
        String invitation = IslandPayloadV2.build("Try on?", "Try this outfit?", "Cloud AI",
                List.of("cancel", "accept"), "accept", true, 60);
        JSONObject offer = parse("org.agentos.proactivity", invitation, 60).getJSONObject("expanded");
        check("accept".equals(offer.getString("primaryAction")) && "cancel".equals(offer.getJSONArray("actions").getString(0)),
                "highlighting accept leaves decline first");
        String longText = "👚".repeat(90);
        JSONObject bounded = parse(pkg, IslandPayloadV2.build(longText, longText, "\u0001".repeat(2000), List.of(), false), 120);
        check("👚".repeat(16).equals(bounded.getJSONObject("compact").getJSONObject("b").getString("text"))
                && "👚".repeat(80).equals(bounded.getJSONObject("expanded").getString("title")), "Unicode boundaries");
        check(publisher.postCard("result", "Try-on stopped", "Camera is off", List.of(close, retry), open,
                pkg + "/ResultService", "local-test", 160), "terminal notification");
        Notification result = context.manager.posted;
        check(!result.ongoing && result.extras.isEmpty() && result.open == open && result.delete == null && result.actions.size() == 2
                && result.actions.get(0).intent() == close.intent() && result.actions.get(1).intent() == retry.intent(),
                "terminal failure keeps native controls without an island or private content token");
        rejected(() -> publisher.post("live", "x", "x", "x", true, List.of(close, close), null, open, true));
        rejected(() -> publisher.post("live", "x", "x", "x", true, List.of(close), "retry", open, true));
        rejected(() -> IslandPayloadV2.build("x", "x", "x", List.of(), null, false, 0));
        rejected(() -> IslandPayloadV2.build("x", "x", "x", List.of(), null, false, 121));
        rejected(() -> publisher.post("live", "x", "x", "x", true, List.of(close), null,
                new PendingIntent(pkg, context.uid + 1), true));
        rejected(() -> publisher.post("live", "x", "x", "x", true,
                List.of(new Action("retry", "Retry", new PendingIntent("other.pkg", context.uid))), null, open, true));
        publisher.dismiss("result");
        context.manager.channel.importance = 0;
        check(!publisher.post("live", "x", "x", "x", true, choices, "select", open, true), "blocked channel");
        context.manager.channel.importance = 3;
        context.manager.enabled = false;
        check(!publisher.post("live", "x", "x", "x", true, choices, "select", open, true)
                && context.manager.posted == null, "notifications disabled");
        System.out.println("LIVE notification / SystemUI v2 parser checks: " + checks);
    }
}
