package org.agentos.lab;

import org.agentos.localapp.LocalAppReceipt;
import org.agentos.localapp.LocalAppReplies;
import org.agentos.localapp.LocalAppReply;
import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** The conversation list's activity record: latest request, unread replies, read marks and titles. */
public final class ThreadActivityTest {
    private static final String A = "0f0e0d0c-0b0a-4908-8706-050403020100";
    private static final String B = "1f0e0d0c-0b0a-4908-8706-050403020100";
    private static final String FIGURINE = "taku-figurine-app:org.agentos.localapp.figurine.f" + "0123456789abcdef".repeat(2);
    private static final String MENU = "taku-menu-app:org.agentos.localapp.menu.m" + "0123456789abcdef".repeat(2);

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }

    private static JSONObject user(String thread, String text) throws Exception {
        return new JSONObject().put("threadId", thread).put("item", new JSONObject().put("type", "userMessage")
                .put("content", new JSONArray().put(new JSONObject().put("type", "text").put("text", text))));
    }

    private static JSONObject turn(String thread, String status) throws Exception {
        return new JSONObject().put("threadId", thread).put("turn", new JSONObject().put("id", "t").put("status", status));
    }

    private static JSONObject row(String thread) throws Exception {
        return ThreadActivity.fields(thread, new JSONObject().put("id", thread).put("name", ""));
    }

    /**
     * The Agent UI's receipt cases (`localAppReply.cases.json`, [args] 0), which the chat and the Home
     * island run too: the broker's copy of the rule answers them alike, and the list hides exactly
     * the receipt a finished reply's card takes.
     */
    private static void sharedReceiptCases(Path file) throws Exception {
        JSONArray cases = new JSONObject(new String(Files.readAllBytes(file), StandardCharsets.UTF_8)).getJSONArray("cases");
        for (int i = 0; i < cases.length(); i++) {
            JSONObject c = cases.getJSONObject(i);
            String name = c.getString("name"), text = c.getString("text");
            JSONObject expect = c.getJSONObject("expect");
            LocalAppReply reply = LocalAppReplies.localAppReply(text, c.getBoolean("active"), c.getBoolean("interrupted"));
            check(expect.getString("text").equals(reply.getText()), name + ": text " + reply.getText());
            LocalAppReceipt app = reply.getLocalApp();
            JSONObject named = expect.optJSONObject("localApp");
            check(named == null ? app == null : app != null && named.getString("kind").equals(app.getKind().name().toLowerCase(java.util.Locale.ROOT))
                    && named.getString("packageName").equals(app.getPackageName()), name + ": app " + app);
            if (!c.getBoolean("active"))
                check(ThreadActivity.readable(text).equals(ThreadActivity.readable(expect.getString("text"))), name + ": list text " + ThreadActivity.readable(text));
        }
    }

    private static boolean pinnedOnDisk(Path file, String thread) throws Exception {
        return new JSONObject(Files.readString(file)).getJSONObject("threads").getJSONObject(thread).has("pinnedToTopAt");
    }

    /** A pin is the user's choice: on disk before it is confirmed, never evicted, and gone only when unpinned. */
    private static void pins() throws Exception {
        Path directory = Files.createTempDirectory("thread-activity");
        Path file = directory.resolve("thread-activity.json");
        try {
            ThreadActivity.restart(file.toFile());
            ThreadActivity.event("item/completed", user(A, "Plan a Kyoto trip"), true, 1_000);
            JSONObject pinned = ThreadActivity.pinToTop(A, true, 2_000);
            check(pinned.getBoolean("pinnedToTop") && pinned.getLong("pinnedToTopAt") == 2_000 && A.equals(pinned.getString("threadId")), "the answer carries the pin");
            check(pinnedOnDisk(file, A), "a confirmed pin is already on disk, not waiting for the delayed write");
            check(ThreadActivity.pinToTop(A, true, 3_000).getLong("pinnedToTopAt") == 2_000, "pinning again keeps the first pin");
            check(!row(B).getBoolean("pinnedToTop"), "other threads are not pinned");

            for (int i = 0; i < ThreadActivity.MAX_THREADS + 20; i++)
                ThreadActivity.event("item/completed", user(String.format("2f0e0d0c-0b0a-4908-8706-%012d", i), "x"), true, 10_000 + i);
            ThreadActivity.pinToTop(B, true, 4_000);
            JSONObject saved = new JSONObject(Files.readString(file)).getJSONObject("threads");
            check(saved.has(A) && saved.has(B), "the oldest records stay while they are pinned");
            check(saved.length() == ThreadActivity.MAX_THREADS + 2 && !saved.has(String.format("2f0e0d0c-0b0a-4908-8706-%012d", 0)), "the oldest unpinned ones are dropped: " + saved.length());

            ThreadActivity.restart(file.toFile());
            check(row(A).getBoolean("pinnedToTop") && row(B).getBoolean("pinnedToTop"), "pins survive a broker restart");
            pinsBeyondTheListPage();
            ThreadActivity.event("item/completed", user(A, "And a hotel"), true, 20_000);
            check(!ThreadActivity.pinToTop(A, false, 5_000).getBoolean("pinnedToTop") && !pinnedOnDisk(file, A), "unpinning is on disk too");
            check("And a hotel".equals(row(A).getString("lastUserText")), "and keeps the rest of the record");
            ThreadActivity.pinToTop("3f0e0d0c-0b0a-4908-8706-050403020100", false, 6_000);
            check(!new JSONObject(Files.readString(file)).getJSONObject("threads").has("3f0e0d0c-0b0a-4908-8706-050403020100"), "unpinning an unknown thread records nothing");

            // The directory's name is taken by a file: nothing can be written there.
            Path blocked = Files.writeString(directory.resolve("blocked"), "");
            ThreadActivity.restart(blocked.resolve("thread-activity.json").toFile());
            try { ThreadActivity.pinToTop(A, true, 7_000); check(false, "an unsaved pin is not confirmed"); }
            catch (java.io.IOException expected) { check("PIN_NOT_SAVED".equals(expected.getMessage()), "the failure names itself"); }
            check(!row(A).getBoolean("pinnedToTop"), "and is taken back");
        } finally {
            try (java.util.stream.Stream<Path> files = Files.list(directory)) { for (Path one : files.toList()) Files.delete(one); }
            Files.delete(directory);
        }
    }

    /** With A and B pinned: the list reads those its own page did not reach, and only those it would show. */
    private static void pinsBeyondTheListPage() throws Exception {
        java.util.List<String> read = new java.util.ArrayList<>();
        ThreadActivity.Reader codex = id -> {
            read.add(id);
            return new JSONObject().put("id", id).put("modelProvider", A.equals(id) ? "openai" : "magpie");
        };
        java.util.List<JSONObject> rows = ThreadActivity.pinnedBeyond(B::equals, codex, "openai");
        check(rows.size() == 1 && A.equals(rows.get(0).getString("id")) && read.equals(java.util.List.of(A)), "a pinned thread beyond the page is read, a listed one is not");
        check(ThreadActivity.pinnedBeyond(id -> false, codex, "openai").size() == 1, "a thread of another provider stays out, as in the list");
        check(ThreadActivity.pinnedBeyond(id -> false, id -> { throw new java.io.IOException("gone"); }, "openai").isEmpty(), "an unreadable one does not fail the list");
    }

    public static void main(String[] args) throws Exception {
        sharedReceiptCases(Path.of(args[0]));
        pins();
        ThreadActivity.reset(new JSONObject());
        check(!row(A).has("lastUserText") && !row(A).getBoolean("unread"), "a thread seen before the record starts read");

        // Named threads never ask for a title, so no model run starts on the host.
        ThreadActivity.event("item/completed", user(A, "Plan a\n  Kyoto trip"), true, 1_000);
        check("Plan a Kyoto trip".equals(row(A).getString("lastUserText")), "the latest request, on one line");
        check(row(A).getLong("lastUserAt") == 1_000 && !row(A).getBoolean("unread"), "a request alone is not unread");

        ThreadActivity.event("turn/completed", turn(A, "completed"), true, 2_000);
        check(row(A).getBoolean("unread") && row(A).getLong("lastReplyAt") == 2_000, "a finished reply is unread");

        JSONObject read = ThreadActivity.markRead(A, 3_000);
        check(!read.getBoolean("unread") && read.getLong("readAt") == 3_000 && A.equals(read.getString("threadId")), "markRead clears it");

        ThreadActivity.event("turn/completed", turn(A, "interrupted"), true, 4_000);
        check(!row(A).getBoolean("unread"), "a turn the user stopped brings no new message");
        ThreadActivity.event("turn/completed", turn(A, "failed"), true, 5_000);
        check(row(A).getBoolean("unread"), "a failed turn has an error to read");

        ThreadActivity.event("item/completed", user(A, "Check the flight on Nov 2"), true, 6_000);
        check("Check the flight on Nov 2".equals(row(A).getString("lastUserText")), "the newest request replaces the older");

        JSONObject attachmentOnly = new JSONObject().put("threadId", A).put("item", new JSONObject().put("type", "userMessage")
                .put("content", new JSONArray().put(new JSONObject().put("type", "localImage").put("path", "/x.png"))));
        ThreadActivity.event("item/completed", attachmentOnly, true, 7_000);
        check(row(A).getLong("lastUserAt") == 6_000, "a message without text keeps the last request");

        StringBuilder long_ = new StringBuilder();
        for (int i = 0; i < 100; i++) long_.append("word ");
        ThreadActivity.event("item/completed", user(A, long_.toString()), true, 8_000);
        check(row(A).getString("lastUserText").length() == ThreadActivity.MAX_TEXT && row(A).getString("lastUserText").endsWith("…"), "long requests are clipped");

        ThreadActivity.event("item/completed", user("not-a-thread", "x"), true, 9_000);
        ThreadActivity.event("item/started", user(B, "x"), true, 9_000);
        check(!row(B).has("lastUserText"), "only completed user items of real threads count");

        ThreadActivity.reset(new JSONObject().put(B, new JSONObject().put("title", "Kyoto travel plan")));
        check("Kyoto travel plan".equals(row(B).getString("name")), "an unnamed row takes the generated title");
        JSONObject own = ThreadActivity.fields(B, new JSONObject().put("id", B).put("name", "My trip"));
        check("My trip".equals(own.getString("name")), "a title the user set wins");

        ThreadActivity.reset(new JSONObject());
        ThreadActivity.event("item/completed", new JSONObject().put("threadId", A).put("item", new JSONObject().put("type", "agentMessage")
                .put("phase", "final_answer").put("text", "Your figurine is ready.\n" + FIGURINE + "\n")), true, 9_500);
        check("Your figurine is ready.".equals(row(A).getString("lastReplyText")), "a figurine receipt is not reply text");
        // Only a receipt the chat makes a card is left out: anything else that starts like one stays as written.
        check("Ready.\ntaku-figurine-app:org.x".equals(ThreadActivity.readable("Ready.\ntaku-figurine-app:org.x")), "keep a receipt that names no local app");
        check(ThreadActivity.readable("Ready.\n" + MENU + "0").endsWith(MENU + "0"), "keep a receipt with a 33-digit ID");
        check(ThreadActivity.readable(MENU + "\nMore").startsWith(MENU), "keep a receipt that is not the last line");
        JSONObject reply = new JSONObject().put("threadId", A).put("item", new JSONObject().put("type", "agentMessage")
                .put("phase", "final_answer").put("text", "## Done\n**The overall layout** is ready for review.\n" + MENU));
        ThreadActivity.event("item/completed", reply, true, 10_000);
        check("Done The overall layout is ready for review.".equals(row(A).getString("lastReplyText")), "the final answer, plain: " + row(A).optString("lastReplyText"));
        String web = "taku-web-app:my-project@" + "d".repeat(64);
        check(ThreadActivity.readable("Ready.\n" + web + "\n").equals("Ready."), "hide terminal web receipt in the list");
        check(ThreadActivity.readable(web + "\nMore").startsWith(web), "keep a non-terminal example");
        JSONObject commentary = new JSONObject().put("threadId", A).put("item", new JSONObject().put("type", "agentMessage")
                .put("phase", "commentary").put("text", "Let me check"));
        ThreadActivity.event("item/completed", commentary, true, 11_000);
        check(row(A).getString("lastReplyText").startsWith("Done"), "commentary between tools is not the reply");
        check(!row(A).has("lastUserText"), "a reply is not the user's request");

        // TurnStep: what a running turn is doing, for the pinned Task capsules.
        JSONObject state = new JSONObject();
        TurnStep.observe(state, "turn/started", new JSONObject().put("threadId", A).put("turn", new JSONObject().put("id", "t")));
        TurnStep.observe(state, "item/started", new JSONObject().put("item", new JSONObject().put("type", "reasoning").put("id", "r1")));
        for (String delta : new String[]{"**Searching ", "for hotels**\n\nI will look"})
            TurnStep.observe(state, "item/reasoning/summaryTextDelta", new JSONObject().put("itemId", "r1").put("summaryIndex", 0).put("delta", delta));
        check("Searching for hotels".equals(state.getJSONObject("step").getString("title")), "the reasoning heading names the step");
        TurnStep.observe(state, "item/started", new JSONObject().put("item", new JSONObject().put("type", "webSearch").put("id", "w")));
        check("webSearch".equals(state.getJSONObject("step").getString("type"))
                && "Searching for hotels".equals(state.getJSONObject("step").getString("title")), "a tool keeps the heading that explains it");
        TurnStep.observe(state, "item/started", new JSONObject().put("item", new JSONObject().put("type", "dynamicToolCall")
                .put("tool", "panels_create").put("namespace", "taku_phone")));
        check("panels_create".equals(state.getJSONObject("step").getString("tool")), "a tool call keeps its own name");
        TurnStep.observe(state, "item/started", new JSONObject().put("item", new JSONObject().put("type", "userMessage")));
        check("dynamicToolCall".equals(state.getJSONObject("step").getString("type")), "the user's own message is not a step");
        TurnStep.observe(state, "turn/completed", new JSONObject().put("turn", new JSONObject().put("id", "t")));
        check(!state.has("step") && !state.has("stepSummary"), "the step ends with its turn");

        // Review fixes: Android reads a JSON-null name as "null"; runtime notes are not typed text;
        // only paired emphasis marks are Markdown.
        check(!ThreadActivity.hasName(new JSONObject().put("name", JSONObject.NULL)), "a JSON-null name is no name");
        check(!ThreadActivity.hasName(new JSONObject().put("name", "null")), "Android's text \"null\" is no name");
        check(!ThreadActivity.hasName(new JSONObject().put("name", "  ")) && !ThreadActivity.hasName(new JSONObject()), "blank or absent is no name");
        check(ThreadActivity.hasName(new JSONObject().put("name", "My trip")), "a real name");
        ThreadActivity.reset(new JSONObject().put(B, new JSONObject().put("title", "Kyoto travel plan")));
        check("Kyoto travel plan".equals(ThreadActivity.fields(B, new JSONObject().put("id", B).put("name", "null")).getString("name")),
                "a generated title replaces Android's \"null\"");
        JSONObject noted = new JSONObject().put("threadId", A).put("item", new JSONObject().put("type", "userMessage").put("content", new JSONArray()
                .put(new JSONObject().put("type", "text").put("text", "Which seat?"))
                .put(new JSONObject().put("type", "text").put("text", "The user's message replies to an earlier reply from Taku (quote: reply, id: r1). Quoted:\nYour flight is booked"))
                .put(new JSONObject().put("type", "text").put("text", "The user attached the plugin \"Maps\" (id: maps) to this message."))
                .put(new JSONObject().put("type", "text").put("text", "User-selected attachment: a.pdf\nLocal path: /data/user/0/org.agentos.assistant/files/composer-attachments/x/a.pdf"))));
        check("Which seat?".equals(ThreadActivity.userText(noted.getJSONObject("item"))), "runtime notes are left out: " + ThreadActivity.userText(noted.getJSONObject("item")));
        JSONObject file = new JSONObject().put("type", "agentMessage").put("phase", "final_answer")
                .put("text", "Saved to report_2026_q4.csv, *done* and __checked__; a*b and `snake_case` too.");
        check("Saved to report_2026_q4.csv, done and checked; a*b and snake_case too.".equals(ThreadActivity.replyText(file)),
                "only paired marks go: " + ThreadActivity.replyText(file));
        JSONObject nullTool = new JSONObject();
        TurnStep.observe(nullTool, "item/started", new JSONObject().put("item", new JSONObject().put("type", "webSearch").put("tool", JSONObject.NULL).put("server", "null")));
        check(!nullTool.getJSONObject("step").has("tool") && !nullTool.getJSONObject("step").has("server"), "a null tool name is no name");

        // Issue #131 F01: a reply is its readable text; the reply protocol is never shown.
        String protocol = "@taku.reply/1\n{\"catalogVersion\":\"taku-chat-feed-1\",\"root\":\"card\"}";
        check(ThreadActivity.readable(protocol).isEmpty() && ThreadActivity.readable("```\n" + protocol + "\n```").isEmpty(), "protocol text is never a reply");
        ThreadActivity.reset(new JSONObject());
        ThreadActivity.event("item/completed", new JSONObject().put("threadId", A).put("item", new JSONObject().put("type", "agentMessage")
                .put("phase", "final_answer").put("text", protocol)), true, 1);
        check(!row(A).has("lastReplyText"), "a raw protocol item is not recorded");
        ThreadActivity.event("turn/completed", turn(A, "completed"), true, 2, "The overall layout is **ready** for review.");
        check("The overall layout is ready for review.".equals(row(A).getString("lastReplyText")), "the turn's readable reply is recorded");
        // F01 / F02 for records saved by earlier builds: repaired as they load.
        JSONObject old = new JSONObject()
                .put(A, new JSONObject().put("lastUserText", "Reply only: Quote received. The user's message replies to the card (quote: card, id: c1). Quoted: Hi")
                        .put("lastReplyText", protocol))
                .put(B, new JSONObject().put("lastUserText", "The user attached the plugin \"Maps\" (id: maps) to this message.").put("lastReplyText", "Fine"));
        check(ThreadActivity.repair(old), "old records change");
        check("Reply only: Quote received.".equals(old.getJSONObject(A).getString("lastUserText")), "the request keeps only what was typed");
        check(!old.getJSONObject(A).has("lastReplyText") && old.getJSONObject(A).getBoolean("replyPending"), "a protocol reply waits to be rebuilt");
        check(!old.getJSONObject(B).has("lastUserText") && "Fine".equals(old.getJSONObject(B).getString("lastReplyText")), "a note-only request goes; a readable reply stays");
        check(!ThreadActivity.repair(old), "repair is idempotent");
        ThreadActivity.reset(old);
        check(ThreadActivity.replyPending(A), "pending until the list rebuilds it");
        ThreadActivity.restoreReply(A, "## Done\nThe overall layout is ready");
        check(!ThreadActivity.replyPending(A) && "Done The overall layout is ready".equals(row(A).getString("lastReplyText")), "rebuilt from the conversation");
        ThreadActivity.restoreReply(B, protocol);
        check("Fine".equals(row(B).getString("lastReplyText")), "an unreadable rebuild keeps nothing new");

        // A thread back from the archive keeps the time it was last used until someone uses it again.
        ThreadActivity.reset(new JSONObject());
        ThreadActivity.restored(A, 1_000, 9_000);
        check(ThreadActivity.fields(A, new JSONObject().put("updatedAt", 9_000)).getLong("updatedAt") == 1_000, "the restore itself is not a use");
        check(ThreadActivity.fields(A, new JSONObject().put("updatedAt", 9_001)).getLong("updatedAt") == 9_001, "a new turn is");
        check(ThreadActivity.fields(B, new JSONObject().put("updatedAt", 9_000)).getLong("updatedAt") == 9_000, "other threads keep their own time");
        ThreadActivity.restored(A, 9_000, 12_000);
        check(ThreadActivity.fields(A, new JSONObject().put("updatedAt", 12_000)).getLong("updatedAt") == 1_000, "archived and restored again unused, it is still as old");
        ThreadActivity.restored(A, 12_500, 15_000);
        check(ThreadActivity.fields(A, new JSONObject().put("updatedAt", 15_000)).getLong("updatedAt") == 12_500, "used in between, it is as old as that use");

        try { ThreadActivity.markRead("../x", 1); check(false, "markRead checks the identifier"); }
        catch (IllegalArgumentException expected) { }
        System.out.println("PASS ThreadActivityTest: latest request and reply, unread replies, read marks, titles, turn steps");
    }
}
