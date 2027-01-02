package org.agentos.assistant;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import org.json.JSONObject;

public final class TaskDetailsTest {
    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("taku-task-details-");
        String id = "1771234567000";
        String thread = "f891f77d-019c-48e1-8935-75ee445126c1";
        Path task = Files.createDirectories(root.resolve("runtime/tasks/" + id));
        Path request = task.resolve("request.json");
        Path state = task.resolve("state.json");
        try {
            JSONObject original = new JSONObject().put("id", id).put("conversationId", thread);
            JSONObject receipt = new JSONObject().put("id", id).put("state", "needs_user")
                    .put("prompt", "Collect the order").put("message", "Choose a shop")
                    .put("debug", "not for the task page");
            Files.writeString(request, original.toString());
            Files.writeString(state, receipt.toString());
            if (!thread.equals(TaskDetails.notificationThread(root.toFile(), id)))
                throw new AssertionError("Notification lost its original thread");
            if (!TaskDetails.taskExists(root.toFile(), id) || TaskDetails.taskExists(root.toFile(), "99999999999999999999"))
                throw new AssertionError("Task existence must distinguish a missing directory");
            if (!thread.equals(TaskDetails.notificationState(root.toFile(), id).getString("threadId")))
                throw new AssertionError("Notification must carry its original conversation");
            Path marker = Files.createDirectories(root.resolve("runtime/thread-availability")).resolve(thread + ".json");
            for (String availability : new String[]{"deleted", "archived", "current"}) {
                Files.writeString(marker, new JSONObject().put("schema", "taku.thread-availability/1")
                        .put("threadId", thread).put("state", availability).toString());
                if (TaskDetails.notificationState(root.toFile(), id).getBoolean("threadRemoved") == availability.equals("current"))
                    throw new AssertionError("Late broadcasts must respect authoritative thread availability");
            }
            Files.writeString(marker, new JSONObject().put("schema", "taku.thread-availability/1")
                    .put("threadId", "another-thread").put("state", "deleted").toString());
            if (TaskDetails.notificationState(root.toFile(), id).getBoolean("threadRemoved"))
                throw new AssertionError("A foreign thread marker must not cancel this notification");
            Files.writeString(marker, "broken");
            if (TaskDetails.notificationState(root.toFile(), id).getBoolean("threadRemoved"))
                throw new AssertionError("Unreadable availability is not evidence of removal");
            Files.delete(marker);

            Path retired = task.resolve("notification-retired.json");
            Files.writeString(request, original.put("createdAt", 123L).toString());
            JSONObject oldTask = new JSONObject(original.toString());
            Files.writeString(retired, oldTask.toString());
            if (!TaskDetails.notificationState(root.toFile(), id).getBoolean("threadRemoved"))
                throw new AssertionError("Late child updates must not revive a retired task");
            for (String field : new String[]{"id", "conversationId", "createdAt"}) {
                Files.writeString(retired, new JSONObject(oldTask.toString()).put(field, 124L).toString());
                if (TaskDetails.notificationState(root.toFile(), id).getBoolean("threadRemoved"))
                    throw new AssertionError("Child marker must match " + field);
            }
            Files.delete(retired);
            original.remove("createdAt");
            Files.writeString(request, original.toString());

            if (TaskDetails.notificationState(root.toFile(), id).getBoolean("eventProposal"))
                throw new AssertionError("Ordinary approvals must not depend on the event bus");
            Files.writeString(request, original.put("eventWake", new JSONObject().put("kind", "proposal")).toString());
            Files.writeString(state, receipt.put("snoozeUntil", 1771234667000L).toString());
            JSONObject notification = TaskDetails.notificationState(root.toFile(), id);
            if (!notification.getBoolean("eventProposal") || notification.getLong("snoozeUntil") != 1771234667000L)
                throw new AssertionError("Proposal notifications must retain broker identity and snooze time");
            if (new JSONObject(Files.readString(state)).has("eventProposal"))
                throw new AssertionError("Notification projection must not rewrite the task state");
            // A confirmed proposal keeps its eventWake. A later login prompt belongs to execution.
            Files.writeString(request, original.put("confirmedAt", 1771234667100L).toString());
            Files.writeString(state, new JSONObject().put("id", id).put("state", "needs_user")
                    .put("message", "Sign in again").toString());
            if (TaskDetails.notificationState(root.toFile(), id).getBoolean("eventProposal"))
                throw new AssertionError("A post-confirmation login prompt must survive removal from open proposals");
            original.remove("confirmedAt");
            original.remove("eventWake");
            receipt.remove("snoozeUntil");
            Files.writeString(request, original.toString());
            Files.writeString(state, receipt.toString());

            original.remove("conversationId");
            Files.writeString(request, original.toString());
            if (TaskDetails.notificationState(root.toFile(), id).has("threadId"))
                throw new AssertionError("Unbound tasks must not invent a thread");
            Files.writeString(task.resolve("runtime-info.json"), new JSONObject().put("threadId", thread).toString());
            if (TaskDetails.notificationThread(root.toFile(), id) != null)
                throw new AssertionError("A thread absent from the original request must not replace task details");
            JSONObject detail = TaskDetails.read(root.toFile(), id);
            if (detail.length() != 4 || !id.equals(detail.getString("taskId"))
                    || !"needs_user".equals(detail.getString("state"))
                    || !"Collect the order".equals(detail.getString("prompt"))
                    || !"Choose a shop".equals(detail.getString("message")))
                throw new AssertionError("Task detail must project the saved public fields");

            Files.writeString(state, new JSONObject(receipt.toString()).put("messageCode", "EVENT_NEEDS_SIGN_IN").put("messageDetail", "Example Food").toString());
            detail = TaskDetails.read(root.toFile(), id);
            if (!"EVENT_NEEDS_SIGN_IN".equals(detail.getString("messageCode")) || !"Example Food".equals(detail.getString("messageDetail")))
                throw new AssertionError("Task detail must carry what its message is localized by");
            Files.writeString(state, receipt.toString());

            Files.writeString(request, original.put("displayPrompt", "Prepare a ride to dinner").toString());
            if (!"Prepare a ride to dinner".equals(TaskDetails.read(root.toFile(), id).getString("prompt")))
                throw new AssertionError("Managed task detail exposed the internal execution prompt");

            // CON-510: the full read carries the exact turn binding and the whole completed result.
            Files.writeString(request, original.put("conversationId", thread).toString());
            Files.writeString(task.resolve("runtime-info.json"), new JSONObject().put("taskId", id)
                    .put("threadId", thread).put("turnId", "exact-turn").toString());
            Files.writeString(state, receipt.put("state", "completed").toString());
            String full = "Detailed text \uD83D\uDE03".repeat(2000) + "END_OF_REPORT";
            Files.writeString(task.resolve("result.txt"), full);
            detail = TaskDetails.read(root.toFile(), id);
            if (!thread.equals(detail.getString("threadId")) || !"exact-turn".equals(detail.getString("turnId"))
                    || !detail.getBoolean("resultAvailable") || !full.equals(detail.getString("reply")))
                throw new AssertionError("Task history must keep the full result and exact turn");
            Files.writeString(task.resolve("runtime-info.json"), new JSONObject().put("taskId", "1771234567999")
                    .put("threadId", thread).put("turnId", "foreign-turn").toString());
            if (TaskDetails.read(root.toFile(), id).has("turnId"))
                throw new AssertionError("Another task's runtime record must not name this task's turn");
            Files.delete(task.resolve("result.txt"));
            detail = TaskDetails.read(root.toFile(), id);
            if (detail.getBoolean("resultAvailable") || !"RESULT_UNAVAILABLE".equals(detail.getString("resultCode")))
                throw new AssertionError("A missing result must be reported, not invented");
            Files.writeString(state, receipt.put("state", "needs_user").toString());

            Files.writeString(request, original.put("conversationId", "f891f77d-019c48e1-8935-75ee445126c1-").toString());
            if (TaskDetails.notificationThread(root.toFile(), id) != null)
                throw new AssertionError("Invalid thread ID was accepted");
            if (TaskDetails.notificationState(root.toFile(), id).has("threadId"))
                throw new AssertionError("Invalid notification thread was accepted");
            Files.writeString(state, receipt.put("id", "1771234567001").toString());
            expectError(root, id, "TASK_UNAVAILABLE");
            Files.delete(request);
            expectError(root, id, "TASK_NOT_FOUND");
            expectError(root, "../" + id, "INVALID_TASK_ID");
        } finally {
            try (var entries = Files.walk(root)) {
                for (Path entry : entries.sorted(Comparator.reverseOrder()).toList()) Files.delete(entry);
            }
        }
    }

    private static void expectError(Path root, String id, String expected) throws Exception {
        try {
            TaskDetails.read(root.toFile(), id);
            throw new AssertionError("Expected " + expected);
        } catch (IOException failure) {
            if (!expected.equals(failure.getMessage())) throw failure;
        }
    }
}
