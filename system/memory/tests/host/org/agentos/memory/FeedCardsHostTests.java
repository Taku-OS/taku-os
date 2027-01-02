package org.agentos.memory;

import android.content.Context;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.json.JSONObject;

/** Memory's cards for Home: whole without a body, and with one to have designed that quotes nothing while the user lets AI do so. */
public final class FeedCardsHostTests {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static final FeedCards.Design ON = new FeedCards.Design(true, 4), OFF = new FeedCards.Design(false, 5);

    private static JSONObject data(JSONObject card, String brief) {
        JSONObject ui = card.getJSONObject("ui"), params = ui.getJSONObject("params");
        check(ui.keySet().equals(Set.of("catalog", "brief", "params", "designGeneration")) && ui.getLong("designGeneration") == 4 && ui.getString("catalog").equals("taku-nsh-1"),
                "no built project: " + ui);
        check(ui.getString("brief").equals(brief) && brief.length() <= 1000, "cards of a kind share one description: " + ui);
        check(!params.has("summary") && !params.has("actions"), "Home gives the body the card's own summary and actions: " + params);
        check(!card.getString("summary").isBlank() && !card.getJSONObject("actions").isEmpty(), "the card reads and works without a body: " + card);
        return params;
    }

    /** With the switch off a card is all there at once: every item in its summary, and nothing for a model. */
    private static void withoutDesign(Context context, long now) throws Exception {
        List<String> many = new ArrayList<>();
        for (int i = 1; i <= 9; i++) many.add("Thing " + i + (i % 2 == 0 ? "" : " with a long explanation of why it cannot wait until the day after"));
        JSONObject card = FeedCards.evening(context, OFF, "memory.brief.9", "Thursday", many, now);
        check(card.getJSONObject("ui").toMap().equals(Map.of("catalog", "taku-nsh-1", "body", "summary")), "no body is asked for: " + card);
        String summary = card.getString("summary");
        check(summary.length() <= 200 && summary.startsWith("Thursday"), "Home takes the summary whole: " + summary);
        for (int i = 1; i <= 9; i++) check(summary.contains("Thing " + i), "every item is in the summary: " + summary);
        check(summary.contains("Thing 2 ·"), "a short item is not shortened: " + summary);
        check(card.getJSONObject("actions").keySet().equals(Set.of("hide", "plan")), "the buttons stay: " + card);
        JSONObject state = new JSONObject().put("decisionCount", 1);
        check(OFF.ui("purpose", new JSONObject().put("say", "Private").put("state", state)).getJSONObject("params").keySet().equals(Set.of("state")),
                "Home still gets the publisher's own data");
    }

    /** Turning the switch off changes the cards that are on Home, and brings none back. */
    private static void turnedOff(Context context, long now) throws Exception {
        Map<String, JSONObject> shown = new LinkedHashMap<>();
        for (String id : List.of("memory.nudge.1", "memory.nudge.removed"))
            shown.put(id, FeedCards.message(context, ON, id, "Maya", "Dinner?", "You are out.", FeedCards.MessageKind.NOTICE, "", now));
        shown.put("memory.nudge.plain", FeedCards.message(context, OFF, "memory.nudge.plain", "Maya", "Dinner?", "You are out.", FeedCards.MessageKind.NOTICE, "", now));
        List<String> published = new ArrayList<>();
        boolean[] away = {true};
        FeedCards.Home home = (method, arg) -> {
            check(Set.of("feed/get", "feed/publish").contains(method), "no model is asked: " + method);
            if (method.equals("feed/get")) {
                String id = arg.getString("id");
                if (!shown.containsKey(id)) throw new FeedCards.Refused("NOT_FOUND", id);
                if (away[0] && id.equals("memory.nudge.1")) throw new IOException("home feed did not answer");
                return new JSONObject().put("card", new JSONObject(shown.get(id).toString()));
            }
            JSONObject card = arg.getJSONObject("card");
            String id = card.getString("id");
            check(arg.getLong("unlessRemovedSince") == 0, "a removal of any time holds");
            if (id.equals("memory.nudge.removed")) throw new FeedCards.Refused("CARD_REMOVED", id);
            published.add(id);
            shown.put(id, card);
            return new JSONObject();
        };
        List<String> ids = List.of("memory.nudge.gone", "memory.nudge.removed", "memory.nudge.1", "memory.nudge.plain");
        OutgoingGate.Verdict[] verdict = {OutgoingGate.Verdict.SEND};
        java.util.function.Function<String, OutgoingGate.Verdict> gate = id -> verdict[0];
        check(!FeedCards.undesign(ids, OFF, home, gate) && published.isEmpty(), "Home did not answer for every card, so this is tried again");
        away[0] = false;
        JSONObject before = new JSONObject(shown.get("memory.nudge.1").toString());
        verdict[0] = OutgoingGate.Verdict.LOCKED;
        check(!FeedCards.undesign(ids, OFF, home, gate) && published.isEmpty(), "a locked phone publishes nothing and the rest is still to do");
        verdict[0] = OutgoingGate.Verdict.CANCELLED;
        check(FeedCards.undesign(ids, OFF, home, gate) && published.isEmpty(), "a withdrawn card is not put back on Home");
        verdict[0] = OutgoingGate.Verdict.SEND;
        check(FeedCards.undesign(ids, OFF, home, gate) && published.equals(List.of("memory.nudge.1")), "only the card that is there and has a body: " + published);
        JSONObject after = shown.get("memory.nudge.1");
        check(after.getJSONObject("ui").toMap().equals(Map.of("catalog", "taku-nsh-1", "body", "summary")), "its body is gone: " + after);
        before.remove("ui");
        JSONObject rest = new JSONObject(after.toString());
        rest.remove("ui");
        check(rest.similar(before), "and nothing else changed: " + rest);
        check(FeedCards.undesign(ids, OFF, home, gate) && published.size() == 1, "done once");
    }

    public static void main(String[] args) throws Exception {
        Context context = new Context();
        long now = 1_797_472_800_000L;
        List<String> items = List.of("Pay the bill", "Pack the charger", "Call Alex", "Buy coffee");
        // ProactiveNotice publishes the bedtime brief as memory.brief.<nudge id>.
        for (String id : List.of("memory.brief.7", "memory.brief.preview")) {
            JSONObject brief = data(FeedCards.evening(context, ON, id, "Thursday", items, now), FeedCards.EVENING_BODY);
            check(brief.getJSONArray("items").length() == 4 && brief.getString("title").equals("Thursday"), "every item reaches the body: " + brief);
        }
        for (String id : List.of("memory.nudge.8", "memory.nudge.evening-plans")) {
            JSONObject card = FeedCards.message(context, ON, id, "Maya", "Dinner this evening?", "You are at the theatre.",
                    FeedCards.MessageKind.CONFLICT, "com.whatsapp", now);
            JSONObject chat = data(card, FeedCards.MESSAGE_BODY);
            check(chat.getString("sender").equals("Maya") && chat.getString("kind").equals("CONFLICT")
                    && card.getJSONObject("actions").keySet().equals(Set.of("open", "go")), "the message reaches the body: " + chat);
        }
        withoutDesign(context, now);
        turnedOff(context, now);
        System.out.println("FeedCardsHostTests passed");
    }
}
