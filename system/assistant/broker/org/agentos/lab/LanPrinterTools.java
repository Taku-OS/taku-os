package org.agentos.lab;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The model's {@code lan_printer} tools: probe and status read a printer, upload sends it a file,
 * print uploads and starts G-code, cancel stops the running print. Upload asks first unless the
 * conversation runs with full permission; print and cancel always show a native confirmation card.
 *
 * <p>Files: Codex runs every conversation in the shared /data/local/agentos/work with the
 * danger-full-access sandbox, so the file system does not separate conversations. Upload and print
 * therefore take only this conversation's chat attachments or files inside its own printer workspace,
 * the {@code workspace} probe and status report; the shared work/ and tmp/ are refused. That stops one
 * conversation from naming another's files; the boundary for anything physical remains the trusted
 * confirmation card and the conversation's permission mode.
 */
final class LanPrinterTools {
    static final String NAMESPACE = "lan_printer";

    private LanPrinterTools() {}

    static JSONObject definition() throws Exception {
        JSONArray tools = new JSONArray();
        tools.put(tool("probe",
                "Check which printer interface (Moonraker/Klipper or OctoPrint) answers at a private IPv4 address and port the user gave. "
                        + "Does not scan the network. Read-only. Also returns workspace: this conversation's directory for files it makes for a printer.",
                target()));
        tools.put(tool("status",
                "Read a local-network 3D printer's state (standby, printing, paused, complete, cancelled, error, offline) and its running job. "
                        + "Read-only. Also returns workspace, as probe does.",
                target()));
        tools.put(tool("upload",
                "Upload a G-code file (or, to OctoPrint only, an STL) to the printer without printing. "
                        + "In an ask-permission conversation the user confirms on a native card first.",
                file(target())));
        tools.put(tool("print",
                "Upload sliced G-code (.gcode, .gco, .g) and start printing it. Always shows a native confirmation card; "
                        + "runs only after the user confirms. STL files must be sliced first.",
                file(target())));
        tools.put(tool("cancel",
                "Stop the print that is running now. Always shows a native confirmation card naming that print; "
                        + "refused with STALE_TARGET if a different print is running by then.",
                target()));
        return new JSONObject()
                .put("type", "namespace")
                .put("name", NAMESPACE)
                .put("description", "3D printers on the phone's local network (Moonraker or OctoPrint without an API key), "
                        + "addressed by the private IPv4 address and port the user gives. A file to send is a chat attachment of this "
                        + "conversation or a file saved inside the workspace directory probe and status return; the shared "
                        + "/data/local/agentos/work and /data/local/agentos/tmp are refused.")
                .put("tools", PhoneConfirmation.revisable(tools, java.util.Set.of("upload", "print", "cancel")));
    }

    private static JSONObject target() throws Exception {
        return new JSONObject()
                .put("host", new JSONObject().put("type", "string").put("maxLength", 15)
                        .put("description", "The printer's private IPv4 address, e.g. 192.168.1.50. No host names."))
                .put("port", new JSONObject().put("type", "integer").put("minimum", 1).put("maximum", 65535)
                        .put("description", "Moonraker usually 7125; OctoPrint usually 80 or 5000"));
    }

    private static JSONObject file(JSONObject properties) throws Exception {
        return properties
                .put("path", new JSONObject().put("type", "string").put("maxLength", 1024)
                        .put("description", "Absolute path of a chat attachment of this conversation, or of a file inside the workspace directory "
                                + "probe and status return. Other paths under /data/local/agentos/work and /data/local/agentos/tmp are refused"))
                .put("display_name", new JSONObject().put("type", "string").put("maxLength", LanPrinter.DISPLAY_NAME_LIMIT)
                        .put("description", "The attachment's original file name when path is a chat attachment, otherwise empty string"));
    }

    private static JSONObject tool(String name, String description, JSONObject properties) throws Exception {
        JSONArray required = new JSONArray();
        for (Iterator<String> keys = properties.keys(); keys.hasNext(); ) required.put(keys.next());
        return new JSONObject()
                .put("type", "function")
                .put("name", name)
                .put("description", description)
                .put("inputSchema", new JSONObject()
                        .put("type", "object")
                        .put("properties", properties)
                        .put("required", required)
                        .put("additionalProperties", false));
    }

    static boolean handles(JSONObject call) {
        if (call == null) return false;
        String tool = call.optString("tool");
        return NAMESPACE.equals(call.optString("namespace"))
                || tool.startsWith(NAMESPACE + ".") || tool.startsWith(NAMESPACE + "/") || tool.startsWith(NAMESPACE + "__");
    }

    /** probe, status, upload, print or cancel; empty for anything else. */
    static String name(JSONObject call) {
        String tool = call.optString("tool");
        if (tool.startsWith(NAMESPACE + ".") || tool.startsWith(NAMESPACE + "/")) tool = tool.substring(NAMESPACE.length() + 1);
        else if (tool.startsWith(NAMESPACE + "__")) tool = tool.substring(NAMESPACE.length() + 2);
        else if (!NAMESPACE.equals(call.optString("namespace"))) return "";
        return switch (tool) {
            case "probe", "status", "upload", "print", "cancel" -> tool;
            default -> "";
        };
    }

    /** Whether [action] changes the printer: it is then subject to the conversation's permission mode. */
    static boolean changesPrinter(String action) {
        return action.equals("upload") || action.equals("print") || action.equals("cancel");
    }

    /** Why the conversation's permission [mode] forbids [action], or null. A missing mode (null) forbids every write. */
    static String refusal(String mode, String action) {
        LanPrinter.Failure denied = denial(mode, action);
        return denied == null ? null : denied.code + ": " + denied.getMessage();
    }

    private static LanPrinter.Failure denial(String mode, String action) {
        if (action.isEmpty()) return new LanPrinter.Failure("UNKNOWN_TOOL", "lan_printer has probe, status, upload, print and cancel");
        if (!changesPrinter(action)) return null;
        if ("readOnly".equals(mode)) return new LanPrinter.Failure("PERMISSION_DENIED", "This conversation is read-only; lan_printer." + action + " was blocked");
        if (!"full".equals(mode) && !"ask".equals(mode))
            return new LanPrinter.Failure("PERMISSION_DENIED", "This conversation has no confirmed permission mode for lan_printer." + action);
        return null;
    }

    /** Print and cancel always ask; upload asks unless the conversation has full permission. */
    static boolean requiresConfirmation(String mode, String action) {
        return action.equals("print") || action.equals("cancel") || action.equals("upload") && !"full".equals(mode);
    }

    /**
     * The check a prepared write repeats under the printer's write lock, against the conversation's
     * [liveMode] at that moment (null when it cannot be read). A [confirmed] card still runs in ask or
     * full mode; an unconfirmed upload runs only while the mode stays full, since ask would have shown a card.
     */
    static LanPrinter.Permit permit(Supplier<String> liveMode, String action, boolean confirmed) {
        return () -> {
            String mode = liveMode.get();
            LanPrinter.Failure denied = denial(mode, action);
            if (denied != null) throw denied;
            if (!confirmed && requiresConfirmation(mode, action))
                throw new LanPrinter.Failure("CONFIRMATION_REQUIRED",
                        "The conversation now asks before lan_printer." + action + "; nothing was sent. Call it again to show the confirmation card");
        };
    }

    static JSONObject read(LanPrinter printer, String action, JSONObject input, String thread, BooleanSupplier cancelled) throws Exception {
        return action.equals("probe") ? printer.probe(input, thread, cancelled) : printer.status(input, thread, cancelled);
    }

    /**
     * How many lan_printer calls run at once: [perConversation] in one conversation and [total] in all,
     * so one conversation can neither hold every printer worker nor fill the broker with threads. A call
     * takes its slot before its worker thread exists and gives it back when the worker ends; a card that
     * waits for the user holds no slot (its staged file still counts against the staging budget), and
     * its confirmed run takes a new one. The monitor is a leaf lock that only counts.
     */
    static final class Calls {
        static final int PER_CONVERSATION = 2, TOTAL = 6;
        private final int perConversation, total;
        private final Map<String, Integer> running = new HashMap<>();
        private int all;

        Calls(int perConversation, int total) {
            this.perConversation = perConversation;
            this.total = total;
        }

        /** A held slot; giving it back more than once does nothing. */
        final class Slot {
            private final String thread;
            private boolean released;

            private Slot(String thread) { this.thread = thread; }

            void release() {
                synchronized (Calls.this) {
                    if (released) return;
                    released = true;
                    all--;
                    int left = running.get(thread) - 1;
                    if (left == 0) running.remove(thread);
                    else running.put(thread, left);
                }
            }
        }

        synchronized Slot acquire(String thread) throws LanPrinter.Failure {
            int mine = running.getOrDefault(thread, 0);
            if (mine >= perConversation)
                throw new LanPrinter.Failure("PRINTER_CALLS_BUSY", perConversation + " lan_printer calls are already running in this conversation; "
                        + "wait for one to finish, then try again");
            if (all >= total)
                throw new LanPrinter.Failure("PRINTER_CALLS_BUSY", "Taku is already running " + total + " lan_printer calls; wait a moment, then try again");
            running.put(thread, mine + 1);
            all++;
            return new Slot(thread);
        }

        synchronized int running(String thread) { return running.getOrDefault(thread, 0); }

        synchronized int running() { return all; }
    }

    /** The card for a prepared write: at most eight facts, every one taken from what will run. */
    static JSONObject card(LanPrinter.Prepared prepared) throws Exception {
        JSONArray fields = new JSONArray().put(row("Printer", prepared.protocol.label + " at " + prepared.target.label(), "field"));
        switch (prepared.action) {
            case "cancel": {
                LanPrinter.Job job = prepared.observed.job();
                fields.put(row("Printing", job.file(), "field"));
                fields.put(row("Job", jobText(prepared.protocol, job), "fact"));
                fields.put(row("State", prepared.observed.state() + (job.progress() >= 0 ? " · " + Math.round(job.progress() * 100) + "%" : ""), "fact"));
                fields.put(row("Keep printing", "Cancel on this card leaves the print running", "notice"));
                return new JSONObject().put("title", "Stop this 3D print?")
                        .put("summary", "Taku tells the printer to cancel the print shown here. A cancelled print cannot be resumed.")
                        .put("fields", fields).put("confirmLabel", "Stop print");
            }
            case "upload":
            case "print": {
                LanPrinter.Staged staged = prepared.staged;
                // The whole name decided the file's type; the card shows at most 120 characters of it.
                fields.put(row("File", LanPrinter.plain(staged.name, 120), "field"));
                fields.put(row("Size", size(staged.size), "fact"));
                fields.put(row("SHA-256", staged.sha256, "fact"));
                fields.put(row("Saved on printer as", prepared.remotePath(), "fact"));
                fields.put(row("Printer state", prepared.observed.state(), "fact"));
                boolean print = prepared.action.equals("print");
                if (print) fields.put(row("Before you start", "The printer heats up and moves right away. Make sure the bed is clear", "notice"));
                return new JSONObject().put("title", print ? "Start this 3D print?" : "Send this file to the 3D printer?")
                        .put("summary", print ? "Taku uploads this exact file to the printer on your network and starts printing it."
                                : "Taku uploads this exact file to the printer on your network. Nothing starts printing.")
                        .put("fields", fields).put("confirmLabel", print ? "Start print" : "Send file");
            }
            default:
                throw new LanPrinter.Failure("INVALID_ARGUMENT", "Unknown printer action");
        }
    }

    /** The private-table marker a card carries: which broker action it stands for, nothing it would run. */
    static JSONObject marker(LanPrinter.Prepared prepared) throws Exception {
        return new JSONObject().put("confirmedByBroker", true).put("action", prepared.action);
    }

    static String declined(String action, boolean modify) {
        if (modify) return "The user wants changes before this runs. Nothing was sent to the printer; ask what to change";
        return action.equals("cancel")
                ? "The user chose not to stop the print. It keeps printing; do not retry unchanged"
                : "The user declined. Nothing was sent to the printer; do not retry unchanged";
    }

    static String failure(Throwable error) {
        Throwable cause = error;
        while (cause.getCause() != null) cause = cause.getCause();
        if (cause instanceof LanPrinter.Failure failure) return failure.code + ": " + failure.getMessage();
        return "PRINTER_ERROR: The printer action could not be completed right now";
    }

    private static String jobText(LanPrinter.Protocol protocol, LanPrinter.Job job) {
        if (protocol == LanPrinter.Protocol.MOONRAKER)
            return "Job " + job.id() + ", started " + java.time.Instant.ofEpochMilli((long) (job.started() * 1000));
        return "Uploaded " + java.time.Instant.ofEpochSecond(Long.parseLong(job.id())) + ", printing for " + Math.round(job.elapsed() / 60) + " min";
    }

    private static String size(long bytes) {
        return bytes < 1_000_000 ? String.format(Locale.ROOT, "%.1f KB (%d bytes)", bytes / 1000.0, bytes)
                : String.format(Locale.ROOT, "%.1f MB (%d bytes)", bytes / 1_000_000.0, bytes);
    }

    private static JSONObject row(String label, String value, String style) throws Exception {
        return new JSONObject().put("label", label).put("value", value.isBlank() ? "(none)" : LanPrinter.plain(value, 500)).put("style", style);
    }
}
