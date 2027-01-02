package org.agentos.lab;

import android.content.ContentResolver;
import android.content.Context;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import kotlin.Unit;
import org.agentos.assistant.GenUiCoordinator;
import org.agentos.genui.GenUiToolchain;
import org.json.JSONObject;

/** The shape the model asks for is the one Home is given, and only one Home knows. */
public final class CardLayoutTest {
    private static final String REF = "feed:gate", PLAIN = "full card";
    private static final GenUiCoordinator.Caller OWNER = GenUiCoordinator.Caller.owner(0);

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    /** The compiler, and a Home Feed that remembers the last card. */
    private static final class Providers extends ContentResolver {
        JSONObject card;

        @Override public String answer(String authority, String method, String argument) {
            JSONObject request = new JSONObject(argument), result = new JSONObject();
            if (method.equals("bundle")) GenUiToolchain.INSTANCE.stamp(result.put("artifactKey", request.getString("artifactKey")));
            if (method.equals("feed/publish")) {
                card = request.getJSONObject("card");
                result.put("publication", "home:1");
            }
            return new JSONObject().put("ok", true).put("result", result).toString();
        }
    }

    private final Providers providers = new Providers();
    private final GenUiCoordinator coordinator;
    private int submissions;

    private CardLayoutTest(Path root) { coordinator = new GenUiCoordinator(new Context(root.toFile(), providers), (delay, work) -> Unit.INSTANCE); }

    /** The layout Home is given for a version submitted with {@code layout}; null submits none. */
    private String published(Object layout) throws Exception {
        long revision = coordinator.call("genui/views/get", new JSONObject().put("presentationRef", REF), OWNER).getLong("projectRevision");
        JSONObject submit = new JSONObject().put("requestId", "r" + ++submissions).put("presentationRef", REF).put("expectedProjectRevision", revision)
            .put("project", new JSONObject().put("projectId", "gate").put("purpose", "Gate").put("files", new JSONObject().put("App.tsx", "mount(App);//" + submissions)));
        if (layout != null) submit.put("layout", layout);
        check(coordinator.call("genui/builds/submit", submit, OWNER).getString("feedCardId").equals("gate"), "published");
        JSONObject given = providers.card.getJSONObject("layout");
        check(given.length() == 2, "nothing else reaches Home: " + given);
        return given.getString("span") + " " + given.getString("surface");
    }

    private static JSONObject layout(String span, String surface) { return new JSONObject().put("span", span).put("surface", surface); }

    private void run() throws Exception {
        check(published(null).equals(PLAIN), "a card that asks for nothing is a full one");
        // One scale with the automatic reminders' cards (FeedRank): nobody scored this one, so what they score higher stands above it.
        long created = providers.card.getLong("createdAt");
        check(providers.card.getDouble("rank") == FeedRank.of(FeedRank.PLAIN, created) && providers.card.getDouble("rank") < FeedRank.of(0.7, created - 86_400_000L),
            "a conversation's card stands at the plain score: " + providers.card.getDouble("rank"));
        for (String span : new String[] {"full", "half"})
            for (String surface : new String[] {"card", "control", "media"})
                check(published(layout(span, surface)).equals(span + " " + surface), span + " " + surface + " is Home's to show");
        check(published(null).equals("half media"), "a new version keeps the shape the card has");
        check(published(layout("wide", "glass")).equals(PLAIN), "what Home would refuse is the plain card");
        check(published(new JSONObject().put("span", "half").put("height", 900)).equals("half card"), "each part falls back by itself");
        check(published("half").equals("half card"), "a layout that is no object asks for nothing");
    }

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("taku-card-layout");
        try {
            new CardLayoutTest(root).run();
        } finally {
            try (Stream<Path> files = Files.walk(root)) {
                for (Path file : files.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(file);
            }
        }
        System.out.println("CardLayoutTest passed");
    }
}
