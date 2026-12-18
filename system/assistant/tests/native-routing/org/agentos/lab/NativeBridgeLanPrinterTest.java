package org.agentos.lab;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * lan_printer through the real NativeBridge: cards are confirmed only with a trusted UI voucher and
 * consumed once, the card marker must match the broker's private table, permission changes are
 * honoured at confirmation, every end of a card deletes its staged file, a conversation reaches only
 * its own files, printer workers are limited per conversation and in all, and ACP never reaches it.
 */
public final class NativeBridgeLanPrinterTest {
    private static int checks;
    private static final String THREAD = "thread-printer";
    private static final Set<String> CONFIRMING = Set.of(THREAD, "thread-printer-other");
    private static Path staging;
    private static int nextId = 900;

    private static void check(boolean value, String message) {
        checks++;
        if (!value) throw new AssertionError(message);
    }

    private static void start(String turn) throws Exception {
        start(THREAD, turn);
    }

    private static void start(String thread, String turn) throws Exception {
        NativeBridge.event(new JSONObject().put("method", "turn/started").put("params", new JSONObject()
                .put("threadId", thread).put("turn", new JSONObject().put("id", turn))));
    }

    private static int call(String turn, String tool, JSONObject args) throws Exception {
        return call(THREAD, turn, tool, args);
    }

    private static int call(String thread, String turn, String tool, JSONObject args) throws Exception {
        int id = ++nextId;
        NativeBridge.request(CodexAppServer.shared, new JSONObject().put("id", id).put("method", "item/tool/call")
                .put("params", new JSONObject().put("threadId", thread).put("turnId", turn)
                        .put("namespace", "lan_printer").put("tool", "lan_printer." + tool).put("arguments", args)));
        return id;
    }

    /** A steer into [turn] built by ComposerInput from the composer's [attachments], answered by the runtime. */
    private static void steer(String thread, String turn, JSONArray attachments, boolean userWords, boolean accepted) throws Exception {
        JSONObject params = ComposerInput.turnParams(TaskBroker.ROOT, thread, "print these", ComposerInput.text("print these"), attachments)
                .put("expectedTurnId", turn);
        NativeBridge.Call steer = new NativeBridge.Call("turn/steer", params);
        if (userWords) steer.fromUser(attachments);
        int id = ++nextId;
        NativeBridge.calls.put(id, steer);
        NativeBridge.complete(new JSONObject().put("id", id).put(accepted ? "result" : "error", new JSONObject()));
    }

    private static JSONObject attachment(Path path, String name, String mime) throws Exception {
        return new JSONObject().put("path", path.toString()).put("name", name).put("mime", mime);
    }

    private static JSONObject pending() throws Exception {
        return pending(THREAD);
    }

    private static JSONObject pending(String thread) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < end) {
            JSONArray requests = NativeBridge.state(thread).getJSONArray("requests");
            if (requests.length() > 0) return requests.getJSONObject(0);
            Thread.sleep(10);
        }
        throw new AssertionError("no confirmation card was queued");
    }

    /** Waits until [n] workers are parked on the printer's write lock the test holds. */
    private static void queued(java.util.concurrent.locks.ReentrantLock lock, int n) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (lock.getQueueLength() < n && System.nanoTime() < end) Thread.sleep(10);
        check(lock.getQueueLength() == n, n + " printer workers wait for the write lock: " + lock.getQueueLength());
    }

    /** Waits until no printer worker slot is held and no staged byte is counted. */
    private static void idle() throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while ((NativeBridge.printerCalls.running() > 0 || LanPrinter.shared().budget().used() > 0) && System.nanoTime() < end) Thread.sleep(10);
        check(NativeBridge.printerCalls.running() == 0 && LanPrinter.shared().budget().used() == 0 && staged() == 0,
                "every printer slot and staged byte is given back: " + NativeBridge.printerCalls.running() + " slots, "
                        + LanPrinter.shared().budget().used() + " bytes");
    }

    private static JSONObject file(JSONObject target, Path path, String displayName) throws Exception {
        return new JSONObject(target.toString()).put("path", path.toString()).put("display_name", displayName);
    }

    private static JSONObject reply(int id) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!CodexAppServer.shared.replies.containsKey(id) && System.nanoTime() < end) Thread.sleep(10);
        check(CodexAppServer.shared.replies.containsKey(id), "a reply for " + id);
        return CodexAppServer.shared.replies.get(id);
    }

    private static long staged() throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        long count;
        do {
            if (!Files.isDirectory(staging)) return 0;
            try (var children = Files.list(staging)) { count = children.count(); }
            if (count == 0) return 0;
            Thread.sleep(10);
        } while (System.nanoTime() < end);
        return count;
    }

    private static long stagedNow() throws Exception {
        if (!Files.isDirectory(staging)) return 0;
        try (var children = Files.list(staging)) { return children.count(); }
    }

    /** Waits until a worker is parked on the printer's write lock the test holds. */
    private static void waiting(java.util.concurrent.locks.ReentrantLock lock) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!lock.hasQueuedThreads() && System.nanoTime() < end) Thread.sleep(10);
        check(lock.hasQueuedThreads(), "the printer action waits for the write lock");
    }

    private static void refusedRespond(String key, String decision, String voucher, String message, String expected) throws Exception {
        try {
            NativeBridge.respond(key, new JSONObject().put("decision", decision), voucher);
        } catch (IOException refused) {
            check(refused.getMessage().contains(expected), message + ": " + refused.getMessage());
            return;
        }
        throw new AssertionError(message + ": the response was accepted");
    }

    public static void main(String[] args) throws Exception {
        NativeBridge.closed();
        CodexAppServer server = new CodexAppServer();
        CodexAppServer.shared = server;
        Path root = Files.createTempDirectory("nb-lan-printer").toRealPath();
        // Every Codex thread runs with this shared cwd; the bridge never takes a caller's cwd as ownership.
        Path work = Files.createDirectories(root.resolve("work"));
        Path tmp = Files.createDirectories(root.resolve("tmp"));
        staging = root.resolve("private/printer-uploads");
        GeneratedFiles files = new GeneratedFiles(root, 4, 1 << 20);
        Path model = Files.createDirectories(files.printerWorkspace(THREAD)).resolve("benchy.gcode");
        Files.writeString(model, "G28\nG1 X10 Y10 F1500\n", StandardCharsets.US_ASCII);
        LanPrinter.setSharedForTest(new LanPrinter(files, staging, LanPrinter.SESSION_STAGING_BUDGET, LanPrinter.TOTAL_STAGING_BUDGET,
                true, Set::of, 2000, 5000, LanPrinter.READBACK_LIMIT_MS, LanPrinter.BOOT_CLOCK));
        NativeBridge.UiVoucherVerifier previous = NativeBridge.uiVoucherVerifier;
        AtomicReference<String> voucher = new AtomicReference<>("");
        NativeBridge.uiVoucherVerifier = (key, thread, turn, decision, supplied) ->
                !supplied.isEmpty() && decision.equals("confirm") && CONFIRMING.contains(thread) && supplied.equals(voucher.getAndSet(""));
        try (PrinterSim sim = PrinterSim.start("moonraker")) {
            JSONObject target = new JSONObject().put("host", "127.0.0.1").put("port", sim.port);
            JSONObject file = new JSONObject(target.toString()).put("path", model.toString()).put("display_name", "");
            String turn = "turn-printer-1";
            start(turn);

            // A conversation that never set a permission mode has none: it is not read as full.
            NativeBridge.phonePermissions.remove(THREAD);
            JSONObject unset = reply(call(turn, "print", file));
            check(!unset.getBoolean("success") && unset.toString().contains("no confirmed permission mode")
                    && NativeBridge.state(THREAD).getJSONArray("requests").length() == 0 && stagedNow() == 0, "no mode refuses a print");
            NativeBridge.setPhonePermission(THREAD, "full");

            // Print always asks, even with full permission; the card holds nothing it would run.
            int print = call(turn, "print", file);
            JSONObject card = pending();
            String key = card.getString("key");
            JSONObject params = card.getJSONObject("params");
            check(card.getString("method").equals("phone/confirmAction")
                    && params.getJSONObject("lanPrinter").getBoolean("confirmedByBroker")
                    && params.getJSONObject("lanPrinter").getString("action").equals("print")
                    && params.getJSONObject("lanPrinter").length() == 2, "a print card carries only the broker's marker");
            check(params.getJSONObject("arguments").getJSONArray("fields").length() <= 8
                    && params.getJSONObject("arguments").getString("confirmLabel").equals("Start print"), "a STANDARD card");
            check(!card.toString().contains(staging.toString()), "the staged path stays broker-private");
            check(stagedNow() == 1 && sim.state().getInt("starts") == 0 && sim.state().getInt("uploads") == 0,
                    "the file is staged and nothing reached the printer");

            refusedRespond(key, "confirm", "", "a confirm without a UI voucher", "UI_CONFIRMATION_REQUIRED");
            voucher.set("right-voucher");
            refusedRespond(key, "confirm", "forged-voucher", "a confirm with a forged voucher", "UI_CONFIRMATION_REQUIRED");
            voucher.set("");
            check(NativeBridge.requests.containsKey(key) && sim.state().getInt("starts") == 0, "refused confirmations leave the card");

            voucher.set("print-voucher");
            NativeBridge.respond(key, new JSONObject().put("decision", "confirm"), "print-voucher");
            JSONObject printed = reply(print);
            check(printed.getBoolean("success") && sim.state().getInt("starts") == 1, "the trusted confirmation prints once");
            check(staged() == 0 && !NativeBridge.requests.containsKey(key), "the card and its snapshot are gone");
            voucher.set("replayed");
            refusedRespond(key, "confirm", "replayed", "a second confirmation of the same card", "has ended");
            check(sim.state().getInt("starts") == 1, "the replay started nothing");
            voucher.set("");
            sim.control(new JSONObject().put("action", "finish"));

            // Declining or asking for changes sends nothing and releases the snapshot.
            for (String decision : new String[]{"cancel", "modify"}) {
                int declined = call(turn, "print", file);
                String declinedKey = pending().getString("key");
                NativeBridge.respond(declinedKey, new JSONObject().put("decision", decision));
                JSONObject answer = reply(declined);
                check(!answer.getBoolean("success") && answer.toString().contains("Nothing was sent to the printer"), decision + " sends nothing");
                check(staged() == 0 && sim.state().getInt("uploads") == 1, decision + " releases the snapshot");
            }

            // The card's marker must match the private table: a conflict or a missing marker never runs.
            for (String tamper : new String[]{"conflict", "missing"}) {
                int tampered = call(turn, "print", file);
                String tamperedKey = pending().getString("key");
                JSONObject live = NativeBridge.requests.get(tamperedKey).getJSONObject("params");
                if (tamper.equals("conflict")) live.put("takuService", new JSONObject().put("confirmedByBroker", true));
                else live.remove("lanPrinter");
                voucher.set("tamper-voucher");
                refusedRespond(tamperedKey, "confirm", "tamper-voucher", "a " + tamper + " marker", "has ended");
                check(sim.state().getInt("uploads") == 1 && NativeBridge.requests.containsKey(tamperedKey), tamper + " marker ran nothing");
                voucher.set("");
                NativeBridge.respond(tamperedKey, new JSONObject().put("decision", "cancel"));
                reply(tampered);
                check(staged() == 0, "declining the " + tamper + " card still releases its snapshot");
            }

            // Read-only after the card was shown: the confirmation is refused and nothing is sent.
            int revoked = call(turn, "print", file);
            String revokedKey = pending().getString("key");
            NativeBridge.setPhonePermission(THREAD, "readOnly");
            voucher.set("revoked-voucher");
            NativeBridge.respond(revokedKey, new JSONObject().put("decision", "confirm"), "revoked-voucher");
            JSONObject revokedReply = reply(revoked);
            check(!revokedReply.getBoolean("success") && revokedReply.toString().contains("read-only")
                    && sim.state().getInt("uploads") == 1 && staged() == 0, "a conversation made read-only refuses the confirmed print");

            // Read-only refuses every write before staging; probe and status still read.
            for (String tool : new String[]{"print", "upload", "cancel"}) {
                int refused = call(turn, tool, tool.equals("cancel") ? target : file);
                JSONObject answer = reply(refused);
                check(!answer.getBoolean("success") && answer.toString().contains("PERMISSION_DENIED")
                        && NativeBridge.state(THREAD).getJSONArray("requests").length() == 0 && stagedNow() == 0, "read-only refuses " + tool);
            }
            JSONObject probe = reply(call(turn, "probe", target));
            check(probe.getBoolean("success") && probe.toString().contains("Moonraker"), "read-only still probes");

            // Upload asks in ask mode and runs at once with full permission.
            NativeBridge.setPhonePermission(THREAD, "ask");
            int asked = call(turn, "upload", file);
            JSONObject uploadCard = pending();
            check(uploadCard.getJSONObject("params").getJSONObject("arguments").getString("confirmLabel").equals("Send file"), "ask mode cards an upload");
            voucher.set("upload-voucher");
            NativeBridge.respond(uploadCard.getString("key"), new JSONObject().put("decision", "confirm"), "upload-voucher");
            check(reply(asked).getBoolean("success") && sim.state().getInt("uploads") == 2 && sim.state().getInt("starts") == 1,
                    "the confirmed upload uploads without printing");
            NativeBridge.setPhonePermission(THREAD, "full");
            JSONObject direct = reply(call(turn, "upload", file));
            check(direct.getBoolean("success") && sim.state().getInt("uploads") == 3
                    && NativeBridge.state(THREAD).getJSONArray("requests").length() == 0 && staged() == 0, "full permission uploads without a card");

            // The live mode is read again once the printer's write lock is held: a change while waiting wins.
            java.util.concurrent.locks.ReentrantLock writes = LanPrinter.shared().writeLock(new LanPrinter.Target("127.0.0.1", sim.port));
            int uploadsBefore = sim.state().getInt("uploads");
            for (String downgrade : new String[]{"ask", "readOnly"}) {
                NativeBridge.setPhonePermission(THREAD, "full");
                writes.lock();
                int waited;
                try {
                    waited = call(turn, "upload", file);
                    waiting(writes);
                    NativeBridge.setPhonePermission(THREAD, downgrade);
                } finally {
                    writes.unlock();
                }
                JSONObject answer = reply(waited);
                check(!answer.getBoolean("success") && answer.toString().contains(downgrade.equals("ask") ? "CONFIRMATION_REQUIRED" : "PERMISSION_DENIED")
                        && NativeBridge.state(THREAD).getJSONArray("requests").length() == 0
                        && sim.state().getInt("uploads") == uploadsBefore && staged() == 0,
                        "a direct upload whose conversation became " + downgrade + " while it waited sends nothing");
            }
            for (String downgrade : new String[]{"readOnly", "unset"}) {
                NativeBridge.setPhonePermission(THREAD, "full");
                int confirmed = call(turn, "print", file);
                String confirmedKey = pending().getString("key");
                writes.lock();
                try {
                    voucher.set("locked-voucher");
                    NativeBridge.respond(confirmedKey, new JSONObject().put("decision", "confirm"), "locked-voucher");
                    waiting(writes);
                    if (downgrade.equals("unset")) NativeBridge.phonePermissions.remove(THREAD);
                    else NativeBridge.setPhonePermission(THREAD, downgrade);
                } finally {
                    writes.unlock();
                }
                JSONObject answer = reply(confirmed);
                check(!answer.getBoolean("success") && answer.toString().contains("PERMISSION_DENIED")
                        && sim.state().getInt("uploads") == uploadsBefore && sim.state().getInt("starts") == 1 && staged() == 0,
                        "a confirmed print whose conversation became " + downgrade + " while it waited sends nothing");
            }
            NativeBridge.setPhonePermission(THREAD, "full");

            // Cancel names the running job; declining its card keeps printing.
            sim.control(new JSONObject().put("action", "start").put("file", "external.gcode"));
            int keep = call(turn, "cancel", target);
            JSONObject cancelCard = pending();
            check(cancelCard.getJSONObject("params").getJSONObject("arguments").getString("confirmLabel").equals("Stop print"), "a stop card");
            NativeBridge.respond(cancelCard.getString("key"), new JSONObject().put("decision", "cancel"));
            check(reply(keep).toString().contains("keeps printing") && sim.state().getInt("cancels") == 0, "declining the stop card keeps printing");
            int stop = call(turn, "cancel", target);
            String stopKey = pending().getString("key");
            voucher.set("stop-voucher");
            NativeBridge.respond(stopKey, new JSONObject().put("decision", "confirm"), "stop-voucher");
            check(reply(stop).getBoolean("success") && sim.state().getInt("cancels") == 1, "the confirmed stop cancels once");

            // Every other end of a card releases its snapshot: the turn stopping, completing, the runtime closing.
            call(turn, "print", file);
            String stoppedKey = pending().getString("key");
            NativeBridge.stopPhoneTurn(THREAD, turn);
            check(!NativeBridge.requests.containsKey(stoppedKey) && staged() == 0, "stopping the turn releases the card's snapshot");
            String completing = "turn-printer-2";
            start(completing);
            call(completing, "print", file);
            pending();
            NativeBridge.event(new JSONObject().put("method", "turn/completed").put("params", new JSONObject()
                    .put("threadId", THREAD).put("turn", new JSONObject().put("id", completing).put("status", "completed"))));
            check(NativeBridge.state(THREAD).getJSONArray("requests").length() == 0 && staged() == 0, "a completed turn releases it");
            String closing = "turn-printer-3";
            start(closing);
            call(closing, "print", file);
            pending();
            NativeBridge.closed();
            check(NativeBridge.requests.isEmpty() && staged() == 0, "closing the runtime releases it");
            check(sim.state().getInt("starts") == 1, "only the one confirmed print ever started");

            // A task request without permissionMode runs the other tools with full access, but chose nothing for the printer.
            String background = "turn-printer-4";
            start(background);
            NativeBridge.setPhonePermission(THREAD, "full", false);
            JSONObject defaulted = reply(call(background, "upload", file));
            check(!defaulted.getBoolean("success") && defaulted.toString().contains("no confirmed permission mode")
                    && NativeBridge.phonePermission(THREAD).equals("full") && stagedNow() == 0,
                    "a mode filled in for a request without permissionMode refuses a printer write");
            NativeBridge.setPhonePermission(THREAD, "full");

            // The files a user's steer attached count in that conversation only, from the composer's own list.
            TaskBroker.ROOT = root.resolve("runtime").toFile();
            Path stored = Files.createDirectories(root.resolve("runtime/composer-attachments"));
            Path benchy = Files.writeString(stored.resolve(java.util.UUID.randomUUID().toString()), "G28\nG1 X5\n");
            Path cube = Files.writeString(stored.resolve(java.util.UUID.randomUUID().toString()), "G28\nG1 X9\n");
            Path photo = Files.write(stored.resolve(java.util.UUID.randomUUID().toString()), new byte[]{(byte) 0xff, (byte) 0xd8});
            Path notMine = Files.writeString(stored.resolve(java.util.UUID.randomUUID().toString()), "G28\n");
            steer(THREAD, background, new JSONArray().put(attachment(benchy, "benchy.gcode", "text/x-gcode"))
                    .put(attachment(photo, "photo.jpg", "image/jpeg")).put(attachment(cube, "cube.gco", "application/octet-stream")), true, true);
            check(NativeBridge.submittedAttachments(THREAD).equals(java.util.Map.of(benchy.toString(), "benchy.gcode", cube.toString(), "cube.gco")),
                    "an accepted steer records both files it attached, not the picture");
            steer(THREAD, background, new JSONArray().put(attachment(notMine, "planted.gcode", "text/plain")), false, true);
            steer(THREAD, background, new JSONArray().put(attachment(notMine, "refused.gcode", "text/plain")), true, false);
            check(!NativeBridge.submittedAttachments(THREAD).containsKey(notMine.toString()),
                    "a steer that is not the user's words, or that the runtime refused, records nothing");
            int uploadsBeforeAttachments = sim.state().getInt("uploads");
            for (Object[] sent : new Object[][]{{benchy, "benchy.gcode"}, {cube, "cube.gco"}}) {
                JSONObject uploaded = reply(call(background, "upload", new JSONObject(target.toString())
                        .put("path", sent[0].toString()).put("display_name", sent[1])));
                check(uploaded.getBoolean("success"), "the conversation that attached " + sent[1] + " uploads it: " + uploaded);
            }
            check(sim.state().getInt("uploads") == uploadsBeforeAttachments + 2, "both attachments reached the printer");
            String other = "thread-printer-other", otherTurn = "turn-other-1";
            start(other, otherTurn);
            NativeBridge.setPhonePermission(other, "full");
            JSONObject foreign = reply(call(other, otherTurn, "upload", new JSONObject(target.toString())
                    .put("path", benchy.toString()).put("display_name", "benchy.gcode")));
            check(!foreign.getBoolean("success") && foreign.toString().contains("ATTACHMENT_UNKNOWN")
                    && sim.state().getInt("uploads") == uploadsBeforeAttachments + 2,
                    "another conversation cannot use a file this one attached");

            // Both conversations share work/: the other one reaches neither this one's workspace nor the shared
            // work/ and tmp/, before any request or staging; its own workspace and attachments still work.
            Path sharedFile = Files.writeString(work.resolve("shared.gcode"), "G28\n");
            Path tmpFile = Files.writeString(tmp.resolve("cube.gcode"), "G28\n");
            int requests = sim.state().getInt("http_requests");
            for (Path elsewhere : new Path[]{model, sharedFile, tmpFile}) {
                JSONObject refused = reply(call(other, otherTurn, "upload", file(target, elsewhere, "")));
                check(!refused.getBoolean("success") && refused.toString().contains("PATH_NOT_ALLOWED"),
                        "the other conversation cannot upload " + elsewhere + ": " + refused);
            }
            check(sim.state().getInt("http_requests") == requests && stagedNow() == 0, "a refused path contacts no printer and stages nothing");
            JSONObject ownWorkspace = reply(call(THREAD, background, "upload", file(target, model, "")));
            Path otherModel = Files.writeString(Files.createDirectories(files.printerWorkspace(other)).resolve("benchy.gcode"), "G28\nG1 X3\n");
            JSONObject otherWorkspace = reply(call(other, otherTurn, "upload", file(target, otherModel, "")));
            Path otherAttachment = Files.writeString(stored.resolve(java.util.UUID.randomUUID().toString()), "G28\nG1 X4\n");
            steer(other, otherTurn, new JSONArray().put(attachment(otherAttachment, "part.gcode", "text/x-gcode")), true, true);
            JSONObject otherAttached = reply(call(other, otherTurn, "upload", file(target, otherAttachment, "part.gcode")));
            check(ownWorkspace.getBoolean("success") && otherWorkspace.getBoolean("success") && otherAttached.getBoolean("success")
                    && sim.state().getInt("uploads") == uploadsBeforeAttachments + 5,
                    "each conversation uploads its own workspace files and attachments");
            JSONObject status = reply(call(other, otherTurn, "status", target));
            check(status.toString().contains(files.printerWorkspace(other).toString()), "status tells the conversation its own workspace");

            // ACP runtimes are not offered lan_printer: a call by that name is refused, never routed by its prefix.
            for (String tool : new String[]{"lan_printer.upload", "lan_printer__print", "lan_printer/cancel"}) {
                JSONObject acp = NativeBridge.acpTool(new JSONObject().put("threadId", THREAD).put("turnId", background)
                        .put("tool", tool).put("arguments", file(target, model, "")));
                check(!acp.getBoolean("success") && acp.toString().contains("UNKNOWN_TOOL"), "ACP " + tool + " is refused: " + acp);
            }
            check(sim.state().getInt("uploads") == uploadsBeforeAttachments + 5 && stagedNow() == 0, "ACP reached no printer");
            idle();

            // Worker slots: two per conversation, six in all. Uploads with full permission wait on the write lock.
            String third = "thread-printer-third", thirdTurn = "turn-third-1", fourth = "thread-printer-fourth", fourthTurn = "turn-fourth-1";
            start(third, thirdTurn);
            start(fourth, fourthTurn);
            for (String thread : new String[]{third, fourth}) NativeBridge.setPhonePermission(thread, "full");
            Path thirdModel = Files.writeString(Files.createDirectories(files.printerWorkspace(third)).resolve("benchy.gcode"), "G28\nG1 X6\n");
            int uploadsBeforeLimits = sim.state().getInt("uploads");
            java.util.List<Integer> waiting = new java.util.ArrayList<>();
            writes.lock();
            try {
                waiting.add(call(THREAD, background, "upload", file(target, model, "")));
                waiting.add(call(THREAD, background, "upload", file(target, model, "")));
                queued(writes, 2);
                JSONObject busy = reply(call(THREAD, background, "upload", file(target, model, "")));
                check(!busy.getBoolean("success") && busy.toString().contains("PRINTER_CALLS_BUSY")
                        && NativeBridge.printerCalls.running(THREAD) == 2 && NativeBridge.workspaceRuntime(THREAD).getInt("workers") == 2,
                        "a third call in one conversation is refused without a thread: " + busy);
                JSONObject otherStatus = reply(call(other, otherTurn, "status", target));
                int otherPrint = call(other, otherTurn, "print", file(target, otherModel, ""));
                String otherKey = pending(other).getString("key");
                check(otherStatus.getBoolean("success") && NativeBridge.requests.containsKey(otherKey),
                        "meanwhile another conversation reads the printer and prepares a card");
                long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (NativeBridge.printerCalls.running(other) > 0 && System.nanoTime() < end) Thread.sleep(10);
                check(NativeBridge.printerCalls.running(other) == 0 && LanPrinter.shared().budget().used(other) > 0,
                        "a waiting card holds no worker slot, only its staged bytes");
                waiting.add(call(other, otherTurn, "upload", file(target, otherModel, "")));
                waiting.add(call(other, otherTurn, "upload", file(target, otherModel, "")));
                waiting.add(call(third, thirdTurn, "upload", file(target, thirdModel, "")));
                waiting.add(call(third, thirdTurn, "upload", file(target, thirdModel, "")));
                queued(writes, 6);
                JSONObject full = reply(call(fourth, fourthTurn, "status", target));
                check(!full.getBoolean("success") && full.toString().contains("PRINTER_CALLS_BUSY") && NativeBridge.printerCalls.running() == 6,
                        "a seventh call is refused while six run: " + full);
                // Confirming the card needs a slot too: none is free, so it is refused and its file released.
                long cardBytes = LanPrinter.shared().budget().used(other);
                voucher.set("limit-voucher");
                NativeBridge.respond(otherKey, new JSONObject().put("decision", "confirm"), "limit-voucher");
                JSONObject refusedCard = reply(otherPrint);
                check(!refusedCard.getBoolean("success") && refusedCard.toString().contains("PRINTER_CALLS_BUSY")
                        && LanPrinter.shared().budget().used(other) == cardBytes - Files.size(otherModel) && stagedNow() == 6
                        && !NativeBridge.requests.containsKey(otherKey), "a confirmation over the limit is refused and releases its file");
            } finally {
                writes.unlock();
            }
            for (int id : waiting) check(reply(id).getBoolean("success"), "each admitted upload ran once the lock was free");
            check(sim.state().getInt("uploads") == uploadsBeforeLimits + 6 && sim.state().getInt("starts") == 1, "six uploads and no print");
            idle();

            // An interrupted worker gives its slot and its staged bytes back.
            writes.lock();
            try {
                call(THREAD, background, "upload", file(target, model, ""));
                queued(writes, 1);
                NativeBridge.cancelPhoneWorkers(THREAD, background);
            } finally {
                writes.unlock();
            }
            idle();
            NativeBridge.threadAvailability(THREAD, "archived");
            check(NativeBridge.submittedAttachments(THREAD).isEmpty(), "archiving the conversation forgets its attachments");
            steer(THREAD, background, new JSONArray().put(attachment(benchy, "benchy.gcode", "text/x-gcode")), true, true);
            NativeBridge.closed();
            check(NativeBridge.submittedAttachments(THREAD).isEmpty(), "closing the runtime forgets every conversation's attachments");
        } finally {
            NativeBridge.uiVoucherVerifier = previous;
            NativeBridge.closed();
            LanPrinter.setSharedForTest(null);
            try (var walk = Files.walk(root)) {
                for (Path path : walk.sorted((a, b) -> b.compareTo(a)).toList()) Files.deleteIfExists(path);
            }
        }
        System.out.println("NativeBridgeLanPrinterTest: " + checks + " checks passed (printer simulator; no device actions)");
    }
}
