package org.agentos.lab;

import android.content.ContentResolver;
import android.content.Context;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.agentos.assistant.GenUiCoordinator;
import org.agentos.genui.GenUiToolchain;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Where an automatic reminders card's mail and calendar text is kept: {@link ConnectorFeed} publishes
 * through the real {@link GenUiCoordinator}, whose store belongs to the Android user, not to a Taku
 * account. Nothing the card says may be in that store, at any time.
 */
public final class ReminderCardDataTest {
    private static final long NOW = 1_797_472_800_000L;
    private static final String PRIVATE = "PRIVATE-MAIL";
    private static final GenUiCoordinator.Caller OWNER = GenUiCoordinator.Caller.owner(0);
    private static final ConnectorFeed.Guard OPEN = app -> {};

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    /** The compiler and the Home Feed as providers. */
    private static final class Providers extends ContentResolver {
        final Map<String, JSONObject> cards = new HashMap<>();
        int compiled, published;

        @Override public String answer(String authority, String method, String argument) {
            JSONObject request = new JSONObject(argument);
            if (authority.equals("org.agentos.nshgenui.compiler")) {
                check(!argument.contains(PRIVATE), "the compiler is given the source only: " + argument);
                compiled++;
                return ok(GenUiToolchain.INSTANCE.stamp(new JSONObject().put("artifactKey", request.getString("artifactKey"))));
            } else if (method.equals("feed/publish")) {
                cards.put(request.getJSONObject("card").getString("id"), request.getJSONObject("card"));
                return ok(new JSONObject().put("publication", "home:" + ++published));
            } else if (method.equals("feed/retract")) {
                cards.remove(request.getString("id"));
            } else if (method.equals("feed/connector-actions")) {
                return ok(new JSONObject().put("events", new JSONArray()).put("nextCursor", "0").put("hasMore", false));
            }
            return ok(new JSONObject());
        }

        private static String ok(JSONObject result) {
            return new JSONObject().put("ok", true).put("result", result).toString();
        }
    }

    private static JSONObject card(String item) {
        return new JSONObject().put("item", item).put("state", "m1").put("score", 0.8).put("title", PRIVATE + " title").put("summary", PRIVATE + " summary")
                .put("expiresAt", NOW + ConnectorFeed.HOUR)
                .put("project", new JSONObject().put("files", new JSONObject().put("App.tsx", "mount(() => <Text>{host.params.quote}</Text>);")))
                .put("params", new JSONObject().put("sender", PRIVATE + " sender").put("quote", PRIVATE + " quote"))
                .put("actions", new JSONObject().put("go", new JSONObject().put("label", "Reply").put("intent", new JSONObject().put("type", "reply-email")
                        .put("app", "gmail").put("threadId", "t1").put("to", "ada@example.com").put("subject", "Re: Quote").put("text", PRIVATE + " reply"))));
    }

    /** Off the Feed: retracted, reminders switched off, another account. */
    private interface Way {
        void run() throws Exception;
    }

    private static String refusal(java.util.concurrent.Callable<?> call) throws Exception {
        try {
            call.call();
        } catch (ConnectorFeed.Rejected rejected) {
            return rejected.code;
        } catch (IOException refused) {
            return refused.getMessage();
        }
        return "";
    }

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("taku-reminder-cards");
        try {
            run(root);
        } finally {
            try (Stream<Path> files = Files.walk(root)) {
                for (Path file : files.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(file);
            }
        }
        System.out.println("ReminderCardDataTest passed");
    }

    private static void run(Path root) throws Exception {
        Path store = Files.createDirectories(root.resolve("nsh-genui"));
        Path bindings = store.resolve("bindings.json");
        // An earlier build bound reminders cards with what they drew.
        Files.writeString(bindings, new JSONObject()
                .put("feed:rec.connector.gmail.old", new JSONObject().put("ownerKey", OWNER.getOwnerKey()).put("projectRevision", 3).put("params", new JSONObject().put("quote", PRIVATE)))
                .put("feed:recipe", new JSONObject().put("ownerKey", OWNER.getOwnerKey()).put("projectRevision", 1).put("params", new JSONObject().put("dish", "soup"))).toString());
        Providers providers = new Providers();
        GenUiCoordinator coordinator = GenUiCoordinator.get(new Context(root.toFile(), providers));
        JSONObject kept = new JSONObject(Files.readString(bindings));
        check(!kept.has("feed:rec.connector.gmail.old") && kept.has("feed:recipe"), "only the reminders cards' old bindings go: " + kept);

        ConnectorFeed.Projects projects = (ref, project) -> {
            JSONObject built = coordinator.call("genui/builds/submit", PhoneGenUi.cardBuild(ref, project), OWNER);
            check(built.getString("state").equals("compiled"), "compiled: " + built);
            return built;
        };
        ConnectorFeed feed = new ConnectorFeed(root.resolve("connectors").toFile(), (method, argument) ->
                new JSONObject(providers.answer("org.agentos.agent.home-feed", method, argument.toString())).getJSONObject("result"), projects, () -> NOW, () -> ZoneId.of("Asia/Shanghai"));
        Runnable nothingKept = () -> {
            try (Stream<Path> files = Files.walk(store)) {
                for (Path file : files.filter(Files::isRegularFile).toList())
                    check(!Files.readString(file).contains(PRIVATE), file.getFileName() + " keeps what a card said");
                check(!Files.readString(bindings).contains("rec.connector."), "no reminders card is bound");
            } catch (IOException failure) { throw new IllegalStateException(failure); }
        };

        // Compiled, then refused by the checks after it.
        check(refusal(() -> feed.publish("sub:one", card("gmail:refused"), app -> {
            if (app != null && providers.compiled > 0) throw new ConnectorFeed.Rejected("SOURCE_CHANGED", app);
        })).equals("SOURCE_CHANGED") && providers.compiled == 1 && providers.cards.isEmpty(), "refused after its build");
        nothingKept.run();

        // Published: the card itself draws the text, and its three ways off the Feed leave nothing behind.
        List<Way> ways = List.of(
                () -> feed.retract("sub:one", new JSONObject().put("item", "gmail:way"), OPEN),
                () -> feed.forget("sub:one", "gmail"),
                () -> feed.tend("sub:two"));
        for (Way way : ways) {
            JSONObject shown = feed.publish("sub:one", card("gmail:way"), OPEN);
            JSONObject drawn = providers.cards.get(shown.getString("cardId"));
            check(drawn.getJSONObject("ui").getJSONObject("project").getJSONObject("params").getString("quote").equals(PRIVATE + " quote"), "the card has its text");
            nothingKept.run();
            way.run();
            check(providers.cards.isEmpty() && new JSONObject(Files.readString(root.resolve("connectors/feed.json"))).getJSONObject("cards").length() == 0, "the card is gone");
            nothingKept.run();
        }

        // However the ref is written, a reminders card is not published or bound from here.
        JSONObject files = new JSONObject().put("files", new JSONObject().put("App.tsx", "mount(App);")).put("purpose", "Soup");
        for (String ref : List.of("feed:rec.connector.gmail.x", "feed: rec.connector.gmail.x", " feed:\trec.connector.gmail.x "))
            check(refusal(() -> coordinator.call("genui/builds/submit", new JSONObject().put("requestId", "r" + ref).put("presentationRef", ref).put("expectedProjectRevision", 0)
                    .put("project", files), OWNER)).equals("RESERVED_PRESENTATION") && providers.cards.isEmpty(), "reserved: [" + ref + "]");
        coordinator.call("genui/builds/submit", new JSONObject().put("requestId", "params").put("presentationRef", "feed: rec.connector.gmail.x").put("expectedProjectRevision", 0)
                .put("skipAutoPublish", true).put("project", files).put("params", new JSONObject().put("quote", PRIVATE)).put("fallbackText", PRIVATE), OWNER);
        nothingKept.run();

        // Any other card is bound and published under the ID Home stores.
        JSONObject soup = coordinator.call("genui/builds/submit", new JSONObject().put("requestId", "soup").put("presentationRef", "feed: soup of the day").put("expectedProjectRevision", 0)
                .put("project", files).put("params", new JSONObject().put("dish", "soup")), OWNER);
        JSONObject view = coordinator.call("genui/views/get", new JSONObject().put("presentationRef", "feed: soup of the day"), OWNER);
        check(soup.getString("feedCardId").equals("soup-of-the-day") && providers.cards.containsKey("soup-of-the-day")
                && view.getString("presentationRef").equals("feed:soup-of-the-day") && view.getJSONObject("params").getString("dish").equals("soup"), "an ordinary card: " + view);

        // The Feed takes no card from a conversation, however the ref is written; a build that publishes none is no card.
        JSONObject fromChat = new JSONObject().put("threadId", "thread").put("turnId", "turn").put("expectedProjectRevision", 0).put("project", files);
        int shown = providers.cards.size();
        for (String ref : List.of("feed:weather", " feed: weather "))
            check(refusal(() -> coordinator.call("genui/builds/submit", new JSONObject(fromChat.toString()).put("requestId", "chat" + ref).put("presentationRef", ref), OWNER))
                    .equals("FEED_NOT_FROM_CHAT") && providers.cards.size() == shown, "refused: [" + ref + "]");
        check(coordinator.call("genui/builds/submit", new JSONObject(fromChat.toString()).put("requestId", "compiled").put("presentationRef", "feed:weather").put("skipAutoPublish", true), OWNER)
                .getString("state").equals("compiled") && providers.cards.size() == shown, "compiled for a publisher of the Feed, and not shown");
    }
}
