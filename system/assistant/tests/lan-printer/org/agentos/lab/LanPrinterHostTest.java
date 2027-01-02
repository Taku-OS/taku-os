package org.agentos.lab;

import java.io.RandomAccessFile;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Drives the production LanPrinter and LanPrinterTools against tooling/printer-sim over loopback: the
 * network guard, file ownership and staging, both protocols, confirmation cards and every refusal the
 * tools promise. [work] is this test conversation's printer workspace; [shared] is the work/ every
 * Codex thread shares.
 */
public final class LanPrinterHostTest {
    private static int checks;
    private static final String THREAD = "thread-host", OTHER = "thread-other";
    private static Path root, shared, work, tmp, attachments, staging;
    private static GeneratedFiles files;
    private static final BooleanSupplier LIVE = () -> false;
    /** The files this conversation's messages attached, by canonical path, as NativeBridge passes them. */
    private static final Map<String, String> SENT = new HashMap<>();
    private static final LanPrinter.Permit ALLOWED = () -> {};
    private static final String GCODE = "; sliced by a test\nG28 ; home\nG1 X10 Y10 Z0.2 F1500\nM104 S0\n";

    interface Step { void run() throws Exception; }

    private static void check(boolean value, String message) {
        checks++;
        if (!value) throw new AssertionError(message);
    }

    private static LanPrinter.Failure refused(String code, String message, Step step) throws Exception {
        try {
            step.run();
        } catch (LanPrinter.Failure failure) {
            check(failure.code.equals(code), message + ": expected " + code + ", got " + failure.code + " (" + failure.getMessage() + ")");
            return failure;
        }
        throw new AssertionError(message + ": expected " + code);
    }

    private static LanPrinter printer(boolean loopback, Set<String> local, int readTimeoutMs) {
        return new LanPrinter(files, staging, LanPrinter.SESSION_STAGING_BUDGET, LanPrinter.TOTAL_STAGING_BUDGET, loopback,
                () -> local, 2000, readTimeoutMs, LanPrinter.READBACK_LIMIT_MS, LanPrinter.BOOT_CLOCK);
    }

    private static LanPrinter simPrinter() {
        return printer(true, Set.of(), 5000);
    }

    /** A loopback printer whose staged files may hold [session] bytes per conversation and [total] in all. */
    private static LanPrinter budgeted(Path stagingRoot, long session, long total) {
        return new LanPrinter(files, stagingRoot, session, total, true, Set::of, 2000, 5000, LanPrinter.READBACK_LIMIT_MS, LanPrinter.BOOT_CLOCK);
    }

    /** The value of the card row labelled [label]. */
    private static String field(JSONObject card, String label) {
        JSONArray fields = card.getJSONArray("fields");
        for (int i = 0; i < fields.length(); i++)
            if (fields.getJSONObject(i).getString("label").equals(label)) return fields.getJSONObject(i).getString("value");
        throw new AssertionError("the card has no " + label);
    }

    private static int count(PrinterSim sim, String counter) throws Exception {
        return sim.state().getInt(counter);
    }

    private static JSONObject target(String host, Object port) throws Exception {
        return new JSONObject().put("host", host).put("port", port);
    }

    private static JSONObject file(PrinterSim sim, Path path, String displayName) throws Exception {
        return target("127.0.0.1", sim.port).put("path", path.toString()).put("display_name", displayName);
    }

    private static Path write(Path path, String text) throws Exception {
        Files.writeString(path, text, StandardCharsets.ISO_8859_1);
        return path;
    }

    private static String sha256(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    /** A file a message in this conversation attached under [name]. */
    private static void submitted(Path attachment, String name) {
        SENT.put(attachment.toString(), name);
    }

    private static LanPrinter.State octoprint(String state, String origin, String path, double printTime) {
        String identity = origin.isEmpty() || path.isEmpty() ? "" : origin + "\n" + path;
        return new LanPrinter.State(state, state, new LanPrinter.Job(origin + "/" + path, identity, "1700000000", -1, printTime, 0.1));
    }

    private static long staged() throws Exception {
        if (!Files.isDirectory(staging)) return 0;
        try (var children = Files.list(staging)) { return children.count(); }
    }

    private static void waitFor(PrinterSim sim, String state) throws Exception {
        long end = System.nanoTime() + 5_000_000_000L;
        while (System.nanoTime() < end && !sim.state().getString("state").equals(state)) Thread.sleep(50);
        check(sim.state().getString("state").equals(state), "simulator reaches " + state);
    }

    // ------------------------------------------------------------------ network guard

    private static void guard() throws Exception {
        LanPrinter strict = printer(false, Set.of("192.168.50.7", "192.168.50.255"), 1000);
        for (String host : List.of("10.0.0.1", "10.255.255.254", "172.16.0.1", "172.31.255.254", "192.168.1.50", "192.168.0.0"))
            check(strict.validateTarget(host, 7125).host().equals(host), "private address accepted: " + host);
        check(strict.validateTarget("192.168.1.50", 80L).port() == 80, "a Long port is a whole number");
        check(strict.validateTarget("10.0.0.2", 1).port() == 1 && strict.validateTarget("10.0.0.2", 65535).port() == 65535, "port range ends");
        Object[] hosts = {"127.0.0.1", "127.1.2.3", "169.254.10.1", "100.64.0.1", "100.127.255.1", "0.0.0.0", "0.1.2.3",
                "224.0.0.251", "239.255.255.250", "255.255.255.255", "240.0.0.1", "8.8.8.8", "1.1.1.1", "172.15.0.1",
                "172.32.0.1", "192.169.1.1", "11.0.0.1", "010.0.0.1", "10.0.0.01", "012.1.1.1", "0x0a.0.0.1", "10.1",
                "10.0.0", "10.0.0.1.5", "10.0.0.256", "10.0.0.999", " 10.0.0.1", "10.0.0.1 ", "printer.local", "localhost",
                "octopi", "::1", "fe80::1", "[::1]", "::ffff:192.168.1.5", "http://192.168.1.5", "user@192.168.1.5",
                "192.168.1.5:80", "192.168.1.5/", "", null, 42, "192.168.50.7", "192.168.50.255", "１９２.168.1.5"};
        for (Object host : hosts)
            refused("INVALID_TARGET", "refused host " + host, () -> strict.validateTarget(host, 80));
        for (Object port : new Object[]{0, 65536, -1, "80", 80.5, null, 1L << 33})
            refused("INVALID_TARGET", "refused port " + port, () -> strict.validateTarget("192.168.1.50", port));
        LanPrinter blind = new LanPrinter(files, staging, 1 << 20, 1 << 20, false, () -> null, 1000, 1000, LanPrinter.READBACK_LIMIT_MS, LanPrinter.BOOT_CLOCK);
        refused("INVALID_TARGET", "unreadable phone addresses fail closed", () -> blind.validateTarget("192.168.1.50", 80));

        LanPrinter loopback = printer(true, Set.of(), 1000);
        check(loopback.validateTarget("127.0.0.1", 7125).host().equals("127.0.0.1"), "the test constructor admits exactly 127.0.0.1");
        for (String host : List.of("127.0.0.2", "localhost", "127.1"))
            refused("INVALID_TARGET", "the test constructor still refuses " + host, () -> loopback.validateTarget(host, 7125));

        Set<String> own = LanPrinter.interfaceAddresses();
        check(own != null && own.contains("127.0.0.1"), "this host's addresses are readable");
        LanPrinter real = new LanPrinter(files, staging, 1 << 20, 1 << 20, false, LanPrinter::interfaceAddresses, 1000, 1000,
                LanPrinter.READBACK_LIMIT_MS, LanPrinter.BOOT_CLOCK);
        int ownPrivate = 0;
        for (String address : own) {
            String[] parts = address.split("\\.");
            int a = Integer.parseInt(parts[0]), b = Integer.parseInt(parts[1]);
            if (a == 10 || a == 172 && b >= 16 && b <= 31 || a == 192 && b == 168) {
                ownPrivate++;
                refused("INVALID_TARGET", "this host's own address " + address, () -> real.validateTarget(address, 80));
            }
        }
        System.out.println("LanPrinterHostTest: refused " + ownPrivate + " private address(es) of this host");
    }

    // ------------------------------------------------------------------ files before any network

    private static void localFiles() throws Exception {
        LanPrinter offline = printer(false, Set.of(), 1000);
        // Each conversation's workspace follows from its id alone: the same after a restart, never shared.
        check(work.equals(shared.resolve("printer-workspaces/t-" + sha256(THREAD.getBytes(StandardCharsets.UTF_8)).substring(0, 24)))
                && files.printerWorkspace(THREAD).equals(work) && !files.printerWorkspace(OTHER).equals(work),
                "a printer workspace is work/printer-workspaces/t-<24 hex digits of the thread's SHA-256>");
        for (String blank : new String[]{"", "  ", null}) {
            try {
                files.printerWorkspace(blank);
                throw new AssertionError("a blank thread has a printer workspace");
            } catch (java.io.IOException refused) {
                check(refused.getMessage().equals("PATH_NOT_ALLOWED"), "a blank thread has no printer workspace");
            }
            refused("PATH_NOT_ALLOWED", "a blank thread stages nothing", () -> offline.prepare("upload", target("192.168.1.50", 7125)
                    .put("path", work.resolve("missing.gcode").toString()).put("display_name", ""), blank, SENT, LIVE));
        }
        Path stl = write(work.resolve("model.stl"), "solid cube\n facet normal 0 0 1\nendsolid cube\n");
        JSONObject stlAsGcode = target("192.168.1.50", 7125).put("path", stl.toString()).put("display_name", "cube.gcode");
        refused("PRINTER_NEEDS_GCODE", "an STL is never printed, whatever display_name says", () -> offline.prepare("print", stlAsGcode, THREAD, SENT, LIVE));
        Path empty = Files.createFile(work.resolve("empty.gcode"));
        refused("INVALID_FILE_SIZE", "an empty file is refused", () -> offline.prepare("print", target("192.168.1.50", 7125)
                .put("path", empty.toString()).put("display_name", ""), THREAD, SENT, LIVE));
        Path target = write(work.resolve("real.gcode"), GCODE);
        Path link = Files.createSymbolicLink(work.resolve("link.gcode"), target);
        refused("PATH_NOT_ALLOWED", "a symbolic link is refused", () -> offline.prepare("print", target("192.168.1.50", 7125)
                .put("path", link.toString()).put("display_name", ""), THREAD, SENT, LIVE));
        Path linkedDir = Files.createSymbolicLink(work.resolve("linked"), tmp);
        write(tmp.resolve("inside.gcode"), GCODE);
        refused("PATH_NOT_ALLOWED", "a linked directory is refused", () -> offline.prepare("print", target("192.168.1.50", 7125)
                .put("path", linkedDir.resolve("inside.gcode").toString()).put("display_name", ""), THREAD, SENT, LIVE));
        Path secret = write(Files.createDirectories(root.resolve("private")).resolve("broker.gcode"), GCODE);
        Path inShared = write(shared.resolve("shared.gcode"), GCODE);
        Path inTmp = write(tmp.resolve("tmp.gcode"), GCODE);
        Path theirs = write(Files.createDirectories(files.printerWorkspace(OTHER)).resolve("theirs.gcode"), GCODE);
        for (String path : List.of(secret.toString(), "/etc/hosts", "work/real.gcode", work + "/../private/broker.gcode", work.toString(),
                shared.toString(), inShared.toString(), inTmp.toString(), theirs.toString(), shared.resolve("printer-workspaces").toString()))
            refused("PATH_NOT_ALLOWED", "outside this conversation's workspace: " + path, () -> offline.prepare("upload", target("192.168.1.50", 7125)
                    .put("path", path).put("display_name", ""), THREAD, SENT, LIVE));
        LanPrinter.Failure named = refused("PATH_NOT_ALLOWED", "the refusal names the workspace", () -> offline.prepare("upload",
                target("192.168.1.50", 7125).put("path", inShared.toString()).put("display_name", ""), THREAD, SENT, LIVE));
        check(named.getMessage().contains(work.toString()) && named.getMessage().contains("/data/local/agentos/tmp"),
                "PATH_NOT_ALLOWED tells the model where its files belong: " + named.getMessage());
        refused("CANCELLED", "the other conversation's own file passes the ownership check, and only then is a printer contacted",
                () -> offline.prepare("upload", target("192.168.1.50", 7125).put("path", theirs.toString()).put("display_name", ""), OTHER, SENT, () -> true));
        refused("FILE_NOT_FOUND", "a missing file", () -> offline.prepare("upload", target("192.168.1.50", 7125)
                .put("path", work.resolve("missing.gcode").toString()).put("display_name", ""), THREAD, SENT, LIVE));
        Path obj = write(work.resolve("model.obj"), "v 0 0 0\n");
        refused("FILE_TYPE_UNSUPPORTED", "an OBJ is neither G-code nor STL", () -> offline.prepare("upload", target("192.168.1.50", 7125)
                .put("path", obj.toString()).put("display_name", "model.gcode"), THREAD, SENT, LIVE));
        Path big = work.resolve("big.gcode");
        try (RandomAccessFile sparse = new RandomAccessFile(big.toFile(), "rw")) { sparse.setLength(LanPrinter.WORK_FILE_LIMIT + 1); }
        refused("INVALID_FILE_SIZE", "a workspace file over 100 MB", () -> offline.prepare("upload", target("192.168.1.50", 7125)
                .put("path", big.toString()).put("display_name", ""), THREAD, SENT, LIVE));
        Path bigAttachment = attachments.resolve(UUID.randomUUID().toString());
        try (RandomAccessFile sparse = new RandomAccessFile(bigAttachment.toFile(), "rw")) { sparse.setLength(LanPrinter.ATTACHMENT_LIMIT + 1); }
        refused("INVALID_FILE_SIZE", "an attachment over 20 MB", () -> offline.prepare("upload", target("192.168.1.50", 7125)
                .put("path", bigAttachment.toString()).put("display_name", "big.gcode"), THREAD, SENT, LIVE));
        Path unsent = write(attachments.resolve(UUID.randomUUID().toString()), GCODE);
        refused("ATTACHMENT_UNKNOWN", "an attachment no turn submitted has no trusted name", () -> offline.prepare("upload",
                target("192.168.1.50", 7125).put("path", unsent.toString()).put("display_name", "benchy.gcode"), THREAD, SENT, LIVE));
        // The whole name decides the type: the card's 120-character cut never does.
        Path longAttachment = write(attachments.resolve(UUID.randomUUID().toString()), "G28\n");
        String longTxt = "b".repeat(114) + ".gcode.txt";
        submitted(longAttachment, longTxt);
        refused("FILE_TYPE_UNSUPPORTED", "114 characters + .gcode.txt is text, not G-code", () -> offline.prepare("upload",
                target("192.168.1.50", 7125).put("path", longAttachment.toString()).put("display_name", longTxt), THREAD, SENT, LIVE));
        String tooLong = "c".repeat(LanPrinter.DISPLAY_NAME_LIMIT - 5) + ".gcode";
        refused("INVALID_ARGUMENT", "a display_name over 255 characters", () -> offline.prepare("upload",
                target("192.168.1.50", 7125).put("path", longAttachment.toString()).put("display_name", tooLong), THREAD, SENT, LIVE));
        Path sent = write(attachments.resolve(UUID.randomUUID().toString()), GCODE);
        submitted(sent, "notes.txt");
        refused("ATTACHMENT_NAME_MISMATCH", "display_name cannot rename a submitted attachment", () -> offline.prepare("upload",
                target("192.168.1.50", 7125).put("path", sent.toString()).put("display_name", "notes.gcode"), THREAD, SENT, LIVE));
        refused("FILE_TYPE_UNSUPPORTED", "the submitted name gives the type", () -> offline.prepare("upload",
                target("192.168.1.50", 7125).put("path", sent.toString()).put("display_name", "notes.txt"), THREAD, SENT, LIVE));
        // Only names ComposerAttachments creates (a lowercase random UUID) are attachments, whatever display_name claims.
        for (String stored : List.of("notes", "screen-1.png", UUID.randomUUID().toString().toUpperCase(),
                "00000000-0000-0000-0000-000000000000", UUID.randomUUID() + ".gcode")) {
            Path planted = write(attachments.resolve(stored), GCODE);
            submitted(planted, "benchy.gcode");
            refused("PATH_NOT_ALLOWED", "a file in the attachments folder not named by a random UUID: " + stored, () -> offline.prepare("upload",
                    target("192.168.1.50", 7125).put("path", planted.toString()).put("display_name", "benchy.gcode"), THREAD, SENT, LIVE));
        }
        refused("INVALID_ARGUMENT", "unknown arguments are refused", () -> offline.prepare("print", target("192.168.1.50", 7125)
                .put("path", target.toString()).put("display_name", "").put("api_key", "k"), THREAD, SENT, LIVE));
        refused("INVALID_ARGUMENT", "missing arguments are refused", () -> offline.prepare("cancel", new JSONObject().put("host", "192.168.1.50"), THREAD, SENT, LIVE));
        refused("INVALID_TARGET", "the guard runs before any file is read", () -> offline.prepare("print", target("8.8.8.8", 80)
                .put("path", target.toString()).put("display_name", ""), THREAD, SENT, LIVE));
        check(staged() == 0, "nothing was staged by refused calls");
    }

    // ------------------------------------------------------------------ Moonraker

    private static void moonraker() throws Exception {
        Path model = write(work.resolve("benchy.gcode"), GCODE);
        byte[] original = Files.readAllBytes(model);
        try (PrinterSim sim = PrinterSim.start("moonraker", "--print-seconds", "600")) {
            LanPrinter p = simPrinter();
            JSONObject probe = p.probe(target("127.0.0.1", sim.port), THREAD, LIVE);
            check(probe.getString("protocol").equals("Moonraker") && probe.getString("klippyState").equals("ready"), "probe names Moonraker");
            JSONObject status = p.status(target("127.0.0.1", sim.port), THREAD, LIVE);
            check(status.getString("state").equals("standby"), "status reads standby");
            check(probe.getString("workspace").equals(work.toString()) && status.getString("workspace").equals(work.toString())
                    && p.status(target("127.0.0.1", sim.port), OTHER, LIVE).getString("workspace").equals(files.printerWorkspace(OTHER).toString()),
                    "probe and status name the calling conversation's own printer workspace");

            Path stl = write(work.resolve("cube.stl"), "solid cube\n facet normal 0 0 1\nendsolid cube\n");
            refused("PRINTER_NEEDS_GCODE", "Moonraker refuses an STL upload before staging", () -> p.prepare("upload", file(sim, stl, ""), THREAD, SENT, LIVE));
            Path binary = work.resolve("binary.gcode");
            Files.write(binary, new byte[]{'G', '2', '8', '\n', 0, 1, 2, 3});
            refused("FILE_NOT_GCODE", "binary data named .gcode", () -> p.prepare("upload", file(sim, binary, ""), THREAD, SENT, LIVE));
            Path tail = work.resolve("binary-tail.gcode");
            byte[] text = GCODE.repeat(2000).getBytes(StandardCharsets.US_ASCII);
            byte[] padded = java.util.Arrays.copyOf(text, text.length + 16);
            Files.write(tail, padded);
            refused("FILE_NOT_GCODE", "binary data after the first 64 KB of G-code", () -> p.prepare("upload", file(sim, tail, ""), THREAD, SENT, LIVE));
            for (byte control : new byte[]{0x01, 0x07, 0x1B}) {
                Path late = work.resolve("control-tail-" + control + ".gcode");
                byte[] withControl = java.util.Arrays.copyOf(text, text.length + 2);
                withControl[text.length] = control;
                withControl[text.length + 1] = '\n';
                Files.write(late, withControl);
                check(text.length > 64 * 1024, "the control byte comes after the first 64 KiB");
                refused("FILE_NOT_GCODE", "control byte 0x" + Integer.toHexString(control) + " after the first 64 KiB of G-code",
                        () -> p.prepare("upload", file(sim, late, ""), THREAD, SENT, LIVE));
            }
            Path prose = write(work.resolve("notes.gcode"), "These are not printer commands.\nJust text.\n");
            refused("FILE_NOT_GCODE", "text without G-code commands", () -> p.prepare("upload", file(sim, prose, ""), THREAD, SENT, LIVE));
            check(staged() == 0, "refused content leaves nothing staged");

            LanPrinter.Prepared print = p.prepare("print", file(sim, model, ""), THREAD, SENT, LIVE);
            check(staged() == 1 && print.staged.sha256.equals(sha256(original)), "print stages a hashed snapshot");
            check(print.remotePath().equals("gcodes/" + print.remoteName)
                    && print.remoteName.matches("taku-" + sha256(original).substring(0, 12) + "-[0-9a-f]{24}[.]gcode"), "a controlled remote name");
            JSONObject card = PhoneConfirmation.validate(PhoneConfirmation.Origin.STANDARD, LanPrinterTools.card(print));
            check(card.getJSONArray("fields").length() <= 8 && card.toString().contains(print.remotePath())
                    && card.toString().contains(print.staged.sha256), "the print card fits STANDARD and names the remote file and hash");
            Files.writeString(model, GCODE + "G1 X200 ; changed after confirmation\n");
            check(sim.state().getInt("starts") == 0 && sim.state().getInt("uploads") == 0, "preparing sends nothing to the printer");
            JSONObject started = print.run(LIVE, ALLOWED);
            print.release();
            JSONObject stored = sim.state().getJSONObject("files").getJSONObject(print.remoteName);
            check(started.getBoolean("started") && stored.getString("sha256").equals(sha256(original)),
                    "the printer received the snapshot, not the file changed afterwards");
            check(sim.state().getInt("starts") == 1 && sim.state().getString("state").equals("printing") && staged() == 0,
                    "one start; the snapshot is released");
            refused("STALE_TARGET", "a prepared action runs once", () -> print.run(LIVE, ALLOWED));

            refused("PRINTER_BUSY", "a busy printer refuses another print before staging", () -> p.prepare("print", file(sim, model, ""), THREAD, SENT, LIVE));
            check(staged() == 0, "a busy refusal stages nothing");

            // The permit is asked under the write lock and again before each write: a refusal sends nothing more.
            LanPrinter.Prepared stopCard = p.prepare("cancel", target("127.0.0.1", sim.port), THREAD, SENT, LIVE);
            refused("PERMISSION_DENIED", "a cancel whose permission is gone", () -> stopCard.run(LIVE,
                    () -> { throw new LanPrinter.Failure("PERMISSION_DENIED", "read-only"); }));
            check(sim.state().getInt("cancels") == 0 && sim.state().getString("state").equals("printing"), "a refused cancel sends nothing");

            // Cancel is bound to the job on the card: a different job by then is never cancelled.
            LanPrinter.Prepared cancel = p.prepare("cancel", target("127.0.0.1", sim.port), THREAD, SENT, LIVE);
            JSONObject cancelCard = PhoneConfirmation.validate(PhoneConfirmation.Origin.STANDARD, LanPrinterTools.card(cancel));
            check(cancelCard.toString().contains("Job 000001") && cancelCard.getString("confirmLabel").equals("Stop print"), "the cancel card names the job");
            sim.control(new JSONObject().put("action", "finish"));
            sim.control(new JSONObject().put("action", "start").put("file", print.remoteName));
            refused("STALE_TARGET", "a new job of the same file is not the one confirmed", () -> cancel.run(LIVE, ALLOWED));
            check(sim.state().getInt("cancels") == 0, "no cancel reached the printer");
            LanPrinter.Prepared current = p.prepare("cancel", target("127.0.0.1", sim.port), THREAD, SENT, LIVE);
            check(current.run(LIVE, ALLOWED).getBoolean("cancelRequested") && sim.state().getInt("cancels") == 1
                    && sim.state().getString("state").equals("cancelled"), "the confirmed job is cancelled once");
            refused("PRINTER_NOT_PRINTING", "nothing to cancel", () -> p.prepare("cancel", target("127.0.0.1", sim.port), THREAD, SENT, LIVE));

            // The state is checked again under the write lock: a print started at the printer meanwhile wins.
            LanPrinter.Prepared late = p.prepare("print", file(sim, model, ""), THREAD, SENT, LIVE);
            sim.control(new JSONObject().put("action", "start").put("file", "external.gcode"));
            refused("PRINTER_BUSY", "a printer that became busy after the card is not started", () -> late.run(LIVE, ALLOWED));
            late.release();
            check(sim.state().getInt("starts") == 1, "the late print sent no start");
            sim.control(new JSONObject().put("action", "finish"));

            int uploads = sim.state().getInt("uploads");
            LanPrinter.Prepared locked = p.prepare("print", file(sim, model, ""), THREAD, SENT, LIVE);
            refused("PERMISSION_DENIED", "a print whose permission is gone once the lock is held", () -> locked.run(LIVE,
                    () -> { throw new LanPrinter.Failure("PERMISSION_DENIED", "read-only"); }));
            locked.release();
            check(sim.state().getInt("uploads") == uploads && sim.state().getInt("starts") == 1, "nothing was uploaded or started");
            java.util.concurrent.atomic.AtomicInteger asked = new java.util.concurrent.atomic.AtomicInteger();
            LanPrinter.Prepared uploadedOnly = p.prepare("print", file(sim, model, ""), THREAD, SENT, LIVE);
            refused("PERMISSION_DENIED", "a print whose permission is lost between upload and start", () -> uploadedOnly.run(LIVE, () -> {
                if (asked.incrementAndGet() > 2) throw new LanPrinter.Failure("PERMISSION_DENIED", "read-only");
            }));
            uploadedOnly.release();
            check(asked.get() == 3 && sim.state().getInt("uploads") == uploads + 1 && sim.state().getInt("starts") == 1,
                    "asked after the lock, before the upload and before the read-back; the start was never sent");

            sim.control(new JSONObject().put("action", "klippy").put("state", "shutdown"));
            refused("PRINTER_STATE_UNKNOWN", "Klipper not ready", () -> p.prepare("print", file(sim, model, ""), THREAD, SENT, LIVE));
            check(p.status(target("127.0.0.1", sim.port), THREAD, LIVE).getString("state").equals("error"), "status reports a shut-down Klipper as error");
            sim.control(new JSONObject().put("action", "klippy").put("state", "ready"));

            // Writes to one printer run one at a time: of two prints confirmed together, one starts.
            LanPrinter.Prepared first = p.prepare("print", file(sim, model, ""), THREAD, SENT, LIVE);
            LanPrinter.Prepared second = p.prepare("print", file(sim, model, ""), THREAD, SENT, LIVE);
            CountDownLatch go = new CountDownLatch(1);
            List<String> outcomes = java.util.Collections.synchronizedList(new ArrayList<>());
            List<Thread> runners = new ArrayList<>();
            for (LanPrinter.Prepared prepared : List.of(first, second)) {
                Thread runner = new Thread(() -> {
                    try {
                        go.await();
                        prepared.run(LIVE, ALLOWED);
                        outcomes.add("started");
                    } catch (LanPrinter.Failure failure) {
                        outcomes.add(failure.code);
                    } catch (Exception unexpected) {
                        outcomes.add(unexpected.toString());
                    } finally {
                        prepared.release();
                    }
                });
                runner.start();
                runners.add(runner);
            }
            go.countDown();
            for (Thread runner : runners) runner.join(20_000);
            check(outcomes.contains("started") && outcomes.contains("PRINTER_BUSY") && sim.state().getInt("starts") == 2,
                    "concurrent prints to one printer run in turn: " + outcomes);
            check(staged() == 0, "both snapshots are released");
        }

        try (PrinterSim corrupt = PrinterSim.start("moonraker", "--corrupt-upload")) {
            LanPrinter p = simPrinter();
            LanPrinter.Prepared print = p.prepare("print", file(corrupt, model, ""), THREAD, SENT, LIVE);
            refused("PRINTER_CHECKSUM_MISMATCH", "Moonraker's 422 checksum mismatch stops the print", () -> print.run(LIVE, ALLOWED));
            print.release();
            check(corrupt.state().getInt("starts") == 0 && corrupt.state().getJSONObject("files").length() == 0, "nothing printed or kept");
        }

        try (PrinterSim slow = PrinterSim.start("moonraker", "--start-delay", "3")) {
            LanPrinter p = printer(true, Set.of(), 1000);
            LanPrinter.Prepared print = p.prepare("print", file(slow, model, ""), THREAD, SENT, LIVE);
            LanPrinter.Failure unknown = refused("PRINT_OUTCOME_UNKNOWN", "a start without an answer", () -> print.run(LIVE, ALLOWED));
            print.release();
            check(unknown.getMessage().contains("printing") && unknown.getMessage().contains("did not retry"), "the one status read is reported");
            Thread.sleep(3500);
            check(slow.state().getInt("starts") == 1, "the start was sent exactly once");
        }

        try (PrinterSim dropping = PrinterSim.start("moonraker")) {
            LanPrinter p = simPrinter();
            LanPrinter.Prepared print = p.prepare("print", file(dropping, model, ""), THREAD, SENT, LIVE);
            dropping.control(new JSONObject().put("action", "drop_write_reply"));
            LanPrinter.Failure unknown = refused("PRINT_OUTCOME_UNKNOWN", "a start whose connection closed without an answer may have happened",
                    () -> print.run(LIVE, ALLOWED));
            print.release();
            check(unknown.getMessage().contains("now reports printing") && unknown.getMessage().contains("did not retry"),
                    "the dropped start reports the printer's current state: " + unknown.getMessage());
            check(dropping.state().getInt("starts") == 1, "the dropped start reached the printer once");
        }

        try (PrinterSim locked = PrinterSim.start("moonraker", "--api-key", "sk-printer-secret-123")) {
            LanPrinter.Failure auth = refused("PRINTER_AUTH_REQUIRED", "Moonraker 401", () -> simPrinter().probe(target("127.0.0.1", locked.port), THREAD, LIVE));
            check(!auth.getMessage().contains("sk-printer-secret") && auth.getMessage().contains("never paste a key"), "the refusal names no key");
        }

        try (PrinterSim redirect = PrinterSim.start("moonraker", "--redirect-once")) {
            LanPrinter p = simPrinter();
            refused("PRINTER_REDIRECT_REFUSED", "a 302 is never followed", () -> p.probe(target("127.0.0.1", redirect.port), THREAD, LIVE));
            check(p.probe(target("127.0.0.1", redirect.port), THREAD, LIVE).getString("protocol").equals("Moonraker"), "later requests are answered");
        }

        int closed;
        try (ServerSocket socket = new ServerSocket(0)) { closed = socket.getLocalPort(); }
        refused("PRINTER_UNREACHABLE", "a closed port", () -> simPrinter().probe(target("127.0.0.1", closed), THREAD, LIVE));
        refused("CANCELLED", "a stopped turn contacts nothing", () -> simPrinter().probe(target("127.0.0.1", closed), THREAD, () -> true));
    }

    // ------------------------------------------------------------------ OctoPrint

    private static void octoprint() throws Exception {
        Path model = write(work.resolve("octo.gco"), GCODE + "G1 X20\n");
        String cubeText = "solid cube\n facet normal 0 0 1\n  outer loop\n  endloop\n endfacet\nendsolid cube\n";
        Path cube = write(work.resolve("cube.stl"), cubeText);
        Path cubeInTmp = write(tmp.resolve("cube.stl"), cubeText);
        Path cubeInShared = write(shared.resolve("cube.stl"), cubeText);
        byte[] binary = new byte[84 + 50];
        binary[80] = 1;
        Path binaryStl = Files.write(work.resolve("binary.stl"), binary);
        Path attachment = write(attachments.resolve(UUID.randomUUID().toString()), GCODE);
        submitted(attachment, "Benchy.GCODE");
        try (PrinterSim sim = PrinterSim.start("octoprint")) {
            LanPrinter p = simPrinter();
            check(p.probe(target("127.0.0.1", sim.port), THREAD, LIVE).getString("protocol").equals("OctoPrint"), "probe names OctoPrint");
            LanPrinter.Prepared upload = p.prepare("upload", file(sim, model, ""), THREAD, SENT, LIVE);
            JSONObject uploaded = upload.run(LIVE, ALLOWED);
            upload.release();
            check(uploaded.getBoolean("verified") && uploaded.getString("remotePath").matches("local/taku-[0-9a-f]{12}-[0-9a-f]{24}[.]gcode"),
                    "an OctoPrint upload is checked against the remote size and SHA-1");
            check(sim.state().getInt("starts") == 0, "upload never prints");
            for (Path stl : List.of(cube, binaryStl)) {
                LanPrinter.Prepared stlUpload = p.prepare("upload", file(sim, stl, ""), THREAD, SENT, LIVE);
                JSONObject stored = stlUpload.run(LIVE, ALLOWED);
                stlUpload.release();
                check(stored.getString("remotePath").endsWith(".stl") && stored.getBoolean("verified"), "OctoPrint keeps an STL as .stl: " + stl.getFileName());
            }
            // The same STL in the shared tmp/ or work/ is no file of this conversation: refused before any request or staging.
            int requests = count(sim, "http_requests");
            for (Path elsewhere : List.of(cubeInTmp, cubeInShared))
                refused("PATH_NOT_ALLOWED", "an STL outside this conversation's workspace: " + elsewhere,
                        () -> p.prepare("upload", file(sim, elsewhere, ""), THREAD, SENT, LIVE));
            check(count(sim, "http_requests") == requests && staged() == 0, "a refused path contacts no printer and stages nothing");
            refused("PRINTER_NEEDS_GCODE", "OctoPrint never prints an STL", () -> p.prepare("print", file(sim, cube, ""), THREAD, SENT, LIVE));
            Path fakeStl = write(work.resolve("fake.stl"), "not a mesh");
            refused("FILE_NOT_STL", "text that is no STL", () -> p.prepare("upload", file(sim, fakeStl, ""), THREAD, SENT, LIVE));

            Path longGcode = write(attachments.resolve(UUID.randomUUID().toString()), GCODE);
            String longName = "a".repeat(115) + ".gcode";
            submitted(longGcode, longName);
            LanPrinter.Prepared longUpload = p.prepare("upload", file(sim, longGcode, longName), THREAD, SENT, LIVE);
            String shown = LanPrinterTools.card(longUpload).getJSONArray("fields").getJSONObject(1).getString("value");
            check(longUpload.staged.name.equals(longName) && shown.equals(longName.substring(0, 120)),
                    "115 characters + .gcode is G-code; only the card cuts the name to 120 characters");
            longUpload.release();

            LanPrinter.Prepared fromChat = p.prepare("print", file(sim, attachment, "Benchy.GCODE"), THREAD, SENT, LIVE);
            check(fromChat.staged.name.equals("Benchy.GCODE") && LanPrinterTools.card(fromChat).toString().contains("Benchy.GCODE"),
                    "an attachment's display name gives its type and is shown on the card");
            JSONObject started = fromChat.run(LIVE, ALLOWED);
            fromChat.release();
            check(started.getBoolean("started") && sim.state().getInt("starts") == 1, "OctoPrint selects and prints the verified file");
            refused("PRINTER_BUSY", "a printing OctoPrint refuses a print", () -> p.prepare("print", file(sim, model, ""), THREAD, SENT, LIVE));

            // In its first 5 s a print could be a restart of the same file the card's clock would still match.
            refused("STALE_TARGET", "a print in its first 5 seconds gets no stop card", () -> p.prepare("cancel", target("127.0.0.1", sim.port), THREAD, SENT, LIVE));
            JSONObject running = new JSONObject().put("action", "start").put("file", fromChat.remoteName).put("printed", 60);
            sim.control(new JSONObject().put("action", "finish"));
            sim.control(running);
            LanPrinter.Prepared cancel = p.prepare("cancel", target("127.0.0.1", sim.port), THREAD, SENT, LIVE);
            check(PhoneConfirmation.validate(PhoneConfirmation.Origin.STANDARD, LanPrinterTools.card(cancel)).toString().contains("Uploaded"),
                    "the OctoPrint cancel card names the upload and print time");
            sim.control(new JSONObject().put("action", "finish"));
            sim.control(new JSONObject().put("action", "start").put("file", fromChat.remoteName));
            refused("STALE_TARGET", "a restarted print of the same file is a different job", () -> cancel.run(LIVE, ALLOWED));
            sim.control(new JSONObject().put("action", "finish"));
            sim.control(running);
            LanPrinter.Prepared other = p.prepare("cancel", target("127.0.0.1", sim.port), THREAD, SENT, LIVE);
            sim.control(new JSONObject().put("action", "finish"));
            sim.control(new JSONObject().put("action", "start").put("file", "external.gcode").put("printed", 60));
            refused("STALE_TARGET", "a different file is a different job", () -> other.run(LIVE, ALLOWED));
            check(sim.state().getInt("cancels") == 0, "no stale cancel reached OctoPrint");
            // A print OctoPrint reports without origin or path cannot be named, on the card or at confirmation.
            sim.control(new JSONObject().put("action", "job_origin").put("hidden", true));
            refused("STALE_TARGET", "a print without origin and path gets no stop card", () -> p.prepare("cancel", target("127.0.0.1", sim.port), THREAD, SENT, LIVE));
            sim.control(new JSONObject().put("action", "job_origin").put("hidden", false));
            LanPrinter.Prepared unnamed = p.prepare("cancel", target("127.0.0.1", sim.port), THREAD, SENT, LIVE);
            sim.control(new JSONObject().put("action", "job_origin").put("hidden", true));
            refused("STALE_TARGET", "origin and path missing at confirmation", () -> unnamed.run(LIVE, ALLOWED));
            sim.control(new JSONObject().put("action", "job_origin").put("hidden", false));
            check(sim.state().getInt("cancels") == 0, "no unnamed print was cancelled");

            // Confirmed seconds after the card: the print time moved with the clock, so it is the same print.
            LanPrinter.Prepared current = p.prepare("cancel", target("127.0.0.1", sim.port), THREAD, SENT, LIVE);
            Thread.sleep(2500);
            check(current.run(LIVE, ALLOWED).getBoolean("cancelRequested") && sim.state().getInt("cancels") == 1,
                    "a stop card confirmed later still cancels the print it showed");
            waitFor(sim, "standby");

            // The printer reports 6 s printed at second 0, restarts the same file at second 2 while that
            // answer is still travelling, and the answer arrives at second 5. Counting from the answer, a
            // confirmation at second 9 would expect 6 + 4 = 10 s and take the restart's 7 s for the card's print.
            sim.control(new JSONObject().put("action", "start").put("file", fromChat.remoteName).put("printed", 6));
            sim.control(new JSONObject().put("action", "slow_job_reply").put("seconds", 5));
            long second0 = System.nanoTime();
            Thread restart = new Thread(() -> {
                try {
                    Thread.sleep(2000);
                    sim.control(new JSONObject().put("action", "finish"));
                    sim.control(new JSONObject().put("action", "start").put("file", fromChat.remoteName));
                } catch (Exception failed) {
                    throw new AssertionError(failed);
                }
            });
            restart.start();
            LanPrinter patient = printer(true, Set.of(), 15000);
            refused("STALE_TARGET", "6 s printed is not past 5 s plus a 5 s answer, so the restart during the answer is never cancelled", () -> {
                LanPrinter.Prepared slowCard = patient.prepare("cancel", target("127.0.0.1", sim.port), THREAD, SENT, LIVE);
                Thread.sleep(Math.max(0, 9000 - (System.nanoTime() - second0) / 1_000_000));
                slowCard.run(LIVE, ALLOWED);
            });
            restart.join();
            check(sim.state().getInt("cancels") == 1, "the restarted print kept running");

            // The phone slept 10 minutes after the card; a restart 62 s before the confirmation looks like
            // the card's 60 s print plus the 2 s a clock that stops in deep sleep would have counted.
            AtomicLong slept = new AtomicLong();
            LanPrinter sleeper = new LanPrinter(files, staging, LanPrinter.SESSION_STAGING_BUDGET, LanPrinter.TOTAL_STAGING_BUDGET, true, Set::of, 2000, 5000,
                    LanPrinter.READBACK_LIMIT_MS, () -> System.nanoTime() / 1_000_000 + slept.get());
            sim.control(new JSONObject().put("action", "finish"));
            sim.control(running);
            LanPrinter.Prepared beforeSleep = sleeper.prepare("cancel", target("127.0.0.1", sim.port), THREAD, SENT, LIVE);
            slept.addAndGet(600_000);
            sim.control(new JSONObject().put("action", "finish"));
            sim.control(new JSONObject().put("action", "start").put("file", fromChat.remoteName).put("printed", 62));
            refused("STALE_TARGET", "the wait counts the phone's deep sleep", () -> beforeSleep.run(LIVE, ALLOWED));
            check(sim.state().getInt("cancels") == 1, "the print restarted during the sleep kept running");

            // A cancel the printer applied before the connection closed without an answer.
            sim.control(running);
            LanPrinter.Prepared dropped = p.prepare("cancel", target("127.0.0.1", sim.port), THREAD, SENT, LIVE);
            sim.control(new JSONObject().put("action", "drop_write_reply"));
            LanPrinter.Failure unknown = refused("PRINT_OUTCOME_UNKNOWN", "a cancel whose connection closed without an answer may have happened",
                    () -> dropped.run(LIVE, ALLOWED));
            check(unknown.getMessage().contains("now reports standby") && unknown.getMessage().contains("did not retry"),
                    "the dropped cancel reports the printer's current state: " + unknown.getMessage());
            check(sim.state().getInt("cancels") == 2, "the dropped cancel reached the printer once");

            sim.control(new JSONObject().put("action", "connected").put("value", false));
            check(p.status(target("127.0.0.1", sim.port), THREAD, LIVE).getString("state").equals("offline"), "a disconnected OctoPrint is offline");
            refused("PRINTER_STATE_UNKNOWN", "an offline printer cannot print", () -> p.prepare("print", file(sim, model, ""), THREAD, SENT, LIVE));
        }

        try (PrinterSim noSlicer = PrinterSim.start("octoprint", "--no-slicer")) {
            LanPrinter.Prepared stl = simPrinter().prepare("upload", file(noSlicer, cube, ""), THREAD, SENT, LIVE);
            refused("PRINTER_SLICER_UNAVAILABLE", "OctoPrint 415 for an STL", () -> stl.run(LIVE, ALLOWED));
            stl.release();
        }

        try (PrinterSim corrupt = PrinterSim.start("octoprint", "--corrupt-upload")) {
            LanPrinter p = simPrinter();
            LanPrinter.Prepared print = p.prepare("print", file(corrupt, model, ""), THREAD, SENT, LIVE);
            refused("PRINTER_CHECKSUM_MISMATCH", "a remote SHA-1 that differs stops the print", () -> print.run(LIVE, ALLOWED));
            print.release();
            LanPrinter.Prepared upload = p.prepare("upload", file(corrupt, model, ""), THREAD, SENT, LIVE);
            refused("PRINTER_CHECKSUM_MISMATCH", "and fails the upload", () -> upload.run(LIVE, ALLOWED));
            upload.release();
            check(corrupt.state().getInt("starts") == 0, "the unverified file was never selected for printing");
        }

        try (PrinterSim locked = PrinterSim.start("octoprint", "--api-key", "octo-secret-key")) {
            LanPrinter.Failure auth = refused("PRINTER_AUTH_REQUIRED", "OctoPrint 403", () -> simPrinter().status(target("127.0.0.1", locked.port), THREAD, LIVE));
            check(!auth.getMessage().contains("octo-secret"), "the refusal names no key");
        }
        check(staged() == 0, "every OctoPrint snapshot was released");
    }

    // ------------------------------------------------------------------ OctoPrint job identity

    private static void octoprintIdentity() {
        LanPrinter.Protocol octo = LanPrinter.Protocol.OCTOPRINT;
        check(LanPrinter.sameJob(octo, octoprint("printing", "local", "benchy.gcode", 10), octoprint("printing", "local", "benchy.gcode", 40), 30, 30),
                "p0=10, 30 s later p1=40: the same print");
        check(LanPrinter.sameJob(octo, octoprint("printing", "local", "benchy.gcode", 10), octoprint("printing", "local", "benchy.gcode", 36), 30, 30),
                "within the tolerance below the clock");
        check(!LanPrinter.sameJob(octo, octoprint("printing", "local", "benchy.gcode", 10), octoprint("printing", "local", "benchy.gcode", 20), 30, 30),
                "p0=10, 30 s later p1=20: the same file restarted midway is another print");
        check(!LanPrinter.sameJob(octo, octoprint("printing", "local", "benchy.gcode", 1), octoprint("printing", "local", "benchy.gcode", 27), 30, 30),
                "p0=1, 30 s later p1=27: a restart 3 s after the card is within the tolerance, so a card from the first 5 s never cancels");
        check(!LanPrinter.sameJob(octo, octoprint("printing", "local", "benchy.gcode", 5), octoprint("printing", "local", "benchy.gcode", 35), 30, 30),
                "p0=5 is still inside the restart window");
        check(!LanPrinter.sameJob(octo, octoprint("printing", "local", "benchy.gcode", 10), octoprint("printing", "local", "benchy.gcode", 34), 30, 30),
                "just outside the tolerance below the clock");
        check(!LanPrinter.sameJob(octo, octoprint("printing", "local", "benchy.gcode", 10), octoprint("printing", "local", "benchy.gcode", 46), 30, 30),
                "outside the tolerance above the clock");
        check(!LanPrinter.sameJob(octo, octoprint("printing", "local", "benchy.gcode", 10), octoprint("printing", "local", "benchy.gcode", 9), 1, 1),
                "a print time that went back");
        check(!LanPrinter.sameJob(octo, octoprint("printing", "local", "benchy.gcode", 10), octoprint("paused", "local", "benchy.gcode", 10), 30, 30)
                && !LanPrinter.sameJob(octo, octoprint("paused", "local", "benchy.gcode", 10), octoprint("printing", "local", "benchy.gcode", 40), 30, 30),
                "a pause on either side cannot be told from a restart");
        for (String[] missing : new String[][]{{"", "benchy.gcode"}, {"local", ""}, {"", ""}}) {
            check(!LanPrinter.sameJob(octo, octoprint("printing", "local", "benchy.gcode", 10), octoprint("printing", missing[0], missing[1], 40), 30, 30)
                    && !LanPrinter.sameJob(octo, octoprint("printing", missing[0], missing[1], 10), octoprint("printing", missing[0], missing[1], 40), 30, 30),
                    "missing origin or path: " + String.join("|", missing));
        }
        String longPath = "models/" + "a".repeat(300) + ".gcode";
        check(!LanPrinter.sameJob(octo, octoprint("printing", "local", longPath + "x", 10), octoprint("printing", "local", longPath + "y", 40), 30, 30),
                "paths that differ only past the displayed 200 characters are different prints");
        check(!LanPrinter.sameJob(octo, octoprint("printing", "local", "benchy.gcode", 10), octoprint("printing", "sdcard", "benchy.gcode", 40), 30, 30),
                "another origin is another print");
        // Astra's timing: the card's read was sent at second 0 and answered at 5, the confirmation's read at 9.
        check(!LanPrinter.sameJob(octo, octoprint("printing", "local", "benchy.gcode", 6), octoprint("printing", "local", "benchy.gcode", 7), 4, 9),
                "p0=6 read over seconds 0-5, p1=7 at second 9: a restart at second 2 is never the card's print");
        check(LanPrinter.sameJob(octo, octoprint("printing", "local", "benchy.gcode", 12), octoprint("printing", "local", "benchy.gcode", 21), 4, 9),
                "p0=12 read over seconds 0-5, p1=21 at second 9: the same print");
        check(!LanPrinter.sameJob(octo, octoprint("printing", "local", "benchy.gcode", 12), octoprint("printing", "local", "benchy.gcode", 14), 4, 9),
                "p1=14 is not past the 9 s window plus the tolerance");
    }

    // ------------------------------------------------------------------ both protocols: names, read-back, write answers

    private static JSONObject control(String action) throws Exception {
        return new JSONObject().put("action", action);
    }

    /** Every prepared upload or print gets its own name; the card, the upload, the start and the receipt use only it. */
    private static void remoteNames(String mode) throws Exception {
        Path model = write(work.resolve("names-" + mode + ".gcode"), GCODE);
        try (PrinterSim sim = PrinterSim.start(mode)) {
            LanPrinter p = simPrinter();
            for (String action : List.of("upload", "print")) {
                LanPrinter.Prepared first = p.prepare(action, file(sim, model, ""), THREAD, SENT, LIVE);
                LanPrinter.Prepared second = p.prepare(action, file(sim, model, ""), THREAD, SENT, LIVE);
                String prefix = "taku-" + first.staged.sha256.substring(0, 12) + "-";
                check(!first.remoteName.equals(second.remoteName) && first.remoteName.startsWith(prefix) && second.remoteName.startsWith(prefix),
                        mode + " " + action + ": the same file prepared twice gets two remote names");
                String shown = field(LanPrinterTools.card(first), "Saved on printer as");
                JSONObject receipt = first.run(LIVE, ALLOWED);
                first.release();
                second.release();
                JSONObject state = sim.state();
                check(shown.equals(first.remotePath()) && receipt.getString("remotePath").equals(first.remotePath())
                        && state.getJSONObject("files").has(first.remoteName) && !state.getJSONObject("files").has(second.remoteName),
                        mode + " " + action + ": the card, the upload and the receipt name one file");
                if (action.equals("print")) {
                    check(state.getJSONObject("job").getString("filename").equals(first.remoteName), mode + ": the start names that file");
                    sim.control(control("finish"));
                }
            }
        }
    }

    /**
     * A file replaced at the printer after its upload check is read back, found changed and never started:
     * content of the same length only by its streamed SHA-256, a longer one as soon as it outgrows the upload.
     */
    private static void replacedBeforeStart(String mode) throws Exception {
        Path model = write(work.resolve("replaced-" + mode + ".gcode"), GCODE);
        for (boolean grow : new boolean[]{false, true}) {
            String how = mode + (grow ? ", replaced by a longer file" : ", replaced by a file of the same length");
            try (PrinterSim sim = PrinterSim.start(mode)) {
                LanPrinter.Prepared print = simPrinter().prepare("print", file(sim, model, ""), THREAD, SENT, LIVE);
                sim.control(control("replace_on_next_state").put("grow", grow));
                LanPrinter.Failure changed = refused("PRINTER_FILE_CHANGED", how + " during the last idle check", () -> print.run(LIVE, ALLOWED));
                print.release();
                JSONObject state = sim.state();
                JSONObject stored = state.getJSONObject("files").getJSONObject(print.remoteName);
                check(grow ? stored.getLong("size") > print.staged.size && changed.getMessage().contains("larger file")
                                : stored.getLong("size") == print.staged.size && changed.getMessage().contains("different bytes"),
                        how + ": " + (grow ? "refused once it outgrew the upload" : "refused by its hash alone") + ": " + changed.getMessage());
                check(state.getInt("uploads") == 1 && state.getInt("start_requests") == 0 && state.getInt("starts") == 0
                        && !stored.getString("sha256").equals(print.staged.sha256),
                        how + ": the replaced file was uploaded and checked, then never started");
            }
        }
    }

    /**
     * A read-back stuck near its deadline, before the printer's headers or inside the file after a first
     * part, fails when the deadline passes, not when a 15 s read timeout would end it, and never starts.
     */
    private static void readBackDeadline(String mode) throws Exception {
        Path model = write(work.resolve("deadline-" + mode + ".gcode"), GCODE.repeat(20));
        long limit = 2000;
        // The read-back's exchange is the only one off the calling thread: its first clock read times the
        // read-back alone, without the upload and state reads before it.
        Thread caller = Thread.currentThread();
        AtomicLong readingSince = new AtomicLong();
        LanPrinter p = new LanPrinter(files, staging, LanPrinter.SESSION_STAGING_BUDGET, LanPrinter.TOTAL_STAGING_BUDGET, true, Set::of,
                2000, 15000, limit, () -> {
                    long now = LanPrinter.BOOT_CLOCK.getAsLong();
                    if (Thread.currentThread() != caller) readingSince.compareAndSet(0, now);
                    return now;
                });
        // The body stall comes 1.2 s in: a read timeout cut to the time left when the connection opened would end it only at 3.2 s.
        for (JSONObject stall : List.of(control("stall_next_download").put("phase", "headers").put("seconds", 10),
                control("stall_next_download").put("phase", "body").put("lead", 1.2).put("seconds", 10))) {
            String how = mode + ", stalled " + (stall.getString("phase").equals("headers") ? "before the headers" : "inside the file");
            try (PrinterSim sim = PrinterSim.start(mode)) {
                LanPrinter.Prepared print = p.prepare("print", file(sim, model, ""), THREAD, SENT, LIVE);
                sim.control(stall);
                readingSince.set(0);
                long began = LanPrinter.BOOT_CLOCK.getAsLong();
                refused("PRINTER_UPLOAD_UNVERIFIED", how, () -> print.run(LIVE, ALLOWED));
                long failed = LanPrinter.BOOT_CLOCK.getAsLong();
                print.release();
                check(readingSince.get() > 0 && failed - began >= limit && failed - readingSince.get() < limit + 1000,
                        how + ": the print failed at the read-back's deadline, " + (failed - readingSince.get()) + " ms into it");
                check(count(sim, "uploads") == 1 && count(sim, "start_requests") == 0 && count(sim, "starts") == 0, how + ": no start was sent");
            }
        }
        check(staged() == 0, "every read-back snapshot was released");
    }

    /**
     * A read-back whose last read came in time but that ended past its deadline, here because the device
     * slept while the connection closed, proves nothing about the card: the print is never started.
     */
    private static void readBackEndsLate(String mode) throws Exception {
        Path model = write(work.resolve("late-" + mode + ".gcode"), GCODE.repeat(20));
        long limit = 60_000;
        // Every read of the file happens off the calling thread, so the calling thread's first clock read
        // after one of them is the check once the exchange closed: the clock jumps past the deadline there.
        Thread caller = Thread.currentThread();
        AtomicBoolean read = new AtomicBoolean();
        AtomicLong slept = new AtomicLong();
        LanPrinter p = new LanPrinter(files, staging, LanPrinter.SESSION_STAGING_BUDGET, LanPrinter.TOTAL_STAGING_BUDGET, true, Set::of,
                2000, 5000, limit, () -> {
                    if (Thread.currentThread() != caller) read.set(true);
                    else if (read.get()) slept.compareAndSet(0, limit);
                    return LanPrinter.BOOT_CLOCK.getAsLong() + slept.get();
                });
        try (PrinterSim sim = PrinterSim.start(mode)) {
            LanPrinter.Prepared print = p.prepare("print", file(sim, model, ""), THREAD, SENT, LIVE);
            LanPrinter.Failure late = refused("PRINTER_UPLOAD_UNVERIFIED", mode + ": the read-back ended past its deadline",
                    () -> print.run(LIVE, ALLOWED));
            print.release();
            check(read.get() && slept.get() == limit && late.getMessage().contains("took longer than"),
                    mode + ": the whole file was read before the clock passed the deadline: " + late.getMessage());
            check(count(sim, "uploads") == 1 && count(sim, "start_requests") == 0 && count(sim, "starts") == 0,
                    mode + ": a read-back that ended late started nothing");
        }
        check(staged() == 0, "the late read-back's snapshot was released");
    }

    /**
     * Only RFC 8259 objects are printer answers: everything org.json's lenient tokener would also take is
     * refused, and so is nesting past 64 levels counting the object itself.
     */
    private static void strictJson() {
        for (String valid : List.of("{}", " \t\r\n{ }\n", "{\"result\":\"ok\"}", "{\"a\":[1,-0,0.5,-12.5e+3,1E-2,true,false,null,{},[]]}",
                "{\"s\":\"\\\" \\\\ \\/ \\b \\f \\n \\r \\t \\u00e9 \\uD83D\\uDE00 é\"}", "{\"\":{\"\":[[]]}}",
                "{\"deep\":" + "[".repeat(63) + "]".repeat(63) + "}"))
            check(LanPrinter.StrictJson.object(valid), "an RFC 8259 object is accepted: " + valid);
        for (String invalid : List.of("", "  ", "[]", "\"ok\"", "1", "null", "{\"result\":bad}", "{result:ok}", "{'result':'ok'}",
                "{\"result\":'ok'}", "{\"a\":1,}", "{\"a\":[1,]}", "{\"a\":1}x", "{\"a\":1}{}", "{\"a\":1} // done", "/* c */{}",
                "{\"a\":1 /* c */}", "{\"a\":01}", "{\"a\":+1}", "{\"a\":.5}", "{\"a\":1.}", "{\"a\":1e}", "{\"a\":0x1F}",
                "{\"a\":NaN}", "{\"a\":Infinity}", "{\"a\":-}", "{\"a\":True}", "{\"a\":nul}", "{\"a\":\"\\x41\"}",
                "{\"a\":\"\\u00g0\"}", "{\"a\":\"\\u00\"}", "{\"a\":\"tab\there\"}", "{\"a\":\"open}", "{\"a\" 1}",
                "{\"a\":1;\"b\":2}", "{\"a\":1,,\"b\":2}", "{,}", "\u00a0{}", "{}\u2003", "{\"a\":\"\\",
                "{\"deep\":" + "[".repeat(64) + "]".repeat(64) + "}", "{\"a\":" + "[".repeat(100_000)))
            check(!LanPrinter.StrictJson.object(invalid), "not an RFC 8259 object: " + (invalid.length() > 80 ? invalid.substring(0, 80) + "..." : invalid));
        check(LanPrinter.StrictJson.blank("") && LanPrinter.StrictJson.blank(" \t\r\n") && !LanPrinter.StrictJson.blank("\u00a0"),
                "only JSON's own whitespace is an empty answer");
    }

    /** Permission lost or the turn stopped while the stored copy is read back: the start is never sent. */
    private static void stoppedDuringReadBack(String mode) throws Exception {
        Path model = write(work.resolve("readback-" + mode + ".gcode"), GCODE.repeat(5000));
        try (PrinterSim sim = PrinterSim.start(mode)) {
            LanPrinter p = simPrinter();
            AtomicInteger asked = new AtomicInteger();
            LanPrinter.Prepared revoked = p.prepare("print", file(sim, model, ""), THREAD, SENT, LIVE);
            refused("PERMISSION_DENIED", mode + ": permission lost during the read-back", () -> revoked.run(LIVE, () -> {
                if (asked.incrementAndGet() == 4) throw new LanPrinter.Failure("PERMISSION_DENIED", "read-only");
            }));
            revoked.release();
            check(asked.get() == 4 && count(sim, "upload_requests") == 1 && count(sim, "start_requests") == 0,
                    mode + ": asked again after the read-back, before the start");

            // Armed at the check right before the read-back; the fourth poll after it falls inside the read-back loop.
            AtomicBoolean armed = new AtomicBoolean();
            AtomicInteger polls = new AtomicInteger(), permits = new AtomicInteger();
            LanPrinter.Prepared stopped = p.prepare("print", file(sim, model, ""), THREAD, SENT, LIVE);
            refused("CANCELLED", mode + ": the turn stopped during the read-back", () -> stopped.run(
                    () -> armed.get() && polls.incrementAndGet() > 3,
                    () -> { if (permits.incrementAndGet() == 3) armed.set(true); }));
            stopped.release();
            check(polls.get() == 4 && count(sim, "upload_requests") == 2 && count(sim, "start_requests") == 0,
                    mode + ": the read-back stopped part-way and no start was sent");
        }
    }

    /**
     * Start and cancel answers that cannot tell whether the printer acted are PRINT_OUTCOME_UNKNOWN, sent
     * once and never retried; explicit refusals keep their codes; normal answers still succeed.
     */
    private static void writeAnswers(String mode) throws Exception {
        Path model = write(work.resolve("answers-" + mode + ".gcode"), GCODE);
        String stopped = mode.equals("moonraker") ? "cancelled" : "standby";
        JSONObject running = new JSONObject().put("action", "start").put("file", "external.gcode").put("printed", 60);
        for (String reply : List.of("corrupt_write_reply", "bare_value_write_reply", "bare_key_write_reply", "invalid_utf8_write_reply",
                "oversize_write_reply", "http_5xx_write_reply")) {
            try (PrinterSim sim = PrinterSim.start(mode)) {
                LanPrinter p = simPrinter();
                LanPrinter.Prepared print = p.prepare("print", file(sim, model, ""), THREAD, SENT, LIVE);
                sim.control(control(reply));
                LanPrinter.Failure start = refused("PRINT_OUTCOME_UNKNOWN", mode + " start, " + reply, () -> print.run(LIVE, ALLOWED));
                print.release();
                check(count(sim, "start_requests") == 1 && count(sim, "starts") == 1 && start.getMessage().contains("could not be confirmed")
                        && start.getMessage().contains("now reports printing") && start.getMessage().contains("did not retry"),
                        mode + " start, " + reply + ": sent once, reported with the printer's state: " + start.getMessage());
                sim.control(control("finish"));
                sim.control(running);
                LanPrinter.Prepared cancel = p.prepare("cancel", target("127.0.0.1", sim.port), THREAD, SENT, LIVE);
                sim.control(control(reply));
                LanPrinter.Failure stop = refused("PRINT_OUTCOME_UNKNOWN", mode + " cancel, " + reply, () -> cancel.run(LIVE, ALLOWED));
                check(count(sim, "cancel_requests") == 1 && count(sim, "cancels") == 1 && stop.getMessage().contains("now reports " + stopped)
                        && stop.getMessage().contains("did not retry"),
                        mode + " cancel, " + reply + ": sent once, reported with the printer's state: " + stop.getMessage());
            }
        }
        try (PrinterSim sim = PrinterSim.start(mode)) {
            LanPrinter p = simPrinter();
            for (int status : new int[]{409, 400}) {
                LanPrinter.Prepared print = p.prepare("print", file(sim, model, ""), THREAD, SENT, LIVE);
                int before = count(sim, "start_requests");
                sim.control(control("refuse_next_write").put("status", status));
                refused(status == 409 ? "PRINTER_BUSY" : "PRINTER_PROTOCOL_ERROR", mode + " start refused with " + status + " and a text body",
                        () -> print.run(LIVE, ALLOWED));
                print.release();
                check(count(sim, "start_requests") == before + 1 && count(sim, "starts") == 0, mode + ": a refused start is a refusal, not an unknown outcome");
            }
            sim.control(running);
            for (int status : new int[]{409, 400}) {
                LanPrinter.Prepared cancel = p.prepare("cancel", target("127.0.0.1", sim.port), THREAD, SENT, LIVE);
                int before = count(sim, "cancel_requests");
                sim.control(control("refuse_next_write").put("status", status));
                refused(status == 409 ? "STALE_TARGET" : "PRINTER_PROTOCOL_ERROR", mode + " cancel refused with " + status + " and a text body",
                        () -> cancel.run(LIVE, ALLOWED));
                check(count(sim, "cancel_requests") == before + 1 && count(sim, "cancels") == 0, mode + ": a refused cancel is a refusal");
            }
            // Moonraker answers 200 with JSON, OctoPrint 204 with no body: both are done.
            LanPrinter.Prepared cancel = p.prepare("cancel", target("127.0.0.1", sim.port), THREAD, SENT, LIVE);
            check(cancel.run(LIVE, ALLOWED).getBoolean("cancelRequested") && count(sim, "cancels") == 1, mode + ": a normal cancel answer succeeds");
            LanPrinter.Prepared print = p.prepare("print", file(sim, model, ""), THREAD, SENT, LIVE);
            check(print.run(LIVE, ALLOWED).getBoolean("started") && count(sim, "starts") == 1, mode + ": a normal start answer succeeds");
            print.release();
        }
    }

    // ------------------------------------------------------------------ staging budget and cleanup

    private static void stagingLifecycle() throws Exception {
        check(LanPrinter.SESSION_STAGING_BUDGET == 128L << 20 && LanPrinter.TOTAL_STAGING_BUDGET == 256L << 20,
                "staging holds 128 MiB per conversation and 256 MiB in all");
        Path model = write(work.resolve("budget.gcode"), GCODE.repeat(40));
        long size = Files.size(model);
        Path theirs = write(Files.createDirectories(files.printerWorkspace(OTHER)).resolve("budget.gcode"), GCODE.repeat(40));
        String third = "thread-third";
        Path thirds = write(Files.createDirectories(files.printerWorkspace(third)).resolve("budget.gcode"), GCODE.repeat(40));
        try (PrinterSim sim = PrinterSim.start("moonraker")) {
            LanPrinter small = budgeted(staging, 2 * size, 3 * size);
            LanPrinter.StagingBudget budget = small.budget();
            LanPrinter.Prepared mine = small.prepare("upload", file(sim, model, ""), THREAD, SENT, LIVE);
            LanPrinter.Prepared alsoMine = small.prepare("upload", file(sim, model, ""), THREAD, SENT, LIVE);
            refused("STORAGE_FULL", "one conversation's staged files fill its own budget",
                    () -> small.prepare("upload", file(sim, model, ""), THREAD, SENT, LIVE));
            LanPrinter.Prepared other = small.prepare("upload", file(sim, theirs, ""), OTHER, SENT, LIVE);
            check(budget.used(THREAD) == 2 * size && budget.used(OTHER) == size && budget.used() == 3 * size && staged() == 3,
                    "another conversation still stages within the total");
            refused("STORAGE_FULL", "the total budget holds across conversations",
                    () -> small.prepare("upload", file(sim, thirds, ""), third, SENT, LIVE));
            check(budget.used(third) == 0 && staged() == 3, "a refused reservation copies and counts nothing");
            mine.release();
            mine.release();
            check(budget.used(THREAD) == size && budget.used() == 2 * size && staged() == 2, "a release returns its bytes exactly once");
            small.releaseAll();
            check(staged() == 0 && budget.used() == 0 && budget.used(THREAD) == 0 && budget.used(OTHER) == 0,
                    "releaseAll deletes every staged file and returns its bytes");
            refused("CANCELLED", "a file releaseAll ended never runs", () -> alsoMine.run(LIVE, ALLOWED));
            alsoMine.release();
            other.release();
            check(budget.used() == 0 && count(sim, "upload_requests") == 0, "nothing ended by releaseAll reached the printer");

            // Stopping the turn during the copy, or the runtime closing during it, leaves no file and no bytes.
            Path large = write(work.resolve("large.gcode"), GCODE.repeat(200_000));
            AtomicReference<Boolean> stop = new AtomicReference<>(false);
            Thread stopper = new Thread(() -> { try { Thread.sleep(5); } catch (InterruptedException ignored) {} stop.set(true); });
            LanPrinter roomy = budgeted(staging, LanPrinter.SESSION_STAGING_BUDGET, LanPrinter.TOTAL_STAGING_BUDGET);
            stopper.start();
            try {
                roomy.prepare("upload", file(sim, large, ""), THREAD, SENT, stop::get).release();
            } catch (LanPrinter.Failure stopped) {
                check(stopped.code.equals("CANCELLED"), "a stopped turn ends staging: " + stopped.code);
            }
            stopper.join();
            check(staged() == 0 && roomy.budget().used() == 0, "a stopped copy leaves no partial file and no reserved bytes");
            AtomicInteger polls = new AtomicInteger();
            LanPrinter.Failure closed = refused("CANCELLED", "releaseAll during a copy", () -> roomy.prepare("upload", file(sim, large, ""), THREAD, SENT, () -> {
                if (polls.incrementAndGet() == 10) roomy.releaseAll();
                return false;
            }));
            check(closed.getMessage().contains("stopped preparing") && staged() == 0 && roomy.budget().used() == 0,
                    "a copy revoked by releaseAll stops, deletes its file and returns its bytes");
        }
        Files.createDirectories(staging);
        write(staging.resolve("left-over.part"), "x");
        simPrinter().removeLeftovers();
        check(staged() == 0, "a starting broker removes staged files a previous process left");

        // Leftovers that cannot be deleted keep counting against the total.
        Path stuckRoot = Files.createDirectories(root.resolve("private/stuck-uploads"));
        Path stuck = write(stuckRoot.resolve("stuck.part"), "y".repeat(1000));
        Path alsoStuck = write(stuckRoot.resolve("also-stuck.part"), "z".repeat(500));
        // Without the leftovers, the model would fit.
        LanPrinter keeper = budgeted(stuckRoot, LanPrinter.SESSION_STAGING_BUDGET, 1499 + size);
        Files.setPosixFilePermissions(stuckRoot, java.nio.file.attribute.PosixFilePermissions.fromString("r-x------"));
        try {
            keeper.removeLeftovers();
            if (Files.exists(stuck)) {
                check(keeper.budget().used() == 1500, "every undeletable leftover's bytes count against the total");
                try (PrinterSim sim = PrinterSim.start("moonraker")) {
                    refused("STORAGE_FULL", "the leftovers leave less room", () -> keeper.prepare("upload", file(sim, model, ""), THREAD, SENT, LIVE));
                }
                // Some file systems report a child of a regular file as missing. A loop in the
                // parent path makes stat fail even with NOFOLLOW_LINKS on the final component.
                Path loop = Files.createSymbolicLink(root.resolve("loop"), Path.of("loop"));
                Path unreadable = loop.resolve("unknown.part");
                check(LanPrinter.undeletable(List.of(unreadable, stuck, alsoStuck)) == LanPrinter.WORK_FILE_LIMIT + 1500
                                && LanPrinter.undeletable(List.of(stuck, unreadable, alsoStuck)) == LanPrinter.WORK_FILE_LIMIT + 1500,
                        "an unreadable leftover counts as the largest staged file and never stops the others being counted");
                check(LanPrinter.undeletable(List.of(stuckRoot.resolve("gone.part"), alsoStuck)) == 500, "a leftover already gone counts nothing");
            } else {
                System.out.println("LanPrinterHostTest: running with rights to delete in a read-only directory; the undeletable-leftover check is skipped");
            }
        } finally {
            Files.setPosixFilePermissions(stuckRoot, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
        }
        keeper.removeLeftovers();
        check(keeper.budget().used() == 0 && !Files.exists(stuck) && !Files.exists(alsoStuck), "once deletable, the leftovers are removed and no longer count");
    }

    // ------------------------------------------------------------------ tool surface

    private static void tools() throws Exception {
        JSONObject definition = LanPrinterTools.definition();
        JSONArray tools = definition.getJSONArray("tools");
        check(definition.getString("name").equals("lan_printer") && tools.length() == 5, "five lan_printer tools");
        for (int i = 0; i < tools.length(); i++) {
            JSONObject schema = tools.getJSONObject(i).getJSONObject("inputSchema");
            check(!schema.getBoolean("additionalProperties")
                    && schema.getJSONArray("required").length() == schema.getJSONObject("properties").length()
                    // The link to a confirmation the user wanted changed is the bridge's, not an input of the printer.
                    - (schema.getJSONObject("properties").has(PhoneConfirmation.REVISES) ? 1 : 0),
                    "strict schema for " + tools.getJSONObject(i).getString("name"));
            check(!schema.toString().toLowerCase().contains("api_key") && !schema.toString().toLowerCase().contains("apikey"),
                    "no schema takes an API key");
        }
        check(LanPrinterTools.name(new JSONObject().put("tool", "lan_printer.print")).equals("print")
                && LanPrinterTools.name(new JSONObject().put("tool", "lan_printer__cancel")).equals("cancel")
                && LanPrinterTools.name(new JSONObject().put("namespace", "lan_printer").put("tool", "status")).equals("status")
                && LanPrinterTools.name(new JSONObject().put("tool", "lan_printer.delete")).isEmpty()
                && !LanPrinterTools.handles(new JSONObject().put("tool", "taku_service.call")), "tool names");
        for (String action : List.of("upload", "print", "cancel")) {
            check(LanPrinterTools.refusal("readOnly", action) != null, "readOnly refuses " + action);
            check(LanPrinterTools.refusal("", action) != null, "an unknown mode refuses " + action);
            check(LanPrinterTools.refusal("ask", action) == null && LanPrinterTools.refusal("full", action) == null, "ask and full allow " + action);
        }
        for (String action : List.of("probe", "status"))
            check(LanPrinterTools.refusal("readOnly", action) == null && !LanPrinterTools.changesPrinter(action), action + " only reads");
        check(LanPrinterTools.refusal("full", "") != null, "an unknown tool is refused");
        check(!LanPrinterTools.requiresConfirmation("full", "upload") && LanPrinterTools.requiresConfirmation("ask", "upload"),
                "upload asks unless the conversation has full permission");
        for (String mode : List.of("full", "ask"))
            check(LanPrinterTools.requiresConfirmation(mode, "print") && LanPrinterTools.requiresConfirmation(mode, "cancel"),
                    "print and cancel always ask in " + mode);
        check(LanPrinterTools.failure(new RuntimeException(new LanPrinter.Failure("PRINTER_BUSY", "busy"))).equals("PRINTER_BUSY: busy")
                && LanPrinterTools.failure(new IllegalStateException("raw printer body")).startsWith("PRINTER_ERROR:"),
                "failures carry codes, never raw errors");
        check(LanPrinterTools.declined("cancel", false).contains("keeps printing") && LanPrinterTools.declined("print", false).contains("Nothing was sent"),
                "declining a stop card keeps the print running");
        check(definition.toString().contains("workspace") && definition.toString().contains("/data/local/agentos/tmp are refused"),
                "the tools tell the model where its files belong and what is refused");

        // Worker slots: two per conversation, six in all, each given back once.
        LanPrinterTools.Calls calls = new LanPrinterTools.Calls(LanPrinterTools.Calls.PER_CONVERSATION, LanPrinterTools.Calls.TOTAL);
        check(LanPrinterTools.Calls.PER_CONVERSATION == 2 && LanPrinterTools.Calls.TOTAL == 6, "2 calls per conversation, 6 in all");
        List<LanPrinterTools.Calls.Slot> held = new ArrayList<>(List.of(calls.acquire("a"), calls.acquire("a")));
        refused("PRINTER_CALLS_BUSY", "a third call in one conversation", () -> calls.acquire("a"));
        for (String thread : List.of("b", "b", "c", "c")) held.add(calls.acquire(thread));
        refused("PRINTER_CALLS_BUSY", "a seventh call in all", () -> calls.acquire("d"));
        check(calls.running() == 6 && calls.running("a") == 2 && calls.running("d") == 0, "the limits count every held slot");
        held.get(0).release();
        held.get(0).release();
        check(calls.running() == 5 && calls.running("a") == 1, "a slot is given back once");
        held.add(calls.acquire("d"));
        for (LanPrinterTools.Calls.Slot slot : held) slot.release();
        check(calls.running() == 0 && calls.running("a") == 0, "every slot given back");
    }

    public static void main(String[] args) throws Exception {
        boolean quick = args.length == 1 && args[0].equals("--quick");
        if (args.length != 0 && !quick) throw new IllegalArgumentException("Expected [--quick]");
        root = Files.createTempDirectory("taku-lan-printer").toRealPath();
        shared = Files.createDirectories(root.resolve("work"));
        tmp = Files.createDirectories(root.resolve("tmp"));
        attachments = Files.createDirectories(root.resolve("runtime/composer-attachments"));
        staging = root.resolve("private/printer-uploads");
        files = new GeneratedFiles(root, 4, 1 << 20);
        work = Files.createDirectories(files.printerWorkspace(THREAD));
        try {
            guard();
            localFiles();
            // The full protocol runs include real delays for timeouts and same-file restarts.
            if (!quick) {
                moonraker();
                octoprint();
            }
            for (String mode : List.of("moonraker", "octoprint")) {
                remoteNames(mode);
                replacedBeforeStart(mode);
                if (!quick) {
                    readBackDeadline(mode);
                    readBackEndsLate(mode);
                    stoppedDuringReadBack(mode);
                }
                writeAnswers(mode);
            }
            octoprintIdentity();
            strictJson();
            stagingLifecycle();
            tools();
            System.out.println("LanPrinterHostTest: " + checks + " checks passed (loopback printer simulator)");
        } finally {
            try (var walk = Files.walk(root)) {
                for (Path path : walk.sorted((a, b) -> b.compareTo(a)).toList()) Files.deleteIfExists(path);
            }
        }
    }
}
