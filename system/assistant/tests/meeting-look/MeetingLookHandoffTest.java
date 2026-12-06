package org.agentos.lab;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;
import org.json.JSONArray;
import org.json.JSONObject;

/** Exercises the native action with fixed provider receipts and no Android device. */
public final class MeetingLookHandoffTest {
    private static final String PROMPT = "5分钟后有一场产品设计师面试，帮我换装";
    private static final String INVITE = "https://example.zoom.us/j/1234567890?pwd=example";
    private static final String ID = "3fbf80ea-2401-478d-98ad-663e11185943";
    private static final String INACTIVE = "Result: Bundle[{active=false, requestId=, ok=true}]\n";
    private static final String OPENED = "Result: Bundle[{startsCameraOrModel=false, opened=true, ok=true}]\n";

    public static void main(String[] args) throws Exception {
        JSONObject request = new JSONObject().put("prompt", PROMPT + " " + INVITE).put("meetingUrl", INVITE)
                .put("meetingTitle", "Interview: product design");
        MemoryBridge.replies(INACTIVE, OPENED, status(PROMPT, true), "Result: Bundle[{ok=true}]\n");
        JSONObject result = MeetingLookHandoff.prepare(request);
        check(result.getBoolean("recommendationRequested") && result.getBoolean("meetingContextProvided"), "real invite handoff");
        List<String> open = MemoryBridge.commands.get(1);
        JSONObject openArgs = new JSONObject(open.get(open.indexOf("--arg")+1));
        check(!open.contains("--extra") && openArgs.getString("meetingUrl").equals(INVITE), "exact invitation uses JSON, never colon-split extras");
        check(openArgs.getString("meetingTitle").equals("Interview: product design"), "title punctuation survives JSON carrier");
        List<String> submit = MemoryBridge.commands.get(3);
        JSONObject submitted = new JSONObject(submit.get(submit.indexOf("--arg")+1));
        check(submitted.getString("requestId").equals(ID) && submitted.getString("action").equals("submit")
                && submitted.getString("text").equals(PROMPT), "submits current visible one-shot draft");
        check(submit.stream().noneMatch(value -> value.contains("pwd=")) && !result.toString().contains("pwd="),
                "invitation stays out of recommendation and receipt");

        JSONObject previewOnly = new JSONObject().put("prompt", PROMPT);
        MemoryBridge.replies(INACTIVE, OPENED, status(PROMPT, false), "Result: Bundle[{ok=true}]\n");
        check(!MeetingLookHandoff.prepare(previewOnly).getBoolean("meetingContextProvided"), "hidden launcher supports preview without invite");
        check(MemoryBridge.commands.get(1).stream().noneMatch(value -> value.startsWith("meetingUrl:")), "no fabricated invite");

        MemoryBridge.replies();
        PhoneAppCatalog.enabled = false;
        expectFailure(previewOnly, "MEETING_LOOK_APP_UNAVAILABLE", 0);
        PhoneAppCatalog.enabled = true;
        PhoneAppCatalog.suspended = true;
        expectFailure(previewOnly, "MEETING_LOOK_APP_UNAVAILABLE", 0);
        PhoneAppCatalog.suspended = false;
        PhoneAppCatalog.installed = false;
        expectFailure(previewOnly, "MEETING_LOOK_APP_NOT_INSTALLED", 0);
        PhoneAppCatalog.installed = true;

        MemoryBridge.replies(status(PROMPT, false));
        expectFailure(previewOnly, "MEETING_LOOK_ALREADY_OPEN", 1);

        MemoryBridge.replies(INACTIVE, OPENED, status("The user changed this request", false));
        expectFailure(previewOnly, "MEETING_LOOK_DRAFT_CHANGED", 3);

        MemoryBridge.replies(INACTIVE, OPENED, status(PROMPT, false).replace("ok=true", "ok=false, ok=true"));
        expectFailure(previewOnly, "MEETING_LOOK_DRAFT_CHANGED", 3);

        MemoryBridge.replies(INACTIVE, OPENED, status(PROMPT, false).replace("canSubmit=true", "canSubmit=false"));
        expectFailure(previewOnly, "MEETING_LOOK_DRAFT_CHANGED", 3);

        MemoryBridge.replies(INACTIVE, "Result: Bundle[{error=invalid_request, opened=false, ok=false}]\n");
        expectFailure(request, "MEETING_LOOK_INVITE_UNSUPPORTED", 2);
        System.out.println("MeetingLookHandoffTest: provider checks passed (no Android device)");
    }

    private static String status(String draft, boolean hasMeeting) {
        return "Result: Bundle[{phase=idle, active=true, requestId=" + ID
                + ", allowedActions=Supplier{VAL_LIST@436+124}, canSubmit=true, meetingContextProvided=" + hasMeeting
                + ", ok=true, draft=" + draft + "}]\n";
    }

    private static void expectFailure(JSONObject request, String code, int calls) throws Exception {
        try {
            MeetingLookHandoff.prepare(request);
            throw new AssertionError("expected " + code);
        } catch (IOException error) {
            check(code.equals(error.getMessage()), "reported " + code);
            check(MemoryBridge.commands.size() == calls, "stopped after " + code);
        }
    }

    private static void check(boolean condition, String detail) {
        if (!condition) throw new AssertionError(detail);
    }
}

final class PhoneNativeTools {
    static JSONObject string(int max) { return new JSONObject().put("type", "string").put("maxLength", max); }
}

final class PhoneAppCatalog {
    interface Source { JSONObject read(String exactPackage); }
    static boolean installed = true, enabled = true, suspended;
    static final Source DEVICE = exactPackage -> {
        if (!"org.taku.tryon".equals(exactPackage)) throw new AssertionError("unexpected package " + exactPackage);
        JSONArray apps = new JSONArray();
        if (installed) apps.put(new JSONObject().put("packageName", exactPackage).put("installed", true)
                .put("enabled", enabled).put("suspended", suspended).put("launchable", false));
        return new JSONObject().put("userId", currentUser()).put("apps", apps);
    };
    static int currentUser() { return 0; }
}

final class WorkspacePolicy {
    static void requireAppAllowed(String pkg) { }
}

final class PhoneTextInput {
    static final ReentrantLock AUTOMATION_LOCK = new ReentrantLock();
}

final class PhoneGestures {
    static void requireIdle() { }
}

final class MemoryBridge {
    private static final ArrayDeque<String> answers = new ArrayDeque<>();
    static final List<List<String>> commands = new ArrayList<>();

    static void replies(String... results) {
        commands.clear();
        answers.clear();
        answers.addAll(List.of(results));
    }

    static String command(String... args) throws InterruptedException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        commands.add(List.of(args));
        return answers.remove();
    }
}
