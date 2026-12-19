package org.agentos.lab;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.Proxy;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * A 3D printer on the phone's local network, reached through Moonraker (Klipper) or OctoPrint without
 * an API key. Every connection goes to an address that passed {@link #validateTarget}: a private
 * RFC 1918 IPv4 address the user gave, never this phone, never a host name, never a redirect.
 *
 * <p>A file is read from this conversation's attachments or its own printer workspace through
 * {@link GeneratedFiles} and streamed into broker-private staging, hashed as it is copied and counted
 * against a {@link StagingBudget}. The printer always receives that snapshot under a fresh name Taku
 * chose for this one action, so a later change to the original never reaches the printer, and a print
 * starts only after the printer's stored copy was read back and hashed. Writes (upload, print, cancel)
 * to one printer run one at a time.
 */
final class LanPrinter {
    static final long WORK_FILE_LIMIT = 100_000_000L;
    static final long ATTACHMENT_LIMIT = 20_000_000L;
    /** What one conversation's staged files may hold, and what all of them together may. */
    static final long SESSION_STAGING_BUDGET = 128L << 20, TOTAL_STAGING_BUDGET = 256L << 20;
    /** The longest a print's read-back of the stored file may take on a phone before the print is refused. */
    static final long READBACK_LIMIT_MS = 120_000;
    private static final int RESPONSE_LIMIT = 256 * 1024;
    /** The deepest nesting a printer's JSON answer may have, so validating or parsing it cannot exhaust the stack. */
    private static final int JSON_DEPTH_LIMIT = 64;
    private static final int SNIFF_BYTES = 64 * 1024;
    private static final int CHUNK = 64 * 1024;
    private static final Set<String> GCODE = Set.of("gcode", "gco", "g");
    private static final Pattern DOTTED_DECIMAL =
            Pattern.compile("(0|[1-9][0-9]{0,2})\\.(0|[1-9][0-9]{0,2})\\.(0|[1-9][0-9]{0,2})\\.(0|[1-9][0-9]{0,2})");
    private static final Pattern GCODE_COMMAND = Pattern.compile("^[ \\t]*[GMT][0-9]{1,4}\\b.*");
    private static final SecureRandom RANDOM = new SecureRandom();

    /** A refusal or failure with a stable code; its message never carries a printer's raw reply. */
    static class Failure extends IOException {
        final String code;

        Failure(String code, String message) {
            super(message);
            this.code = code;
        }
    }

    /**
     * A request sent over an open connection whose answer never came (a timeout, a reset, an early
     * end of stream) or, for a start or cancel, whose answer cannot be read as a definite outcome (a
     * 5xx, a 2xx that is not exactly one JSON object or is too large): the printer may have acted on it.
     */
    static final class Unanswered extends Failure {
        Unanswered(String code, String message) {
            super(code, message);
        }
    }

    /**
     * Milliseconds since boot, deep sleep included: SystemClock.elapsedRealtime() on Android, whose
     * System.nanoTime() stops while the phone sleeps. A host JVM (no android.os.SystemClock, or
     * android.jar's stubs that throw) has no deep sleep and uses System.nanoTime().
     */
    static final LongSupplier BOOT_CLOCK = bootClock();

    private static LongSupplier bootClock() {
        try {
            Method elapsedRealtime = Class.forName("android.os.SystemClock").getMethod("elapsedRealtime");
            elapsedRealtime.invoke(null);
            return () -> {
                try {
                    return (Long) elapsedRealtime.invoke(null);
                } catch (ReflectiveOperationException unreachable) {
                    throw new IllegalStateException(unreachable);
                }
            };
        } catch (ReflectiveOperationException | RuntimeException notAndroid) {
            return () -> System.nanoTime() / 1_000_000L;
        }
    }

    record Target(String host, int port) {
        String label() { return host + ":" + port; }
    }

    enum Protocol {
        MOONRAKER("Moonraker"), OCTOPRINT("OctoPrint");

        final String label;

        Protocol(String label) { this.label = label; }
    }

    enum Kind { GCODE, STL }

    /**
     * The print a printer reports. [file] and [id] are cut for display; [identity] is the printer's
     * full, uncut name for the job (Moonraker's file and history job id, OctoPrint's origin and path),
     * empty when the printer did not report it. [id] and [started] identify it as the protocol allows:
     * Moonraker's history job id and start time; OctoPrint's file upload date, with [elapsed] print seconds.
     */
    record Job(String file, String identity, String id, double started, double elapsed, double progress) {
        JSONObject json() throws JSONException {
            JSONObject out = new JSONObject().put("file", file);
            if (!id.isEmpty()) out.put("id", id);
            if (started >= 0) out.put("started", Instant.ofEpochMilli((long) (started * 1000)).toString());
            if (elapsed >= 0) out.put("elapsedSeconds", Math.round(elapsed));
            if (progress >= 0) out.put("progress", Math.round(progress * 100) + "%");
            return out;
        }
    }

    /** [state]: standby, printing, paused, cancelling, complete, cancelled, error, offline or unknown. */
    record State(String state, String text, Job job) {
        boolean running() { return state.equals("printing") || state.equals("paused"); }
    }

    private record Reply(int status, JSONObject json) {}

    /**
     * Reads a non-redirect answer of [status]: [in] is the response body, or the error body for 4xx/5xx,
     * and may be null. Every request runs through one {@link #send} and only its answer differs.
     */
    private interface Answer<T> { T read(int status, InputStream in) throws IOException; }

    /** A state read, between [sentMs] (before its first request) and [answeredMs] (after its last answer). */
    private record Reading(State state, long sentMs, long answeredMs) {}

    private interface Body { void write(OutputStream out) throws IOException; }

    /**
     * The [clockMs] time by which an exchange must be over, and the failure it ends with once that passed.
     * {@link #NONE} leaves a request to the fixed connect and read timeouts.
     */
    private record Deadline(long atMs, Supplier<Failure> passed) {
        static final Deadline NONE = new Deadline(Long.MAX_VALUE, () -> null);
    }

    /**
     * Runs exchanges that have a deadline, so the calling worker (and the printer's write lock it holds)
     * waits no longer than the deadline even where closing a connection cannot end a read blocked on it.
     */
    private static final ExecutorService DEADLINED = Executors.newCachedThreadPool(task -> {
        Thread thread = new Thread(task, "lan-printer-deadlined");
        thread.setDaemon(true);
        return thread;
    });

    private static volatile LanPrinter shared;

    static LanPrinter shared() {
        LanPrinter current = shared;
        if (current == null) {
            synchronized (LanPrinter.class) {
                current = shared;
                if (current == null) {
                    shared = current = new LanPrinter(GeneratedFiles.DEVICE,
                            Paths.get("/data/local/agentos/private/printer-uploads"), SESSION_STAGING_BUDGET, TOTAL_STAGING_BUDGET,
                            false, LanPrinter::interfaceAddresses, 3000, 15000, READBACK_LIMIT_MS, BOOT_CLOCK);
                }
            }
        }
        return current;
    }

    static void setSharedForTest(LanPrinter printer) {
        synchronized (LanPrinter.class) {
            shared = printer;
        }
    }

    private final GeneratedFiles files;
    private final Path stagingRoot;
    private final StagingBudget budget;
    private final boolean allowLoopbackForTest;
    private final Supplier<Set<String>> localAddresses;
    private final int connectTimeoutMs, readTimeoutMs;
    private final long readBackLimitMs;
    private final LongSupplier clockMs;
    private final Map<String, ReentrantLock> writeLocks = new ConcurrentHashMap<>();

    /**
     * [sessionBudget] and [totalBudget] bound the staged bytes of one conversation and of all of them.
     * [allowLoopbackForTest] admits exactly 127.0.0.1 so host tests can reach a local printer
     * simulator; it is a constructor argument only, never read from the environment. [readBackLimitMs]
     * bounds a print's whole read-back, {@link #READBACK_LIMIT_MS} outside tests. [clockMs] is a
     * monotonic millisecond clock that keeps counting in deep sleep, {@link #BOOT_CLOCK} outside tests.
     */
    LanPrinter(GeneratedFiles files, Path stagingRoot, long sessionBudget, long totalBudget, boolean allowLoopbackForTest,
               Supplier<Set<String>> localAddresses, int connectTimeoutMs, int readTimeoutMs, long readBackLimitMs,
               LongSupplier clockMs) {
        this.files = files;
        this.stagingRoot = stagingRoot;
        this.budget = new StagingBudget(sessionBudget, totalBudget);
        this.allowLoopbackForTest = allowLoopbackForTest;
        this.localAddresses = localAddresses;
        this.connectTimeoutMs = connectTimeoutMs;
        this.readTimeoutMs = readTimeoutMs;
        this.readBackLimitMs = readBackLimitMs;
        this.clockMs = clockMs;
    }

    // ---------------------------------------------------------------- the one network guard

    /**
     * The only way to name a printer: a canonical dotted-decimal private IPv4 address (10/8,
     * 172.16/12, 192.168/16) that is not one of this phone's addresses or a subnet broadcast address,
     * and a port 1..65535. Host names (including .local), IPv6, URLs and other notations are refused,
     * so nothing is resolved through DNS.
     */
    Target validateTarget(Object rawHost, Object rawPort) throws Failure {
        if (!(rawHost instanceof String host) || !DOTTED_DECIMAL.matcher(host).matches())
            throw new Failure("INVALID_TARGET", "host must be the printer's private IPv4 address written like 192.168.1.50");
        String[] parts = host.split("\\.");
        int[] octets = new int[4];
        for (int i = 0; i < 4; i++) {
            octets[i] = Integer.parseInt(parts[i]);
            if (octets[i] > 255) throw new Failure("INVALID_TARGET", "host is not a valid IPv4 address");
        }
        if (!(rawPort instanceof Integer) && !(rawPort instanceof Long))
            throw new Failure("INVALID_TARGET", "port must be a whole number from 1 to 65535");
        long port = ((Number) rawPort).longValue();
        if (port < 1 || port > 65535) throw new Failure("INVALID_TARGET", "port must be from 1 to 65535");
        if (allowLoopbackForTest && host.equals("127.0.0.1")) return new Target(host, (int) port);
        String reserved = reservedRange(octets);
        if (reserved != null) throw new Failure("INVALID_TARGET", host + " is a " + reserved + " address, not a printer on the local network");
        if (!privateRange(octets))
            throw new Failure("INVALID_TARGET", host + " is not a private local-network address (10.x, 172.16-31.x or 192.168.x)");
        Set<String> own = localAddresses.get();
        if (own == null) throw new Failure("INVALID_TARGET", "This phone's network addresses cannot be read, so the printer address cannot be checked");
        if (own.contains(host)) throw new Failure("INVALID_TARGET", host + " belongs to this phone or its network's broadcast, not a printer");
        return new Target(host, (int) port);
    }

    private static String reservedRange(int[] o) {
        if (o[0] == 0) return "\"this network\"";
        if (o[0] == 127) return "loopback";
        if (o[0] == 169 && o[1] == 254) return "link-local";
        if (o[0] == 100 && (o[1] & 0xC0) == 64) return "shared (carrier NAT)";
        if (o[0] >= 224 && o[0] <= 239) return "multicast";
        if (o[0] >= 240) return "broadcast or reserved";
        return null;
    }

    private static boolean privateRange(int[] o) {
        return o[0] == 10 || o[0] == 172 && o[1] >= 16 && o[1] <= 31 || o[0] == 192 && o[1] == 168;
    }

    /** This phone's IPv4 addresses and their broadcast addresses; null when they cannot be read. */
    static Set<String> interfaceAddresses() {
        Set<String> out = new HashSet<>();
        try {
            for (NetworkInterface network : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                for (InterfaceAddress address : network.getInterfaceAddresses()) {
                    if (address.getAddress() instanceof Inet4Address) out.add(address.getAddress().getHostAddress());
                    if (address.getBroadcast() != null) out.add(address.getBroadcast().getHostAddress());
                }
            }
        } catch (Exception unreadable) {
            return null;
        }
        return out;
    }

    // ---------------------------------------------------------------- reads

    // org.json on Android throws the checked JSONException from put(); a printer's reply is read only
    // through opt* so a malformed answer is a protocol failure, never an exception from a getter.
    // Both reads name [thread]'s printer workspace: where this conversation saves files it makes for a printer.
    JSONObject probe(JSONObject args, String thread, BooleanSupplier cancelled) throws Failure, JSONException {
        exact(args, Set.of("host", "port"));
        Target target = validateTarget(args.opt("host"), args.opt("port"));
        String workspace = workspace(thread).toString();
        Reply moonraker = send(target, "GET", "/server/info", null, cancelled);
        JSONObject server = moonraker.status() == 200 ? result(moonraker.json()) : null;
        if (server != null && server.has("klippy_state")) {
            return describe(target, Protocol.MOONRAKER).put("version", plain(server.optString("moonraker_version"), 60))
                    .put("klippyState", plain(server.optString("klippy_state"), 30)).put("workspace", workspace);
        }
        Reply octoprint = send(target, "GET", "/api/version", null, cancelled);
        JSONObject version = octoprint.status() == 200 ? octoprint.json() : null;
        if (version != null && version.has("api") && version.has("server")) {
            return describe(target, Protocol.OCTOPRINT).put("version", plain(version.optString("server"), 60)).put("workspace", workspace);
        }
        throw new Failure("PRINTER_UNSUPPORTED", "No Moonraker or OctoPrint interface answered at " + target.label());
    }

    JSONObject status(JSONObject args, String thread, BooleanSupplier cancelled) throws Failure, JSONException {
        exact(args, Set.of("host", "port"));
        Target target = validateTarget(args.opt("host"), args.opt("port"));
        String workspace = workspace(thread).toString();
        Protocol protocol = detect(target, cancelled);
        State state = state(target, protocol, cancelled);
        JSONObject out = describe(target, protocol).put("state", state.state()).put("stateText", state.text());
        if (state.job() != null) out.put("job", state.job().json());
        return out.put("workspace", workspace);
    }

    /** The directory [thread]'s own files for a printer must be in; a blank thread has none. */
    Path workspace(String thread) throws Failure {
        try {
            return files.printerWorkspace(thread);
        } catch (IOException none) {
            throw new Failure("PATH_NOT_ALLOWED", "This call has no conversation, so it has no printer workspace");
        }
    }

    private Protocol detect(Target target, BooleanSupplier cancelled) throws Failure {
        Reply moonraker = send(target, "GET", "/server/info", null, cancelled);
        JSONObject server = moonraker.status() == 200 ? result(moonraker.json()) : null;
        if (server != null && server.has("klippy_state")) return Protocol.MOONRAKER;
        Reply octoprint = send(target, "GET", "/api/version", null, cancelled);
        if (octoprint.status() == 200 && octoprint.json() != null && octoprint.json().has("api")) return Protocol.OCTOPRINT;
        throw new Failure("PRINTER_UNSUPPORTED", "No Moonraker or OctoPrint interface answered at " + target.label());
    }

    private static JSONObject describe(Target target, Protocol protocol) throws JSONException {
        return new JSONObject().put("protocol", protocol.label).put("printer", target.label());
    }

    private State state(Target target, Protocol protocol, BooleanSupplier cancelled) throws Failure {
        return protocol == Protocol.MOONRAKER ? moonrakerState(target, cancelled) : octoprintState(target, cancelled);
    }

    private Reading read(Target target, Protocol protocol, BooleanSupplier cancelled) throws Failure {
        long sent = clockMs.getAsLong();
        State state = state(target, protocol, cancelled);
        return new Reading(state, sent, clockMs.getAsLong());
    }

    private State moonrakerState(Target target, BooleanSupplier cancelled) throws Failure {
        JSONObject info = result(okJson(send(target, "GET", "/printer/info", null, cancelled), "printer info"));
        String klippy = info == null ? "" : info.optString("state");
        if (!klippy.equals("ready"))
            return new State(klippy.equals("startup") ? "offline" : klippy.isEmpty() ? "unknown" : "error", plain("Klipper " + klippy, 60), null);
        JSONObject query = result(okJson(send(target, "GET", "/printer/objects/query?print_stats&virtual_sdcard", null, cancelled), "print status"));
        JSONObject status = query == null ? null : query.optJSONObject("status");
        JSONObject stats = status == null ? null : status.optJSONObject("print_stats");
        if (stats == null) throw new Failure("PRINTER_PROTOCOL_ERROR", "The printer did not report print_stats");
        String raw = stats.optString("state");
        String state = Set.of("standby", "printing", "paused", "complete", "cancelled", "error").contains(raw) ? raw : "unknown";
        Job job = null;
        if (state.equals("printing") || state.equals("paused")) {
            JSONObject sdcard = status.optJSONObject("virtual_sdcard");
            job = moonrakerJob(target, stats, sdcard == null ? -1 : sdcard.optDouble("progress", -1), cancelled);
        }
        return new State(state, plain(raw, 30), job);
    }

    // Moonraker's job history names the running print; without it the job cannot be told from a reprint.
    private Job moonrakerJob(Target target, JSONObject stats, double progress, BooleanSupplier cancelled) throws Failure {
        String file = string(stats, "filename");
        double elapsed = stats.optDouble("total_duration", -1);
        Reply history = send(target, "GET", "/server/history/list?limit=1&order=desc", null, cancelled);
        JSONObject list = history.status() == 200 ? result(history.json()) : null;
        JSONArray jobs = list == null ? null : list.optJSONArray("jobs");
        JSONObject latest = jobs == null ? null : jobs.optJSONObject(0);
        double started = latest == null ? -1 : latest.optDouble("start_time", -1);
        String jobId = string(latest, "job_id");
        if ("in_progress".equals(string(latest, "status")) && !file.isEmpty() && file.equals(string(latest, "filename"))
                && !jobId.isEmpty() && started > 0)
            return new Job(plain(file, 200), file + "\n" + jobId, plain(jobId, 40), started, elapsed, progress);
        return new Job(plain(file, 200), "", "", -1, elapsed, progress);
    }

    private State octoprintState(Target target, BooleanSupplier cancelled) throws Failure {
        Reply printer = send(target, "GET", "/api/printer", null, cancelled);
        if (printer.status() == 409) return new State("offline", "Printer not connected", null);
        JSONObject state = okJson(printer, "printer state").optJSONObject("state");
        JSONObject flags = state == null ? null : state.optJSONObject("flags");
        if (flags == null) throw new Failure("PRINTER_PROTOCOL_ERROR", "The printer did not report its state flags");
        JSONObject jobReply = okJson(send(target, "GET", "/api/job", null, cancelled), "job");
        String text = plain(state.optString("text"), 60);
        String normalized;
        if (flags.optBoolean("cancelling")) normalized = "cancelling";
        else if (flags.optBoolean("paused") || flags.optBoolean("pausing")) normalized = "paused";
        else if (flags.optBoolean("printing")) normalized = "printing";
        else if (flags.optBoolean("error") || flags.optBoolean("closedOrError")) normalized = "error";
        else if (flags.optBoolean("operational") && flags.optBoolean("ready") && "Operational".equals(jobReply.optString("state"))) normalized = "standby";
        else normalized = "unknown";
        Job job = null;
        if (normalized.equals("printing") || normalized.equals("paused")) {
            JSONObject current = jobReply.optJSONObject("job");
            JSONObject file = current == null ? null : current.optJSONObject("file");
            JSONObject progress = jobReply.optJSONObject("progress");
            String origin = string(file, "origin"), path = string(file, "path");
            String identity = origin.isEmpty() || path.isEmpty() ? "" : origin + "\n" + path;
            String uploaded = file == null || file.isNull("date") ? "" : String.valueOf(file.optLong("date", 0));
            double elapsed = progress == null || progress.isNull("printTime") ? -1 : progress.optDouble("printTime", -1);
            double completion = progress == null || progress.isNull("completion") ? -1 : progress.optDouble("completion", -1) / 100;
            job = new Job(plain(origin + "/" + path, 200), identity, uploaded.equals("0") ? "" : uploaded, -1, elapsed, completion);
        }
        return new State(normalized, text, job);
    }

    // ---------------------------------------------------------------- prepared writes

    /**
     * A write the broker staged and may hold behind a confirmation card. It runs at most once and is
     * released (its staged file deleted) on every end, whether it ran or not.
     */
    final class Prepared {
        final String action;
        final Target target;
        final Protocol protocol;
        final Staged staged;
        /**
         * The one name this action's file has on the printer, empty for cancel. The card, the upload, its
         * check, the read-back, the start and the receipt all use it, so no other action's file is touched.
         */
        final String remoteName;
        final State observed;
        private final long observedSentMs, observedAnsweredMs;
        private boolean ran;

        private Prepared(String action, Target target, Protocol protocol, Staged staged, Reading observed) {
            this.action = action;
            this.target = target;
            this.protocol = protocol;
            this.staged = staged;
            this.remoteName = staged == null ? "" : remoteName(staged);
            this.observed = observed.state();
            this.observedSentMs = observed.sentMs();
            this.observedAnsweredMs = observed.answeredMs();
        }

        /** The printer's own path for the uploaded file, as its interface names it. */
        String remotePath() {
            if (staged == null) return observed.job() == null ? "" : observed.job().file();
            return (protocol == Protocol.MOONRAKER ? "gcodes/" : "local/") + remoteName;
        }

        /**
         * Runs the action once. [permit] is asked again as soon as this printer's write lock is held and
         * right before each request that changes the printer, so permission lost while waiting stops it.
         */
        JSONObject run(BooleanSupplier cancelled, Permit permit) throws Exception {
            synchronized (this) {
                if (ran) throw new Failure("STALE_TARGET", "This printer action already ran");
                ran = true;
            }
            ReentrantLock lock = writeLock(target);
            try {
                lock.lockInterruptibly();
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                throw new Failure("CANCELLED", "The turn stopped; nothing was sent to the printer");
            }
            try {
                permit.check();
                if (staged != null && !staged.live())
                    throw new Failure("CANCELLED", "Taku released this file before it ran; nothing was sent to the printer");
                switch (action) {
                    case "upload": return upload(this, cancelled);
                    case "print": return print(this, cancelled, permit);
                    case "cancel": return cancel(this, cancelled, permit);
                    default: throw new Failure("INVALID_ARGUMENT", "Unknown printer action");
                }
            } finally {
                lock.unlock();
            }
        }

        void release() {
            if (staged != null) staged.release();
        }
    }

    /**
     * Whether the conversation still allows a prepared write, asked under the printer's write lock.
     * It throws the refusal; it must not treat a permission it cannot read as granted.
     */
    interface Permit {
        void check() throws Failure;
    }

    /** The lock every write to [target] holds, so writes to one printer run one at a time. */
    ReentrantLock writeLock(Target target) {
        return writeLocks.computeIfAbsent(target.label(), key -> new ReentrantLock());
    }

    /**
     * Checks and stages a write for conversation [thread]. [attachments] are the files the user's own
     * messages in this conversation attached, by canonical path, with the name each message gave: an
     * attachment's type comes only from there. The file's ownership is settled before any request reaches
     * the printer and before anything is staged.
     */
    Prepared prepare(String action, JSONObject args, String thread, Map<String, String> attachments, BooleanSupplier cancelled) throws Failure {
        switch (action) {
            case "upload":
            case "print": {
                exact(args, Set.of("host", "port", "path", "display_name"));
                Target target = validateTarget(args.opt("host"), args.opt("port"));
                Source source = source(args.opt("path"), args.opt("display_name"), workspace(thread), attachments);
                if (action.equals("print") && source.kind() != Kind.GCODE)
                    throw new Failure("PRINTER_NEEDS_GCODE", "Only sliced G-code (.gcode, .gco, .g) can be printed; slice the STL first");
                Protocol protocol = detect(target, cancelled);
                if (protocol == Protocol.MOONRAKER && source.kind() == Kind.STL)
                    throw new Failure("PRINTER_NEEDS_GCODE", "Moonraker printers accept sliced G-code only; slice the STL first");
                Reading reading = read(target, protocol, cancelled);
                if (action.equals("print")) requireIdle(protocol, reading.state());
                return new Prepared(action, target, protocol, stage(source, thread, cancelled), reading);
            }
            case "cancel": {
                exact(args, Set.of("host", "port"));
                Target target = validateTarget(args.opt("host"), args.opt("port"));
                Protocol protocol = detect(target, cancelled);
                Reading reading = read(target, protocol, cancelled);
                State state = reading.state();
                if (!state.running()) throw new Failure("PRINTER_NOT_PRINTING", "The printer is " + state.state() + "; there is no print to cancel");
                if (!identifiable(protocol, state.job()))
                    throw new Failure("STALE_TARGET", "The running print cannot be identified reliably, so Taku will not cancel it");
                if (protocol == Protocol.OCTOPRINT && !state.state().equals("printing"))
                    throw new Failure("STALE_TARGET", "OctoPrint cannot tell a paused print from a restarted one, so Taku will not cancel it; resume it or stop it at the printer");
                double answerSeconds = (reading.answeredMs() - reading.sentMs()) / 1000.0;
                if (protocol == Protocol.OCTOPRINT && !pastRestartWindow(state.job(), answerSeconds))
                    throw new Failure("STALE_TARGET", "This print has not yet printed for more than "
                            + (long) Math.ceil(PRINT_TIME_TOLERANCE_SECONDS + answerSeconds)
                            + " seconds, so OctoPrint cannot tell it from a restart; try again in a few seconds or stop it at the printer");
                return new Prepared(action, target, protocol, null, reading);
            }
            default:
                throw new Failure("INVALID_ARGUMENT", "Unknown printer action");
        }
    }

    private static void requireIdle(Protocol protocol, State state) throws Failure {
        Set<String> idle = protocol == Protocol.MOONRAKER ? Set.of("standby", "complete", "cancelled") : Set.of("standby");
        if (idle.contains(state.state())) return;
        if (Set.of("printing", "paused", "cancelling").contains(state.state()))
            throw new Failure("PRINTER_BUSY", "The printer is " + state.state() + "; wait until it is idle");
        throw new Failure("PRINTER_STATE_UNKNOWN", "The printer is not ready to print (" + state.text() + ")");
    }

    private static boolean identifiable(Protocol protocol, Job job) {
        if (job == null || job.identity().isEmpty() || job.id().isEmpty()) return false;
        return protocol == Protocol.MOONRAKER ? job.started() > 0 : job.elapsed() >= 0;
    }

    /** How far OctoPrint's whole-second print time may differ from the wall time that passed. */
    static final double PRINT_TIME_TOLERANCE_SECONDS = 5;

    /**
     * Whether an OctoPrint print had printed for longer than the tolerance plus [answerSeconds], the time
     * its state took to arrive: the printer may have restarted the same file while the answer travelled.
     * A print the confirmation could not tell from such a restart gets no stop card.
     */
    private static boolean pastRestartWindow(Job job, double answerSeconds) {
        return job.elapsed() > PRINT_TIME_TOLERANCE_SECONDS + answerSeconds;
    }

    /**
     * Whether [now] is still the print the card showed as [bound]. The two state reads lie at least
     * [minWaited] seconds apart (from the card read's last answer to this read's first request) and at
     * most [maxWaited] (from the card read's first request to this read's last answer).
     * Moonraker names the job. OctoPrint has no job id: the same origin and path from the same upload
     * must still be printing (a pause stops the print time, so it cannot be told apart) with a print
     * time that never went back and advanced with the wall time, within the tolerance. Any print that
     * started after the card's printer reading, such as a restart of the same file, has printed for at
     * most [maxWaited], so a print time not past that plus the tolerance is never cancelled.
     */
    static boolean sameJob(Protocol protocol, State bound, State now, double minWaited, double maxWaited) {
        Job before = bound.job(), after = now.job();
        if (!now.running() || !identifiable(protocol, before) || !identifiable(protocol, after)
                || !before.identity().equals(after.identity()) || !before.id().equals(after.id())) return false;
        if (protocol == Protocol.MOONRAKER) return before.started() == after.started();
        if (!bound.state().equals("printing") || !now.state().equals("printing")) return false;
        double printedBefore = before.elapsed(), printedNow = after.elapsed();
        if (printedNow < printedBefore || printedNow <= maxWaited + PRINT_TIME_TOLERANCE_SECONDS) return false;
        return printedNow >= printedBefore + minWaited - PRINT_TIME_TOLERANCE_SECONDS
                && printedNow <= printedBefore + maxWaited + PRINT_TIME_TOLERANCE_SECONDS;
    }

    private JSONObject upload(Prepared prepared, BooleanSupplier cancelled) throws Exception {
        String verified = transfer(prepared, cancelled);
        if (verified.equals("mismatch"))
            throw new Failure("PRINTER_CHECKSUM_MISMATCH", "The printer holds different bytes than Taku sent");
        return receipt(prepared).put("uploaded", true).put("verified", verified.equals("verified"));
    }

    /**
     * Uploads and checks the file, then reads the stored copy back and hashes it, and starts it only if
     * those are still the bytes on the card. Permission and the turn are checked again on each side of
     * the read-back, which can take long. Neither Moonraker nor OctoPrint can start a print on the
     * condition that the file is unchanged, so a change during the read-back, or between it and the start
     * request, can still go unseen: the protocols leave that race open.
     */
    private JSONObject print(Prepared prepared, BooleanSupplier cancelled, Permit permit) throws Exception {
        requireIdle(prepared.protocol, state(prepared.target, prepared.protocol, cancelled));
        permit.check();
        String verified = transfer(prepared, cancelled);
        if (verified.equals("mismatch"))
            throw new Failure("PRINTER_CHECKSUM_MISMATCH", "The printer holds different bytes than Taku sent; the print was not started");
        if (!verified.equals("verified"))
            throw new Failure("PRINTER_UPLOAD_UNVERIFIED", "The printer did not confirm the uploaded file's size and hash; the print was not started");
        requireIdle(prepared.protocol, state(prepared.target, prepared.protocol, cancelled));
        permit.check();
        if (cancelled.getAsBoolean()) throw new Failure("CANCELLED", "The turn stopped before the print started");
        readBack(prepared, cancelled);
        permit.check();
        if (cancelled.getAsBoolean()) throw new Failure("CANCELLED", "The turn stopped before the print started");
        String name = prepared.remoteName;
        Reply reply = prepared.protocol == Protocol.MOONRAKER
                ? write(prepared, "Starting the print", "/printer/print/start", new JSONObject().put("filename", name), cancelled)
                : write(prepared, "Starting the print", "/api/files/local/" + segment(name),
                        new JSONObject().put("command", "select").put("print", true), cancelled);
        if (reply.status() == 409) throw new Failure("PRINTER_BUSY", "The printer refused to start because it is busy");
        if (reply.status() != 200 && reply.status() != 204) throw unexpected(reply.status(), "start the print");
        return receipt(prepared).put("started", true);
    }

    /**
     * Streams the printer's stored copy of this action's file from the address the card named and hashes
     * it as it arrives, in chunks and never whole in memory. Connecting, waiting for the answer, every
     * read and closing the connection share one deadline, [readBackLimitMs] from now: the read-back fails
     * as soon as it passes, wherever it is waiting, and a read-back that ends past it fails too. Only a
     * complete HTTP 200 counts; the print is never started otherwise.
     */
    private void readBack(Prepared prepared, BooleanSupplier cancelled) throws Failure {
        Staged staged = prepared.staged;
        String path = (prepared.protocol == Protocol.MOONRAKER ? "/server/files/gcodes/" : "/downloads/files/local/") + segment(prepared.remoteName);
        Deadline deadline = new Deadline(clockMs.getAsLong() + readBackLimitMs, () -> new Failure("PRINTER_UPLOAD_UNVERIFIED",
                "Reading the file back from the printer took longer than " + readBackLimitMs / 1000 + " seconds; the print was not started"));
        Answer<Void> digest = (status, in) -> {
            if (status != 200 || in == null)
                throw new Failure("PRINTER_UPLOAD_UNVERIFIED", "The printer did not return the uploaded file (HTTP " + status + "); the print was not started");
            MessageDigest sha256 = sha256();
            byte[] buffer = new byte[CHUNK];
            long total = 0;
            while (true) {
                stillReading(deadline, cancelled);
                int n = in.read(buffer);
                stillReading(deadline, cancelled);
                if (n == -1) break;
                total += n;
                if (total > staged.size)
                    throw new Failure("PRINTER_FILE_CHANGED", "The printer now holds a larger file under this name than Taku sent; the print was not started");
                sha256.update(buffer, 0, n);
            }
            if (total != staged.size || !HexFormat.of().formatHex(sha256.digest()).equals(staged.sha256))
                throw new Failure("PRINTER_FILE_CHANGED", "The printer now holds different bytes under this name than Taku sent; the print was not started");
            return null;
        };
        try {
            send(prepared.target, "GET", path, null, 0, null, "application/octet-stream, */*", digest, deadline, cancelled);
        } catch (Unanswered lost) {
            throw new Failure("PRINTER_UPLOAD_UNVERIFIED", "The printer's copy of the file could not be read back; the print was not started");
        }
    }

    private void stillReading(Deadline deadline, BooleanSupplier cancelled) throws Failure {
        if (cancelled.getAsBoolean()) throw new Failure("CANCELLED", "The turn stopped before the print started");
        remaining(deadline);
    }

    /** The milliseconds left before [deadline]; its failure once none are. */
    private long remaining(Deadline deadline) throws Failure {
        long left = deadline.atMs() - clockMs.getAsLong();
        if (left <= 0) throw deadline.passed().get();
        return left;
    }

    private static MessageDigest sha256() throws Failure {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException unavailable) {
            throw new Failure("STORAGE_ERROR", "SHA-256 is unavailable");
        }
    }

    /** [name] as one URL path segment. Taku's remote names need no escaping; this keeps any name inside its segment. */
    private static String segment(String name) {
        return URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private JSONObject cancel(Prepared prepared, BooleanSupplier cancelled, Permit permit) throws Exception {
        Reading now = read(prepared.target, prepared.protocol, cancelled);
        double minWaited = (now.sentMs() - prepared.observedAnsweredMs) / 1000.0;
        double maxWaited = (now.answeredMs() - prepared.observedSentMs) / 1000.0;
        if (!sameJob(prepared.protocol, prepared.observed, now.state(), minWaited, maxWaited))
            throw new Failure("STALE_TARGET", "The print on the card is no longer the one running; nothing was cancelled");
        permit.check();
        if (cancelled.getAsBoolean()) throw new Failure("CANCELLED", "The turn stopped before the cancel was sent");
        Reply reply = prepared.protocol == Protocol.MOONRAKER
                ? write(prepared, "Cancelling the print", "/printer/print/cancel", new JSONObject(), cancelled)
                : write(prepared, "Cancelling the print", "/api/job", new JSONObject().put("command", "cancel"), cancelled);
        if (reply.status() == 409) throw new Failure("STALE_TARGET", "The printer had no print to cancel any more");
        if (reply.status() != 200 && reply.status() != 204) throw unexpected(reply.status(), "cancel the print");
        return receipt(prepared).put("cancelRequested", true);
    }

    /**
     * Sends a start or cancel. Its answer is classified by status before any body is read: 200 or 204
     * with no body or exactly one JSON object (see {@link #jsonBody}) is done; 401/403, 409 and other 4xx
     * are refusals whose body is never read; 3xx is refused as everywhere. Anything that cannot tell
     * whether the printer acted (a 5xx, another 2xx, a 2xx body that is not strict UTF-8, not exactly one
     * RFC 8259 JSON object or too large, a connection lost after it opened) is PRINT_OUTCOME_UNKNOWN.
     */
    private Reply write(Prepared prepared, String what, String path, JSONObject body, BooleanSupplier cancelled) throws Failure {
        byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
        try {
            return send(prepared.target, "POST", path, "application/json", bytes.length, out -> out.write(bytes),
                    "application/json", LanPrinter::writeAnswer, Deadline.NONE, cancelled);
        } catch (Unanswered unconfirmed) {
            throw outcomeUnknown(prepared, what, unconfirmed, cancelled);
        }
    }

    private static Reply writeAnswer(int status, InputStream in) throws IOException {
        if (status >= 500) throw new Unanswered("PRINTER_SERVER_ERROR", "the printer answered HTTP " + status);
        if (status < 200 || status >= 300) return new Reply(status, null);
        if (status != 200 && status != 204) throw new Unanswered("PRINTER_PROTOCOL_ERROR", "the printer answered HTTP " + status);
        try {
            return new Reply(status, jsonBody(in));
        } catch (Failure unreadable) {
            throw new Unanswered("PRINTER_PROTOCOL_ERROR", unreadable.getMessage());
        }
    }

    // A write whose outcome cannot be confirmed may still have happened: report what the printer shows once,
    // never retry. A connection that was never opened sent nothing and stays PRINTER_UNREACHABLE.
    private Failure outcomeUnknown(Prepared prepared, String what, Unanswered why, BooleanSupplier cancelled) {
        String seen;
        try {
            seen = "The printer now reports " + state(prepared.target, prepared.protocol, cancelled).state() + ".";
        } catch (Failure unreadable) {
            seen = "Its state could not be read.";
        }
        return new Failure("PRINT_OUTCOME_UNKNOWN", what + " was sent, but the printer's answer never arrived or could not be confirmed ("
                + why.getMessage() + "). " + seen + " Taku did not retry; check the printer before trying again");
    }

    private static JSONObject receipt(Prepared prepared) throws JSONException {
        JSONObject out = describe(prepared.target, prepared.protocol).put("action", prepared.action);
        if (!prepared.remotePath().isEmpty()) out.put("remotePath", prepared.remotePath());
        if (prepared.staged != null) out.put("size", prepared.staged.size).put("sha256", prepared.staged.sha256);
        return out;
    }

    /** Uploads the staged snapshot; answers verified, unverified or mismatch. */
    private String transfer(Prepared prepared, BooleanSupplier cancelled) throws Exception {
        Staged staged = prepared.staged;
        Multipart form = new Multipart();
        if (prepared.protocol == Protocol.MOONRAKER) {
            form.field("root", "gcodes").field("checksum", staged.sha256);
            form.file("file", prepared.remoteName, staged, cancelled);
            Reply reply = send(prepared.target, "POST", "/server/files/upload", form, cancelled);
            if (reply.status() == 422) return "mismatch";
            if (reply.status() == 409) throw new Failure("PRINTER_BUSY", "The printer refused the upload because it is busy");
            if (reply.status() != 200 && reply.status() != 201) throw unexpected(reply.status(), "upload the file");
            JSONObject item = result(reply.json()) == null ? null : result(reply.json()).optJSONObject("item");
            if (item == null || !prepared.remoteName.equals(item.optString("path")))
                throw new Failure("PRINTER_PROTOCOL_ERROR", "The printer did not confirm the uploaded file name");
            // Moonraker compared our SHA-256 with what it stored and would have answered 422 otherwise.
            return "verified";
        }
        form.file("file", prepared.remoteName, staged, cancelled).field("select", "false").field("print", "false");
        Reply reply = send(prepared.target, "POST", "/api/files/local", form, cancelled);
        if (reply.status() == 415) {
            if (staged.kind == Kind.STL)
                throw new Failure("PRINTER_SLICER_UNAVAILABLE", "This OctoPrint has no slicer for STL files; slice it into G-code first");
            throw new Failure("PRINTER_PROTOCOL_ERROR", "The printer refused this file type");
        }
        if (reply.status() == 409) throw new Failure("PRINTER_BUSY", "The printer refused the upload because it is busy");
        if (reply.status() != 200 && reply.status() != 201) throw unexpected(reply.status(), "upload the file");
        Reply metadata = send(prepared.target, "GET", "/api/files/local/" + segment(prepared.remoteName), null, cancelled);
        JSONObject file = metadata.status() == 200 ? metadata.json() : null;
        if (file == null || !file.has("size") || string(file, "hash").isEmpty()) return "unverified";
        boolean same = file.optLong("size", -1) == staged.size && staged.sha1.equalsIgnoreCase(string(file, "hash"));
        return same ? "verified" : "mismatch";
    }

    private static Failure unexpected(int status, String what) {
        return new Failure("PRINTER_PROTOCOL_ERROR", "The printer answered HTTP " + status + " when asked to " + what);
    }

    // ---------------------------------------------------------------- staged files

    private record Source(GeneratedFiles.FileRef file, Kind kind, String name) {}

    /** A snapshot of the user's file in broker-private storage, with the hashes the printers check. */
    final class Staged {
        final Path path;
        final Kind kind;
        final String name, sourcePath, sha256, sha1;
        final long size;
        private final StagingBudget.Reservation reservation;

        private Staged(StagingBudget.Reservation reservation, Kind kind, String name, String sourcePath, long size, String sha256, String sha1) {
            this.reservation = reservation;
            this.path = reservation.file;
            this.kind = kind;
            this.name = name;
            this.sourcePath = sourcePath;
            this.size = size;
            this.sha256 = sha256;
            this.sha1 = sha1;
        }

        /** Whether the file is still staged: neither released nor ended by {@link #releaseAll}. */
        boolean live() {
            return budget.live(reservation);
        }

        /** Deletes the file and returns its bytes to the budget; any later call does nothing. */
        void release() {
            if (budget.claim(reservation)) budget.settle(reservation, delete(path));
        }
    }

    /**
     * A name Taku controls and chooses anew for every prepared action, so printers never see the user's
     * file name and two actions never share a file on the printer: taku-, the content's SHA-256 prefix,
     * 96 random bits, and the type's extension.
     */
    private static String remoteName(Staged staged) {
        byte[] random = new byte[12];
        RANDOM.nextBytes(random);
        return "taku-" + staged.sha256.substring(0, 12) + "-" + HexFormat.of().formatHex(random) + (staged.kind == Kind.STL ? ".stl" : ".gcode");
    }

    /**
     * The bytes staged files may hold: [sessionLimit] for one conversation and [totalLimit] in all, with
     * files that could not be deleted still counted. Room is reserved before the first byte is copied and
     * tracked from then on. Its monitor is a leaf lock: it only counts and records, never touches a file
     * or the network and never calls back, and nothing else is locked while it is held.
     */
    static final class StagingBudget {
        private final long sessionLimit, totalLimit;
        private final Map<String, Long> byOwner = new HashMap<>();
        private final Set<Reservation> open = new HashSet<>();
        private long reserved, leftover;

        StagingBudget(long sessionLimit, long totalLimit) {
            this.sessionLimit = sessionLimit;
            this.totalLimit = totalLimit;
        }

        /**
         * Room for one file of [bytes] for [owner], to be written at [file]. It is copying until committed;
         * ended once released or once {@link #endAll} revoked it; claimed by the one caller that deletes
         * its file and settles it.
         */
        final class Reservation {
            final String owner;
            final long bytes;
            final Path file;
            private boolean copying = true, ended, claimed;

            private Reservation(String owner, long bytes, Path file) {
                this.owner = owner;
                this.bytes = bytes;
                this.file = file;
            }
        }

        synchronized Reservation reserve(String owner, long bytes, Path file) throws Failure {
            long mine = byOwner.getOrDefault(owner, 0L);
            if (mine + bytes > sessionLimit)
                throw new Failure("STORAGE_FULL", "This conversation's printer files waiting to run fill its " + mib(sessionLimit)
                        + " of staging; answer or cancel them first");
            if (reserved + leftover + bytes > totalLimit)
                throw new Failure("STORAGE_FULL", "Printer files waiting to run fill Taku's " + mib(totalLimit) + " of staging; try again later");
            Reservation reservation = new Reservation(owner, bytes, file);
            byOwner.put(owner, mine + bytes);
            reserved += bytes;
            open.add(reservation);
            return reservation;
        }

        private static String mib(long bytes) {
            return (bytes >> 20) + " MiB";
        }

        /** Whether a copy may still go on: false once {@link #endAll} revoked its reservation. */
        synchronized boolean copying(Reservation reservation) {
            return !reservation.ended;
        }

        /** Marks the copy complete; false when {@link #endAll} revoked it meanwhile, so it must not be used. */
        synchronized boolean commit(Reservation reservation) {
            if (reservation.ended) return false;
            reservation.copying = false;
            return true;
        }

        synchronized boolean live(Reservation reservation) {
            return !reservation.ended && !reservation.copying;
        }

        /** True for exactly one caller, which must then delete the file and {@link #settle} it. */
        synchronized boolean claim(Reservation reservation) {
            if (reservation.claimed) return false;
            reservation.claimed = reservation.ended = true;
            open.remove(reservation);
            return true;
        }

        /** Returns a claimed reservation's bytes; a file that could not be deleted keeps counting in the total. */
        synchronized void settle(Reservation reservation, boolean deleted) {
            long mine = byOwner.getOrDefault(reservation.owner, 0L) - reservation.bytes;
            if (mine > 0) byOwner.put(reservation.owner, mine);
            else byOwner.remove(reservation.owner);
            reserved -= reservation.bytes;
            if (!deleted) leftover += reservation.bytes;
        }

        /**
         * Revokes every reservation at once and claims the committed ones, which the caller deletes and
         * settles outside this lock. A copy still running sees its reservation ended at its next chunk or
         * at commit, and deletes and settles its own file.
         */
        synchronized List<Reservation> endAll() {
            List<Reservation> committed = new ArrayList<>();
            for (Reservation reservation : open) {
                reservation.ended = true;
                if (!reservation.copying) {
                    reservation.claimed = true;
                    committed.add(reservation);
                }
            }
            open.removeAll(committed);
            return committed;
        }

        /** The bytes of files a previous process left that could not be deleted. */
        synchronized void leftovers(long bytes) {
            leftover = bytes;
        }

        synchronized long used() {
            return reserved + leftover;
        }

        synchronized long used(String owner) {
            return byOwner.getOrDefault(owner, 0L);
        }
    }

    StagingBudget budget() {
        return budget;
    }

    private static boolean delete(Path file) {
        try {
            Files.deleteIfExists(file);
            return true;
        } catch (IOException kept) {
            return false;
        }
    }

    /** The longest attachment name the composer accepts, so the longest display_name. */
    static final int DISPLAY_NAME_LIMIT = 255;

    /**
     * The file a write names: an attachment of this conversation, or a file inside [workspace], this
     * conversation's printer workspace. Nothing else under the shared work/ or tmp/ is accepted.
     */
    private Source source(Object rawPath, Object rawDisplayName, Path workspace, Map<String, String> attachments) throws Failure {
        if (!(rawPath instanceof String path) || !(rawDisplayName instanceof String displayName))
            throw new Failure("INVALID_ARGUMENT", "path and display_name must be strings");
        if (displayName.length() > DISPLAY_NAME_LIMIT)
            throw new Failure("INVALID_ARGUMENT", "display_name is longer than " + DISPLAY_NAME_LIMIT + " characters");
        GeneratedFiles.FileRef file;
        try {
            file = files.agentFile(path, workspace, WORK_FILE_LIMIT, ATTACHMENT_LIMIT);
        } catch (NoSuchFileException missing) {
            throw new Failure("FILE_NOT_FOUND", "The file does not exist");
        } catch (IOException refused) {
            String code = refused.getMessage() != null && refused.getMessage().matches("[A-Z_]+") ? refused.getMessage() : "PATH_NOT_ALLOWED";
            throw new Failure(code, code.equals("INVALID_FILE_SIZE")
                    ? "The file is empty or larger than the limit (attachments 20 MB, workspace files 100 MB)"
                    : "The file must be a chat attachment of this conversation or a regular file inside this conversation's printer workspace "
                    + workspace + "; the shared /data/local/agentos/work and /data/local/agentos/tmp are refused");
        }
        String name = file.path().getFileName().toString();
        // An attachment is stored under a random UUID without its extension. Its type comes only from
        // the whole name the user's own message in this conversation gave that exact file, which
        // display_name must repeat. Only the card cuts it for display.
        if (files.attached(file)) {
            String submitted = attachments.get(file.path().toString());
            if (submitted == null)
                throw new Failure("ATTACHMENT_UNKNOWN", "No message in this conversation attached this file since Taku started; ask the user to attach the file again");
            if (!submitted.equals(displayName))
                throw new Failure("ATTACHMENT_NAME_MISMATCH", "display_name must be the attachment's file name exactly as the user's message gave it");
            name = submitted;
        }
        String extension = extension(name);
        Kind kind = GCODE.contains(extension) ? Kind.GCODE : extension.equals("stl") ? Kind.STL : null;
        if (kind == null) throw new Failure("FILE_TYPE_UNSUPPORTED", "Only G-code (.gcode, .gco, .g) or STL files can be sent to a printer");
        return new Source(file, kind, name);
    }

    private static String extension(String name) {
        int dot = name.lastIndexOf('.');
        return dot <= 0 || dot == name.length() - 1 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    /** Copies [source] into staging for [owner], within the budget reserved before its first byte. */
    private Staged stage(Source source, String owner, BooleanSupplier cancelled) throws Failure {
        long size = source.file().size();
        StagingBudget.Reservation reservation = budget.reserve(owner, size, stagingRoot.resolve(UUID.randomUUID() + ".part"));
        Path dest = reservation.file;
        boolean kept = false;
        try {
            stagingDirectory();
            MessageDigest sha256 = MessageDigest.getInstance("SHA-256"), sha1 = MessageDigest.getInstance("SHA-1");
            ByteArrayOutputStream head = new ByteArrayOutputStream();
            boolean text = true;
            long total = 0;
            try (InputStream in = files.read(source.file());
                 OutputStream out = Channels.newOutputStream(Files.newByteChannel(dest,
                         Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS),
                         PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))))) {
                byte[] buffer = new byte[CHUNK];
                int n;
                while ((n = in.read(buffer)) != -1) {
                    if (cancelled.getAsBoolean()) throw new Failure("CANCELLED", "The turn stopped while the file was being prepared");
                    if (!budget.copying(reservation)) throw new Failure("CANCELLED", "Taku stopped preparing printer files");
                    total += n;
                    if (total > size) throw new Failure("FILE_CHANGED", "The file changed while it was being read; try again");
                    sha256.update(buffer, 0, n);
                    sha1.update(buffer, 0, n);
                    if (head.size() < SNIFF_BYTES) head.write(buffer, 0, Math.min(n, SNIFF_BYTES - head.size()));
                    // Every chunk, not only the start: G-code is text to its last byte.
                    text = text && text(buffer, n);
                    if (!text && source.kind() == Kind.GCODE)
                        throw new Failure("FILE_NOT_GCODE", "The file contains binary data or control characters, so it is not G-code text");
                    out.write(buffer, 0, n);
                }
            }
            if (total != size) throw new Failure("FILE_CHANGED", "The file changed while it was being read; try again");
            files.unchanged(source.file());
            checkContent(source.kind(), head.toByteArray(), text, size);
            HexFormat hex = HexFormat.of();
            Staged staged = new Staged(reservation, source.kind(), source.name(), source.file().path().toString(), size,
                    hex.formatHex(sha256.digest()), hex.formatHex(sha1.digest()));
            if (!budget.commit(reservation)) throw new Failure("CANCELLED", "Taku stopped preparing printer files");
            kept = true;
            return staged;
        } catch (Failure failure) {
            throw failure;
        } catch (IOException changed) {
            String code = changed.getMessage() != null && changed.getMessage().equals("ARTIFACT_CHANGED") ? "FILE_CHANGED" : "STORAGE_ERROR";
            throw new Failure(code, code.equals("FILE_CHANGED") ? "The file changed while it was being read; try again" : "The file could not be prepared for the printer");
        } catch (Exception unavailable) {
            throw new Failure("STORAGE_ERROR", "The file could not be prepared for the printer");
        } finally {
            // An uncommitted copy is never claimed by releaseAll: this is the one place that deletes its file.
            if (!kept && budget.claim(reservation)) budget.settle(reservation, delete(dest));
        }
    }

    /** Whether [n] bytes hold no NUL or other control character than tab, line feed and carriage return. */
    private static boolean text(byte[] buffer, int n) {
        for (int i = 0; i < n; i++) {
            int b = buffer[i] & 0xFF;
            if (b < 0x20 && b != '\n' && b != '\r' && b != '\t' || b == 0x7F) return false;
        }
        return true;
    }

    // G-code is text with G/M/T commands; stage() refused a G-code file with any control byte while
    // reading it ([text] says the whole file passed text()). STL is binary, or ASCII text starting "solid".
    private static void checkContent(Kind kind, byte[] head, boolean text, long size) throws Failure {
        if (kind == Kind.GCODE) {
            for (String line : new String(head, StandardCharsets.ISO_8859_1).split("\r?\n")) {
                int comment = line.indexOf(';');
                if (GCODE_COMMAND.matcher(comment < 0 ? line : line.substring(0, comment)).matches()) return;
            }
            throw new Failure("FILE_NOT_GCODE", "The file has no G-code commands near its start; slice the model into G-code first");
        }
        if (size >= 84 && head.length >= 84) {
            long triangles = (head[80] & 0xFFL) | (head[81] & 0xFFL) << 8 | (head[82] & 0xFFL) << 16 | (head[83] & 0xFFL) << 24;
            if (84 + 50 * triangles == size && triangles > 0) return;
        }
        String ascii = new String(head, StandardCharsets.ISO_8859_1).stripLeading();
        if (text && ascii.startsWith("solid") && ascii.contains("facet")) return;
        throw new Failure("FILE_NOT_STL", "The file is not an STL model");
    }

    private void stagingDirectory() throws IOException {
        if (!Files.exists(stagingRoot, LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectories(stagingRoot.getParent());
            try {
                Files.createDirectory(stagingRoot, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            } catch (java.nio.file.FileAlreadyExistsException concurrent) {
                // Checked below.
            }
        }
        if (!Files.isDirectory(stagingRoot, LinkOption.NOFOLLOW_LINKS) || !stagingRoot.toRealPath().equals(stagingRoot))
            throw new IOException("STORAGE_ERROR");
    }

    /**
     * Ends every staged file: the runtime closed, so no card that held one can be confirmed. The budget
     * revokes them all under its lock first, so a copy still running cannot register its file afterwards;
     * the files are deleted outside it.
     */
    void releaseAll() {
        for (StagingBudget.Reservation ended : budget.endAll()) budget.settle(ended, delete(ended.file));
    }

    /**
     * Deletes files a previous broker process staged: no card that held them survives a restart. The
     * bytes of any it cannot delete stay counted against the total budget.
     */
    void removeLeftovers() {
        if (!Files.isDirectory(stagingRoot, LinkOption.NOFOLLOW_LINKS)) return;
        List<Path> children = new ArrayList<>();
        try (DirectoryStream<Path> listing = Files.newDirectoryStream(stagingRoot)) {
            listing.forEach(children::add);
        } catch (IOException | DirectoryIteratorException unlisted) {
            // What was listed is still removed; a later stage refuses a directory it cannot use.
        }
        budget.leftovers(undeletable(children));
    }

    /**
     * Deletes each regular file of [children] and answers the bytes of those that stay. One child that
     * cannot be read or deleted never keeps the others from being deleted and counted: a child whose type
     * and size cannot be read is left alone and counts as {@link #WORK_FILE_LIMIT}, more than any staged file holds.
     */
    static long undeletable(List<Path> children) {
        long kept = 0;
        for (Path child : children) {
            BasicFileAttributes attributes;
            try {
                attributes = Files.readAttributes(child, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            } catch (NoSuchFileException gone) {
                continue;
            } catch (IOException unreadable) {
                kept += WORK_FILE_LIMIT;
                continue;
            }
            if (attributes.isRegularFile() && !delete(child)) kept += attributes.size();
        }
        return kept;
    }

    // ---------------------------------------------------------------- HTTP

    /** A multipart/form-data body with a known length, so the file streams without buffering. */
    private static final class Multipart {
        private final String boundary;
        private final List<byte[]> before = new ArrayList<>(), after = new ArrayList<>();
        private Staged file;
        private BooleanSupplier cancelled;
        private byte[] fileHeader;

        Multipart() {
            byte[] random = new byte[12];
            RANDOM.nextBytes(random);
            boundary = "taku-" + HexFormat.of().formatHex(random);
        }

        Multipart field(String name, String value) {
            (file == null ? before : after).add(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + name
                    + "\"\r\n\r\n" + value + "\r\n").getBytes(StandardCharsets.UTF_8));
            return this;
        }

        Multipart file(String name, String remoteName, Staged staged, BooleanSupplier cancelled) {
            this.file = staged;
            this.cancelled = cancelled;
            fileHeader = ("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + name + "\"; filename=\""
                    + remoteName + "\"\r\nContent-Type: application/octet-stream\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
            return this;
        }

        String contentType() { return "multipart/form-data; boundary=" + boundary; }

        private byte[] closing() { return ("--" + boundary + "--\r\n").getBytes(StandardCharsets.US_ASCII); }

        long length() {
            long total = fileHeader.length + file.size + 2 + closing().length;
            for (byte[] part : before) total += part.length;
            for (byte[] part : after) total += part.length;
            return total;
        }

        void write(OutputStream out) throws IOException {
            for (byte[] part : before) out.write(part);
            out.write(fileHeader);
            long written = 0;
            try (InputStream in = Files.newInputStream(file.path, LinkOption.NOFOLLOW_LINKS)) {
                byte[] buffer = new byte[CHUNK];
                int n;
                while ((n = in.read(buffer)) != -1) {
                    if (cancelled.getAsBoolean()) throw new Failure("CANCELLED", "The turn stopped during the upload");
                    written += n;
                    if (written > file.size) throw new Failure("FILE_CHANGED", "The staged file changed");
                    out.write(buffer, 0, n);
                }
            }
            if (written != file.size) throw new Failure("FILE_CHANGED", "The staged file changed");
            out.write("\r\n".getBytes(StandardCharsets.US_ASCII));
            for (byte[] part : after) out.write(part);
            out.write(closing());
        }
    }

    private Reply send(Target target, String method, String path, Multipart form, BooleanSupplier cancelled) throws Failure {
        return form == null ? send(target, method, path, null, 0, null, "application/json", LanPrinter::jsonAnswer, Deadline.NONE, cancelled)
                : send(target, method, path, form.contentType(), form.length(), form::write, "application/json", LanPrinter::jsonAnswer,
                        Deadline.NONE, cancelled);
    }

    // A 2xx must be empty or one JSON object; an error body that is not one is ignored.
    private static Reply jsonAnswer(int status, InputStream in) throws IOException {
        try {
            return new Reply(status, jsonBody(in));
        } catch (Failure unreadable) {
            if (status >= 200 && status < 300) throw unreadable;
            return new Reply(status, null);
        }
    }

    /**
     * The one way a request reaches a printer: [target] passes the network guard again, no proxy, no
     * redirect, no API key. [answer] reads the body of any status but 3xx, 401 and 403. Without a
     * [deadline] the exchange runs here within the fixed timeouts. With one, the timeouts are cut to the
     * time left, the exchange runs on {@link #DEADLINED}, and this thread waits for it only until the
     * deadline: then the connection is closed from yet another thread (on Android that ends a read blocked
     * on it at once; a host JVM's read ends at its own timeout) and the deadline's failure is thrown. An
     * exchange that ends past the deadline, its closing or a deep sleep included, fails the same way.
     */
    private <T> T send(Target target, String method, String path, String contentType, long length, Body body,
                       String accept, Answer<T> answer, Deadline deadline, BooleanSupplier cancelled) throws Failure {
        // Every connection passes the one guard again: no request reaches an address it did not admit.
        Target checked = validateTarget(target.host(), target.port());
        if (cancelled.getAsBoolean()) throw new Failure("CANCELLED", "The turn stopped; nothing more was sent to the printer");
        long remaining = remaining(deadline);
        HttpURLConnection connection;
        try {
            connection = (HttpURLConnection) new URL("http", checked.host(), checked.port(), path).openConnection(Proxy.NO_PROXY);
            connection.setRequestMethod(method);
        } catch (IOException invalid) {
            throw new Failure("PRINTER_UNREACHABLE", "The printer address cannot be opened");
        }
        connection.setConnectTimeout((int) Math.min(connectTimeoutMs, remaining));
        connection.setReadTimeout((int) Math.min(readTimeoutMs, remaining));
        if (deadline == Deadline.NONE) return exchange(connection, checked, contentType, length, body, accept, answer, deadline);
        // Opening the connection took time too: the wait is cut to what is left now, not when it began.
        long left = remaining(deadline);
        Future<T> running = DEADLINED.submit(() -> exchange(connection, checked, contentType, length, body, accept, answer, deadline));
        try {
            T answered = running.get(left, TimeUnit.MILLISECONDS);
            remaining(deadline);
            return answered;
        } catch (TimeoutException late) {
            throw deadline.passed().get();
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new Failure("CANCELLED", "The turn stopped; nothing more was sent to the printer");
        } catch (ExecutionException failed) {
            Throwable cause = failed.getCause();
            if (cause instanceof Failure failure) throw failure;
            if (cause instanceof RuntimeException unchecked) throw unchecked;
            if (cause instanceof Error error) throw error;
            throw new Failure("PRINTER_PROTOCOL_ERROR", "The printer's answer could not be read");
        } finally {
            if (!running.isDone()) {
                DEADLINED.execute(connection::disconnect);
                running.cancel(true);
            }
        }
    }

    private <T> T exchange(HttpURLConnection connection, Target checked, String contentType, long length, Body body,
                           String accept, Answer<T> answer, Deadline deadline) throws Failure {
        try {
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            connection.setRequestProperty("Accept", accept);
            if (body != null) {
                connection.setDoOutput(true);
                connection.setFixedLengthStreamingMode(length);
                connection.setRequestProperty("Content-Type", contentType);
            }
            try {
                connection.connect();
            } catch (IOException unreachable) {
                throw new Failure("PRINTER_UNREACHABLE", "The printer at " + checked.label() + " did not accept a connection");
            }
            int status;
            try {
                if (body != null) try (OutputStream out = connection.getOutputStream()) { body.write(out); }
                remaining(deadline);
                status = connection.getResponseCode();
            } catch (Failure failure) {
                throw failure;
            } catch (IOException lost) {
                throw unanswered(checked, lost);
            }
            if (status >= 300 && status < 400)
                throw new Failure("PRINTER_REDIRECT_REFUSED", "The printer answered with a redirect, which Taku does not follow");
            if (status == 401 || status == 403)
                throw new Failure("PRINTER_AUTH_REQUIRED", "This printer requires an API key. Taku only works with printers on the local network that need no key; never paste a key into the chat");
            try (InputStream in = status >= 400 ? connection.getErrorStream() : connection.getInputStream()) {
                return answer.read(status, in);
            } catch (Failure failure) {
                throw failure;
            } catch (IOException lost) {
                throw unanswered(checked, lost);
            }
        } finally {
            connection.disconnect();
        }
    }

    // Once the connection is open the request may have reached the printer, whatever ended the exchange.
    private static Unanswered unanswered(Target target, IOException lost) {
        return lost instanceof SocketTimeoutException
                ? new Unanswered("PRINTER_TIMEOUT", "The printer at " + target.label() + " did not answer in time")
                : new Unanswered("PRINTER_UNREACHABLE", "The connection to the printer at " + target.label() + " was lost");
    }

    /**
     * A body of at most RESPONSE_LIMIT bytes that is strict UTF-8 and, unless it is empty or only JSON
     * whitespace, exactly one RFC 8259 JSON object (null for an empty body).
     */
    private static JSONObject jsonBody(InputStream in) throws IOException {
        String text = in == null ? "" : bounded(in);
        return StrictJson.blank(text) ? null : strictObject(text);
    }

    private static String bounded(InputStream in) throws IOException {
        byte[] data = in.readNBytes(RESPONSE_LIMIT + 1);
        if (data.length > RESPONSE_LIMIT) throw new Failure("PRINTER_PROTOCOL_ERROR", "The printer's answer was too large");
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(data)).toString();
        } catch (CharacterCodingException malformed) {
            throw new Failure("PRINTER_PROTOCOL_ERROR", "The printer's answer was not valid UTF-8");
        }
    }

    // Parsed only once StrictJson accepted it: org.json's own tokener also takes unquoted, single-quoted and commented text.
    private static JSONObject strictObject(String text) throws Failure {
        try {
            if (StrictJson.object(text)) return new JSONObject(text);
        } catch (JSONException invalid) {
            // Refused below.
        }
        throw new Failure("PRINTER_PROTOCOL_ERROR", "The printer's answer was not one valid JSON object");
    }

    /**
     * RFC 8259's grammar, checked without building anything: one JSON object between optional whitespace,
     * with only double-quoted strings and their escapes, RFC 8259 numbers, true, false and null, nested at
     * most {@link #JSON_DEPTH_LIMIT} deep. Unquoted names or values, single quotes, comments, trailing
     * commas and anything after the object are refused.
     */
    static final class StrictJson {
        private final String text;
        private int at;

        private StrictJson(String text) {
            this.text = text;
        }

        static boolean blank(String text) {
            return text.chars().allMatch(StrictJson::whitespace);
        }

        static boolean object(String text) {
            StrictJson json = new StrictJson(text);
            json.space();
            if (json.peek() != '{' || !json.value(1)) return false;
            json.space();
            return json.at == text.length();
        }

        private static boolean whitespace(int c) {
            return c == ' ' || c == '\t' || c == '\n' || c == '\r';
        }

        private char peek() {
            return at < text.length() ? text.charAt(at) : 0;
        }

        private boolean take(char c) {
            if (peek() != c) return false;
            at++;
            return true;
        }

        private void space() {
            while (at < text.length() && whitespace(text.charAt(at))) at++;
        }

        private boolean value(int depth) {
            switch (peek()) {
                case '{': return depth <= JSON_DEPTH_LIMIT && members(depth);
                case '[': return depth <= JSON_DEPTH_LIMIT && elements(depth);
                case '"': return string();
                case 't': return literal("true");
                case 'f': return literal("false");
                case 'n': return literal("null");
                default: return number();
            }
        }

        private boolean members(int depth) {
            at++;
            space();
            if (take('}')) return true;
            do {
                space();
                if (peek() != '"' || !string()) return false;
                space();
                if (!take(':')) return false;
                space();
                if (!value(depth + 1)) return false;
                space();
            } while (take(','));
            return take('}');
        }

        private boolean elements(int depth) {
            at++;
            space();
            if (take(']')) return true;
            do {
                space();
                if (!value(depth + 1)) return false;
                space();
            } while (take(','));
            return take(']');
        }

        private boolean string() {
            at++;
            while (at < text.length()) {
                char c = text.charAt(at++);
                if (c == '"') return true;
                if (c < 0x20) return false;
                if (c != '\\') continue;
                if (take('u')) {
                    for (int i = 0; i < 4; i++, at++) if (!hex(peek())) return false;
                } else if (at == text.length() || "\"\\/bfnrt".indexOf(text.charAt(at++)) < 0) {
                    return false;
                }
            }
            return false;
        }

        private static boolean hex(char c) {
            return c >= '0' && c <= '9' || c >= 'a' && c <= 'f' || c >= 'A' && c <= 'F';
        }

        private boolean literal(String word) {
            if (!text.startsWith(word, at)) return false;
            at += word.length();
            return true;
        }

        // -? (0 | [1-9][0-9]*) (. [0-9]+)? ([eE] [+-]? [0-9]+)?
        private boolean number() {
            take('-');
            if (!take('0') && digits() == 0) return false;
            if (take('.') && digits() == 0) return false;
            if (take('e') || take('E')) {
                if (!take('+')) take('-');
                return digits() > 0;
            }
            return true;
        }

        private int digits() {
            int start = at;
            while (at < text.length() && text.charAt(at) >= '0' && text.charAt(at) <= '9') at++;
            return at - start;
        }
    }

    private static JSONObject okJson(Reply reply, String what) throws Failure {
        if (reply.status() != 200 || reply.json() == null) throw unexpected(reply.status(), "report its " + what);
        return reply.json();
    }

    // Moonraker wraps its HTTP answers in {"result": ...}.
    private static JSONObject result(JSONObject json) {
        if (json == null) return null;
        JSONObject wrapped = json.optJSONObject("result");
        return wrapped != null ? wrapped : json;
    }

    // Android's optString answers "null" for a JSON null; a missing or non-text field is empty here.
    private static String string(JSONObject object, String key) {
        return object != null && object.opt(key) instanceof String value ? value : "";
    }

    private static void exact(JSONObject args, Set<String> keys) throws Failure {
        boolean same = args != null && args.length() == keys.size();
        for (String key : keys) same = same && args.has(key);
        if (!same)
            throw new Failure("INVALID_ARGUMENT", "Expected exactly these arguments: " + String.join(", ", keys.stream().sorted().toList()));
    }

    /** Printer-supplied text, cut to [max] printable characters before it reaches a card or the model. */
    static String plain(String text, int max) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < text.length() && out.length() < max; i++) {
            char c = text.charAt(i);
            if (!Character.isISOControl(c)) out.append(c);
        }
        return out.toString();
    }
}
