package org.agentos.lab;

import org.json.JSONArray;
import org.json.JSONObject;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Foreground handoff to the existing meeting-look page and its one-shot Submit action. */
final class MeetingLookHandoff {
    private static final String PACKAGE = "org.taku.tryon";
    private static final String SCHEMA = "taku.zoom-meeting-look.v1";
    private static final Pattern REQUEST = Pattern.compile("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}");
    private static final Pattern ZOOM_INVITE = Pattern.compile(
            "https://(?:[A-Za-z0-9-]+\\.)*zoom\\.us(?::443)?/j/[0-9]{9,11}(?:\\?[^\\s<>\"\\p{IsHan}]*)?",
            Pattern.CASE_INSENSITIVE);

    static JSONObject definition() throws Exception {
        return new JSONObject().put("type", "function").put("name", "prepare_meeting_look")
                .put("description", "For an explicit request to prepare or recommend an outfit for an interview, Zoom or video meeting, including 帮我准备穿搭，我要面试: show the real Meeting Look surface and request an outfit recommendation. The user does not need to say virtual, try-on or Zoom. Use their known occasion and preferences as prompt; missing role or style can be adjusted after the first proposal. "
                        + "Pass the user's outfit goal, role and style in prompt, without invitation URLs or passcodes. Include a single exact Zoom invitation and title only when their association with this meeting is verified. "
                        + "The meeting can remain unspecified. The user chooses Preview on me and Use this look in Zoom in the UI. This tool does not start the camera, accept the outfit, open Zoom or join.")
                .put("inputSchema", new JSONObject().put("type", "object").put("additionalProperties", false)
                        .put("required", new JSONArray().put("prompt"))
                        .put("properties", new JSONObject().put("prompt", PhoneNativeTools.string(1000))
                                .put("meetingUrl", PhoneNativeTools.string(2048))
                                .put("meetingTitle", PhoneNativeTools.string(160))));
    }

    static JSONObject prepare(JSONObject args) throws Exception {
        String prompt = ZOOM_INVITE.matcher(requiredText(args, "prompt", 1000)).replaceAll("").strip();
        if (prompt.isEmpty()) throw new IOException("MEETING_LOOK_OUTFIT_REQUEST_REQUIRED");
        String url = optionalText(args, "meetingUrl", 2048);
        String title = optionalText(args, "meetingTitle", 160);
        int user = requireTryOnPackage();

        PhoneTextInput.AUTOMATION_LOCK.lockInterruptibly();
        try {
            PhoneGestures.requireIdle();
            String before = call(user, "zoomMeetingLookStatus");
            if (!"true".equals(field(before, "ok"))) throw new IOException("MEETING_LOOK_UNAVAILABLE");
            if (!"false".equals(field(before, "active"))) throw new IOException("MEETING_LOOK_ALREADY_OPEN");
            String oldRequest = field(before, "requestId");
            String opened = call(user, "zoomMeetingLookOpen",
                    "prompt", prompt, "meetingUrl", url, "meetingTitle", title);
            if (!"true".equals(field(opened, "ok")) || !"true".equals(field(opened, "opened"))
                    || !"false".equals(field(opened, "startsCameraOrModel"))) {
                if ("invalid_request".equals(field(opened, "error")) && !url.isEmpty()) {
                    throw new IOException("MEETING_LOOK_INVITE_UNSUPPORTED");
                }
                throw new IOException("MEETING_LOOK_OPEN_UNCONFIRMED");
            }

            String request = awaitDraft(user, oldRequest, prompt, !url.isEmpty());
            String submitted = call(user, "zoomMeetingLookRespond", "requestId", request,
                    "action", "submit", "text", prompt);
            if (!"true".equals(field(submitted, "ok"))) throw new IOException("MEETING_LOOK_SUBMIT_UNCONFIRMED");
            return new JSONObject().put("opened", true).put("recommendationRequested", true)
                    .put("meetingContextProvided", !url.isEmpty());
        } finally {
            PhoneTextInput.AUTOMATION_LOCK.unlock();
        }
    }

    private static int requireTryOnPackage() throws Exception {
        WorkspacePolicy.requireAppAllowed(PACKAGE);
        // The provider and explicit meeting-look Activity also work when launcher entries are hidden.
        JSONObject snapshot = PhoneAppCatalog.DEVICE.read(PACKAGE);
        JSONArray packages = snapshot.getJSONArray("apps");
        JSONObject app = packages.optJSONObject(0);
        if (packages.length() != 1 || app == null || !PACKAGE.equals(app.optString("packageName"))
                || !app.optBoolean("installed")) throw new IOException("MEETING_LOOK_APP_NOT_INSTALLED");
        if (!app.optBoolean("enabled") || app.optBoolean("suspended")) {
            throw new IOException("MEETING_LOOK_APP_UNAVAILABLE");
        }
        return snapshot.getInt("userId");
    }

    private static String awaitDraft(int user, String oldRequest, String prompt, boolean hasMeeting) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        do {
            String status = call(user, "zoomMeetingLookStatus");
            if ("true".equals(field(status, "active"))) {
                String request = field(status, "requestId");
                if (REQUEST.matcher(request).matches() && !request.equals(oldRequest)
                        && "true".equals(field(status, "ok"))
                        && "idle".equals(field(status, "phase"))
                        && Boolean.toString(hasMeeting).equals(field(status, "meetingContextProvided"))
                        && "true".equals(field(status, "canSubmit")) && hasExactDraft(status, prompt)) return request;
                throw new IOException("MEETING_LOOK_DRAFT_CHANGED");
            }
            Thread.sleep(100);
        } while (System.nanoTime() < deadline);
        throw new IOException("MEETING_LOOK_DRAFT_NOT_VISIBLE");
    }

    private static String call(int user, String method, String... extras) throws Exception {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        if (PhoneAppCatalog.currentUser() != user) throw new IOException("ANDROID_USER_CHANGED");
        WorkspacePolicy.requireAppAllowed(PACKAGE);
        JSONObject payload = new JSONObject().put("schema", SCHEMA);
        for (int i = 0; i < extras.length; i += 2)
            if (!extras[i + 1].isEmpty()) payload.put(extras[i], extras[i + 1]);
        List<String> command = new ArrayList<>(List.of("/system/bin/content", "call",
                "--user", Integer.toString(user), "--uri", "content://org.taku.tryon.api",
                "--method", method, "--arg", payload.toString()));
        try {
            return MemoryBridge.command(command.toArray(new String[0]));
        } catch (InterruptedException interrupted) {
            throw interrupted;
        } catch (Exception unavailable) {
            // Never return the content command or its output, which may contain an invite.
            throw new IOException("MEETING_LOOK_SERVICE_UNAVAILABLE");
        }
    }

    static String contentExtra(String value) {
        return value.replace("\\", "\\\\").replace(":", "\\:");
    }

    // Android's content utility renders Bundle fields as text. Repeated or ambiguous fields
    // cannot authorize a response. The Activity also verifies the opaque current request ID.
    static String field(String bundle, String name) {
        if (!bundle.strip().startsWith("Result: Bundle[{")) return "";
        Matcher field = Pattern.compile("(?:\\[\\{|, )" + name + "=([^,}\\r\\n]*)(?:, |\\}\\])").matcher(bundle);
        if (!field.find()) return "";
        String value = field.group(1);
        return field.find(field.end(1)) ? "" : value;
    }

    static boolean hasExactDraft(String bundle, String prompt) {
        return Pattern.compile("(?:\\[\\{|, )draft=" + Pattern.quote(prompt) + "(?:, |\\}\\])")
                .matcher(bundle).find()
                && Pattern.compile("(?:\\[\\{|, )draft=").matcher(bundle).results().limit(2).count() == 1;
    }

    private static String requiredText(JSONObject args, String key, int max) throws IOException {
        String value = optionalText(args, key, max);
        if (value.isEmpty()) throw new IOException("MEETING_LOOK_OUTFIT_REQUEST_REQUIRED");
        return value;
    }

    private static String optionalText(JSONObject args, String key, int max) throws IOException {
        Object input = args.opt(key);
        if (input == null) return "";
        if (!(input instanceof String)) throw new IOException("MEETING_LOOK_INVALID_ARGUMENTS");
        String value = ((String) input).strip();
        if (value.length() > max || value.chars().anyMatch(Character::isISOControl)) {
            throw new IOException("MEETING_LOOK_INVALID_ARGUMENTS");
        }
        return value;
    }
}
