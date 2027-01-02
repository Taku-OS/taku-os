package org.agentos.nshgenui;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;
import org.json.JSONArray;
import org.json.JSONObject;

/** What the user set in a card is still there when its surface comes back to it. */
public final class CardStatesTest {
    private static final long NEVER = 3_600_000L;
    private static final String REF = "panel:habits";

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static void eventually(BooleanSupplier met, String message) throws InterruptedException {
        for (long end = System.currentTimeMillis() + 5_000L; !met.getAsBoolean(); Thread.sleep(5)) check(System.currentTimeMillis() < end, message);
    }

    private static JSONObject ticks(int bits) { return new JSONObject().put("bits", bits); }

    private static Path fileOf(File directory, String ref) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(ref.getBytes(StandardCharsets.UTF_8));
        return directory.toPath().resolve(HexFormat.of().formatHex(digest) + ".json");
    }

    /** How many states are in their files; one that is still staged does not count. */
    private static int written(File directory) {
        String[] files = directory.list((in, name) -> name.endsWith(".json"));
        return files == null ? 0 : files.length;
    }

    /** Flushes {@code ref} and waits until the writer has come past it: it takes one task after the other. */
    private static void flushed(CardStates states, String ref) throws Exception {
        states.flush(ref);
        var writer = CardStates.class.getDeclaredField("writer");
        writer.setAccessible(true);
        ((ExecutorService) writer.get(states)).submit(() -> {}).get();
    }

    /** The bits a session of {@code project} starts with, or -1 when nothing is restored. */
    private static int restored(CardStates states, String ref, String project) {
        JSONObject params = new JSONObject();
        CardStates.Saved saved = states.restore(ref, project, params);
        check((saved != null) == params.has("state"), "the project is given exactly what is restored");
        return saved == null ? -1 : params.getJSONObject("state").getInt("bits");
    }

    private static void theNextSessionSeesWhatIsNotWrittenYet(File directory) {
        CardStates states = new CardStates(directory, NEVER);
        check(restored(states, REF, "proj-1") == -1, "nothing was reported");
        states.save(REF, "proj-1", 1L, 7L, ticks(5));
        states.save(REF, "proj-1", 1L, 8L, ticks(6));
        check(restored(states, REF, "proj-1") == 6, "the latest report");
        check(states.restore(REF, "proj-1", new JSONObject()).getRevision() == 8L, "its revision goes on from there");
        check(!directory.exists(), "a report is not written while more may come");
    }

    private static void aNewProcessReadsWhatWasFlushed(File directory) throws InterruptedException {
        CardStates before = new CardStates(directory, NEVER);
        before.save(REF, "proj-1", 3L, 4L, ticks(9));
        before.flush(REF);
        eventually(() -> written(directory) == 1, "flushing does not wait for the delay");
        CardStates after = new CardStates(directory, NEVER);
        check(restored(after, REF, "proj-1") == 9, "restored from the file");
        check(directory.list().length == 1, "no staged file is left behind");
        after.flush("panel:never-reported");
    }

    private static void aLaterReportIsWrittenToo(File directory) throws InterruptedException {
        CardStates states = new CardStates(directory, 1L);
        for (int bits = 1; bits <= 200; bits++) states.save(REF, "proj-1", 1L, bits, ticks(bits));
        eventually(() -> restored(new CardStates(directory, NEVER), REF, "proj-1") == 200, "the last of many reports is the one kept");
    }

    private static void aStateStaysWithItsProjectAndPresentation(File directory) throws InterruptedException {
        CardStates states = new CardStates(directory, NEVER);
        states.save(REF, "proj-1", 1L, 1L, ticks(5));
        check(restored(states, REF, "proj-2") == -1, "another project starts afresh");
        check(restored(states, "panel:other", "proj-1") == -1, "so does the same project elsewhere");
    }

    private static void presentationsWithSimilarNamesKeepTheirOwn(File directory) throws InterruptedException {
        CardStates states = new CardStates(directory, NEVER);
        String endless = "feed:" + "x".repeat(300);
        List<String> refs = List.of("feed:a:b", "feed:a_b", endless + "1", endless + "2");
        for (String ref : refs) {
            states.save(ref, "proj-1", 1L, 1L, ticks(refs.indexOf(ref)));
            states.flush(ref);
        }
        eventually(() -> written(directory) == refs.size(), "each has a file");
        for (String ref : refs) check(restored(new CardStates(directory, NEVER), ref, "proj-1") == refs.indexOf(ref), "its own state");
    }

    private static void aReportThatCouldNotBeWrittenIsNotLost(File directory) throws Exception {
        Files.writeString(directory.toPath(), "in the way");
        CardStates states = new CardStates(directory, NEVER);
        states.save(REF, "proj-1", 1L, 1L, ticks(5));
        flushed(states, REF);
        check(restored(states, REF, "proj-1") == 5, "it waits after a write that failed");
        states.save(REF, "proj-1", 1L, 2L, ticks(6));
        flushed(states, REF);
        check(restored(states, REF, "proj-1") == 6, "so does the one that follows it");
        Files.delete(directory.toPath());
        states.flush(REF);
        eventually(() -> restored(new CardStates(directory, NEVER), REF, "proj-1") == 6, "the next flush writes it");
    }

    private static void aFailedWriteIsTriedAgain(File directory) throws Exception {
        Files.writeString(directory.toPath(), "in the way");
        CardStates states = new CardStates(directory, 1L);
        states.save(REF, "proj-1", 1L, 1L, ticks(5));
        Thread.sleep(60);
        Files.delete(directory.toPath());
        eventually(() -> restored(new CardStates(directory, NEVER), REF, "proj-1") == 5, "without another report or flush");
    }

    private static void whatTheCallerGivesComesFirst(File directory) {
        CardStates states = new CardStates(directory, NEVER);
        states.save(REF, "proj-1", 1L, 1L, ticks(5));
        JSONObject given = new JSONObject().put("state", ticks(1));
        check(states.restore(REF, "proj-1", given) == null && given.getJSONObject("state").getInt("bits") == 1, "the caller's state is used");
        JSONObject empty = new JSONObject().put("city", "Tokyo").put("state", new JSONObject());
        check(states.restore(REF, "proj-1", empty) != null && empty.getJSONObject("state").getInt("bits") == 5 && empty.getString("city").equals("Tokyo"), "an empty one is none");
    }

    /** A card is published with the state it starts from, and shown with it each time: the user's own choice is not undone by that. */
    private static void aCardShownAgainIsAsTheUserLeftIt(File directory) {
        CardStates states = new CardStates(directory, NEVER);
        JSONObject published = new JSONObject().put("state", new JSONObject().put("bits", 1).put("plan", new JSONObject().put("b", 2).put("a", new JSONArray().put(1).put("x"))));
        String shownWith = CardStates.stateOf(published);
        check(shownWith.length() == 64 && CardStates.stateOf(new JSONObject()).isEmpty() && CardStates.stateOf(null).isEmpty(), "a state has a name, and none has none");
        states.save(REF, "proj-1", 1L, 1L, ticks(5), shownWith);

        JSONObject again = new JSONObject().put("state", new JSONObject().put("plan", new JSONObject().put("a", new JSONArray().put(1).put("x")).put("b", 2)).put("bits", 1));
        check(states.restore(REF, "proj-1", again) != null && again.getJSONObject("state").getInt("bits") == 5, "shown again with what it was published with, in whatever order");
        JSONObject other = new JSONObject().put("state", new JSONObject().put("bits", 2));
        check(states.restore(REF, "proj-1", other) == null && other.getJSONObject("state").getInt("bits") == 2, "published again with other data, it starts from that");
        check(states.restore(REF, "proj-1", new JSONObject()) != null, "and without any, from what the user set");
    }

    private static void onlyTheUsersOwnCardsAreKept(File directory) throws InterruptedException {
        CardStates states = new CardStates(directory, NEVER);
        List<String> refused = List.of(CardStates.REMINDER_CARDS + "gmail.x", "feed:memory.invite.d-1.3", "feed:memory.brief.7", "feed:dining.calendar.1", "elsewhere");
        for (String ref : refused) {
            states.save(ref, "proj-1", 1L, 1L, new JSONObject().put("bits", 1).put("shown", "PRIVATE-INVITATION"));
            states.flush(ref);
            check(restored(states, ref, "proj-1") == -1, ref + " is not even remembered");
        }
        List<String> kept = List.of(REF, "feed:memory-game", "chat:thread-1:turn-4");
        for (String ref : kept) {
            states.save(ref, "proj-1", 1L, 1L, ticks(5));
            states.flush(ref);
        }
        eventually(() -> written(directory) == kept.size(), "the user's own cards are kept");
        check(directory.list().length == kept.size(), "and nothing else is written");
        check(restored(new CardStates(directory, NEVER), "chat:thread-1:turn-4", "proj-1") == 5, "a card in a conversation is as the user left it");
    }

    private static void onlyTheLatestAreKept(File directory) throws Exception {
        CardStates states = new CardStates(directory, NEVER, 3);
        for (int card = 1; card <= 5; card++) {
            states.save("chat:t:" + card, "proj-1", 1L, 1L, ticks(card));
            flushed(states, "chat:t:" + card);
            // File times are too coarse to tell two writes in a row apart.
            check(fileOf(directory, "chat:t:" + card).toFile().setLastModified(1_000_000L * card), "its time is set");
        }
        states.save("chat:t:1", "proj-1", 1L, 2L, ticks(11));
        flushed(states, "chat:t:1");
        check(written(directory) == 3, "the oldest make way: " + written(directory));
        CardStates next = new CardStates(directory, NEVER, 3);
        check(restored(next, "chat:t:2", "proj-1") == -1 && restored(next, "chat:t:5", "proj-1") == 5, "the latest are still there");
        check(restored(next, "chat:t:1", "proj-1") == 11, "and a card that reports again is one of them");
    }

    private static void aPrivateCardIsNotReadFromAFile(File directory) throws Exception {
        String invitation = "feed:memory.invite.d-1.3";
        Files.createDirectories(directory.toPath());
        String record = new JSONObject().put("presentationRef", invitation).put("projectId", "proj-1").put("stateRevision", 1).put("state", ticks(1)).toString();
        for (String ref : List.of(invitation, REF)) Files.writeString(fileOf(directory, ref), record);
        CardStates states = new CardStates(directory, NEVER);
        check(restored(states, REF, "proj-1") == 1, "a file of this name is read");
        check(restored(states, invitation, "proj-1") == -1, "but not for a private card");
    }

    private static void aBrokenFileIsNoState(File directory) throws Exception {
        Files.createDirectories(directory.toPath());
        Files.writeString(fileOf(directory, REF), "{\"state\":");
        check(restored(new CardStates(directory, NEVER), REF, "proj-1") == -1, "the project starts afresh");
    }

    private static void legacyFeedChoices(File directory) {
        CardStates store = new CardStates(directory, NEVER);
        store.save("feed:trip", "trip", 1, 1, new JSONObject().put("choice", "B"));
        JSONArray options = new JSONArray().put(new JSONObject().put("id", "A"));
        JSONObject initial = new JSONObject().put("choice", "A").put("options", options);
        JSONObject removed = new JSONObject(initial.toString());
        store.restore("feed:trip", "trip", removed);
        check(removed.getString("choice").equals("A"), "a removed option cannot be selected");
        options.put(new JSONObject().put("id", "B"));
        store.restore("feed:trip", "trip", initial);
        check(initial.getString("choice").equals("B"), "pinned legacy selector resumes the user's choice");
    }

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("taku-card-states");
        try {
            legacyFeedChoices(root.resolve("legacy").toFile());
            theNextSessionSeesWhatIsNotWrittenYet(root.resolve("1").toFile());
            aNewProcessReadsWhatWasFlushed(root.resolve("2").toFile());
            aLaterReportIsWrittenToo(root.resolve("3").toFile());
            aStateStaysWithItsProjectAndPresentation(root.resolve("4").toFile());
            whatTheCallerGivesComesFirst(root.resolve("5").toFile());
            aCardShownAgainIsAsTheUserLeftIt(root.resolve("13").toFile());
            onlyTheUsersOwnCardsAreKept(root.resolve("6").toFile());
            onlyTheLatestAreKept(root.resolve("12").toFile());
            aPrivateCardIsNotReadFromAFile(root.resolve("7").toFile());
            aBrokenFileIsNoState(root.resolve("8").toFile());
            presentationsWithSimilarNamesKeepTheirOwn(root.resolve("9").toFile());
            aReportThatCouldNotBeWrittenIsNotLost(root.resolve("10").toFile());
            aFailedWriteIsTriedAgain(root.resolve("11").toFile());
        } finally {
            try (Stream<Path> all = Files.walk(root)) {
                for (Path file : all.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(file);
            }
        }
        System.out.println("CardStatesTest passed");
    }
}
