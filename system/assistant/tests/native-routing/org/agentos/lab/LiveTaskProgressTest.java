package org.agentos.lab;

import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/** What `live/task-read` progress may say: tool and command names, bare hosts, and no codes or secrets. */
public final class LiveTaskProgressTest {
    private static final String THREAD = "thread", TURN = "turn";

    private static void check(boolean condition, String label) { if (!condition) throw new AssertionError(label); }

    private static JSONObject view(JSONObject... items) {
        JSONArray list = new JSONArray().put(new JSONObject().put("type", "userMessage").put("text", "Do it"));
        for (JSONObject item : items) list.put(item);
        return new JSONObject().put("id", THREAD).put("turns", new JSONArray()
                .put(new JSONObject().put("id", "older").put("items", new JSONArray().put(new JSONObject().put("type", "agentMessage").put("text", "old turn"))))
                .put(new JSONObject().put("id", TURN).put("items", list)));
    }

    private static String progress(JSONObject view) throws Exception { return progress(view, null, List.of(), false); }

    private static String progress(JSONObject view, JSONObject state, List<JSONObject> pending, boolean needsUser) throws Exception {
        JSONObject result = new JSONObject();
        LiveTaskProgress.append(result, THREAD, TURN, LiveTaskProgress.capture(view, TURN), state, pending, needsUser);
        return result.optString("progress");
    }

    private static JSONObject running(JSONObject item) { return item.put("status", "inProgress"); }

    public static void main(String[] args) throws Exception {
        for(String[] spec:new String[][]{{"camera","record_video","Recording a video"},{"calls","place_call","Placing a phone call"},{"sms","send_mms","Sending an MMS"},{"recorder","play","Playing a voice memo"}}) {
            for(boolean encoded:new boolean[]{true,false}) {
                JSONObject details=new JSONObject().put("action",spec[1]).put("number","+12025550123").put("body","private caption");
                String label=progress(view(running(new JSONObject().put("type","dynamicToolCall").put("tool","taku_phone."+spec[0])
                        .put("arguments",encoded?details.toString():details))));
                check(label.equals(spec[2]),"Native action progress labels exclude arguments: "+spec[1]);
            }
        }
        // Commands: the executable's name only, never its arguments.
        String curl = progress(view(running(new JSONObject().put("type", "commandExecution")
                .put("command", "/usr/bin/curl -u alice:hunter2 https://api.example.com/v1?token=abc"))));
        check(curl.equals("Running curl"), "command name only: " + curl);
        String wrapped = progress(view(running(new JSONObject().put("type", "commandExecution")
                .put("command", "/bin/bash -lc \"grep -r password ~/notes\""))));
        check(wrapped.equals("Running grep"), "a shell wrapper is named by its command: " + wrapped);
        String odd = progress(view(running(new JSONObject().put("type", "commandExecution").put("command", "PASSWORD=x ./deploy"))));
        check(odd.equals("Running a command"), "an assignment is not a command name: " + odd);

        // Tools: names, never arguments; a URL argument names its host without userinfo.
        String app = progress(view(running(new JSONObject().put("type", "dynamicToolCall").put("tool", "taku_phone.open_app")
                .put("arguments", new JSONObject().put("app", "My Bank")))));
        check(app.equals("Opening an app"), "app argument withheld: " + app);
        String page = progress(view(running(new JSONObject().put("type", "mcpToolCall").put("tool", "browser__fetch")
                .put("arguments", "{\"url\":\"https://bob:s3cret@WWW.Example.com:8443/private/path?q=1\"}"))));
        check(page.equals("Reading example.com:8443"), "host only, userinfo dropped: " + page);
        String search = progress(view(running(new JSONObject().put("type", "webSearch").put("query", "symptoms of my diagnosis"))));
        check(search.equals("Searching the web"), "search query withheld: " + search);
        String open = progress(view(running(new JSONObject().put("type", "webSearch")
                .put("action", new JSONObject().put("type", "openPage").put("url", "http://user@news.example.org/a")))));
        check(open.equals("Reading news.example.org"), "opened page host: " + open);
        String custom = progress(view(running(new JSONObject().put("type", "mcpToolCall").put("tool", "calendar__create_event")
                .put("arguments", new JSONObject().put("title", "Doctor at 3")))));
        check(custom.equals("Using create event"), "generic tool name: " + custom);

        // Agent text passes the one-time code filter.
        String note = progress(view(new JSONObject().put("type", "agentMessage").put("text", "Comparing three flights now")));
        check(note.equals("Comparing three flights now"), "ordinary note kept: " + note);
        String otp = progress(view(new JSONObject().put("type", "agentMessage").put("text", "Your verification code is 482913, entering it")));
        check(otp.isEmpty(), "a one-time code is withheld: " + otp);
        String reasoning = progress(view(
                new JSONObject().put("type", "reasoning").put("summary", new JSONArray().put("Checking the seat map")),
                new JSONObject().put("type", "agentMessage").put("text", "Using key sk-abcdefghijklmnopqrstuvwxyz123456")));
        check(reasoning.equals("Checking the seat map"), "a withheld message falls back to clean reasoning: " + reasoning);
        String secretReasoning = progress(view(new JSONObject().put("type", "reasoning").put("summary", new JSONArray().put("The SMS says the passcode is 1234"))));
        check(secretReasoning.isEmpty(), "reasoning passes the filter: " + secretReasoning);
        JSONObject plan = new JSONObject().put("plan", new JSONObject().put("plan", new JSONArray()
                .put(new JSONObject().put("step", "Enter the login code 774411").put("status", "in_progress"))));
        String planned = progress(view(), plan, List.of(), false);
        check(planned.isEmpty(), "a plan step with a code is withheld: " + planned);

        // Questions: filtered text, else the generic wait.
        JSONObject codeQuestion = new JSONObject().put("key", "q1").put("params", new JSONObject().put("threadId", THREAD).put("turnId", TURN)
                .put("arguments", new JSONObject().put("question", "Read me the 6-digit OTP from your SMS")));
        String waiting = progress(view(), null, List.of(codeQuestion), true);
        check(waiting.equals("Waiting for user input on screen"), "an OTP question is not read out: " + waiting);
        JSONObject plainQuestion = new JSONObject().put("key", "q2").put("params", new JSONObject().put("threadId", THREAD).put("turnId", TURN)
                .put("arguments", new JSONObject().put("question", "Window or aisle?")));
        String asked = progress(view(), null, List.of(plainQuestion), true);
        check(asked.equals("Waiting for user: Window or aisle?"), "an ordinary question is read out: " + asked);

        // History steps (`history scope=task`) follow the same rules as progress.
        JSONArray steps = LiveTaskProgress.historySteps(new JSONObject().put("items", new JSONArray()
                .put(new JSONObject().put("type", "userMessage").put("content", new JSONArray()
                        .put(new JSONObject().put("type", "text").put("text", "Book the table")).put(new JSONObject().put("type", "image"))))
                .put(new JSONObject().put("type", "commandExecution").put("command", "curl -H '" + "Authorization: Bearer sk-live-abc' https://user:pass@api.example.com/x"))
                .put(new JSONObject().put("type", "mcpToolCall").put("tool", "browser__fetch").put("arguments", "{\"url\":\"https://bob:pw@shop.example.com/cart\"}"))
                .put(new JSONObject().put("type", "agentMessage").put("text", "Your verification code is 482913"))
                .put(new JSONObject().put("type", "reasoning").put("summary", new JSONArray().put("Comparing two times")))
                .put(new JSONObject().put("type", "agentMessage").put("text", "@taku.reply/abc"))
                .put(new JSONObject().put("type", "agentMessage").put("text", "Booked for 7pm"))
                .put(new JSONObject().put("type", "contextCompaction").put("summary", "raw"))));
        String projected = steps.toString();
        check(steps.length() == 5, "user words, two step labels, reasoning and the final reply: " + projected);
        check(steps.getJSONObject(0).getString("text").equals("Book the table"), "user words kept: " + projected);
        check(steps.getJSONObject(1).getString("text").equals("Running curl"), "command named only: " + projected);
        check(steps.getJSONObject(2).getString("text").equals("Reading shop.example.com"), "tool host only: " + projected);
        check(!projected.contains("sk-live") && !projected.contains("pass@") && !projected.contains("pw@") && !projected.contains("482913"),
                "no argument, credential or code: " + projected);
        check(steps.getJSONObject(3).getString("text").equals("Comparing two times") && steps.getJSONObject(4).getString("text").equals("Booked for 7pm"),
                "clean reasoning and message kept: " + projected);
        check(LiveTaskProgress.historySteps(null).length() == 0, "no turn, no steps");

        check(LiveTaskProgress.hostOf("https://a:b@Example.COM/x").equals("example.com"), "hostOf drops userinfo");
        check(LiveTaskProgress.commandName("\"python3\" script.py --token x").equals("python3"), "quoted executable");
        System.out.println("PASS LiveTaskProgressTest: names without arguments, bare hosts, filtered notes, plans, questions and history steps");
    }
}
