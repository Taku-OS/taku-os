package org.agentos.lab;

import org.json.JSONArray;
import org.json.JSONObject;

/** The conversation list's activity record: latest request, unread replies, read marks and titles. */
public final class ThreadActivityTest {
    private static final String A = "0f0e0d0c-0b0a-4908-8706-050403020100";
    private static final String B = "1f0e0d0c-0b0a-4908-8706-050403020100";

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

    public static void main(String[] args) throws Exception {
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

        try { ThreadActivity.markRead("../x", 1); check(false, "markRead checks the identifier"); }
        catch (IllegalArgumentException expected) { }
        System.out.println("PASS ThreadActivityTest: latest request, unread replies, read marks, titles");
    }
}
