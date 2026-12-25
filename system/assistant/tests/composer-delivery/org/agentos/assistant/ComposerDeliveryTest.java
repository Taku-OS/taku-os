package org.agentos.assistant;

import android.content.Context;
import android.content.SharedPreferences;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;

public final class ComposerDeliveryTest {
    public static void main(String[] args) throws Exception {
        Path files = Files.createTempDirectory("composer-steer");
        try {
            // The signed Agent UI (AgentGatewayProvider) marks its messages as the user's words; open-access callers do not.
            for (boolean agentUi : new boolean[]{true, false})
                for (boolean active : new boolean[]{true, false}) testSteer(files, active, agentUi);
            testMoveLeavesFromTheNamedDraft(files);
            testScreenshotStagedOutsideComposerLock(files);
            for (boolean granted : new boolean[]{false, true}) testSwitchTurnedOffWhileScreenshotStaged(files, granted);
            testReceiptKeepsFailureBeforeTurn(files);
        } finally {
            try (var paths = Files.walk(files)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
        System.out.println("PASS ComposerDeliveryTest");
    }

    /** `composer/move` takes the draft its threadId names, Home's or New task's, and only into a thread nothing was sent in. */
    private static void testMoveLeavesFromTheNamedDraft(Path files) throws Exception {
        Context context = new Context(files.toFile());
        SharedPreferences prefs = context.getSharedPreferences("agent-settings", Context.MODE_PRIVATE);
        String home = ComposerState.write(prefs, "", ComposerState.read(prefs, "").getString("revision"), "Written in Home").getString("revision");
        String task = ComposerState.write(prefs, ComposerPreferences.NEW_TASK, "", "For the task").getString("revision");
        String target = UUID.randomUUID().toString();
        var fresh = new AtomicReference<>(false);
        TaskRequests.threadRead = params -> new JSONObject().put("threadId", params.getString("threadId")).put("loaded", true).put("freshEmpty", fresh.get());
        NativeClient.transport = request -> new JSONObject().put("ready", true).put("activeTurnId", "");
        try {
            JSONObject input = AgentGatewayProtocol.request(AgentGatewayProtocol.COMPOSER_MOVE, new JSONObject()
                    .put("threadId", ComposerPreferences.NEW_TASK).put("revision", task).put("targetThreadId", target).toString());
            try {
                ComposerDelivery.move(context, input);
                throw new AssertionError("a thread with a conversation takes no draft");
            } catch (Exception expected) { check("DRAFT_TARGET_OCCUPIED".equals(expected.getMessage()), "occupied"); }
            fresh.set(true);
            check(ComposerDelivery.move(context, input).getString("text").equals("For the task"), "New task's draft moves");
            check(ComposerState.read(prefs, "").getString("revision").equals(home), "Home's draft stays as it was");
            input = AgentGatewayProtocol.request(AgentGatewayProtocol.COMPOSER_MOVE, new JSONObject()
                    .put("threadId", "").put("revision", home).put("targetThreadId", UUID.randomUUID().toString()).toString());
            check(ComposerDelivery.move(context, input).getString("text").equals("Written in Home"), "an existing caller still moves the \"\" draft");
        } finally { TaskRequests.threadRead = null; }
    }

    private static void testSteer(Path files, boolean active, boolean agentUi) throws Exception {
        Context context = new Context(files.toFile());
        SharedPreferences prefs = context.getSharedPreferences("agent-settings", Context.MODE_PRIVATE);
        check(prefs.edit().putString("modelConnectionMode", "magpie").commit(), "select the Magpie connection");
        String thread = UUID.randomUUID().toString();
        String text = "What is on the menu?";
        Path image = Files.createDirectories(files.resolve("composer-attachments")).resolve("menu.jpg");
        JSONObject scan = new JSONObject().put("menuText", "Curry 12").put("dishes", new JSONArray());
        JSONObject photo = new JSONObject().put("name", "Scanned menu.jpg").put("path", image.toString())
                .put("mime", "image/jpeg").put("menuContext", scan);
        String revision = ComposerState.write(prefs, thread, "", text).getString("revision");
        revision = ComposerState.addAttachment(prefs, thread, revision, photo).getString("revision");
        JSONObject input = new JSONObject().put("action", "steer").put("threadId", thread).put("expectedTurnId", "turn-a")
                .put("requestId", UUID.randomUUID().toString()).put("revision", revision).put("attachmentIds", new JSONArray().put("menu.jpg"));
        var steerParams = new AtomicReference<JSONObject>();
        var steerUserWords = new AtomicReference<Boolean>();
        NativeClient.transport = request -> {
            if ("state".equals(request.getString("op")))
                return new JSONObject().put("ready", true).put("activeTurnId", active ? "turn-a" : "");
            JSONObject params = request.getJSONObject("params");
            return switch (request.getString("method")) {
                case "model/list" -> new JSONObject().put("data", new JSONArray().put(new JSONObject().put("model", "group/current")));
                case "thread/read" -> new JSONObject().put("thread", new JSONObject().put("id", params.getString("threadId")));
                case "turn/steer" -> {
                    steerParams.set(params);
                    steerUserWords.set(request.optBoolean("userWords"));
                    check(!params.has("songFiles") && !params.has("songMessage"), "grants stay outside model parameters");
                    if (agentUi) {
                        check(input.getString("requestId").equals(request.opt("songMessage"))
                                && request.getJSONArray("songFiles").getString(0).equals("menu.jpg"),
                                "signed steer carries exactly the selected file identifiers in the private envelope");
                    } else check(!request.has("songMessage") && !request.has("songFiles"), "no OpenAccess grant");
                    yield new JSONObject().put("turnId", "turn-a");
                }
                default -> throw new AssertionError(request);
            };
        };
        TaskRequests.publishedOptions = null;
        Files.deleteIfExists(image);
        JSONObject denied = ComposerDelivery.call(context, AgentGatewayProtocol.COMPOSER_SUBMIT, input, agentUi);
        check("notSent".equals(denied.getString("state")) && "ATTACHMENT_UNAVAILABLE".equals(denied.getString("code")), "missing attachment receipt");
        check(ComposerState.INSTANCE.pendingRequestIds(prefs).isEmpty(), "missing file releases pending submission");
        check(steerParams.get() == null && TaskRequests.publishedOptions == null, "missing files cannot steer or publish");

        Files.write(image, new byte[]{1});
        input.put("requestId", UUID.randomUUID().toString());
        JSONObject receipt = ComposerDelivery.call(context, AgentGatewayProtocol.COMPOSER_SUBMIT, input, agentUi);
        check("accepted".equals(receipt.getString("state")), "next submission succeeds after replacing the attachment");
        if (active) {
            JSONObject params = steerParams.get();
            check(params.getString("expectedTurnId").equals("turn-a") && TaskRequests.publishedOptions == null, "steer the active turn");
            check(Boolean.valueOf(agentUi).equals(steerUserWords.get()), agentUi
                    ? "the Agent UI composer's steer is marked as the user's words for Taku Memory"
                    : "an open-access composer steer is not marked as the user's words");
            JSONArray content = params.getJSONArray("input");
            check(content.getJSONObject(0).getString("text").equals(text)
                    && content.getJSONObject(1).getString("path").equals(image.toFile().getCanonicalPath()), "steer carries speech and photo");
            JSONObject menu = params.getJSONObject("additionalContext").getJSONObject("taku-menu-photo-1");
            check(menu.getString("kind").equals("untrusted") && new JSONObject(menu.getString("value")).similar(scan), "steer carries menu data");
        } else {
            check(steerParams.get() == null && receipt.getJSONObject("result").getBoolean("queuedAfterTurn"), "changed turn publishes instead");
            check("group/current".equals(TaskRequests.publishedOptions.getString("model")), "published task uses the current assistant route");
            check(TaskRequests.publishedOptions.getJSONArray("attachments").getJSONObject(0).similar(photo), "published task retains the original menu photo and scan");
            check(TaskRequests.publishedOptions.optBoolean("userWords") == agentUi, agentUi
                    ? "the Agent UI's published task carries the user's-words mark"
                    : "an open-access published task carries no user's-words mark");
        }
    }

    /**
     * The invocation screenshot is encoded and synced before the reservation, outside the composer
     * lock: the draft stays readable while it is written, and the submission still goes through.
     */
    private static void testScreenshotStagedOutsideComposerLock(Path files) throws Exception {
        Context context = new Context(files.toFile());
        SharedPreferences prefs = context.getSharedPreferences("agent-settings", Context.MODE_PRIVATE);
        check(prefs.edit().putString("modelConnectionMode", "magpie").commit(), "select the Magpie connection");
        String thread = UUID.randomUUID().toString();
        String revision = ComposerState.write(prefs, thread, "", "Look at this").getString("revision");
        JSONObject input = new JSONObject().put("action", "steer").put("threadId", thread).put("expectedTurnId", "turn-a")
                .put("requestId", UUID.randomUUID().toString()).put("revision", revision).put("attachmentIds", new JSONArray());
        NativeClient.transport = request -> {
            if ("state".equals(request.getString("op"))) return new JSONObject().put("ready", true).put("activeTurnId", "turn-a");
            return switch (request.getString("method")) {
                case "model/list" -> new JSONObject().put("data", new JSONArray().put(new JSONObject().put("model", "group/current")));
                case "turn/steer" -> new JSONObject().put("turnId", "turn-a");
                default -> throw new AssertionError(request);
            };
        };
        var locked = new AtomicReference<Boolean>();
        var draftRead = new AtomicReference<Throwable>();
        AssistantInvocationCapture.staging = id -> {
            locked.set(Thread.holdsLock(ComposerPreferences.class));
            Thread reader = new Thread(() -> {
                try { ComposerState.read(prefs, thread); } catch (Throwable failure) { draftRead.set(failure); }
            });
            reader.start();
            try { reader.join(2000); } catch (InterruptedException interrupted) { throw new AssertionError(interrupted); }
            if (reader.isAlive()) draftRead.set(new AssertionError("composer/read waited for the screenshot to be written"));
            return StagedScreenshot.NONE;
        };
        try {
            JSONObject receipt = ComposerDelivery.call(context, AgentGatewayProtocol.COMPOSER_SUBMIT, input, true);
            check("accepted".equals(receipt.getString("state")), "the submission goes through after its screenshot is staged");
        } finally {
            AssistantInvocationCapture.staging = id -> StagedScreenshot.NONE;
        }
        check(Boolean.FALSE.equals(locked.get()), "the screenshot is staged outside the composer lock");
        check(draftRead.get() == null, "the draft stays readable while the screenshot is written: " + draftRead.get());
    }

    /**
     * The composer screenshot switch is on as the screenshot is chosen and written, outside the
     * composer lock, and turned off before the reservation takes the lock. A screenshot only the
     * switch asked for is then not sent and its written file is deleted; the power-key one-shot
     * grant ([granted]) does not depend on the switch, so its screenshot still goes with the message.
     */
    private static void testSwitchTurnedOffWhileScreenshotStaged(Path files, boolean granted) throws Exception {
        Context context = new Context(files.toFile());
        SharedPreferences prefs = context.getSharedPreferences("agent-settings", Context.MODE_PRIVATE);
        check(prefs.edit().putString("modelConnectionMode", "magpie").putBoolean("includeScreenshot", true).commit(), "screenshots on");
        String thread = UUID.randomUUID().toString(), requestId = UUID.randomUUID().toString();
        String prompt = "What is on screen?";
        String revision = ComposerState.write(prefs, thread, "", prompt).getString("revision");
        JSONObject input = new JSONObject().put("action", "steer").put("threadId", thread).put("expectedTurnId", "turn-a")
                .put("requestId", requestId).put("revision", revision).put("attachmentIds", new JSONArray());
        NativeClient.transport = request -> {
            if ("state".equals(request.getString("op"))) return new JSONObject().put("ready", true).put("activeTurnId", "turn-a");
            return switch (request.getString("method")) {
                case "model/list" -> new JSONObject().put("data", new JSONArray().put(new JSONObject().put("model", "group/current")));
                case "turn/steer" -> new JSONObject().put("turnId", "turn-a");
                default -> throw new AssertionError(request);
            };
        };
        Path screenshots = Files.createDirectories(files.resolve("screenshots-" + granted));
        Path target = screenshots.resolve("screen-" + requestId + ".png"), staged = screenshots.resolve(target.getFileName() + ".tmp");
        InvocationScreenshots<String> shots = new InvocationScreenshots<>(120_000L, () -> 1_000L);
        String invocation = granted ? UUID.randomUUID().toString() : null;
        shots.receive(shots.begin(1_000L, invocation, granted), "Maps", false, () -> "screen");
        AssistantInvocationCapture.staging = id -> {
            JSONObject decision = new JSONObject().put("includeScreenshot", prefs.getBoolean("includeScreenshot", false));
            boolean claimed = shots.reserve(id, decision, invocation, prompt, () -> true, image -> {
                try { Files.writeString(staged, image); return true; } catch (java.io.IOException failure) { return false; }
            });
            check(claimed == granted && decision.getBoolean("includeScreenshot") && Files.isRegularFile(staged), "the screenshot is written before the reservation");
            // The user turns the switch off while the screenshot was being written.
            check(prefs.edit().putBoolean("includeScreenshot", false).commit(), "screenshots off");
            return new StagedScreenshot(decision, staged.toFile(), target.toFile(), claimed);
        };
        try {
            JSONObject receipt = ComposerDelivery.call(context, AgentGatewayProtocol.COMPOSER_SUBMIT, input, true);
            check("accepted".equals(receipt.getString("state")), "the message is still sent");
        } finally {
            AssistantInvocationCapture.staging = id -> StagedScreenshot.NONE;
        }
        JSONObject options = ComposerState.INSTANCE.submission(prefs, requestId).getJSONObject("options");
        check(!Files.exists(staged), "no written screenshot is left behind");
        if (granted) {
            check(options.getBoolean("includeScreenshot") && requestId.equals(options.getString("invocationScreenshot"))
                    && Files.isRegularFile(target), "the power-key grant still carries its screenshot");
            check(requestId.equals(shots.current(() -> true).getGrant().getClaimedBy()), "the request keeps the grant it claimed");
        } else {
            check(!options.getBoolean("includeScreenshot") && !options.has("invocationScreenshot") && !Files.exists(target),
                    "a screenshot only the switch asked for is not sent once the switch is off");
        }
    }

    /** A task that failed before any turn started stays failed in its request's receipt after its card is closed. */
    private static void testReceiptKeepsFailureBeforeTurn(Path files) throws Exception {
        Context context = new Context(files.toFile());
        SharedPreferences prefs = context.getSharedPreferences("agent-settings", Context.MODE_PRIVATE);
        check(prefs.edit().putString("modelConnectionMode", "magpie").putBoolean("includeScreenshot", false).commit(), "select the Magpie connection");
        String thread = UUID.randomUUID().toString(), requestId = UUID.randomUUID().toString(), prompt = "Check the screen";
        String revision = ComposerState.write(prefs, thread, "", prompt).getString("revision");
        NativeClient.transport = request -> {
            if ("state".equals(request.getString("op"))) return new JSONObject().put("ready", true).put("activeTurnId", "");
            return switch (request.getString("method")) {
                case "model/list" -> new JSONObject().put("data", new JSONArray().put(new JSONObject().put("model", "group/current")));
                case "thread/read" -> new JSONObject().put("thread", new JSONObject().put("id", thread));
                default -> throw new AssertionError(request);
            };
        };
        JSONObject submission = new JSONObject().put("action", "sendMessage").put("threadId", thread)
                .put("requestId", requestId).put("revision", revision).put("attachmentIds", new JSONArray());
        JSONObject sent = ComposerDelivery.call(context, AgentGatewayProtocol.COMPOSER_SUBMIT, submission, true);
        String taskId = sent.getString("taskId");
        check("queued".equals(sent.getString("state")) && !sent.has("taskFailure"), "the message is queued");

        Path task = Files.createDirectories(TaskRuntime.TASKS.toPath().resolve(taskId));
        Files.writeString(task.resolve("request.json"), new JSONObject().put("id", taskId).put("conversationId", thread)
                .put("prompt", prompt).put("composerRequestId", requestId).toString());
        Files.writeString(task.resolve("ready"), "1");
        JSONObject request = new JSONObject().put("threadId", thread).put("requestId", requestId);
        try {
            writeState(task, "running", "Working", null);
            check(!ComposerDelivery.call(context, AgentGatewayProtocol.COMPOSER_RECEIPT, request).has("taskFailure"), "a running task has not failed");
            writeState(task, "failed", "Not installed.", "RUNTIME_NOT_INSTALLED");
            ComposerDelivery.dismissTask(context, new JSONObject().put("threadId", thread).put("taskId", taskId));
            check(TaskPointers.shown(prefs, thread).isEmpty(), "the conversation no longer shows the task");
            JSONObject expected = new JSONObject().put("messageCode", "RUNTIME_NOT_INSTALLED").put("message", "Not installed.");
            for (String method : new String[]{AgentGatewayProtocol.COMPOSER_RECEIPT, AgentGatewayProtocol.COMPOSER_SETTLE}) {
                JSONObject receipt = ComposerDelivery.call(context, method, request);
                check("queued".equals(receipt.getString("state")) && expected.similar(receipt.opt("taskFailure")), method + " keeps the failure: " + receipt);
            }
            check(expected.similar(ComposerDelivery.call(context, AgentGatewayProtocol.COMPOSER_SUBMIT, submission, true).opt("taskFailure")),
                    "a replayed submission keeps the failure");
            writeState(task, "failed", "Provider text", null);
            check(!ComposerDelivery.call(context, AgentGatewayProtocol.COMPOSER_RECEIPT, request).has("taskFailure"), "an uncoded message stays in the task's record");
            writeState(task, "failed", "This turn failed. Please retry.", "TURN_FAILED");
            Files.writeString(task.resolve("runtime-info.json"), new JSONObject().put("turnStarted", true).toString());
            check(!ComposerDelivery.call(context, AgentGatewayProtocol.COMPOSER_RECEIPT, request).has("taskFailure"), "a turn that started is told by its own records");
        } finally {
            try (var paths = Files.walk(task)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }

    private static void writeState(Path task, String state, String message, String code) throws Exception {
        Files.writeString(task.resolve("state.json"), new JSONObject().put("state", state).put("message", message).putOpt("messageCode", code).toString());
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
