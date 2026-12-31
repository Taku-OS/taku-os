package org.agentos.lab;

import android.content.ContentResolver;
import android.content.Context;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import kotlin.Unit;
import org.agentos.assistant.GenUiCoordinator;
import org.agentos.genui.GenUiToolchain;
import org.agentos.genui.RenderTarget;
import org.json.JSONArray;
import org.json.JSONObject;

/** An operation is sent to a card once, data counts once the card has it, and both only reach the version they are for. */
public final class CardDeliveryTest {
    private static final GenUiCoordinator.Caller OWNER = GenUiCoordinator.Caller.owner(0);
    private static final String REF = "chat:t:1";

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static JSONObject ok(JSONObject result) { return new JSONObject().put("ok", true).put("result", result); }

    private static JSONObject refusal(String code) { return new JSONObject().put("ok", false).put("code", code); }

    /** Compiles everything, and answers for the view as {@link #reply} says; an answer of null is one that got lost. */
    private static final class RenderHost extends ContentResolver {
        static final UnaryOperator<JSONObject> TAKES = message -> ok(new JSONObject().put("delivered", true).put("dataRevision", message.opt("dataRevision")));

        final List<JSONObject> sent = new ArrayList<>();
        volatile UnaryOperator<JSONObject> reply = TAKES;

        @Override public String answer(String authority, String method, String argument) {
            JSONObject message = new JSONObject(argument);
            if (method.equals("bundle"))
                return ok(GenUiToolchain.INSTANCE.stamp(new JSONObject().put("artifactKey", message.getString("artifactKey")))).toString();
            if (method.equals("feed/publish")) return ok(new JSONObject().put("publication", "e:7")).toString();
            if (!method.equals("view/dispatchV2") && !method.equals("view/pushDataV2")) {
                check(!method.startsWith("view/dispatch") && !method.startsWith("view/push"), "never sent without its version: " + method);
                return ok(new JSONObject()).toString();
            }
            synchronized (sent) { sent.add(message); }
            JSONObject answer = reply.apply(message);
            return answer == null ? null : answer.toString();
        }
    }

    private static final class Phone implements AutoCloseable {
        final Path root = Files.createTempDirectory("taku-delivery");
        final Path stored = Files.createDirectories(root.resolve("nsh-genui"));
        final RenderHost host = new RenderHost();
        GenUiCoordinator coordinator = start();
        private int requests;

        Phone() throws IOException {}

        GenUiCoordinator start() { return new GenUiCoordinator(new Context(root.toFile(), host), (delay, work) -> Unit.INSTANCE); }

        JSONObject call(String method, JSONObject input) throws Exception { return coordinator.call(method, input, OWNER); }

        JSONObject submit(String ref, String source) throws Exception {
            return call("genui/builds/submit", new JSONObject().put("requestId", "s" + ++requests).put("presentationRef", ref)
                    .put("expectedProjectRevision", view(ref).getLong("projectRevision"))
                    .put("project", new JSONObject().put("projectId", "plan").put("files", new JSONObject().put("App.tsx", source))));
        }

        JSONObject view(String ref) throws Exception { return call("genui/views/get", new JSONObject().put("presentationRef", ref)); }

        JSONObject push(String ref) throws Exception { return call("genui/views/pushData", new JSONObject().put("presentationRef", ref).put("data", new JSONObject().put("n", 1))); }

        JSONObject receipts() throws IOException { return new JSONObject(Files.readString(stored.resolve("receipts.json"))); }

        String refused(String method, JSONObject input) throws Exception {
            try {
                return "answered: " + call(method, input);
            } catch (IOException refused) {
                return refused.getMessage();
            }
        }

        @Override public void close() throws Exception {
            try (Stream<Path> files = Files.walk(root)) {
                for (Path file : files.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(file);
            }
        }
    }

    private static JSONObject operation(String requestId) {
        return new JSONObject().put("presentationRef", REF).put("requestId", requestId).put("operationId", "add").put("projectRevision", 1)
                .put("args", new JSONObject().put("n", 1).put("who", new JSONObject().put("a", 1).put("b", new JSONArray().put(new JSONObject().put("x", 1).put("y", 2)))));
    }

    private static <T> FutureTask<T> begin(Callable<T> work) {
        FutureTask<T> task = new FutureTask<>(work);
        new Thread(task).start();
        return task;
    }

    private static void twoAtOnceShareOneOperation() throws Exception {
        try (Phone phone = new Phone()) {
            phone.submit(REF, "one");
            CountDownLatch sending = new CountDownLatch(1), answered = new CountDownLatch(1);
            phone.host.reply = message -> {
                sending.countDown();
                try { answered.await(); } catch (InterruptedException stopped) { throw new AssertionError(stopped); }
                return ok(new JSONObject().put("count", 5));
            };
            FutureTask<JSONObject> first = begin(() -> phone.call("genui/views/dispatch", operation("same")));
            sending.await();
            JSONObject stored = phone.receipts();
            String receiptId = stored.keys().next();
            check(stored.getJSONObject(receiptId).getString("status").equals("dispatching"), "stored before it is sent: " + stored);
            Thread[] waiting = new Thread[1];
            FutureTask<JSONObject> second = new FutureTask<>(() -> phone.call("genui/views/dispatch", operation("same")));
            waiting[0] = new Thread(second);
            waiting[0].start();
            while (waiting[0].getState() != Thread.State.WAITING) {
                check(!second.isDone(), "the second waits for the first");
                Thread.sleep(1);
            }
            check(phone.refused("genui/views/dispatch", operation("same").put("operationId", "remove")).equals("IDEMPOTENCY_CONFLICT"), "another operation is told apart at once");
            answered.countDown();
            JSONObject one = first.get(), other = second.get();
            check(phone.host.sent.size() == 1, "sent once: " + phone.host.sent);
            check(one.getString("receiptId").equals(receiptId) && other.getString("receiptId").equals(receiptId) && other.getBoolean("replayed") && !one.has("replayed"), "one receipt: " + one + other);
            check(one.getString("status").equals("completed") && other.getJSONObject("result").getInt("count") == 5, "with its result");
            check(phone.call("genui/views/receipts/get", new JSONObject().put("receiptId", receiptId)).similar(one), "which can be read again");
        }
    }

    private static void aRequestIsHeldToWhatItAskedFor() throws Exception {
        try (Phone phone = new Phone()) {
            phone.submit(REF, "one");
            phone.submit("chat:t:2", "two");
            JSONObject done = phone.call("genui/views/dispatch", operation("r").put("expectedDataRevision", 0));
            JSONObject reordered = new JSONObject("""
                    {"args":{"who":{"b":[{"y":2,"x":1}],"a":1},"n":1},"expectedDataRevision":0,"projectRevision":1,"operationId":"add","requestId":"r","presentationRef":"chat:t:1"}""");
            check(phone.call("genui/views/dispatch", reordered).getString("receiptId").equals(done.getString("receiptId")), "the order of keys says nothing");
            JSONObject asked = operation("r").put("expectedDataRevision", 0);
            for (JSONObject changed : List.of(
                    new JSONObject(asked.toString()).put("presentationRef", "chat:t:2"),
                    new JSONObject(asked.toString()).put("projectRevision", 2),
                    new JSONObject(asked.toString()).put("operationId", "remove"),
                    new JSONObject(asked.toString()).put("args", new JSONObject()),
                    new JSONObject(asked.toString()).put("args", new JSONObject(asked.getJSONObject("args").toString()).put("n", "1")),
                    new JSONObject(asked.toString()).put("expectedDataRevision", 1),
                    operation("r")))
                check(phone.refused("genui/views/dispatch", changed).equals("IDEMPOTENCY_CONFLICT"), "not the same request: " + changed);
            check(phone.host.sent.size() == 1, "none of them was sent");

            JSONObject stored = phone.receipts();
            stored.getJSONObject(done.getString("receiptId")).remove("requestHash");
            Files.writeString(phone.stored.resolve("receipts.json"), stored.toString());
            phone.coordinator = phone.start();
            check(phone.refused("genui/views/dispatch", asked).equals("IDEMPOTENCY_CONFLICT"), "an old receipt cannot say what it was for");
        }
    }

    private static void aRepeatedRequestStaysWithItsTurn() throws Exception {
        try (Phone phone = new Phone()) {
            for (String turn : new String[] {"1", "2"}) phone.submit("chat:t:" + turn, "turn " + turn);
            phone.call("genui/turns/active", new JSONObject().put("threadId", "t").put("turnId", "1"));
            JSONObject asked = operation("r").put("presentationRef", "chat:t");
            String receiptId = phone.call("genui/views/dispatch", asked).getString("receiptId");
            phone.call("genui/turns/active", new JSONObject().put("threadId", "t").put("turnId", "2"));
            JSONObject again = phone.call("genui/views/dispatch", asked);
            check(again.getString("receiptId").equals(receiptId) && again.getString("presentationRef").equals(REF) && phone.host.sent.size() == 1, "not carried out for the next turn: " + again);
        }
    }

    private static void whatWasRefusedStaysRefused() throws Exception {
        try (Phone phone = new Phone()) {
            phone.submit(REF, "one");
            phone.host.reply = message -> refusal("VIEW_NOT_MOUNTED");
            check(phone.refused("genui/views/dispatch", operation("r")).equals("VIEW_NOT_MOUNTED"), "the card's own code");
            phone.host.reply = RenderHost.TAKES;
            check(phone.refused("genui/views/dispatch", operation("r")).equals("VIEW_NOT_MOUNTED"), "also when it would go through now");
            phone.coordinator = phone.start();
            check(phone.refused("genui/views/dispatch", operation("r")).equals("VIEW_NOT_MOUNTED") && phone.host.sent.size() == 1, "and after a restart");
            check(phone.call("genui/views/dispatch", operation("next")).getString("status").equals("completed"), "a new request is a new attempt");
            phone.host.reply = message -> refusal("UNKNOWN_METHOD");
            check(phone.refused("genui/views/dispatch", operation("old host")).equals("RENDER_HOST_OUTDATED"), "a render host that cannot tell versions apart is not asked in the old way");
        }
    }

    private static void anUnknownOutcomeIsNeverTriedAgain() throws Exception {
        List<UnaryOperator<JSONObject>> silences = List.of(
                message -> null,
                message -> { throw new IllegalStateException("the render host died"); },
                message -> new JSONObject(),
                message -> refusal("OPERATION_TIMEOUT"),
                message -> refusal("INTERNAL_ERROR"));
        for (UnaryOperator<JSONObject> silence : silences) {
            try (Phone phone = new Phone()) {
                phone.submit(REF, "one");
                phone.host.reply = silence;
                check(phone.refused("genui/views/dispatch", operation("r")).equals("DISPATCH_OUTCOME_UNKNOWN"), "nobody knows whether it was carried out");
                phone.host.reply = RenderHost.TAKES;
                check(phone.refused("genui/views/dispatch", operation("r")).equals("DISPATCH_OUTCOME_UNKNOWN") && phone.host.sent.size() == 1, "so it is not sent again");
                String receiptId = phone.receipts().keys().next();
                check(phone.call("genui/views/receipts/get", new JSONObject().put("receiptId", receiptId)).getString("status").equals("unknown"), "and the receipt says so");
            }
        }
    }

    private static void aRestartDuringAnOperationLeavesItUnknown() throws Exception {
        try (Phone phone = new Phone()) {
            phone.submit(REF, "one");
            String receiptId = phone.call("genui/views/dispatch", operation("r")).getString("receiptId");
            JSONObject stored = phone.receipts();
            stored.getJSONObject(receiptId).put("status", "dispatching").remove("result");
            Files.writeString(phone.stored.resolve("receipts.json"), stored.toString());
            phone.coordinator = phone.start();
            check(phone.refused("genui/views/dispatch", operation("r")).equals("DISPATCH_OUTCOME_UNKNOWN") && phone.host.sent.size() == 1, "the process ended before the answer came");
            check(phone.receipts().getJSONObject(receiptId).getString("status").equals("unknown"), "stored as that");
        }
    }

    private static void nothingIsSentWithoutAStoredReceipt() throws Exception {
        try (Phone phone = new Phone()) {
            phone.submit(REF, "one");
            Path blocked = Files.createDirectory(phone.stored.resolve("receipts.json.tmp"));
            check(phone.refused("genui/views/dispatch", operation("r")).equals("STORAGE_UNAVAILABLE") && phone.host.sent.isEmpty(), "not sent");
            Files.delete(blocked);
            check(phone.call("genui/views/dispatch", operation("r")).getString("status").equals("completed") && phone.host.sent.size() == 1, "and free to be made once it can be stored");
        }
    }

    private static void everythingNamesTheVersionItIsFor() throws Exception {
        try (Phone phone = new Phone()) {
            JSONObject chat = phone.submit(REF, "one"), feed = phone.submit("feed:gate", "gate");
            phone.call("genui/views/dispatch", operation("r"));
            phone.push(REF);
            phone.push("feed:gate");
            List<RenderTarget> targets = phone.host.sent.stream().map(RenderTarget.Companion::from).toList();
            RenderTarget shown = RenderTarget.Companion.from(chat);
            check(shown != null && targets.equals(List.of(shown, shown, RenderTarget.Companion.from(new JSONObject(feed.toString()).put("publication", "e:7")))),
                    "the build that is bound, and for a Feed card its publication: " + targets);
            JSONObject bindings = new JSONObject(Files.readString(phone.stored.resolve("bindings.json")));
            bindings.getJSONObject(REF).remove("buildId");
            Files.writeString(phone.stored.resolve("bindings.json"), bindings.toString());
            phone.coordinator = phone.start();
            check(phone.refused("genui/views/dispatch", operation("old")).equals("BUILD_NOT_FOUND") && phone.host.sent.size() == 3, "a card from before builds were named is only shown");
        }
    }

    /** Whoever compiles a card and publishes it itself knows which publication it is; here nobody does. */
    private static void aCardOfAnUnknownPublicationIsSentNothing() throws Exception {
        try (Phone phone = new Phone()) {
            phone.call("genui/builds/submit", new JSONObject().put("requestId", "own").put("presentationRef", "feed:own").put("expectedProjectRevision", 0).put("skipAutoPublish", true)
                    .put("project", new JSONObject().put("projectId", "plan").put("files", new JSONObject().put("App.tsx", "own"))));
            check(phone.refused("genui/views/pushData", new JSONObject().put("presentationRef", "feed:own").put("data", new JSONObject())).equals("PUBLICATION_UNKNOWN")
                    && phone.refused("genui/views/dispatch", operation("own").put("presentationRef", "feed:own")).equals("PUBLICATION_UNKNOWN") && phone.host.sent.isEmpty(),
                    "it could be any publication of that build");
        }
    }

    private static void dataCountsOnceTheCardHasIt() throws Exception {
        try (Phone phone = new Phone()) {
            phone.submit(REF, "one");
            List<UnaryOperator<JSONObject>> failures = List.of(
                    message -> ok(new JSONObject().put("delivered", false).put("dataRevision", message.get("dataRevision"))),
                    message -> ok(new JSONObject()),
                    message -> ok(new JSONObject().put("delivered", true).put("dataRevision", 99)),
                    message -> new JSONObject(),
                    message -> null,
                    message -> refusal("VIEW_NOT_MOUNTED"));
            List<String> codes = List.of("DATA_NOT_DELIVERED", "DATA_NOT_DELIVERED", "DATA_NOT_DELIVERED", "DATA_NOT_DELIVERED", "RENDER_HOST_UNAVAILABLE", "VIEW_NOT_MOUNTED");
            for (int i = 0; i < failures.size(); i++) {
                phone.host.reply = failures.get(i);
                JSONObject answer = phone.push(REF);
                check(!answer.getBoolean("delivered") && answer.getLong("dataRevision") == 0 && answer.getLong("attemptedDataRevision") == 1
                        && answer.getString("code").equals(codes.get(i)), i + " did not arrive: " + answer);
                check(phone.view(REF).getLong("dataRevision") == 0, "and does not count");
            }
            phone.host.reply = RenderHost.TAKES;
            check(phone.refused("genui/views/dispatch", operation("early").put("expectedDataRevision", 1)).equals("DATA_REVISION_CONFLICT"), "the card never had revision 1");
            check(phone.call("genui/views/dispatch", operation("before").put("expectedDataRevision", 0)).getString("status").equals("completed"), "it still has what it had");
            JSONObject taken = phone.push(REF);
            check(taken.getBoolean("delivered") && taken.getLong("dataRevision") == 1 && !taken.has("code"), "tried again as the same revision: " + taken);
            check(phone.view(REF).getLong("dataRevision") == 1 && phone.push(REF).getLong("dataRevision") == 2, "counted once");
            check(phone.call("genui/views/dispatch", operation("after").put("expectedDataRevision", 2)).getString("status").equals("completed"), "operations go by what arrived");
        }
    }

    private static void aCardReplacedMeanwhileDoesNotCountTheData() throws Exception {
        try (Phone phone = new Phone()) {
            phone.submit(REF, "one");
            phone.host.reply = message -> {
                try {
                    phone.submit(REF, "two");
                    check(phone.refused("genui/views/pushData", new JSONObject().put("presentationRef", REF).put("data", new JSONObject())).equals("BUSY"), "one at a time");
                } catch (Exception failure) {
                    throw new AssertionError(failure);
                }
                return RenderHost.TAKES.apply(message);
            };
            JSONObject answer = phone.push(REF);
            check(!answer.getBoolean("delivered") && answer.getString("code").equals("VERSION_CONFLICT") && answer.getLong("dataRevision") == 0, "the next version never had it: " + answer);
            check(phone.host.sent.size() == 1 && phone.view(REF).getLong("dataRevision") == 0, "and the second push was not sent");
            phone.host.reply = RenderHost.TAKES;
            check(phone.push(REF).getLong("dataRevision") == 1, "the place is free again");
        }
    }

    public static void main(String[] args) throws Exception {
        twoAtOnceShareOneOperation();
        aRequestIsHeldToWhatItAskedFor();
        aRepeatedRequestStaysWithItsTurn();
        whatWasRefusedStaysRefused();
        anUnknownOutcomeIsNeverTriedAgain();
        aRestartDuringAnOperationLeavesItUnknown();
        nothingIsSentWithoutAStoredReceipt();
        everythingNamesTheVersionItIsFor();
        aCardOfAnUnknownPublicationIsSentNothing();
        dataCountsOnceTheCardHasIt();
        aCardReplacedMeanwhileDoesNotCountTheData();
        System.out.println("CardDeliveryTest passed");
    }
}
