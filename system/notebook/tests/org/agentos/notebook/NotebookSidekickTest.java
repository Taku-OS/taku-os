package org.agentos.notebook;

import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

public final class NotebookSidekickTest {
    private static final String IMAGE = "content://media/external_primary/images/media/12";

    private static void check(boolean value) {
        if (!value) throw new AssertionError();
    }

    private interface Attempt { void run() throws Exception; }

    private static void rejects(String code, Attempt action) throws Exception {
        try {
            action.run();
            throw new AssertionError("Expected " + code);
        } catch (IOException failure) {
            check(code.equals(failure.getMessage()));
        }
    }

    private static JSONObject plan(String handler, String pkg) throws Exception {
        return new JSONObject().put("handler", handler).put("packageName", pkg).put("appLabel", "Source")
                .put("imageUri", IMAGE).put("capturedAt", 5000).put("targetLanguage", "fr-FR");
    }

    public static void main(String[] args) throws Exception {
        String reader = "org.example.reader";
        for (String op : new String[]{"SHARE", "EDIT"}) {
            for (String pkg : new String[]{"com.discord", "com.instagram.android", "com.twitter.android"}) {
                var action = NotebookSidekick.parse(plan(op, pkg), 6000, true);
                check(action.intentAction().equals(op.equals("SHARE") ? "send" : "edit") && IMAGE.equals(action.uri()));
            }
            rejects("NOTEBOOK_ACTION_UNAVAILABLE", () -> NotebookSidekick.parse(plan(op, reader), 6000, true));
        }
        check(IMAGE.equals(NotebookSidekick.parse(plan("SAVE", reader), 6000, true).uri()));
        rejects("SIDEKICK_SELECTION_EXPIRED", () -> NotebookSidekick.parse(plan("SAVE", reader), 65001, true));
        rejects("SIDEKICK_SELECTION_EXPIRED", () -> NotebookSidekick.parse(plan("SAVE", reader), 6000, false));
        rejects("SIDEKICK_SELECTION_EXPIRED", () -> NotebookSidekick.parse(
                plan("SAVE", reader).put("imageUri", "file:///secret"), 6000, true));
        rejects("NOTEBOOK_ACTION_UNAVAILABLE", () -> NotebookSidekick.parse(plan("UNKNOWN", reader), 6000, true));
        var ocr = NotebookSidekick.parse(plan("EXTRACT", reader), 6000, true);
        check(ocr.readImage(prompt -> {
            check(prompt.startsWith("Transcribe"));
            return "  line 1\nline 2  ";
        }).getString("extractedText").equals("line 1\nline 2"));
        var translation = NotebookSidekick.parse(plan("TRANSLATE", reader), 6000, true);
        check(translation.readImage(prompt -> {
            check(prompt.contains("fr-FR"));
            return "bonjour";
        }).getString("translation").equals("bonjour"));
        rejects("NO_TEXT", () -> ocr.readImage(prompt -> "[NO_TEXT]"));
        rejects("AI_DISABLED", () -> ocr.readImage(prompt -> { throw new IOException("System AI is paused"); }));
        rejects("PERMISSION_DENIED", () -> ocr.readImage(prompt -> { throw new SecurityException(); }));
        operations(ocr);
        System.out.println("NotebookSidekickTest: image binding, actions, caller isolation, cancellation and limits passed");
    }

    private static void operations(NotebookSidekick action) throws Exception {
        var entered = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        NotebookSidekick.ImageReader slow = prompt -> {
            entered.countDown();
            while (release.getCount() != 0) {
                try { release.await(); } catch (InterruptedException ignored) { /* uncooperative AI */ }
            }
            return "late";
        };
        try (var ops = new NotebookSidekick.Operations(500)) {
            var first = ops.start(1, "a", 5000, action, slow).getString("operationId");
            var second = ops.start(2, "b", 5000, action, slow).getString("operationId");
            check(entered.await(2, TimeUnit.SECONDS));
            check("pending".equals(ops.poll(1, "a", first, false).getString("state")));
            rejects("SIDEKICK_SELECTION_EXPIRED", () -> ops.poll(2, "a", first, false));
            rejects("SIDEKICK_SELECTION_EXPIRED", () -> ops.poll(1, "other", first, true));
            rejects("AI_BUSY", () -> ops.start(1, "c", 5000, action, slow));
            rejects("AI_BUSY", () -> ops.start(3, "c", 5000, action, slow));
            check("cancelled".equals(ops.poll(1, "a", first, true).getString("state")));
            rejects("SIDEKICK_SELECTION_EXPIRED", () -> ops.poll(1, "a", first, false));
            Thread.sleep(650);
            rejects("AI_TIMEOUT", () -> ops.poll(2, "b", second, false));
            for (int i = 0; i < 10; i++) rejects("AI_BUSY", () -> ops.start(1, "d", 5000, action, slow));
        } finally {
            release.countDown();
        }
        try (var ops = new NotebookSidekick.Operations(2000)) {
            var id = ops.start(1, "a", 5000, action, p -> "done").getString("operationId");
            JSONObject result;
            do {
                Thread.sleep(10);
                result = ops.poll(1, "a", id, false);
            } while ("pending".equals(result.getString("state")));
            check("done".equals(result.getString("extractedText")));
            rejects("SIDEKICK_SELECTION_EXPIRED", () -> ops.poll(1, "a", id, false));
            var expired = ops.start(1, "b", 30, action, p -> "unclaimed").getString("operationId");
            Thread.sleep(150);
            rejects("SIDEKICK_SELECTION_EXPIRED", () -> ops.poll(1, "b", expired, false));
        }
    }
}
