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
            testScreenshotStagedOutsideComposerLock(files);
        } finally {
            try (var paths = Files.walk(files)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
        System.out.println("PASS ComposerDeliveryTest");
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
        };
        try {
            JSONObject receipt = ComposerDelivery.call(context, AgentGatewayProtocol.COMPOSER_SUBMIT, input, true);
            check("accepted".equals(receipt.getString("state")), "the submission goes through after its screenshot is staged");
        } finally {
            AssistantInvocationCapture.staging = id -> { };
        }
        check(Boolean.FALSE.equals(locked.get()), "the screenshot is staged outside the composer lock");
        check(draftRead.get() == null, "the draft stays readable while the screenshot is written: " + draftRead.get());
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
