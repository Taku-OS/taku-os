package org.agentos.lab;

import android.content.ContentResolver;
import android.content.Context;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import kotlin.Unit;
import org.agentos.assistant.GenUiCoordinator;
import org.agentos.genui.GenUiToolchain;
import org.json.JSONObject;

/** Every turn of a conversation has a card of its own, although the model names only the conversation. */
public final class ChatTurnCardsTest {
    private static final GenUiCoordinator.Caller OWNER = GenUiCoordinator.Caller.owner(0);

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private interface Step { void run() throws Exception; }

    private static final class Compiler extends ContentResolver {
        /** Happens once, while the next source is compiled. */
        Step meanwhile = () -> {};

        @Override public String answer(String authority, String method, String argument) {
            JSONObject result = new JSONObject();
            if (method.equals("bundle")) {
                Step step = meanwhile;
                meanwhile = () -> {};
                try {
                    step.run();
                } catch (Exception failure) {
                    throw new AssertionError(failure);
                }
                GenUiToolchain.INSTANCE.stamp(result.put("artifactKey", new JSONObject(argument).getString("artifactKey")));
            }
            if (method.equals("view/pushDataV2")) result.put("delivered", true).put("dataRevision", new JSONObject(argument).getLong("dataRevision"));
            return new JSONObject().put("ok", true).put("result", result).toString();
        }
    }

    private final Compiler compiler = new Compiler();
    private final GenUiCoordinator coordinator;
    private int requests;
    private long now;

    private ChatTurnCardsTest(Path root) {
        coordinator = new GenUiCoordinator(new Context(root.toFile(), compiler), (delay, work) -> Unit.INSTANCE,
                (request, deadline) -> { throw new AssertionError("no model is asked"); }, () -> "", () -> ++now);
    }

    private JSONObject call(String method, JSONObject input) throws Exception { return coordinator.call(method, input, OWNER); }

    /** What the genui tool sends for a card about {@code said}; without a turn, what the shell sends. */
    private JSONObject submit(String ref, String thread, String turn, long expected, String said) throws Exception {
        JSONObject input = new JSONObject().put("requestId", "r" + ++requests).put("presentationRef", ref).put("threadId", thread)
                .put("expectedProjectRevision", expected).put("params", new JSONObject().put("said", said))
                .put("project", new JSONObject().put("projectId", "weather").put("files", new JSONObject().put("App.tsx", "mount(" + said + ");")));
        if (turn != null) input.put("turnId", turn);
        return call("genui/builds/submit", input);
    }

    private void conflicts(String ref, String turn, long expected) throws Exception {
        try {
            submit(ref, "t", turn, expected, "late");
        } catch (IOException refused) {
            check(refused.getMessage().equals("VERSION_CONFLICT"), "refused for its version: " + refused);
            return;
        }
        throw new AssertionError(ref + " took a card that expects revision " + expected);
    }

    private JSONObject view(String ref) throws Exception { return call("genui/views/get", new JSONObject().put("presentationRef", ref)); }

    private void shows(String ref, String said) throws Exception {
        String shown = view(ref).getJSONObject("params").optString("said");
        check(shown.equals(said), ref + " shows " + said + ", not " + shown);
    }

    private void twoTurnsInARow() throws Exception {
        JSONObject first = submit("chat:t", "t", "1", 0, "Guangzhou"), second = submit("chat:t", "t", "2", 0, "Shenzhen");
        check(first.getString("state").equals("compiled") && second.getString("state").equals("compiled"), "both turns get their card");
        check(first.getString("presentationRef").equals("chat:t:1") && second.getString("presentationRef").equals("chat:t:2"), "each under its own answer");
        shows("chat:t:1", "Guangzhou");
        shows("chat:t:2", "Shenzhen");

        conflicts("chat:t", "2", 0);
        long revision = submit("chat:t", "t", "2", second.getLong("projectRevision"), "Shenzhen today").getLong("projectRevision");
        conflicts("chat:t:2", "2", second.getLong("projectRevision"));
        submit("chat:t:2", "t", "2", revision, "Shenzhen tomorrow");
        shows("chat:t:2", "Shenzhen tomorrow");
        shows("chat:t:1", "Guangzhou");
    }

    private void theConversationMeansItsCurrentCard() throws Exception {
        check(view("chat:t").getString("presentationRef").equals("chat:t:2"), "the card that changed last");
        call("genui/turns/active", new JSONObject().put("threadId", "t").put("turnId", "1"));
        shows("chat:t", "Guangzhou");
        check(call("genui/views/pushData", new JSONObject().put("presentationRef", "chat:t").put("data", new JSONObject())).getString("presentationRef").equals("chat:t:1"), "data goes there too");
        check(call("genui/builds/list", new JSONObject().put("presentationRef", "chat:t")).getInt("totalCount") == 4, "every build of the conversation");
        check(call("genui/builds/list", new JSONObject().put("presentationRef", "chat:t:1")).getInt("totalCount") == 1, "the builds of one turn");
    }

    private void theShellNamesNoTurn() throws Exception {
        check(submit("chat:s", "s", null, 0, "before any turn").getString("presentationRef").equals("chat:s"), "no turn is known");
        for (String turn : new String[] {"1", "2"}) {
            call("genui/turns/active", new JSONObject().put("threadId", "s").put("turnId", turn));
            check(submit("chat:s", "s", null, 0, "turn " + turn).getString("presentationRef").equals("chat:s:" + turn), "the turn under way");
        }
        shows("chat:s:1", "turn 1");
        shows("chat:s:2", "turn 2");
    }

    private void turn(String what, String thread, String turn) throws Exception {
        call("genui/turns/" + what, new JSONObject().put("threadId", thread).put("turnId", turn));
    }

    private void theNextTurnBeginsDuringACompilation() throws Exception {
        turn("active", "c", "1");
        compiler.meanwhile = () -> turn("active", "c", "2");
        check(submit("chat:c", "c", null, 0, "one").getString("presentationRef").equals("chat:c:1"), "the turn that submitted it");
        check(view("chat:c:2").getLong("projectRevision") == 0, "the turn that began meanwhile has no card yet");
        check(submit("chat:c", "c", null, 0, "two").getString("presentationRef").equals("chat:c:2"), "and makes its first one");
        shows("chat:c:1", "one");
        shows("chat:c:2", "two");

        compiler.meanwhile = () -> turn("active", "d", "1");
        check(submit("chat:d", "d", null, 0, "before any turn").getString("presentationRef").equals("chat:d"), "no turn was known then");
        check(view("chat:d:1").getLong("projectRevision") == 0, "a turn that began later did not make it");
    }

    /** Every way to use the view of a conversation reaches the card of {@code turn}. */
    private void means(String thread, String turn) throws Exception {
        String conversation = "chat:" + thread, card = conversation + ":" + turn;
        JSONObject shown = view(conversation);
        check(shown.getString("presentationRef").equals(card), conversation + " shows " + card + ", not " + shown.getString("presentationRef"));
        check(call("genui/views/dispatch", new JSONObject().put("presentationRef", conversation).put("requestId", "r" + ++requests).put("operationId", "refresh")
                .put("projectRevision", shown.getLong("projectRevision"))).getString("presentationRef").equals(card), "an operation reaches " + card);
        check(call("genui/views/pushData", new JSONObject().put("presentationRef", conversation).put("data", new JSONObject())).getString("presentationRef").equals(card), "data reaches " + card);
    }

    private void aTurnThatEndedIsNotTheCurrentOne() throws Exception {
        for (String turn : new String[] {"1", "2"}) {
            turn("active", "e", turn);
            submit("chat:e", "e", null, 0, "turn " + turn);
        }
        JSONObject update = new JSONObject().put("presentationRef", "chat:e:1").put("data", new JSONObject());
        call("genui/views/pushData", update);
        means("e", "2");
        turn("ended", "e", "2");
        call("genui/views/pushData", update);
        means("e", "1");

        turn("active", "e", "3");
        submit("chat:e", "e", null, 0, "turn 3");
        call("genui/views/pushData", update);
        turn("ended", "e", "1");
        means("e", "3");
    }

    private void aPanelIsOneForAllTurns() throws Exception {
        long revision = submit("panel:trip", "t", "1", 0, "day 1").getLong("projectRevision");
        conflicts("panel:trip", "2", 0);
        submit("panel:trip", "t", "2", revision, "day 2");
        shows("panel:trip", "day 2");
    }

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("taku-chat-turns");
        try {
            ChatTurnCardsTest test = new ChatTurnCardsTest(root);
            test.twoTurnsInARow();
            test.theConversationMeansItsCurrentCard();
            test.theShellNamesNoTurn();
            test.theNextTurnBeginsDuringACompilation();
            test.aTurnThatEndedIsNotTheCurrentOne();
            test.aPanelIsOneForAllTurns();
        } finally {
            try (Stream<Path> files = Files.walk(root)) {
                for (Path file : files.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(file);
            }
        }
        System.out.println("ChatTurnCardsTest passed");
    }
}
