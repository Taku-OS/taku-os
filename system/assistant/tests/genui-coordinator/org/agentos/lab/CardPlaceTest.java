package org.agentos.lab;

import java.io.IOException;
import org.json.JSONObject;

/** A card the model gives no place is refused: it does not end up in Chat by itself. */
public final class CardPlaceTest {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static JSONObject submit(Object place) {
        JSONObject arguments = new JSONObject().put("action", "submit_project").put("expectedProjectRevision", 0)
            .put("project", new JSONObject().put("purpose", "Soup of the day"));
        if (place != null) arguments.put("presentationRef", place);
        return new JSONObject().put("threadId", "t").put("turnId", "1").put("arguments", arguments);
    }

    public static void main(String[] args) throws Exception {
        for (Object none : new Object[] {null, JSONObject.NULL, "", "  "}) {
            JSONObject answer = PhoneGenUi.execute(submit(none));
            String said = answer.getString("text");
            check(!answer.getBoolean("success") && said.startsWith("INVALID_ARGUMENT"), "refused: " + answer);
            for (String place : new String[] {"presentationRef", "chat:<threadId>", "panel:<slug>"})
                check(said.contains(place), "the model is told what to give: " + said);
            check(!said.contains("feed:"), "the Home Feed is no place for an answer: " + said);
        }
        for (String place : new String[] {"panel:soup", "chat:t", "chat:t:1"}) {
            try {
                check(PhoneGenUi.execute(submit(place)) == null, "there is no device to answer here");
            } catch (IOException sent) {
                // Past the check: the request was on its way to the phone's `content` command.
            }
        }
        System.out.println("CardPlaceTest passed");
    }
}
