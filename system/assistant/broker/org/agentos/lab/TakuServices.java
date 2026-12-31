package org.agentos.lab;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.net.ConnectException;
import java.net.HttpURLConnection;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.net.SocketFactory;
import org.agentos.assistant.ClawJobs;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Broker-owned gateway client for Taku Proxy services ({@code https://worker.taku.ai/service/...}).
 *
 * <p>Uses {@link TakuProxyRelay#socketTokens()} so the user's Supabase JWT stays inside
 * {@code taku_broker} and never crosses the SELinux boundary into {@code taku_agent_worker}.
 * Upload files are staged into broker-exclusive storage ({@code /data/local/agentos/private/service-uploads},
 * labeled {@code taku_secret_file}) prior to user confirmation so digests cannot diverge from
 * transmitted bytes. Artifact writes stage downloads inside broker-exclusive storage first, then
 * publish via stable-anchor {@link SecureDirectoryStream} traversal with inode pinning and
 * non-overwriting {@code CREATE_NEW | NOFOLLOW_LINKS} writes (zero temporary files or unlinks
 * inside shared {@code saveDir}). Every HTTPS download hop uses only public addresses the broker
 * validated: it connects to them directly, or asks the trusted loopback HTTP proxy to tunnel to them
 * (a proxy configured to rewrite destinations decides the final address itself).
 */
final class TakuServices {
    static final int RODIN_CREDITS = 108;
    static final int MAX_JSON_BODY_BYTES = 32 * 1024;
    // A Rodin key must fit in the /status body even at six JSON bytes per escaped character.
    private static final int MAX_SUBSCRIPTION_KEY_CHARS = 4096;
    static final long DEFAULT_CALL_DEADLINE_MS = 180_000L;
    private static final long MIN_CALL_DEADLINE_MS = 1_000L;
    private static final int CONNECT_TIMEOUT_MS = 15_000;
    // The turn's cancel flag offers no callback, so a download lease samples it at this interval.
    private static final long LEASE_WATCH_MS = 100L;
    // Behind the proxy, artifact hosts resolve over DNS-over-HTTPS. An IP-literal resolver needs no
    // lookup of its own, and its certificate covers that address.
    private static final String DOH_RESOLVER = "https://1.1.1.1/dns-query";
    private static final byte[] DOH_RESOLVER_ADDRESS = {1, 1, 1, 1};
    private static final Pattern DOH_IPV4 = Pattern.compile(
            "(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(\\.(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3}");
    private static final int MAX_DOH_ANSWER_BYTES = 64 * 1024;
    private static final int DNS_NXDOMAIN = 3;
    private static final int DNS_TYPE_A = 1;
    private static final int READ_TIMEOUT_MS = 150_000;
    private static final int DOCS_TIMEOUT_MS = 30_000;
    private static final int DOWNLOAD_TIMEOUT_MS = 120_000;
    private static final int PUBLIC_CONNECT_TIMEOUT_MS = 2_000;
    private static final int PUBLIC_READ_TIMEOUT_MS = 3_000;
    private static final int MAX_JSON_RESPONSE_BYTES = 256 * 1024;
    private static final int MAX_DOCS_BYTES = 64 * 1024;
    static final long MAX_UPLOAD_BYTES = 24L * 1024 * 1024;
    private static final long MAX_DOWNLOAD_FILE_BYTES = 128L * 1024 * 1024;
    private static final int MAX_UPLOAD_FILES = 8;
    private static final int MAX_DOWNLOAD_FILES = 10;
    private static final int MAX_REDIRECTS = 3;
    private static final int MAX_ACTIVE_STAGES = 32;
    private static final int MAX_RECEIPTS = 64;
    private static final int RECEIPT_SETTLEMENT_HEADROOM_BYTES = 512;
    private static final int MAX_ACCOUNT_SUB_CHARS = 256;
    static final int MAX_RECEIPT_JOURNAL_BYTES = 256 * 1024;
    static final long DEFAULT_STAGE_TTL_NANOS = TimeUnit.MINUTES.toNanos(15);
    private static final Set<PosixFilePermission> DIR_0700 = PosixFilePermissions.fromString("rwx------");
    private static final Set<PosixFilePermission> FILE_0600 = PosixFilePermissions.fromString("rw-------");

    static final ScheduledThreadPoolExecutor DEADLINE_WATCHER = singleThreadTimer("taku-service-deadline");
    // Separate from DEADLINE_WATCHER: sampling a cancel flag may wait on a lock, and must never
    // delay any deadline abort.
    static final ScheduledThreadPoolExecutor LEASE_WATCHER = singleThreadTimer("taku-service-lease");

    private static final ExecutorService DNS_EXECUTOR = new ThreadPoolExecutor(
            0, 4, 30L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(16),
            r -> {
                Thread t = new Thread(r, "taku-service-dns");
                t.setDaemon(true);
                return t;
            });

    private static final Pattern SERVICE_ID = Pattern.compile("[a-z0-9][a-z0-9_-]{0,63}");
    private static final Pattern REQUEST_ID = Pattern.compile("[A-Za-z0-9._:~-]{1,240}");
    private static final String CLAW_ID_PREFIX = "taku-claw-";
    private static final String CLAW_DOWNLOAD_ONLY = "clawDownloadOnly";
    private static final Pattern CLAW_INPUT = Pattern.compile(
            "claw[.][A-Za-z0-9]{8}/input/([1-8])[.]png(?:[.]vinyl-v1/figure-([a-f0-9]{64})-([a-f0-9]{64})[.]png)?");
    private static final Pattern TASK_UUID = Pattern.compile("[A-Za-z0-9._-]{1,160}");
    private static final Pattern RODIN_UUID = Pattern.compile(
            "(?i)[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}");
    private static final String RODIN_SUBMITTED =
            "Submitted. Please check progress via /api/v2/status and get download link via /api/v2/download";
    private static final Pattern FIELD_NAME = Pattern.compile("[A-Za-z0-9_.-]{1,80}");
    // Redact the entire query string of any HTTP/HTTPS URL (allowing RFC 3986 sub-delims such as
    // apostrophe '\'' in URL paths and queries) so no signed token format can leak.
    private static final Pattern ANY_URL_QUERY = Pattern.compile("(?i)(https?://[^\\s\"<>?#]+)\\?[^\\s\"<>#]*");

    interface DnsResolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    /** Opens {@code uri} to one of {@code addresses}, creating its TCP sockets with {@code sockets}. */
    interface DownloadConnector {
        HttpURLConnection open(URI uri, List<InetAddress> addresses, SocketFactory sockets) throws Exception;
    }

    interface DirectorySyncer {
        void sync(Path dir, boolean requireDurable) throws IOException;
    }

    static final class Failure extends IOException {
        final String code;
        int status;
        // Only a typed Rodin rejection with its own committed journal entry can set this.
        RodinReason rodinReason;
        JSONArray saved;
        JSONArray incomplete;
        // Private, process-local proof of the exact settlement. Never exposed via OpenAccess.
        private transient JSONObject downloadOnlyReceipt;
        private transient RodinPollShape downloadOnlyShape;

        String pollKeyShape() {
            return downloadOnlyShape == null ? "" : downloadOnlyShape.name();
        }

        Failure(String code, String message) {
            super(message);
            this.code = code;
        }
    }

    enum RodinReason { IMAGE, INCOMPLETE, CAPACITY, CREDIT, REQUEST, AMBIGUOUS, UNSPECIFIED }

    // Only a single, exact image error code may isolate one item. Conflicting fields,
    // free text, partial bodies and unknown errors must never authorize more work.
    private static RodinReason rodinReason(BoundedBytes body, HttpURLConnection conn, String type) {
        if (body.truncated || body.bytes.length>8192 || conn.getHeaderField("Content-Range")!=null
                || conn.getHeaderField("X-Taku-Credits-Charged")!=null
                || conn.getHeaderField("Retry-After")!=null) return RodinReason.AMBIGUOUS;
        String text=decodeStrictUtf8OrNull(body.bytes,false);
        if (text==null || text.isBlank()) return RodinReason.UNSPECIFIED;
        if (isJsonContentType(type) && parseStrictJsonAny(text,true) instanceof JSONObject json
                && json.length()==1 && json.opt("error") instanceof String code
                && Set.of("unsupported_image_format","invalid_image_format","corrupt_image").contains(code))
            return RodinReason.IMAGE;
        // These are non-authorizing, value-free diagnostic hints only.
        String hint=text.toLowerCase(Locale.ROOT).replace('_',' ').replace('-',' ');
        if (hint.contains("credit") || hint.contains("funds") || hint.contains("balance")
                || hint.contains("payment") || hint.contains("subscription")) return RodinReason.CREDIT;
        if (hint.contains("concurren") || hint.contains("parallelism") || hint.contains("too many")
                || hint.contains("rate limit") || hint.contains("quota") || hint.contains("capacity"))
            return RodinReason.CAPACITY;
        if (hint.contains("incomplete") || hint.contains("truncated") || hint.contains("数据不完整"))
            return RodinReason.INCOMPLETE;
        if (hint.contains("multipart") || hint.contains("parameter") || hint.contains("invalid request")
                || hint.contains("execution header")) return RodinReason.REQUEST;
        return RodinReason.UNSPECIFIED;
    }

    // Fixed, value-free diagnostics. Never attach the response, key, its length, or a hash.
    private enum RodinPollShape {
        JOBS_MISSING, JOBS_NULL, JOBS_WRONG_TYPE, KEY_MISSING, KEY_NULL, KEY_EMPTY,
        KEY_WRONG_TYPE, KEY_INVALID, KEY_OVERSIZED, KEY_VALID;

        boolean downloadOnlyCandidate() {
            return this == JOBS_MISSING || this == JOBS_NULL || this == KEY_MISSING
                    || this == KEY_NULL || this == KEY_EMPTY || this == KEY_OVERSIZED;
        }
    }

    private static RodinPollShape rodinPollShape(JSONObject rodin) {
        if (!rodin.has("jobs")) return RodinPollShape.JOBS_MISSING;
        if (rodin.isNull("jobs")) return RodinPollShape.JOBS_NULL;
        JSONObject jobs = rodin.optJSONObject("jobs");
        if (jobs == null) return RodinPollShape.JOBS_WRONG_TYPE;
        if (!jobs.has("subscription_key")) return RodinPollShape.KEY_MISSING;
        if (jobs.isNull("subscription_key")) return RodinPollShape.KEY_NULL;
        Object raw = jobs.opt("subscription_key");
        if (!(raw instanceof String)) return RodinPollShape.KEY_WRONG_TYPE;
        String key = (String) raw;
        if (key.isEmpty()) return RodinPollShape.KEY_EMPTY;
        // Do not trim. Check even an oversized token before considering UUID-only recovery.
        if (key.length() > MAX_JSON_RESPONSE_BYTES) return RodinPollShape.KEY_INVALID;
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            if (Character.isISOControl(c) || Character.isWhitespace(c) || Character.isSpaceChar(c)
                    || Character.getType(c) == Character.FORMAT) return RodinPollShape.KEY_INVALID;
        }
        return key.length() > MAX_SUBSCRIPTION_KEY_CHARS ? RodinPollShape.KEY_OVERSIZED : RodinPollShape.KEY_VALID;
    }

    private static boolean rodinError(JSONObject obj) {
        if (obj == null) return false;
        if (obj.has("error") || obj.has("errors") || obj.has("error_code") || obj.has("errorCode")
                || (obj.has("success") && !Boolean.TRUE.equals(obj.opt("success")))
                || (obj.has("ok") && !Boolean.TRUE.equals(obj.opt("ok")))) return true;
        Object status = obj.opt("status");
        return status instanceof String && ((String) status).trim().matches(
                "(?i)error|failed|failure|rejected|denied|declined|cancell?ed|aborted|expired");
    }

    // Rodin v2 also returns an informational message on successful submissions. Accept
    // only the observed receipt shape. An arbitrary message with a UUID is ambiguous.
    private static boolean rodinSubmittedNotice(JSONObject rodin, JSONObject jobs, RodinPollShape shape) {
        if (shape != RodinPollShape.KEY_OVERSIZED || jobs == null || jobs.length() != 2
                || (rodin.has("prompt") && !(rodin.opt("prompt") instanceof String))
                || (rodin.has("submit_time") && !(rodin.opt("submit_time") instanceof String))
                || !RODIN_SUBMITTED.equals(rodin.opt("message"))) return false;
        for (Iterator<String> it = rodin.keys(); it.hasNext();) {
            switch (it.next()) {
                case "message", "uuid", "jobs", "consumed", "prompt", "submit_time", "success", "ok" -> {}
                default -> { return false; }
            }
        }
        Object consumed = rodin.opt("consumed");
        if (!(consumed instanceof Number)) return false;
        double credits = ((Number) consumed).doubleValue();
        if (!Double.isFinite(credits) || credits <= 0) return false;
        JSONArray ids = jobs.optJSONArray("uuids");
        if (ids == null || ids.length() == 0) return false;
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < ids.length(); i++) {
            Object id = ids.opt(i);
            if (!(id instanceof String) || !RODIN_UUID.matcher((String) id).matches()
                    || !seen.add(((String) id).toLowerCase(Locale.ROOT))) return false;
        }
        return true;
    }

    private static final class RodinPollKeyUnavailable extends IOException {
        final RodinPollShape shape;

        RodinPollKeyUnavailable(RodinPollShape shape) {
            super("Hyper3D /rodin polling unavailable, poll_key_shape=" + shape.name());
            this.shape = shape;
        }
    }

    /** Zero-I/O parsed intent used to enforce permission modes before staging files or fetching tokens. */
    static final class CallIntent {
        final String service;
        final String method;
        final String path;
        final boolean free;
        final boolean writesDisk;
        final boolean uploadsFiles;

        CallIntent(String service, String method, String path, boolean free, boolean writesDisk, boolean uploadsFiles) {
            this.service = service;
            this.method = method;
            this.path = path;
            this.free = free;
            this.writesDisk = writesDisk;
            this.uploadsFiles = uploadsFiles;
        }
    }

    static final class UploadFile {
        final String field;
        final String sourcePath;
        final String filename;
        final String contentType;
        final long length;
        final String sha256;
        final File stagedFile;
        /** The staged bytes open as an image; the name and declared content type say nothing about it. */
        final boolean image;

        UploadFile(
                String field,
                String sourcePath,
                String filename,
                String contentType,
                long length,
                String sha256,
                File stagedFile,
                boolean image) {
            this.field = field;
            this.sourcePath = sourcePath;
            this.filename = filename;
            this.contentType = contentType;
            this.length = length;
            this.sha256 = sha256;
            this.stagedFile = stagedFile;
            this.image = image;
        }
    }

    static final class PreparedCall {
        final String service;
        final String method;
        final String path;
        final Map<String, String> query;
        final String jsonBody;
        final Map<String, String> fields;
        final List<UploadFile> files;
        final ResolvedPath saveDir;
        final String requestId;
        final String explicitRequestId;
        final String multipartBoundary;
        final boolean free;
        final boolean writesDisk;
        final boolean uploadsFiles;
        final String pin;
        final String accountSub;
        final String accountLabel;
        final String initialAccessToken;
        final String stageId;
        final long deadlineMs;

        PreparedCall(
                String service,
                String method,
                String path,
                Map<String, String> query,
                String jsonBody,
                Map<String, String> fields,
                List<UploadFile> files,
                ResolvedPath saveDir,
                String requestId,
                String explicitRequestId,
                String multipartBoundary,
                boolean free,
                String pin,
                String accountSub,
                String accountLabel,
                String initialAccessToken,
                String stageId,
                long deadlineMs) {
            this.service = service;
            this.method = method;
            this.path = path;
            this.query = query;
            this.jsonBody = jsonBody;
            this.fields = fields;
            this.files = files;
            this.saveDir = saveDir;
            this.requestId = requestId;
            this.explicitRequestId = explicitRequestId == null ? "" : explicitRequestId;
            this.multipartBoundary = multipartBoundary;
            this.free = free;
            this.writesDisk = saveDir != null;
            this.uploadsFiles = !files.isEmpty();
            this.pin = pin;
            this.accountSub = accountSub;
            this.accountLabel = accountLabel;
            this.initialAccessToken = initialAccessToken;
            this.stageId = stageId;
            this.deadlineMs = deadlineMs;
        }

        /**
         * What the confirmation card says this call costs. Only the standard Rodin form (tier
         * Gen-2.5-High, no add-ons, no query) has a known price; other tiers, add-ons and other
         * billable endpoints can cost more, so the card names no number for them.
         */
        Estimate estimate() {
            if (free) return new Estimate("Free (0 credits)", "");
            boolean standardRodin = isRodinEndpoint(service, method, path) && query.isEmpty()
                    && "Gen-2.5-High".equals(fields.get("tier")) && !fields.containsKey("addons");
            return standardRodin ? new Estimate(RODIN_CREDITS + " credits", "~$0.30") : new Estimate("Billed in Taku credits", "");
        }
    }

    /** An estimated cost in Taku credits, and in US dollars when the price is known (else empty). */
    record Estimate(String credits, String usd) {
        String text() {
            return usd.isEmpty() ? credits : credits + " (" + usd + ")";
        }
    }

    private static final class PinnedRoot {
        final String aliasPrefix;
        final Path configuredPath;
        final Path anchorDir;
        final List<String> anchorSegments;
        volatile Path resolvedCanonical;
        volatile Object pinnedFileKey;
        volatile Object pinnedAnchorKey;

        PinnedRoot(File dir) {
            String raw = dir.getPath().replaceAll("/+$", "");
            this.aliasPrefix = raw.isEmpty() ? "/" : raw;
            this.configuredPath = Paths.get(this.aliasPrefix);
            // Anchor /data/local/agentos/{work,tmp} at /data/local/agentos (0750 system:shell,
            // taku_data_file, owned and readable by taku_broker).
            if ("/data/local/agentos/work".equals(this.aliasPrefix)) {
                this.anchorDir = Paths.get("/data/local/agentos");
                this.anchorSegments = Collections.singletonList("work");
            } else if ("/data/local/agentos/tmp".equals(this.aliasPrefix)) {
                this.anchorDir = Paths.get("/data/local/agentos");
                this.anchorSegments = Collections.singletonList("tmp");
            } else {
                this.anchorDir = null;
                this.anchorSegments = Collections.emptyList();
            }
            pinNowIfPresent();
        }

        private synchronized void pinNowIfPresent() {
            if (resolvedCanonical != null && pinnedFileKey != null
                    && (anchorDir == null || pinnedAnchorKey != null)) {
                return;
            }
            try {
                if (anchorDir != null && pinnedAnchorKey == null && Files.isDirectory(anchorDir)) {
                    Path realAnchor = anchorDir.toRealPath();
                    BasicFileAttributes anchorAttrs = Files.readAttributes(
                            realAnchor, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    if (anchorAttrs.isDirectory() && !anchorAttrs.isSymbolicLink()) {
                        pinnedAnchorKey = anchorAttrs.fileKey();
                    }
                }
                if (resolvedCanonical == null && Files.isDirectory(configuredPath)) {
                    Path real = configuredPath.toRealPath();
                    BasicFileAttributes attrs = Files.readAttributes(real, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    if (attrs.isDirectory() && !attrs.isSymbolicLink()) {
                        resolvedCanonical = real;
                        pinnedFileKey = attrs.fileKey();
                    }
                }
            } catch (IOException ignored) {
            }
        }

        Path canonicalRoot() throws Failure {
            pinNowIfPresent();
            Path cached = resolvedCanonical;
            if (cached == null) {
                throw new Failure("PATH_NOT_ALLOWED", "Allowed root directory is unavailable: " + aliasPrefix);
            }
            verifyRootIdentity(cached);
            return cached;
        }

        void verifyRootIdentity(Path currentPath) throws Failure {
            Object expected = pinnedFileKey;
            if (expected == null) return;
            try {
                BasicFileAttributes attrs = Files.readAttributes(currentPath, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (!attrs.isDirectory() || attrs.isSymbolicLink() || !expected.equals(attrs.fileKey())) {
                    throw new Failure("PATH_NOT_ALLOWED", "Allowed root directory identity changed");
                }
            } catch (Failure f) {
                throw f;
            } catch (IOException io) {
                throw new Failure("PATH_NOT_ALLOWED", "Allowed root directory is unavailable");
            }
        }

        String canonicalPrefix() {
            pinNowIfPresent();
            Path cached = resolvedCanonical;
            if (cached == null) return null;
            String s = cached.toString().replaceAll("/+$", "");
            return s.isEmpty() ? "/" : s;
        }
    }

    static final class ResolvedPath {
        final PinnedRoot root;
        final List<String> segments;
        final String displayPath;

        ResolvedPath(PinnedRoot root, List<String> segments, String displayPath) {
            this.root = root;
            this.segments = segments;
            this.displayPath = displayPath;
        }
    }

    private static final class StagedSession {
        final File directory;
        final List<UploadFile> files;
        final long createdNanos;
        volatile boolean inUse;

        StagedSession(File directory, List<UploadFile> files) {
            this.directory = directory;
            this.files = files;
            this.createdNanos = System.nanoTime();
        }
    }

    private final String workerBase;
    private final TakuProxyRelay.TokenSupplier tokens;
    private final List<PinnedRoot> allowedRoots;
    private final File stagingRoot;
    private final File receiptsFile;
    private final boolean allowLoopbackDownloads;
    private final DnsResolver dnsResolver;
    private final DownloadConnector downloadConnector;
    private final PhoneNetwork network;
    private final long stageTtlNanos;
    private final Map<String, StagedSession> activeStages = new ConcurrentHashMap<>();
    private final LinkedHashMap<String, JSONObject> recentReceipts = new LinkedHashMap<>();
    private final Map<String, String> inFlightDispatches = new HashMap<>();
    private final Object stagingRootLock = new Object();
    private volatile boolean stagingRootReady;
    volatile DirectorySyncer directorySyncer = TakuServices::syncDirectoryDefault;
    volatile Runnable testAfterPublishCopyHook;
    volatile Runnable testBeforeDigestFinalizeHook;

    private static volatile TakuServices shared;

    static TakuServices shared() {
        TakuServices current = shared;
        if (current == null) {
            synchronized (TakuServices.class) {
                current = shared;
                if (current == null) {
                    shared = current = new TakuServices(
                            TakuProxyRelay.DEFAULT_WORKER_BASE,
                            TakuProxyRelay.socketTokens(),
                            defaultAllowedRoots(),
                            defaultStagingRoot(),
                            false,
                            InetAddress::getAllByName,
                            null);
                }
            }
        }
        return current;
    }

    static void setSharedForTest(TakuServices instance) {
        synchronized (TakuServices.class) {
            shared = instance;
        }
    }

    static List<File> defaultAllowedRoots() {
        return Arrays.asList(
                new File("/data/local/agentos/work"),
                new File("/data/local/agentos/tmp"));
    }

    static File defaultStagingRoot() {
        return new File("/data/local/agentos/private/service-uploads");
    }

    TakuServices(
            String workerBase,
            TakuProxyRelay.TokenSupplier tokens,
            List<File> allowedRoots,
            File stagingRoot,
            boolean allowLoopbackDownloads,
            DnsResolver dnsResolver,
            DownloadConnector downloadConnector) {
        this(workerBase, tokens, allowedRoots, stagingRoot, allowLoopbackDownloads, dnsResolver,
                downloadConnector, DEFAULT_STAGE_TTL_NANOS, PhoneNetwork.SYSTEM);
    }

    TakuServices(
            String workerBase,
            TakuProxyRelay.TokenSupplier tokens,
            List<File> allowedRoots,
            File stagingRoot,
            boolean allowLoopbackDownloads,
            DnsResolver dnsResolver,
            DownloadConnector downloadConnector,
            long stageTtlNanos,
            PhoneNetwork network) {
        this.network = network;
        this.workerBase = workerBase.replaceAll("/+$", "");
        this.tokens = tokens;
        this.allowedRoots = new ArrayList<>();
        for (File root : allowedRoots) {
            this.allowedRoots.add(new PinnedRoot(root));
        }
        this.stagingRoot = stagingRoot;
        this.receiptsFile = stagingRoot != null && stagingRoot.getParentFile() != null
                ? new File(stagingRoot.getParentFile(), "service-receipts.json")
                : null;
        this.allowLoopbackDownloads = allowLoopbackDownloads;
        this.dnsResolver = dnsResolver != null ? dnsResolver : InetAddress::getAllByName;
        this.downloadConnector = downloadConnector != null
                ? downloadConnector
                : (allowLoopbackDownloads ? TakuServices::openLoopbackDownload : TakuServices::openPinnedHttps);
        this.stageTtlNanos = Math.max(1L, stageTtlNanos);
        cleanupOrphanedStagesOnStartup();
        loadReceipts();
    }

    /** Endpoints on worker.taku.ai that carry zero Taku credit charge. */
    static boolean isFreeEndpoint(String service, String method, String path) {
        if ("hyper3d".equals(service) && "POST".equals(method)) {
            return "/status".equals(path) || "/download".equals(path);
        }
        return false;
    }

    /** Endpoints whose JSON response carries short-lived signed CDN URLs that must be downloaded by broker. */
    static boolean isArtifactDownloadEndpoint(String service, String method, String path) {
        return "hyper3d".equals(service) && "POST".equals(method) && "/download".equals(path);
    }

    static boolean isRodinEndpoint(String service, String method, String path) {
        return "hyper3d".equals(service) && "POST".equals(method) && "/rodin".equals(path);
    }

    /** Validates endpoint identity and side-effect flags without reading files or fetching tokens. */
    static CallIntent inspectIntent(JSONObject input) throws Failure {
        if (input == null) throw new Failure("INVALID_ARGUMENT", "Input object required");
        String service = requireServiceId(optStringStrict(input, "service", ""));
        String method = optStringStrict(input, "method", "POST").trim().toUpperCase(Locale.ROOT);
        if (!"POST".equals(method) && !"GET".equals(method)) {
            throw new Failure("INVALID_ARGUMENT", "method must be GET or POST");
        }
        String path = requireServicePath(service, optStringStrict(input, "path", ""));
        boolean free = isFreeEndpoint(service, method, path);
        boolean writesDisk = !optStringStrict(input, "saveDir", "").trim().isEmpty();
        boolean uploadsFiles = hasFiles(input.opt("files"));
        return new CallIntent(service, method, path, free, writesDisk, uploadsFiles);
    }

    JSONObject control(JSONObject input) throws Exception {
        return control(input, () -> false);
    }

    JSONObject control(JSONObject input, BooleanSupplier cancelled) throws Exception {
        if (input == null) throw new Failure("INVALID_ARGUMENT", "Input object required");
        String action = optStringStrict(input, "action", "").trim();
        switch (action) {
            case "catalog":
                return catalog(optStringStrict(input, "query", ""), input.optInt("limit", 25));
            case "docs":
                return docs(optStringStrict(input, "service", ""));
            case "receipts":
                return listReceipts(optStringStrict(input, "requestId", ""));
            case "call":
                return executeCall(
                        input,
                        input.optBoolean("confirmed", false),
                        optStringStrict(input, "pin", ""),
                        optStringStrict(input, "stageId", ""),
                        cancelled, Delivery.GENERIC);
            default:
                throw new Failure("UNSUPPORTED_SERVICE_ACTION", "Unknown takuService action: " + action);
        }
    }

    /**
     * Validates inputs, stages attached upload files into broker-exclusive storage, computes exact
     * digests, and binds an immutable confirmation {@code pin}.
     */
    PreparedCall prepareCall(JSONObject input, boolean retainStage, BooleanSupplier cancelled) throws Exception {
        long deadlineMs = parseDeadlineMs(input);
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(deadlineMs);
        return prepareCallWithDeadline(input, retainStage, deadlineNanos, deadlineMs, cancelled, Delivery.GENERIC);
    }

    /** Check the staged snapshot, not the original path that could change while the card is open. */
    PreparedCall prepareBatchMember(JSONObject input, BooleanSupplier cancelled) throws Exception {
        long deadlineMs = parseDeadlineMs(input);
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(deadlineMs);
        Delivery delivery = VINYL_SERVICE.equals(input.optString("service")) ? Delivery.VINYL : Delivery.RODIN;
        PreparedCall prepared = prepareCallWithDeadline(input, true, deadline, deadlineMs, cancelled, delivery);
        try {
            if (prepared.files.size() != 1 || !matchesRodinImageHeader(prepared.files.get(0))) {
                throw new Failure("INVALID_ARGUMENT", "Expected a PNG, JPEG, or WebP image matching its extension");
            }
            return prepared;
        } catch (Exception error) {
            releaseStage(prepared.stageId);
            throw error;
        }
    }

    // Keep in sync with ClawJobs. Only inputs in the dedicated workspace use stable billing
    // IDs. Ordinary media tools still issue independent, explicitly confirmed requests.
    private String clawRequestId(Delivery delivery, String clawJob, String account, String service, String method,
            String path, Map<String, String> fields, List<UploadFile> files, long deadline,
            BooleanSupplier cancelled) throws Exception {
        for (UploadFile image : files) {
            if (!image.sourcePath.contains("/claw.")) continue;
            ResolvedPath source = parseUnderRoot(image.sourcePath, true);
            List<String> segments = source.segments;
            if (segments.size() < 3 || !segments.get(0).matches("claw[.][A-Za-z0-9]{8}")
                    || !"input".equals(segments.get(1))) continue;
            Matcher input = CLAW_INPUT.matcher(String.join("/", segments));
            if (delivery == Delivery.GENERIC || files.size() != 1 || !input.matches()
                    || (delivery == Delivery.VINYL) != (input.group(2) == null)) {
                throw new Failure("INVALID_ARGUMENT", "Use vinyl_batch for a claw sticker and rodin_batch for its figure");
            }
            String owner = sha256String(account);
            String workspace = source.root.canonicalRoot().resolve(segments.get(0)).toString();
            if (!owner.equals(clawMetadata(workspace + "/owner", image, deadline, cancelled))) {
                throw new Failure("STALE_CONFIRMATION", "Claw workspace belongs to a different account");
            }
            String manifest = clawMetadata(workspace + "/input.tsv", image, deadline, cancelled);
            ClawJobs.Generation generation = ClawJobs.generation(Path.of(workspace),owner,manifest);
            if ((!clawJob.isEmpty() || !"reuse".equals(generation.mode)) && !generation.jobId.equals(clawJob))
                throw new Failure("STALE_CONFIRMATION", "Use claw_start on the selected generation");
            if ("models".equals(generation.mode) && delivery == Delivery.VINYL)
                throw new Failure("INVALID_ARGUMENT", "Model-only generation requires a saved figure");
            String[] rows = manifest.split("\n");
            int index = Integer.parseInt(input.group(1));
            String original = delivery == Delivery.VINYL ? image.sha256 : input.group(2);
            if (index > rows.length || rows.length > 8 || !rows[index - 1].equals(index + "\t" + original)
                    || (delivery == Delivery.RODIN && !image.sha256.equals(input.group(3)))) {
                throw new Failure("INVALID_ARGUMENT", "Claw input digest changed");
            }

            // The tool controls all keys and values. Sort keys explicitly for consistent Android
            // and host hashes, including the full vinyl prompt and every generation parameter.
            JSONObject parameters = delivery == Delivery.VINYL
                    ? new JSONObject(fields.get("settings")) : new JSONObject(fields);
            StringBuilder recipe = new StringBuilder("vinyl-v1|").append(method).append('|').append(service).append(path);
            TreeSet<String> keys = new TreeSet<>();
            for (Iterator<String> it = parameters.keys(); it.hasNext();) keys.add(it.next());
            for (String key : keys) recipe.append('\n').append(key).append('=').append(parameters.get(key));
            return CLAW_ID_PREFIX + generation.keyFor(sha256String(recipe.toString()),image.sha256);
        }
        return null;
    }

    // Read workspace metadata through the same rooted, no-symlink traversal as the staged image.
    private String clawMetadata(String source, UploadFile image, long deadline, BooleanSupplier cancelled)
            throws Exception {
        File snapshot = new File(image.stagedFile.getParentFile(), "metadata-" + UUID.randomUUID());
        try {
            copySourceToStage(parseUnderRoot(source, true), snapshot, 8192, deadline, cancelled);
            return new String(Files.readAllBytes(snapshot.toPath()), StandardCharsets.UTF_8).trim();
        } finally {
            snapshot.delete();
        }
    }

    // The general receipt list is a bounded LRU. Spilling a claw entry must never make an
    // old, uncertain charge look like a fresh request. Keep only broker-private metadata.
    private Path archivePath(String id) throws Failure {
        if (receiptsFile == null || !id.matches(CLAW_ID_PREFIX + "[0-9a-f]{64}"))
            throw new Failure("STORAGE_ERROR", "Invalid claw receipt path");
        return receiptsFile.toPath().resolveSibling(id + ".json");
    }

    private JSONObject clawReceiptLocked(String account, String id) throws Failure {
        JSONObject recent = recentReceipts.get(receiptKey(account,id));
        if (recent != null) return recent;
        Path path = archivePath(id);
        if (Files.notExists(path,LinkOption.NOFOLLOW_LINKS)) return null;
        try {
            if (!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS) || Files.size(path)>MAX_RECEIPT_JOURNAL_BYTES)
                throw new IOException();
            JSONObject receipt = new JSONObject(new String(Files.readAllBytes(path),StandardCharsets.UTF_8));
            if (!id.equals(receipt.opt("requestId"))) throw new IOException();
            return account.equals(receipt.opt("accountSub")) ? receipt : null;
        } catch (Exception e) {
            throw new Failure("STORAGE_ERROR","Claw receipt unavailable. Do not retry this paid request.");
        }
    }

    private void archiveEvictionsLocked(Map<String,JSONObject> retained) throws Failure {
        for (Map.Entry<String,JSONObject> entry : recentReceipts.entrySet()) {
            JSONObject old = entry.getValue();
            String id = old.optString("requestId");
            if (retained.containsKey(entry.getKey()) || !id.matches(CLAW_ID_PREFIX + "[0-9a-f]{64}")) continue;
            Path path = archivePath(id);
            File tmp = new File(path.getParent().toFile(),".claw-" + UUID.randomUUID() + ".tmp");
            try {
                createFile0600(tmp);
                try (FileOutputStream out = new FileOutputStream(tmp)) {
                    out.write(old.toString().getBytes(StandardCharsets.UTF_8));
                    out.getFD().sync();
                }
                if (!tmp.renameTo(path.toFile())) throw new IOException();
                directorySyncer.sync(path.getParent(), true);
            } catch (Exception e) {
                throw new Failure("STORAGE_ERROR","Cannot preserve earlier claw billing receipts");
            } finally { tmp.delete(); }
        }
    }

    private void checkClawReceiptLocked(String account, String id) throws Failure {
        if (id.startsWith(CLAW_ID_PREFIX) && clawReceiptLocked(account,id) != null) {
            throw new Failure("REQUEST_CONFLICT", "A paid receipt exists. Check list_receipts with request_id="
                    + id + " and do not resubmit.");
        }
    }

    private static boolean matchesRodinImageHeader(UploadFile file) throws IOException {
        byte[] h = new byte[12];
        int n = 0;
        try (InputStream in = Files.newInputStream(file.stagedFile.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            while (n < h.length) {
                int read = in.read(h, n, h.length - n);
                if (read <= 0) break;
                n += read;
            }
        }
        switch (file.contentType) {
            case "image/png":
                return n >= 8 && h[0] == (byte) 0x89 && h[1] == 'P' && h[2] == 'N' && h[3] == 'G'
                        && h[4] == 13 && h[5] == 10 && h[6] == 26 && h[7] == 10;
            case "image/jpeg":
                return n >= 3 && h[0] == (byte) 0xff && h[1] == (byte) 0xd8 && h[2] == (byte) 0xff;
            case "image/webp":
                return n == 12 && h[0] == 'R' && h[1] == 'I' && h[2] == 'F' && h[3] == 'F'
                        && h[8] == 'W' && h[9] == 'E' && h[10] == 'B' && h[11] == 'P';
            default:
                return false;
        }
    }

    PreparedCall prepareCall(JSONObject input) throws Exception {
        return prepareCall(input, false, () -> false);
    }

    private PreparedCall prepareCallWithDeadline(
            JSONObject input,
            boolean retainStage,
            long deadlineNanos,
            long deadlineMs,
            BooleanSupplier cancelled,
            Delivery delivery) throws Exception {
        checkDeadlineAndCancelled(deadlineNanos, cancelled, "Timed out preparing service request");
        String service = requireServiceId(optStringStrict(input, "service", ""));
        String method = optStringStrict(input, "method", "POST").trim().toUpperCase(Locale.ROOT);
        if (!"POST".equals(method) && !"GET".equals(method)) {
            throw new Failure("INVALID_ARGUMENT", "method must be GET or POST");
        }
        String path = requireServicePath(service, optStringStrict(input, "path", ""));
        if (input.has("saveTo") && !input.isNull("saveTo") && !optStringStrict(input, "saveTo", "").isBlank()) {
            throw new Failure("UNSUPPORTED_PARAMETER", "Use saveDir instead of saveTo");
        }

        Map<String, String> query = parseStringMap(input.opt("query"), "query", 32, 2048);
        String jsonBody = null;
        if (input.has("body") && !input.isNull("body")) {
            Object rawBody = input.get("body");
            if (rawBody instanceof JSONObject || rawBody instanceof JSONArray) {
                jsonBody = rawBody.toString();
            } else if (rawBody instanceof String) {
                String rawStr = (String) rawBody;
                if (!isOnlyJsonWhitespace(rawStr)) jsonBody = rawStr;
            } else {
                throw new Failure("INVALID_ARGUMENT", "body must be a JSON object, array, or string");
            }
            if (jsonBody != null && jsonBody.getBytes(StandardCharsets.UTF_8).length > MAX_JSON_BODY_BYTES) {
                throw new Failure("PAYLOAD_TOO_LARGE", "JSON body exceeds 32 KiB UTF-8 limit");
            }
        }

        Map<String, String> fields = parseStringMap(input.opt("fields"), "fields", 64, 16_384);
        String rawSaveDir = optStringStrict(input, "saveDir", "").trim();
        ResolvedPath saveDir = rawSaveDir.isEmpty() ? null : parseUnderRoot(rawSaveDir, false);

        String explicitRequestId = optStringStrict(input, "requestId", "").trim();
        String requestId;
        if (explicitRequestId.isEmpty()) {
            requestId = "taku-os-" + UUID.randomUUID();
            if (delivery != Delivery.GENERIC) explicitRequestId = requestId;
        } else {
            if (!REQUEST_ID.matcher(explicitRequestId).matches()) {
                throw new Failure("INVALID_ARGUMENT", "Invalid requestId");
            }
            requestId = explicitRequestId;
        }

        boolean free = isFreeEndpoint(service, method, path);
        if (free) {
            jsonBody = validateFreeEndpointContract(service, path, query, jsonBody, fields, input.opt("files"), saveDir);
        } else if (jsonBody != null && parseStrictJsonContainer(jsonBody) == null) {
            throw new Failure("INVALID_ARGUMENT", "Malformed JSON body");
        }

        if ("GET".equals(method) && (jsonBody != null || !fields.isEmpty() || hasFiles(input.opt("files")))) {
            throw new Failure("INVALID_ARGUMENT", "GET requests cannot include body, fields, or files");
        }
        if (jsonBody != null && (!fields.isEmpty() || hasFiles(input.opt("files")))) {
            throw new Failure("INVALID_ARGUMENT", "body cannot be combined with multipart fields or files");
        }

        String existingStageId = optStringStrict(input, "stageId", "").trim();
        List<UploadFile> files;
        String stageId = "";
        File ownedStageDir = null;

        if (!existingStageId.isEmpty()) {
            StagedSession staged = activeStages.get(existingStageId);
            if (staged == null) {
                throw new Failure("STALE_CONFIRMATION", "Staged upload snapshot expired; ask the user to confirm again");
            }
            synchronized (staged) {
                if (System.nanoTime() - staged.createdNanos > stageTtlNanos) {
                    releaseStage(existingStageId);
                    throw new Failure("STALE_CONFIRMATION", "Staged upload snapshot expired; ask the user to confirm again");
                }
                staged.inUse = true;
            }
            files = reverifyStagedUploads(staged.files, deadlineNanos, cancelled);
            stageId = existingStageId;
        } else if (hasFiles(input.opt("files"))) {
            pruneExpiredStages();
            String newStageId = UUID.randomUUID().toString();
            File dir = createStageDirectory(newStageId);
            ownedStageDir = dir;
            try {
                files = stageUploadFiles(input.opt("files"), dir, deadlineNanos, cancelled);
            } catch (Exception failed) {
                deleteTreeQuietly(dir);
                throw failed;
            }
            if (retainStage) {
                if (activeStages.size() >= MAX_ACTIVE_STAGES) {
                    deleteTreeQuietly(dir);
                    throw new Failure("STORAGE_ERROR", "Too many pending staged service uploads");
                }
                activeStages.put(newStageId, new StagedSession(dir, files));
                stageId = newStageId;
                ownedStageDir = null;
            }
        } else {
            files = Collections.emptyList();
        }

        try {
            TakuProxyRelay.TokenResult tok = fetchTokenWithBudget(
                    false, deadlineNanos, cancelled, "Timed out preparing service request");
            if (tok.accessToken == null) throw signedOut(tok);
            String accountSub = requireJwtSubject(tok.accessToken);
            String accountLabel = jwtEmail(tok.accessToken);
            if (!free) {
                String clawId = clawRequestId(delivery, input.optString("clawJob"), accountSub, service, method, path, fields, files,
                        deadlineNanos, cancelled);
                if (clawId != null) {
                    if (!existingStageId.isEmpty() && !clawId.equals(explicitRequestId)) {
                        throw new Failure("STALE_CONFIRMATION", "The confirmed claw request changed");
                    }
                    // Bind the same ID to the pin, approval UI, submission and receipt. Only a typed
                    // batch can allocate this namespace, even if a caller knows the expected digest.
                    requestId = explicitRequestId = clawId;
                    if (retainStage) {
                        synchronized (recentReceipts) {
                            checkClawReceiptLocked(accountSub, requestId);
                        }
                    }
                } else if (explicitRequestId.startsWith(CLAW_ID_PREFIX)) {
                    throw new Failure("INVALID_ARGUMENT", "Reserved claw request ID");
                }
            }
            String pin = computePin(
                    accountSub, service, method, path, query, jsonBody, fields, files, saveDir, explicitRequestId);
            String boundary = "----TakuOSService" + UUID.randomUUID().toString().replace("-", "");
            if (ownedStageDir != null) {
                String transientId = "tmp-" + UUID.randomUUID();
                StagedSession transientSession = new StagedSession(ownedStageDir, files);
                transientSession.inUse = true;
                activeStages.put(transientId, transientSession);
                stageId = transientId;
                ownedStageDir = null;
            }
            return new PreparedCall(
                    service, method, path, query, jsonBody, fields, files, saveDir,
                    requestId, explicitRequestId, boundary, free, pin, accountSub, accountLabel,
                    tok.accessToken, stageId, deadlineMs);
        } catch (Exception e) {
            if (ownedStageDir != null) deleteTreeQuietly(ownedStageDir);
            if (retainStage && !stageId.isEmpty() && existingStageId.isEmpty()) releaseStage(stageId);
            throw e;
        }
    }

    void releaseStage(String stageId) {
        if (stageId == null || stageId.isEmpty()) return;
        StagedSession removed = activeStages.remove(stageId);
        if (removed != null) deleteTreeQuietly(removed.directory);
    }

    void releaseAllStages() {
        for (String id : new ArrayList<>(activeStages.keySet())) {
            releaseStage(id);
        }
    }

    // Broker only. A batch member must use a previously bound upload; never replay a POST,
    // even if the gateway says the account token needs refreshing.
    JSONObject submitRodinMember(JSONObject input, String pin, String stageId, BooleanSupplier cancelled)
            throws Exception {
        CallIntent intent = inspectIntent(input);
        if (!"hyper3d".equals(intent.service) || !"POST".equals(intent.method) || !"/rodin".equals(intent.path)
                || stageId.isEmpty() || !stageId.equals(input.optString("stageId"))) {
            throw new Failure("STALE_CONFIRMATION", "Invalid batch member");
        }
        return executeCall(input, true, pin, stageId, cancelled, Delivery.RODIN);
    }

    // A paid result with a missing or oversized polling key can still be downloaded by UUID.
    // Receipt text alone is insufficient: require the very object committed by THIS dispatch.
    String downloadOnlyRodinUuid(Exception error, String account, String requestId) {
        if (!(error instanceof Failure) || !"PAID_SAVE_FAILED".equals(((Failure) error).code)) return "";
        JSONObject entry = ((Failure) error).downloadOnlyReceipt;
        if (entry == null || account == null || !account.equals(entry.opt("accountSub"))
                || !requestId.equals(entry.opt("requestId")) || !"hyper3d".equals(entry.opt("service"))
                || !"POST".equals(entry.opt("method")) || !"/rodin".equals(entry.opt("path"))
                || !"save_failed".equals(entry.opt("state")) || entry.optInt("httpStatus") != 201
                || !"PAID_SAVE_FAILED".equals(entry.opt("errorCode")) || entry.has("duplicateAttempts")
                || entry.has("saved") || entry.has("incomplete")) return "";
        try {
            if (!account.equals(resolveLocalAccountSubject())) return "";
        } catch (Exception unavailable) {
            return "";
        }
        synchronized (recentReceipts) {
            if (recentReceipts.get(receiptKey(account, requestId)) != entry) return "";
            return sanitizeReceiptUuid(entry.opt("taskUuid"));
        }
    }

    // Only a typed, confirmed batch can select this transport. Generic call/body limits stay intact.
    private enum Delivery { GENERIC, RODIN, VINYL }
    static final String VINYL_SERVICE = "nano_banana_pro_edit";
    static final String VINYL_PATH = "/edit/generate";
    static final int VINYL_LIMIT = 4 * 1024 * 1024;

    JSONObject submitVinylMember(JSONObject input, String pin, String stageId, BooleanSupplier cancelled)
            throws Exception {
        CallIntent intent = inspectIntent(input);
        if (!VINYL_SERVICE.equals(intent.service) || !"POST".equals(intent.method)
                || !VINYL_PATH.equals(intent.path) || !intent.writesDisk || !intent.uploadsFiles
                || stageId.isEmpty() || !stageId.equals(input.optString("stageId"))) {
            throw new Failure("STALE_CONFIRMATION", "Invalid figure request");
        }
        return executeCall(input, true, pin, stageId, cancelled, Delivery.VINYL);
    }

    // Assemble only after the approval pin, live account and staged image were reverified.
    // The base64 never goes through the model, confirmation snapshot, or local receipt.
    private static byte[] vinylBody(PreparedCall call, long deadline, BooleanSupplier cancelled) throws Exception {
        if (call.files.size() != 1 || call.fields.size() != 1 || !call.fields.containsKey("settings")
                || call.saveDir == null || !call.query.isEmpty() || call.jsonBody != null) {
            throw new Failure("INVALID_ARGUMENT", "Expected one local sticker and pinned settings");
        }
        UploadFile image = call.files.get(0);
        if (image.length > VINYL_LIMIT || !"image_urls".equals(image.field) || !matchesRodinImageHeader(image)) {
            throw new Failure("INVALID_ARGUMENT", "Expected one image up to 4 MiB");
        }
        BoundedBytes bytes = readBounded(Files.newInputStream(image.stagedFile.toPath(), LinkOption.NOFOLLOW_LINKS),
                VINYL_LIMIT, deadline, cancelled);
        if (bytes.truncated || bytes.bytes.length != image.length
                || !image.sha256.equals(toHex(MessageDigest.getInstance("SHA-256").digest(bytes.bytes)))) {
            throw new Failure("STALE_CONFIRMATION", "Staged sticker changed");
        }
        String imageData = "data:" + image.contentType + ";base64,"
                + java.util.Base64.getEncoder().encodeToString(bytes.bytes);
        return new JSONObject(call.fields.get("settings"))
                .put("image_urls", new JSONArray().put(imageData)).toString().getBytes(StandardCharsets.UTF_8);
    }

    private JSONObject saveVinyl(PreparedCall call, Object response, int status, long deadline,
            BooleanSupplier cancelled, List<SavedFile> published, List<String> incomplete) throws Exception {
        JSONArray images = response instanceof JSONObject ? ((JSONObject) response).optJSONArray("images") : null;
        JSONObject result = images != null && images.length() == 1 ? images.optJSONObject(0) : null;
        if (result == null || !(result.opt("url") instanceof String) || result.getString("url").isBlank()
                || containsControlChars(result.getString("url"))) {
            throw new Failure("UPSTREAM_ERROR", "Expected a single figure image URL");
        }
        File staging = createStageDirectory("dl-" + UUID.randomUUID());
        try {
            File target = new File(staging, "figure.png");
            StagedCopy copy = downloadExternalUrlToFile(result.getString("url"), target, deadline, cancelled);
            // Do not publish a provider error page or a cropped/oversized image under a PNG name.
            if (copy.bytes < 45 || copy.bytes > VINYL_LIMIT) {
                throw new Failure("DOWNLOAD_FAILED", "Unexpected figure file size");
            }
            try (java.io.RandomAccessFile png = new java.io.RandomAccessFile(target, "r")) {
                if (png.readLong() != 0x89504e470d0a1a0aL || png.readLong() != 0x0000000d49484452L
                        || png.readInt() != 1024 || png.readInt() != 1024) {
                    throw new Failure("DOWNLOAD_FAILED", "Expected a 1K square PNG");
                }
                png.seek(copy.bytes - 12);
                if (png.readInt() != 0 || png.readLong() != 0x49454e44ae426082L) {
                    throw new Failure("DOWNLOAD_FAILED", "Incomplete figure image");
                }
            }
            checkDeadlineAndCancelled(deadline, cancelled, "Stopped before saving figure");
            // Bind both digests in the output name so the offline planner can reject stale or swapped files.
            String name = "figure-" + call.files.get(0).sha256 + "-" + copy.sha256 + ".png";
            published.add(publishStagedFileToDir(call.saveDir, name, target, copy,
                    deadline, cancelled, incomplete));
            return new JSONObject().put("status", status).put("requestId", call.requestId)
                    .put("sha256", copy.sha256).put("saved", toSavedJsonArray(published));
        } finally {
            deleteTreeQuietly(staging);
        }
    }

    // The input is always a pinned 1024-square PNG. Bound both compressed bytes
    // and decoded scanlines; checking just the first and last chunks misses damaged IDAT.
    static boolean completeClawPng(byte[] bytes) {
        if (bytes.length<57 || bytes.length>VINYL_LIMIT) return false;
        ByteBuffer png=ByteBuffer.wrap(bytes);
        if (png.getLong()!=0x89504e470d0a1a0aL || png.getInt(8)!=13 || png.getInt(12)!=0x49484452
                || png.getInt(16)!=1024 || png.getInt(20)!=1024 || png.getShort(26)!=0) return false;
        int depth=bytes[24]&255, color=bytes[25]&255, interlace=bytes[28]&255;
        int channels=switch (color) { case 0,3 -> 1; case 2 -> 3; case 4 -> 2; case 6 -> 4; default -> 0; };
        if (channels==0 || interlace>1 || (depth!=8 && depth!=16 && depth!=4 && depth!=2 && depth!=1)
                || (channels>1 && depth<8) || (color==3 && depth==16)) return false;
        var crc=new java.util.zip.CRC32();
        byte[] compressed=new byte[bytes.length];
        int count=0;
        boolean palette=false, ended=false, pastData=false;
        while (png.remaining()>=12) {
            int size=png.getInt(), type=png.getInt(), offset=png.position();
            if (size<0 || size>png.remaining()-4) return false;
            crc.reset();
            crc.update(bytes,offset-4,size+4);
            ((java.nio.Buffer)png).position(offset+size);
            if (png.getInt()!=(int)crc.getValue()) return false;
            if (type==0x49454e44) { ended=size==0 && !png.hasRemaining(); break; } // IEND
            if (type==0x49444154) { // IDAT
                if (pastData || (color==3 && !palette)) return false;
                System.arraycopy(bytes,offset,compressed,count,size);
                count+=size;
            } else {
                if (count>0) pastData=true;
                if (type==0x504c5445) {
                    if (palette || pastData || size<3 || size>768 || size%3!=0) return false;
                    palette=true;
                } else if (offset!=16 && (type&0x20000000)==0) return false;
            }
        }
        if (!ended || count==0) return false;
        // Adam7 pass sizes for a 1024 x 1024 image, or a single full-size pass.
        int[] widths=interlace==0 ? new int[]{1024} : new int[]{128,128,256,256,512,512,1024};
        int[] heights=interlace==0 ? new int[]{1024} : new int[]{128,128,128,256,256,512,512};
        var z=new java.util.zip.Inflater();
        try (var in=new java.io.DataInputStream(new java.util.zip.InflaterInputStream(
                new java.io.ByteArrayInputStream(compressed,0,count),z))) {
            byte[] row=new byte[8193];
            for (int pass=0;pass<widths.length;pass++) {
                int stride=1+widths[pass]*channels*depth/8;
                for (int i=0;i<heights[pass];i++) {
                    in.readFully(row,0,stride);
                    if ((row[0]&255)>4) return false;
                }
            }
            return in.read()==-1 && z.finished();
        } catch (IOException badData) { return false; }
        finally { z.end(); }
    }

    private JSONObject executeCall(
            JSONObject input,
            boolean confirmed,
            String expectedPin,
            String suppliedStageId,
            BooleanSupplier cancelled,
            Delivery delivery) throws Exception {
        long deadlineMs = parseDeadlineMs(input);
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(deadlineMs);
        // Check paid confirmation requirement BEFORE staging files or fetching tokens.
        CallIntent intent = inspectIntent(input);
        if (!intent.free && !confirmed) {
            throw new Failure(
                    "CONFIRMATION_REQUIRED",
                    "Calling /service/" + intent.service + intent.path
                            + " spends Taku credits and requires user confirmation via the taku_service tool");
        }

        PreparedCall call = null;
        String stageToClean = suppliedStageId == null ? "" : suppliedStageId.trim();
        try {
            call = prepareCallWithDeadline(input, false, deadlineNanos, deadlineMs, cancelled, delivery);
            if (!call.stageId.isEmpty()) stageToClean = call.stageId;
            if (!call.free) {
                if (expectedPin == null || !expectedPin.equals(call.pin)) {
                    throw new Failure(
                            "STALE_CONFIRMATION",
                            "The confirmed service parameters, account, or attached files changed; ask the user to confirm again");
                }
            } else if (confirmed && expectedPin != null && !expectedPin.isEmpty() && !expectedPin.equals(call.pin)) {
                throw new Failure(
                        "STALE_CONFIRMATION",
                        "The confirmed service parameters or target path changed; ask the user to confirm again");
            }
            if (delivery==Delivery.RODIN && call.requestId.startsWith(CLAW_ID_PREFIX)) {
                UploadFile file=call.files.get(0);
                BoundedBytes png=readBounded(Files.newInputStream(file.stagedFile.toPath(),LinkOption.NOFOLLOW_LINKS),
                        VINYL_LIMIT,deadlineNanos,cancelled);
                if (png.truncated || png.bytes.length!=file.length
                        || !file.sha256.equals(toHex(MessageDigest.getInstance("SHA-256").digest(png.bytes))))
                    throw new Failure("STALE_CONFIRMATION","Figure snapshot changed before upload");
                if (!completeClawPng(png.bytes))
                    throw new Failure("INVALID_FIGURE_DATA","Incomplete figure PNG. No modeling request was sent.");
            }
            return dispatch(call, deadlineNanos, cancelled, delivery);
        } finally {
            if (!stageToClean.isEmpty()) releaseStage(stageToClean);
        }
    }

    private static long parseDeadlineMs(JSONObject input) {
        if (input != null && input.has("deadlineMs") && !input.isNull("deadlineMs")) {
            long requested = input.optLong("deadlineMs", DEFAULT_CALL_DEADLINE_MS);
            return Math.max(MIN_CALL_DEADLINE_MS, Math.min(DEFAULT_CALL_DEADLINE_MS, requested));
        }
        return DEFAULT_CALL_DEADLINE_MS;
    }

    private static String validateFreeEndpointContract(
            String service,
            String path,
            Map<String, String> query,
            String jsonBody,
            Map<String, String> fields,
            Object rawFiles,
            ResolvedPath saveDir) throws Failure {
        if (!query.isEmpty() || !fields.isEmpty() || hasFiles(rawFiles)) {
            throw new Failure("INVALID_ARGUMENT", "Free endpoint /service/" + service + path + " only accepts a JSON body");
        }
        if (jsonBody == null) {
            throw new Failure("INVALID_ARGUMENT", "Free endpoint /service/" + service + path + " requires a JSON object body");
        }
        Object strict = parseStrictJsonContainer(jsonBody);
        if (!(strict instanceof JSONObject)) {
            throw new Failure("INVALID_ARGUMENT", "Malformed JSON body");
        }
        JSONObject obj = (JSONObject) strict;
        try {
            if ("hyper3d".equals(service) && "/status".equals(path)) {
                if (saveDir != null) {
                    throw new Failure("INVALID_ARGUMENT", "/service/hyper3d/status does not accept saveDir");
                }
                String subKey = requireSubscriptionKey(
                        requireOnlyField(obj, "subscription_key"), "INVALID_ARGUMENT", "'subscription_key'");
                return new JSONObject().put("subscription_key", subKey).toString();
            }
            if ("hyper3d".equals(service) && "/download".equals(path)) {
                if (saveDir == null) {
                    throw new Failure("INVALID_ARGUMENT", "saveDir is required for /service/hyper3d/download");
                }
                Object taskUuid = requireOnlyField(obj, "task_uuid");
                if (!(taskUuid instanceof String)) {
                    throw new Failure("INVALID_ARGUMENT", "'task_uuid' must be a non-empty string");
                }
                if (!TASK_UUID.matcher((String) taskUuid).matches()) {
                    throw new Failure("INVALID_ARGUMENT", "'task_uuid' must be a valid task UUID (1..160 safe characters)");
                }
                return new JSONObject().put("task_uuid", taskUuid).toString();
            }
        } catch (Failure f) {
            throw f;
        } catch (Exception jsonErr) {
            throw new Failure("INVALID_ARGUMENT", "Malformed JSON body");
        }
        throw new Failure("INVALID_ARGUMENT", "Unsupported free endpoint contract");
    }

    private static Object requireOnlyField(JSONObject obj, String key) throws Failure {
        if (obj.length() != 1 || !obj.has(key)) {
            throw new Failure("INVALID_ARGUMENT", "Body must contain only '" + key + "'");
        }
        return obj.opt(key);
    }

    JSONObject catalog(String rawQuery, int rawLimit) throws Exception {
        int limit = Math.max(1, Math.min(100, rawLimit <= 0 ? 25 : rawLimit));
        String needle = rawQuery == null ? "" : rawQuery.trim().toLowerCase(Locale.ROOT);
        HttpResult res = publicGet("/service/catalog/v1", MAX_JSON_RESPONSE_BYTES * 8);
        if (res.status < 200 || res.status >= 300) {
            throw new Failure("UPSTREAM_ERROR", "Catalog request failed with HTTP " + res.status);
        }
        JSONObject payload = new JSONObject(new String(res.body, StandardCharsets.UTF_8));
        JSONArray all = payload.optJSONArray("services");
        JSONArray matches = new JSONArray();
        int totalMatched = 0;
        if (all != null) {
            for (int i = 0; i < all.length(); i++) {
                JSONObject svc = all.optJSONObject(i);
                if (svc == null) continue;
                if (!needle.isEmpty() && !serviceMatches(svc, needle)) continue;
                totalMatched++;
                if (matches.length() >= limit) continue;
                String svcId = svc.optString("id");
                String basePath = svc.optString("base_path");
                JSONObject row = new JSONObject()
                        .put("id", svcId)
                        .put("title", svc.optString("title"))
                        .put("description", truncate(svc.optString("description"), 240))
                        .put("basePath", basePath)
                        .put("docsPath", svc.optString("docs_path"));
                JSONArray eps = svc.optJSONArray("endpoints");
                JSONArray outEps = new JSONArray();
                if (eps != null) {
                    List<JSONObject> matchingEps = new ArrayList<>();
                    List<JSONObject> otherEps = new ArrayList<>();
                    for (int j = 0; j < eps.length(); j++) {
                        JSONObject ep = eps.optJSONObject(j);
                        if (ep == null) continue;
                        if (!needle.isEmpty() && endpointMatches(ep, needle)) matchingEps.add(ep);
                        else otherEps.add(ep);
                    }
                    List<JSONObject> ordered = new ArrayList<>(matchingEps.size() + otherEps.size());
                    ordered.addAll(matchingEps);
                    ordered.addAll(otherEps);
                    for (int j = 0; j < ordered.size() && j < 12; j++) {
                        JSONObject ep = ordered.get(j);
                        String normalizedPath = normalizeCatalogEndpointPath(svcId, basePath, ep.optString("path"));
                        outEps.put(new JSONObject()
                                .put("id", ep.optString("id"))
                                .put("method", ep.optString("method"))
                                .put("path", normalizedPath)
                                .put("summary", truncate(ep.optString("summary"), 160)));
                    }
                }
                row.put("endpoints", outEps);
                matches.put(row);
            }
        }
        return new JSONObject()
                .put("services", matches)
                .put("total", totalMatched)
                .put("truncated", totalMatched > matches.length());
    }

    static String normalizeCatalogEndpointPath(String serviceId, String basePath, String rawPath) {
        String p = rawPath == null ? "" : rawPath.trim();
        if (p.isEmpty()) return p;
        String base = basePath == null ? "" : basePath.trim().replaceAll("/+$", "");
        if (!base.isEmpty() && p.startsWith(base + "/")) {
            return p.substring(base.length());
        }
        String svcPrefix = "/service/" + serviceId;
        if (serviceId != null && !serviceId.isEmpty() && p.startsWith(svcPrefix + "/")) {
            return p.substring(svcPrefix.length());
        }
        return p;
    }

    private static boolean endpointMatches(JSONObject ep, String needle) {
        return ep.optString("id").toLowerCase(Locale.ROOT).contains(needle)
                || ep.optString("path").toLowerCase(Locale.ROOT).contains(needle)
                || ep.optString("summary").toLowerCase(Locale.ROOT).contains(needle);
    }

    private static boolean serviceMatches(JSONObject svc, String needle) {
        if (svc.optString("id").toLowerCase(Locale.ROOT).contains(needle)) return true;
        if (svc.optString("title").toLowerCase(Locale.ROOT).contains(needle)) return true;
        if (svc.optString("description").toLowerCase(Locale.ROOT).contains(needle)) return true;
        JSONArray eps = svc.optJSONArray("endpoints");
        if (eps != null) {
            for (int i = 0; i < eps.length(); i++) {
                JSONObject ep = eps.optJSONObject(i);
                if (ep != null && endpointMatches(ep, needle)) return true;
            }
        }
        return false;
    }

    JSONObject docs(String rawService) throws Exception {
        String service = rawService == null ? "" : rawService.trim();
        String urlPath;
        if (service.isEmpty()) {
            urlPath = "/service/docs.md";
        } else {
            service = requireServiceId(service);
            urlPath = "/service/docs/" + service + ".md";
        }
        HttpResult res = publicGet(urlPath, MAX_DOCS_BYTES);
        if (res.status == 404) {
            throw new Failure("SERVICE_NOT_FOUND", "No documentation found for service: " + service);
        }
        if (res.status < 200 || res.status >= 300) {
            throw new Failure("UPSTREAM_ERROR", "Docs request failed with HTTP " + res.status);
        }
        return new JSONObject()
                .put("service", service)
                .put("markdown", new String(res.body, StandardCharsets.UTF_8))
                .put("truncated", res.truncated);
    }

    JSONObject listReceipts(String filterRequestId) throws Exception {
        String needle = filterRequestId == null ? "" : filterRequestId.trim();
        if (!needle.isEmpty() && !REQUEST_ID.matcher(needle).matches()) {
            throw new Failure("INVALID_ARGUMENT", "Invalid requestId");
        }
        String sub = resolveLocalAccountSubject();
        JSONArray out = new JSONArray();
        synchronized (recentReceipts) {
            Iterable<JSONObject> candidates = recentReceipts.values();
            if (needle.matches(CLAW_ID_PREFIX + "[0-9a-f]{64}")) {
                JSONObject one = clawReceiptLocked(sub, needle);
                candidates = one == null ? Collections.emptyList() : Collections.singletonList(one);
            }
            for (JSONObject entry : candidates) {
                if (!sub.equals(entry.optString("accountSub"))) continue;
                if (!needle.isEmpty() && !needle.equals(entry.optString("requestId"))) continue;
                JSONObject pub = new JSONObject(entry.toString());
                pub.remove("accountSub");
                pub.remove(CLAW_DOWNLOAD_ONLY);
                sanitizeReceiptEntry(pub);
                out.put(pub);
            }
        }
        return new JSONObject().put("receipts", out);
    }

    // Internal checks only. Never put the account subject in tool output or on a card.
    String clawOwnerHash() throws Exception {
        return sha256String(resolveLocalAccountSubject());
    }

    /** Whose pictures a card may show, as {@code GenUiImages} names the account; empty when nobody is signed in. */
    String cardImageOwner() throws Exception {
        try {
            return clawOwnerHash();
        } catch (Failure unknown) {
            if ("SIGN_IN_REQUIRED".equals(unknown.code)) return "";
            throw new IOException("IMAGE_OWNER_UNAVAILABLE");
        }
    }

    // After native approval only. Same read-only endpoint and available-credit field as
    // TakuAccountClient. A balance is a snapshot, never a quote, reservation or receipt.
    void requireClawCredits(String owner, int models, BooleanSupplier cancelled) throws Exception {
        if (models < 1 || models > 8) throw new Failure("INVALID_ARGUMENT", "Invalid model count");
        int minimum = models * RODIN_CREDITS;
        String timeout = "Balance check timed out before any new paid request";
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(DOCS_TIMEOUT_MS);
        for (int attempt = 0; attempt < 2; attempt++) {
            TakuProxyRelay.TokenResult token = fetchTokenWithBudget(attempt > 0,deadline,cancelled,timeout);
            if (token.accessToken == null) throw signedOut(token);
            String subject = requireJwtSubject(token.accessToken);
            if (!owner.equals(sha256String(subject)) || !subject.equals(resolveLocalAccountSubject()))
                throw new Failure("STALE_CONFIRMATION", "Account changed before balance check");
            int left = requireRemainingMs(deadline,timeout);
            HttpURLConnection conn = openGatewayConnection(workerBase + "/payment/balance",
                    Math.min(left,CONNECT_TIMEOUT_MS),left);
            ScheduledFuture<?> abort = armDeadlineAbort(conn,deadline,new AtomicBoolean());
            try {
                conn.setRequestMethod("GET");
                conn.setUseCaches(false);
                conn.setRequestProperty("Cache-Control","no-cache");
                conn.setRequestProperty("Accept","application/json");
                conn.setRequestProperty("Authorization","Bearer " + token.accessToken);
                checkDeadlineAndCancelled(deadline,cancelled,timeout);
                int status = conn.getResponseCode();
                if (status == 401 && attempt == 0) continue;
                if (status != 200 || conn.getHeaderField("Content-Range") != null) break;
                BoundedBytes body = readBounded(conn.getInputStream(),65536,deadline,cancelled);
                long expected = expectedIdentityLength(conn);
                if (body.truncated || (expected >= 0 && body.bytes.length != expected)) break;
                Object parsed = parseStrictJsonAny(decodeStrictUtf8OrNull(body.bytes,false),true);
                if (!(parsed instanceof JSONObject balance) || rodinError(balance)) break;
                Object value = balance.opt(balance.has("available_credits") ? "available_credits" : "credits_balance");
                if (!(value instanceof Number || value instanceof String)
                        || !value.toString().matches("-?[0-9]{1,24}([.][0-9]{1,24})?")) break;
                checkDeadlineAndCancelled(deadline,cancelled,timeout);
                if (!subject.equals(resolveLocalAccountSubject()))
                    throw new Failure("STALE_CONFIRMATION", "Account changed during balance check");
                if (new java.math.BigDecimal(value.toString()).compareTo(java.math.BigDecimal.valueOf(minimum)) < 0)
                    throw new Failure("INSUFFICIENT_CREDITS", "Modeling alone needs " + minimum
                            + " Credits. No new paid requests were sent. Keep the original workspace.");
                return;
            } catch (Failure failure) {
                throw failure;
            } catch (IOException unavailable) {
                checkDeadlineAndCancelled(deadline,cancelled,timeout);
                break;
            } finally {
                abort.cancel(false);
                conn.disconnect();
            }
        }
        throw new Failure("BALANCE_UNAVAILABLE", "Cannot verify available Credits. No new paid requests were sent.");
    }

    // Only for a verified free download, including after a broker restart. A taskUuid by itself
    // can also be present on a malformed response, which must never authorize recovery.
    boolean mayResumeClaw(String requestId, String taskUuid) throws Exception {
        if (requestId == null || !requestId.matches(CLAW_ID_PREFIX + "[0-9a-f]{64}")
                || taskUuid == null || taskUuid.startsWith(".") || !TASK_UUID.matcher(taskUuid).matches()) return false;
        String account = resolveLocalAccountSubject();
        synchronized (recentReceipts) {
            JSONObject r = clawReceiptLocked(account, requestId);
            if (r == null || !account.equals(r.opt("accountSub")) || !requestId.equals(r.opt("requestId"))
                    || !"hyper3d".equals(r.opt("service")) || !"POST".equals(r.opt("method"))
                    || !"/rodin".equals(r.opt("path")) || r.optInt("httpStatus") != 201
                    || !taskUuid.equals(r.opt("taskUuid")) || r.has("duplicateAttempts")
                    || r.has("incomplete") || r.has("saved")) return false;
            if ("succeeded".equals(r.opt("state"))) return !r.has("errorCode");
            return "save_failed".equals(r.opt("state")) && "PAID_SAVE_FAILED".equals(r.opt("errorCode"))
                    && Boolean.TRUE.equals(r.opt(CLAW_DOWNLOAD_ONLY)) && RODIN_UUID.matcher(taskUuid).matches();
        }
    }

    // Internal only. Build the exact free request here. Recheck the fetched token subject
    // as well as the local identity, so an account switch cannot send the prior user's UUID.
    JSONObject downloadClaw(String owner, String requestId, String uuid, Path dest,
            long timeoutMs, BooleanSupplier cancelled) throws Exception {
        if (!mayResumeClaw(requestId, uuid))
            throw new Failure("REQUEST_CONFLICT","Unverified model receipt. No download or paid submission.");
        JSONObject input = new JSONObject().put("service","hyper3d").put("method","POST")
                .put("path","/download").put("body",new JSONObject().put("task_uuid",uuid))
                .put("saveDir",dest.toString()).put("deadlineMs",timeoutMs);
        long ms = parseDeadlineMs(input);
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ms);
        PreparedCall call = prepareCallWithDeadline(input,false,deadline,ms,cancelled,Delivery.GENERIC);
        if (!call.free || !owner.equals(sha256String(call.accountSub)))
            throw new Failure("STALE_CONFIRMATION","Account changed before model download");
        return dispatch(call,deadline,cancelled,Delivery.GENERIC,call.accountSub);
    }

    // Only claw downloads carry a pinned subject. Recheck at trust boundaries, never per byte
    // or per buffer. The cheap cancellation predicate still guards streaming and file copies.
    private void checkDownloadOwner(String subject, long deadline, BooleanSupplier cancelled) throws Exception {
        if (subject == null) return;
        checkDeadlineAndCancelled(deadline,cancelled,"Stopped before model transfer");
        if (!subject.equals(resolveLocalAccountSubject()))
            throw new Failure("STALE_CONFIRMATION","Account changed during model download");
        checkDeadlineAndCancelled(deadline,cancelled,"Stopped during model transfer");
    }

    private String resolveLocalAccountSubject() throws Exception {
        TakuProxyRelay.TokenResult local = tokens.getLocalAccountSubject(DOCS_TIMEOUT_MS);
        if (local != null) {
            if (local.accessToken == null) throw signedOut(local);
            String sub = local.accessToken.trim();
            if (sub.isEmpty() || sub.length() > MAX_ACCOUNT_SUB_CHARS) {
                throw new Failure("SIGN_IN_REQUIRED", "Taku account identity is invalid");
            }
            return sub;
        }
        TakuProxyRelay.TokenResult tok = tokens.getAccessToken(false, DOCS_TIMEOUT_MS);
        if (tok.accessToken == null) throw signedOut(tok);
        return requireJwtSubject(tok.accessToken);
    }

    private static String receiptKey(String accountSub, String requestId) {
        return accountSub.length() + ":" + accountSub + ":" + requestId;
    }

    private static String sanitizeReceiptUuid(Object raw) {
        if (!(raw instanceof String)) return "";
        String s = (String) raw;
        return TASK_UUID.matcher(s).matches() ? s : "";
    }

    private static String sanitizeReceiptErrorCode(String raw) {
        if (raw == null) return "";
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) return "";
        return truncate(redactSignedUrls(trimmed), 64);
    }

    private static boolean sanitizeReceiptEntry(JSONObject obj) throws Exception {
        boolean changed = false;
        if (obj.has("taskUuid")) {
            Object raw = obj.opt("taskUuid");
            String clean = sanitizeReceiptUuid(raw);
            if (clean.isEmpty()) {
                obj.remove("taskUuid");
                changed = true;
            } else if (!clean.equals(raw)) {
                obj.put("taskUuid", clean);
                changed = true;
            }
        }
        for (String field : Arrays.asList("errorCode", "lastDuplicateError")) {
            if (obj.has(field)) {
                Object raw = obj.opt(field);
                String clean = raw instanceof String ? sanitizeReceiptErrorCode((String) raw) : "";
                if (clean.isEmpty()) {
                    obj.remove(field);
                    changed = true;
                } else if (!clean.equals(raw)) {
                    obj.put(field, clean);
                    changed = true;
                }
            }
        }
        if (obj.has("saved")) {
            JSONArray saved = obj.optJSONArray("saved");
            if (saved != null) {
                for (int i = 0; i < saved.length(); i++) {
                    JSONObject item = saved.optJSONObject(i);
                    if (item == null) continue;
                    if (item.has("name")) {
                        Object raw = item.opt("name");
                        if (raw instanceof String) {
                            String rawStr = (String) raw;
                            if (rawStr.indexOf('?') >= 0 || rawStr.indexOf('#') >= 0 || rawStr.contains("://")) {
                                String cleanName = sanitizeFilename(rawStr, "", i);
                                if (!cleanName.equals(rawStr)) {
                                    item.put("name", cleanName);
                                    changed = true;
                                }
                            }
                        }
                    }
                    if (item.has("path")) {
                        Object raw = item.opt("path");
                        if (raw instanceof String) {
                            String cleanPath = redactSignedUrls((String) raw);
                            if (!cleanPath.equals(raw)) {
                                item.put("path", cleanPath);
                                changed = true;
                            }
                        }
                    }
                }
            }
        }
        if (obj.has("incomplete")) {
            JSONArray inc = obj.optJSONArray("incomplete");
            if (inc != null) {
                for (int i = 0; i < inc.length(); i++) {
                    Object raw = inc.opt(i);
                    if (raw instanceof String) {
                        String cleanPath = redactSignedUrls((String) raw);
                        if (!cleanPath.equals(raw)) {
                            inc.put(i, cleanPath);
                            changed = true;
                        }
                    }
                }
            }
        }
        return changed;
    }

    private static boolean isProtectedReceiptState(String state) {
        return "succeeded".equals(state) || "save_failed".equals(state) || "outcome_unknown".equals(state);
    }

    /**
     * Durably marks a paid request before transmission. Rejects concurrent duplicate submissions
     * for an actively in-flight {@code (accountSub, requestId)} locally before any network I/O.
     * Reserves settlement headroom for all active in-flight receipts so settlement never evicts
     * an active entry. Returns {@code true} if this dispatch owns the primary receipt entry;
     * returns {@code false} for a sequential retry of an already-recorded historical receipt.
     */
    private boolean beginPaidReceipt(PreparedCall call, String dispatchToken) throws Failure {
        if (call.free) return false;
        String key = receiptKey(call.accountSub, call.requestId);
        synchronized (recentReceipts) {
            // Another card can be approved between preparation and this durable admission.
            checkClawReceiptLocked(call.accountSub, call.requestId);
            String activeOwner = inFlightDispatches.get(key);
            if (activeOwner != null && !dispatchToken.equals(activeOwner)) {
                throw new Failure(
                        "REQUEST_CONFLICT",
                        "Request " + call.requestId + " is already in flight; do not submit concurrently");
            }
            JSONObject existing = recentReceipts.get(key);
            boolean duplicate = existing != null
                    && (isProtectedReceiptState(existing.optString("state"))
                            || "transmitted".equals(existing.optString("state")));
            JSONObject next;
            try {
                if (duplicate) {
                    next = new JSONObject(existing.toString());
                    next.put("updatedAtMs", System.currentTimeMillis());
                    next.put("duplicateAttempts", existing.optInt("duplicateAttempts", 0) + 1);
                    sanitizeReceiptEntry(next);
                } else {
                    next = new JSONObject()
                            .put("requestId", call.requestId)
                            .put("accountSub", call.accountSub)
                            .put("service", call.service)
                            .put("method", call.method)
                            .put("path", call.path)
                            .put("state", "transmitted")
                            .put("updatedAtMs", System.currentTimeMillis());
                    if (existing != null && existing.optInt("duplicateAttempts", 0) > 0) {
                        next.put("duplicateAttempts", existing.optInt("duplicateAttempts", 0));
                    }
                }
            } catch (Exception jsonErr) {
                throw new Failure("STORAGE_ERROR", "Cannot serialize paid request receipt");
            }

            Set<String> protectedKeys = new HashSet<>(inFlightDispatches.keySet());
            protectedKeys.add(key);
            LinkedHashMap<String, JSONObject> candidate = buildBoundedReceiptMap(key, next, protectedKeys);
            if (candidate.size() > MAX_RECEIPTS) {
                throw new Failure(
                        "STORAGE_ERROR",
                        "Too many active in-flight paid requests; wait for existing requests to finish");
            }
            int beginByteLimit = Math.max(
                    4096,
                    MAX_RECEIPT_JOURNAL_BYTES - protectedKeys.size() * RECEIPT_SETTLEMENT_HEADROOM_BYTES);
            byte[] serialized = serializeReceiptsBoundedInternal(candidate, protectedKeys, key, beginByteLimit, true);
            byte[] rollbackSerialized = serializeReceiptsBounded(new LinkedHashMap<>(recentReceipts));
            archiveEvictionsLocked(candidate);
            persistReceiptsLocked(serialized, rollbackSerialized, true);
            recentReceipts.clear();
            recentReceipts.putAll(candidate);
            inFlightDispatches.put(key, dispatchToken);
            return !duplicate;
        }
    }

    // Only a newly written primary receipt can serve as evidence for a batch continuation.
    private JSONObject finishPaidReceipt(
            PreparedCall call,
            String dispatchToken,
            boolean ownsInFlight,
            String state,
            int httpStatus,
            String errorCode,
            JSONArray savedPaths,
            JSONArray incompletePaths,
            String taskUuid) {
        return finishPaidReceipt(call, dispatchToken, ownsInFlight, state, httpStatus, errorCode,
                savedPaths, incompletePaths, taskUuid, false, null);
    }

    private JSONObject finishPaidReceipt(
            PreparedCall call, String dispatchToken, boolean ownsInFlight, String state, int httpStatus,
            String errorCode, JSONArray savedPaths, JSONArray incompletePaths, String taskUuid,
            boolean verifiedDownloadOnly, RodinReason diagnostic) {
        if (call.free) return null;
        String key = receiptKey(call.accountSub, call.requestId);
        String cleanUuid = sanitizeReceiptUuid(taskUuid);
        String cleanError = sanitizeReceiptErrorCode(errorCode);
        synchronized (recentReceipts) {
            boolean isRegisteredDispatch = dispatchToken.equals(inFlightDispatches.get(key));
            boolean isOwner = ownsInFlight && isRegisteredDispatch;
            try {
                JSONObject existing = recentReceipts.get(key);
                JSONObject next;
                try {
                    boolean preservePrior = !isOwner
                            || (existing != null && isProtectedReceiptState(existing.optString("state")));
                    if (preservePrior && existing != null) {
                        next = new JSONObject(existing.toString());
                        String priorState = existing.optString("state");
                        next.put("updatedAtMs", System.currentTimeMillis());
                        if ("failed".equals(state)
                                || ("outcome_unknown".equals(state) && "REQUEST_CONFLICT".equals(cleanError))) {
                            if (!cleanError.isEmpty()) {
                                next.put("lastDuplicateError", cleanError);
                            }
                        } else if ("succeeded".equals(state) && !"succeeded".equals(priorState)) {
                            next.put("state", "succeeded");
                            if (httpStatus > 0) next.put("httpStatus", httpStatus);
                            next.remove("errorCode");
                            if (!cleanUuid.isEmpty()) next.put("taskUuid", cleanUuid);
                            if (savedPaths != null && savedPaths.length() > 0) next.put("saved", savedPaths);
                        } else if ("save_failed".equals(state)
                                && ("outcome_unknown".equals(priorState) || "transmitted".equals(priorState))) {
                            next.put("state", "save_failed");
                            if (httpStatus > 0) next.put("httpStatus", httpStatus);
                            if (!cleanError.isEmpty()) next.put("errorCode", cleanError);
                            if (!cleanUuid.isEmpty()) next.put("taskUuid", cleanUuid);
                            if (savedPaths != null && savedPaths.length() > 0) next.put("saved", savedPaths);
                            if (incompletePaths != null && incompletePaths.length() > 0) {
                                next.put("incomplete", incompletePaths);
                            }
                        } else {
                            if (next.optString("taskUuid", "").isEmpty() && !cleanUuid.isEmpty()) {
                                next.put("taskUuid", cleanUuid);
                            }
                            if ((next.optJSONArray("saved") == null || next.optJSONArray("saved").length() == 0)
                                    && savedPaths != null && savedPaths.length() > 0) {
                                next.put("saved", savedPaths);
                            }
                            if ((next.optJSONArray("incomplete") == null || next.optJSONArray("incomplete").length() == 0)
                                    && incompletePaths != null && incompletePaths.length() > 0) {
                                next.put("incomplete", incompletePaths);
                            }
                        }
                        sanitizeReceiptEntry(next);
                    } else {
                        next = new JSONObject()
                                .put("requestId", call.requestId)
                                .put("accountSub", call.accountSub)
                                .put("service", call.service)
                                .put("method", call.method)
                                .put("path", call.path)
                                .put("state", state)
                                .put("updatedAtMs", System.currentTimeMillis());
                        if (existing != null && existing.optInt("duplicateAttempts", 0) > 0) {
                            next.put("duplicateAttempts", existing.optInt("duplicateAttempts", 0));
                        }
                        if (existing != null && !existing.optString("lastDuplicateError", "").isEmpty()) {
                            String prevDupErr = sanitizeReceiptErrorCode(existing.optString("lastDuplicateError"));
                            if (!prevDupErr.isEmpty()) next.put("lastDuplicateError", prevDupErr);
                        }
                        if (httpStatus > 0) next.put("httpStatus", httpStatus);
                        if (!cleanError.isEmpty()) next.put("errorCode", cleanError);
                        if (!cleanUuid.isEmpty()) next.put("taskUuid", cleanUuid);
                        if (savedPaths != null && savedPaths.length() > 0) next.put("saved", savedPaths);
                        if (incompletePaths != null && incompletePaths.length() > 0) {
                            next.put("incomplete", incompletePaths);
                        }
                        if (diagnostic!=null) next.put("rodinReason",diagnostic.name());
                        // Save proof in the very same journal transaction as the UUID. Never
                        // infer this from old save_failed entries or persist the polling key.
                        if (verifiedDownloadOnly && call.requestId.startsWith(CLAW_ID_PREFIX)
                                && isOwner && existing != null && "transmitted".equals(existing.opt("state"))
                                && !next.has("duplicateAttempts") && !next.has("incomplete") && !next.has("saved")) {
                            next.put(CLAW_DOWNLOAD_ONLY, true);
                        }
                        sanitizeReceiptEntry(next);
                    }
                } catch (Exception ignored) {
                    return null;
                }

                Set<String> protectedKeys = new HashSet<>(inFlightDispatches.keySet());
                protectedKeys.add(key);
                LinkedHashMap<String, JSONObject> candidate = buildBoundedReceiptMap(key, next, protectedKeys);
                byte[] serialized;
                try {
                    serialized = serializeReceiptsBoundedInternal(
                            candidate, protectedKeys, key, MAX_RECEIPT_JOURNAL_BYTES, false);
                } catch (Failure impossible) {
                    return null;
                }
                boolean committed = false;
                try {
                    archiveEvictionsLocked(candidate);
                    committed = persistReceiptsLocked(serialized, null, false);
                } catch (Failure ignored) {
                    return null; // Retain the prior transmitted marker and receipt list on archive failure.
                }
                if (!committed) next.remove(CLAW_DOWNLOAD_ONLY);
                recentReceipts.clear();
                recentReceipts.putAll(candidate);
                return committed && isOwner && existing != null && "transmitted".equals(existing.opt("state"))
                        && recentReceipts.get(key) == next ? next : null;
            } finally {
                if (isRegisteredDispatch) {
                    inFlightDispatches.remove(key, dispatchToken);
                }
            }
        }
    }

    private void releaseInFlightDispatch(PreparedCall call, String dispatchToken) {
        if (call.free) return;
        String key = receiptKey(call.accountSub, call.requestId);
        synchronized (recentReceipts) {
            inFlightDispatches.remove(key, dispatchToken);
        }
    }

    private LinkedHashMap<String, JSONObject> buildBoundedReceiptMap(
            String key, JSONObject entry, Set<String> protectedKeys) {
        LinkedHashMap<String, JSONObject> candidate = new LinkedHashMap<>(recentReceipts);
        candidate.remove(key);
        candidate.put(key, entry);
        if (candidate.size() > MAX_RECEIPTS) {
            Iterator<String> it = candidate.keySet().iterator();
            while (candidate.size() > MAX_RECEIPTS && it.hasNext()) {
                String k = it.next();
                if (!protectedKeys.contains(k)) {
                    it.remove();
                }
            }
        }
        return candidate;
    }

    static byte[] serializeReceiptsBounded(LinkedHashMap<String, JSONObject> entries) {
        try {
            return serializeReceiptsBoundedInternal(
                    entries, Collections.emptySet(), null, MAX_RECEIPT_JOURNAL_BYTES, false);
        } catch (Failure impossible) {
            return "[]".getBytes(StandardCharsets.UTF_8);
        }
    }

    static byte[] serializeReceiptsBoundedForTest(
            LinkedHashMap<String, JSONObject> entries,
            Set<String> protectedKeys,
            String focusKey,
            int maxBytes,
            boolean strictProtected) throws Failure {
        return serializeReceiptsBoundedInternal(entries, protectedKeys, focusKey, maxBytes, strictProtected);
    }

    private static byte[] serializeReceiptsBoundedInternal(
            LinkedHashMap<String, JSONObject> entries,
            Set<String> protectedKeys,
            String focusKey,
            int maxBytes,
            boolean strictProtected) throws Failure {
        boolean compactedFocus = false;
        Set<String> compactedKeys = new HashSet<>();
        while (true) {
            JSONArray arr = new JSONArray();
            for (JSONObject entry : entries.values()) arr.put(entry);
            byte[] bytes = arr.toString().getBytes(StandardCharsets.UTF_8);
            if (bytes.length <= maxBytes) {
                return bytes;
            }
            // 1. Evict oldest non-protected entry first.
            if (entries.size() > 1) {
                String evictKey = null;
                for (String k : entries.keySet()) {
                    if (!protectedKeys.contains(k)) {
                        evictKey = k;
                        break;
                    }
                }
                if (evictKey != null) {
                    entries.remove(evictKey);
                    continue;
                }
            }
            // 2. Compact focus entry (strip bulky saved/incomplete path arrays, keep core tracking fields).
            if (!compactedFocus && focusKey != null && entries.containsKey(focusKey)) {
                compactedFocus = true;
                compactedKeys.add(focusKey);
                if (compactReceiptEntry(entries, focusKey)) {
                    continue;
                }
            }
            // 3. Compact bulky saved/incomplete arrays on other entries (including protected in-flight retries)
            //    so active in-flight receipt tracking is NEVER evicted to make room for path lists.
            String compactOtherKey = null;
            for (Map.Entry<String, JSONObject> e : entries.entrySet()) {
                if (compactedKeys.contains(e.getKey())) continue;
                JSONObject v = e.getValue();
                if (v != null && (v.has("saved") || v.has("incomplete"))) {
                    compactOtherKey = e.getKey();
                    break;
                }
            }
            if (compactOtherKey != null) {
                compactedKeys.add(compactOtherKey);
                compactReceiptEntry(entries, compactOtherKey);
                continue;
            }
            // 4. Never evict any protected in-flight key.
            if (strictProtected) {
                throw new Failure(
                        "STORAGE_ERROR",
                        "Paid receipt journal is full of active in-flight requests; wait for existing requests to finish");
            }
            if (entries.size() == 1) {
                String onlyKey = entries.keySet().iterator().next();
                if (!compactedKeys.contains(onlyKey)) {
                    compactedKeys.add(onlyKey);
                    if (compactReceiptEntry(entries, onlyKey)) {
                        continue;
                    }
                }
            }
            return "[]".getBytes(StandardCharsets.UTF_8);
        }
    }

    private static boolean compactReceiptEntry(LinkedHashMap<String, JSONObject> entries, String key) {
        JSONObject raw = entries.get(key);
        if (raw == null) return false;
        try {
            JSONObject compact = new JSONObject(raw.toString());
            boolean changed = compact.remove("saved") != null;
            changed = compact.remove("incomplete") != null || changed;
            changed = sanitizeReceiptEntry(compact) || changed;
            entries.put(key, compact);
            return changed;
        } catch (Exception ignored) {
            return false;
        }
    }

    private void loadReceipts() {
        if (receiptsFile == null || !receiptsFile.isFile() || Files.isSymbolicLink(receiptsFile.toPath())) return;
        try {
            byte[] raw = Files.readAllBytes(receiptsFile.toPath());
            if (raw.length > MAX_RECEIPT_JOURNAL_BYTES) return;
            JSONArray arr = new JSONArray(new String(raw, StandardCharsets.UTF_8));
            boolean dirty = false;
            synchronized (recentReceipts) {
                for (int i = 0; i < arr.length() && recentReceipts.size() < MAX_RECEIPTS; i++) {
                    JSONObject obj = arr.optJSONObject(i);
                    if (obj == null) continue;
                    String id = obj.optString("requestId", "");
                    String sub = obj.optString("accountSub", "");
                    if (!id.isEmpty() && !sub.isEmpty()) {
                        // A 'transmitted' record left on disk after broker exit has an uncertain billing outcome.
                        if ("transmitted".equals(obj.optString("state"))) {
                            obj.put("state", "outcome_unknown");
                            if (obj.optString("errorCode", "").isEmpty()) {
                                obj.put("errorCode", "BROKER_RESTARTED");
                            }
                            dirty = true;
                        }
                        if (sanitizeReceiptEntry(obj)) {
                            dirty = true;
                        }
                        recentReceipts.put(receiptKey(sub, id), obj);
                    }
                }
                if (dirty) {
                    try {
                        persistReceiptsLocked(serializeReceiptsBounded(new LinkedHashMap<>(recentReceipts)), null, false);
                    } catch (Failure ignored) {
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    private boolean persistReceiptsLocked(
            byte[] serialized, byte[] rollbackSerialized, boolean requireDurable) throws Failure {
        if (receiptsFile == null) {
            if (requireDurable) throw new Failure("STORAGE_ERROR", "Receipt storage path is unavailable");
            return false;
        }
        File parent = receiptsFile.getParentFile();
        if (parent == null) {
            if (requireDurable) throw new Failure("STORAGE_ERROR", "Receipt storage parent is unavailable");
            return false;
        }
        File tmp = null;
        boolean renamed = false;
        try {
            if (!parent.exists() && !parent.mkdirs()) {
                throw new IOException("Cannot create receipt directory");
            }
            if (Files.isSymbolicLink(parent.toPath()) || !parent.isDirectory()) {
                throw new IOException("Receipt storage parent is invalid");
            }
            if (Files.isSymbolicLink(receiptsFile.toPath())) {
                throw new IOException("Receipt journal target must not be a symlink");
            }
            tmp = new File(parent, ".service-receipts-" + UUID.randomUUID() + ".tmp");
            createFile0600(tmp);
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(serialized);
                out.getFD().sync();
            }
            if (!tmp.renameTo(receiptsFile)) {
                throw new IOException("Cannot commit paid receipt journal");
            }
            renamed = true;
            try {
                directorySyncer.sync(parent.toPath(), requireDurable);
            } catch (IOException syncErr) {
                if (requireDurable && rollbackSerialized != null) {
                    rollbackReceiptJournalQuietly(parent, rollbackSerialized);
                }
                throw syncErr;
            }
            return true;
        } catch (Exception err) {
            if (requireDurable) {
                throw new Failure(
                        "STORAGE_ERROR",
                        "Cannot persist paid request receipt before dispatch: " + safeDetail(err.getMessage()));
            }
            return false;
        } finally {
            if (tmp != null && !renamed) {
                tmp.delete();
            }
        }
    }

    private void rollbackReceiptJournalQuietly(File parent, byte[] rollbackSerialized) {
        File rbTmp = null;
        boolean rbRenamed = false;
        try {
            if (Files.isSymbolicLink(parent.toPath()) || !parent.isDirectory()) return;
            if (Files.isSymbolicLink(receiptsFile.toPath())) return;
            rbTmp = new File(parent, ".service-receipts-rb-" + UUID.randomUUID() + ".tmp");
            createFile0600(rbTmp);
            try (FileOutputStream out = new FileOutputStream(rbTmp)) {
                out.write(rollbackSerialized);
                out.getFD().sync();
            }
            if (rbTmp.renameTo(receiptsFile)) {
                rbRenamed = true;
                try {
                    directorySyncer.sync(parent.toPath(), false);
                } catch (IOException ignored) {
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (rbTmp != null && !rbRenamed) {
                rbTmp.delete();
            }
        }
    }

    private static void syncDirectoryDefault(Path dir, boolean requireDurable) throws IOException {
        FileChannel ch;
        try {
            ch = FileChannel.open(dir, StandardOpenOption.READ);
        } catch (UnsupportedOperationException | IOException openErr) {
            if (requireDurable && isLinuxOrAndroid()) {
                throw openErr instanceof IOException ? (IOException) openErr : new IOException(openErr);
            }
            return;
        }
        try (FileChannel opened = ch) {
            opened.force(true);
        }
    }

    private TakuProxyRelay.TokenResult fetchTokenWithBudget(
            boolean forceRefresh, long deadlineNanos, BooleanSupplier cancelled, String timeoutMessage)
            throws Exception {
        checkDeadlineAndCancelled(deadlineNanos, cancelled, timeoutMessage);
        int remainingMs = requireRemainingMs(deadlineNanos, timeoutMessage);
        TakuProxyRelay.TokenResult tok = tokens.getAccessToken(forceRefresh, remainingMs);
        checkDeadlineAndCancelled(deadlineNanos, cancelled, timeoutMessage);
        return tok;
    }

    /** A daemon timer whose cancelled tasks leave its queue at once instead of at their due time. */
    private static ScheduledThreadPoolExecutor singleThreadTimer(String name) {
        ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, name);
            t.setDaemon(true);
            return t;
        });
        timer.setRemoveOnCancelPolicy(true);
        return timer;
    }

    private static ScheduledFuture<?> armDeadlineAbort(
            HttpURLConnection conn, long deadlineNanos, AtomicBoolean expiredFlag) {
        long delayNs = Math.max(1L, deadlineNanos - System.nanoTime());
        return DEADLINE_WATCHER.schedule(() -> {
            expiredFlag.set(true);
            try {
                conn.disconnect();
            } catch (Exception ignored) {
            }
        }, delayNs, TimeUnit.NANOSECONDS);
    }

    private JSONObject dispatch(PreparedCall call, long deadlineNanos, BooleanSupplier cancelled,
            Delivery delivery) throws Exception {
        return dispatch(call, deadlineNanos, cancelled, delivery, null);
    }

    private JSONObject dispatch(PreparedCall call, long deadlineNanos, BooleanSupplier cancelled,
            Delivery delivery, String clawSubject) throws Exception {
        StringBuilder target = new StringBuilder(workerBase)
                .append("/service/")
                .append(call.service)
                .append(call.path);
        if (!call.query.isEmpty()) {
            target.append('?');
            boolean first = true;
            for (Map.Entry<String, String> e : call.query.entrySet()) {
                if (!first) target.append('&');
                first = false;
                target.append(urlEncode(e.getKey())).append('=').append(urlEncode(e.getValue()));
            }
        }

        boolean vinyl = delivery == Delivery.VINYL;
        boolean multipart = !vinyl && (!call.fields.isEmpty() || !call.files.isEmpty());
        String activeToken = call.initialAccessToken;
        String dispatchToken = UUID.randomUUID().toString();
        boolean receiptBegun = false;
        boolean ownsPrimaryReceipt = false;
        boolean receiptSettled = false;
        boolean attemptTransmitted = false;

        try {
            for (int attempt = 0; ; attempt++) {
                HttpURLConnection conn = null;
                ScheduledFuture<?> abortTask = null;
                AtomicBoolean deadlineExpired = new AtomicBoolean(false);
                attemptTransmitted = false;
                int status = 0;
                try {
                    checkDownloadOwner(clawSubject, deadlineNanos, cancelled);
                    checkDeadlineAndCancelled(deadlineNanos, cancelled, "Timed out before contacting Taku service gateway");
                    int remainingMs = requireRemainingMs(deadlineNanos, "Timed out before contacting Taku service gateway");
                    conn = openGatewayConnection(
                            target.toString(),
                            Math.min(CONNECT_TIMEOUT_MS, remainingMs),
                            Math.min(READ_TIMEOUT_MS, remainingMs));
                    conn.setRequestMethod(call.method);
                    conn.setRequestProperty("Authorization", "Bearer " + activeToken);
                    conn.setRequestProperty("Accept", "*/*");
                    conn.setRequestProperty("X-Request-Id", call.requestId);
                    conn.setRequestProperty("User-Agent", "taku-os-service/1");
                    if (!call.free) {
                        conn.setRequestProperty("Connection", "close");
                    }

                    MultipartEnvelope envelope = null;
                    byte[] jsonBytes = null;
                    if (multipart) {
                        envelope = prepareMultipartEnvelope(call.multipartBoundary, call.fields, call.files);
                    } else if (vinyl || call.jsonBody != null) {
                        jsonBytes = vinyl ? vinylBody(call, deadlineNanos, cancelled)
                                : call.jsonBody.getBytes(StandardCharsets.UTF_8);
                        conn.setDoOutput(true);
                        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                        conn.setFixedLengthStreamingMode(jsonBytes.length);
                    } else if ("POST".equals(call.method)) {
                        conn.setDoOutput(true);
                        conn.setFixedLengthStreamingMode(0);
                    }

                    if (!call.free && !receiptBegun) {
                        ownsPrimaryReceipt = beginPaidReceipt(call, dispatchToken);
                        receiptBegun = true;
                    }
                    // Re-check cancellation and deadline AFTER receipt fsync and BEFORE opening any socket.
                    if (Thread.currentThread().isInterrupted() || (cancelled != null && cancelled.getAsBoolean())) {
                        if (!call.free && receiptBegun && !receiptSettled) {
                            finishPaidReceipt(call, dispatchToken, ownsPrimaryReceipt, "failed", 0, "TURN_NOT_ACTIVE", null, null, "");
                            receiptSettled = true;
                        }
                        throw new Failure("TURN_NOT_ACTIVE", "The conversation turn stopped before the request was sent");
                    }
                    long postPersistRemainingNs = deadlineNanos - System.nanoTime();
                    if (postPersistRemainingNs <= 0) {
                        if (!call.free && receiptBegun && !receiptSettled) {
                            finishPaidReceipt(call, dispatchToken, ownsPrimaryReceipt, "failed", 0, "TIMEOUT", null, null, "");
                            receiptSettled = true;
                        }
                        throw new Failure("TIMEOUT", "Timed out before contacting Taku service gateway");
                    }
                    int sendRemainingMs = (int) Math.max(1L, Math.min(Integer.MAX_VALUE, TimeUnit.NANOSECONDS.toMillis(postPersistRemainingNs)));
                    conn.setConnectTimeout(Math.min(CONNECT_TIMEOUT_MS, sendRemainingMs));
                    conn.setReadTimeout(Math.min(READ_TIMEOUT_MS, sendRemainingMs));
                    abortTask = armDeadlineAbort(conn, deadlineNanos, deadlineExpired);

                    attemptTransmitted = true;
                    if (multipart) {
                        writeMultipartBody(conn, call.multipartBoundary, envelope, call.files, deadlineNanos, cancelled);
                    } else if (jsonBytes != null) {
                        try (OutputStream out = conn.getOutputStream()) {
                            out.write(jsonBytes);
                            out.flush();
                        }
                    }

                    status = conn.getResponseCode();
                    String contentType = conn.getContentType() == null ? "" : conn.getContentType();

                    if (status >= 200 && status < 300) {
                        List<SavedFile> partialSaved = new ArrayList<>();
                        List<String> incompletePaths = new ArrayList<>();
                        String[] capturedTaskUuid = new String[]{""};
                        try {
                            JSONObject ok = handleSuccessResponse(
                                    call, conn, status, contentType, deadlineNanos, cancelled,
                                    partialSaved, incompletePaths, capturedTaskUuid, delivery, clawSubject);
                            String taskUuid = capturedTaskUuid[0];
                            if (taskUuid.isEmpty()) {
                                JSONObject dataObj = ok.optJSONObject("data");
                                if (dataObj != null) taskUuid = sanitizeReceiptUuid(dataObj.opt("uuid"));
                            }
                            finishPaidReceipt(call, dispatchToken, ownsPrimaryReceipt, "succeeded", status, "", ok.optJSONArray("saved"), null, taskUuid);
                            receiptSettled = true;
                            return ok;
                        } catch (Exception saveFailure) {
                            JSONArray savedJson = toSavedJsonArray(partialSaved);
                            JSONArray incompleteJson = toStringJsonArray(incompletePaths);
                            if (!call.free) {
                                String detail = deadlineExpired.get() ? "request timed out" : saveFailure.getMessage();
                                boolean verifiedDownloadOnly = delivery == Delivery.RODIN
                                        && saveFailure instanceof RodinPollKeyUnavailable && !deadlineExpired.get();
                                JSONObject settled = finishPaidReceipt(
                                        call, dispatchToken, ownsPrimaryReceipt, "save_failed", status,
                                        "PAID_SAVE_FAILED", savedJson, incompleteJson, capturedTaskUuid[0],
                                        verifiedDownloadOnly, null);
                                receiptSettled = true;
                                StringBuilder msg = new StringBuilder();
                                msg.append("Paid request ").append(call.requestId)
                                        .append(" succeeded upstream (HTTP ").append(status)
                                        .append("), but saving or reading the response failed (")
                                        .append(safeDetail(detail)).append(").");
                                if (savedJson.length() > 0) {
                                    msg.append(" Already saved: ");
                                    for (int i = 0; i < savedJson.length(); i++) {
                                        if (i > 0) msg.append(", ");
                                        msg.append(savedJson.getJSONObject(i).optString("path"));
                                    }
                                    msg.append('.');
                                }
                                if (!incompletePaths.isEmpty()) {
                                    msg.append(" Incomplete file(s) may remain: ")
                                            .append(String.join(", ", incompletePaths))
                                            .append('.');
                                }
                                msg.append(" Do not resubmit the paid request");
                                Failure outFail = new Failure("PAID_SAVE_FAILED", msg.toString());
                                if (verifiedDownloadOnly && !deadlineExpired.get()
                                        && settled != null && capturedTaskUuid[0].equals(settled.opt("taskUuid"))) {
                                    outFail.downloadOnlyReceipt = settled;
                                    outFail.downloadOnlyShape = ((RodinPollKeyUnavailable) saveFailure).shape;
                                }
                                if (savedJson.length() > 0) outFail.saved = savedJson;
                                if (incompleteJson.length() > 0) outFail.incomplete = incompleteJson;
                                throw outFail;
                            }
                            String freePathsSuffix = buildFreePathSuffix(partialSaved, incompletePaths);
                            if (deadlineExpired.get()) {
                                Failure outFail = new Failure("TIMEOUT", "Taku service request timed out" + freePathsSuffix);
                                if (savedJson.length() > 0) outFail.saved = savedJson;
                                if (incompleteJson.length() > 0) outFail.incomplete = incompleteJson;
                                throw outFail;
                            }
                            if (saveFailure instanceof Failure) {
                                Failure f = (Failure) saveFailure;
                                Failure outFail;
                                if (!freePathsSuffix.isEmpty()) {
                                    String fMsg = f.getMessage() == null ? f.code : f.getMessage();
                                    StringBuilder merged = new StringBuilder(fMsg);
                                    if (!partialSaved.isEmpty() && !fMsg.contains("already published:")) {
                                        merged.append(buildAlreadyPublishedSuffix(partialSaved));
                                    }
                                    if (!incompletePaths.isEmpty() && !fMsg.contains("incomplete file(s):")) {
                                        merged.append(" (incomplete file(s): ")
                                                .append(String.join(", ", incompletePaths))
                                                .append(')');
                                    }
                                    outFail = new Failure(f.code, merged.toString());
                                } else {
                                    outFail = f;
                                }
                                if (savedJson.length() > 0) outFail.saved = savedJson;
                                if (incompleteJson.length() > 0) outFail.incomplete = incompleteJson;
                                throw outFail;
                            }
                            throw saveFailure;
                        }
                    }

                    BoundedBytes err = readBounded(
                            status >= 400 ? conn.getErrorStream() : conn.getInputStream(),
                            MAX_JSON_RESPONSE_BYTES,
                            deadlineNanos,
                            cancelled);
                    String errText = new String(err.bytes, StandardCharsets.UTF_8);

                    if (delivery == Delivery.GENERIC && status == 401 && attempt == 0 && isGatewayAuthUnauthorized(conn, errText)) {
                        // Gateway rejected auth before charging; clear transmitted so any refresh or
                        // pre-retry failure settles the receipt as 'failed' instead of 'outcome_unknown'/'transmitted'.
                        attemptTransmitted = false;
                        abortTask.cancel(false);
                        conn.disconnect();
                        conn = null;
                        TakuProxyRelay.TokenResult refreshed = fetchTokenWithBudget(
                                true, deadlineNanos, cancelled, "Timed out refreshing authentication");
                        if (refreshed.accessToken == null) {
                            throw signedOut(refreshed);
                        }
                        String refreshedSub = requireJwtSubject(refreshed.accessToken);
                        if (!call.accountSub.equals(refreshedSub)) {
                            throw new Failure(
                                    "STALE_CONFIRMATION",
                                    "Taku account changed during authentication refresh; ask the user to confirm again");
                        }
                        activeToken = refreshed.accessToken;
                        continue;
                    }

                    if (!call.free && attemptTransmitted && status >= 500 && status != 501) {
                        finishPaidReceipt(call, dispatchToken, ownsPrimaryReceipt, "outcome_unknown", status, "OUTCOME_UNKNOWN", null, null, "");
                        receiptSettled = true;
                        throw unknownOutcome(call.requestId, "Upstream returned HTTP " + status);
                    }
                    Failure mapped = mapHttpError(status, conn, errText, call);
                    boolean clawRodin=delivery==Delivery.RODIN && call.requestId.startsWith(CLAW_ID_PREFIX);
                    if (clawSubject!=null || clawRodin) mapped.status=status;
                    RodinReason diagnostic=clawRodin && status==400 && "BAD_REQUEST".equals(mapped.code)
                            ? rodinReason(err,conn,contentType) : null;
                    // A 409 idempotency/already-started conflict on a fresh paid call means a prior
                    // execution (including a transparent transport retry on GET) may have billed.
                    String terminalState = (!call.free && "REQUEST_CONFLICT".equals(mapped.code))
                            ? "outcome_unknown"
                            : "failed";
                    JSONObject settled=finishPaidReceipt(call, dispatchToken, ownsPrimaryReceipt, terminalState,
                            status,mapped.code,null,null,"",false,diagnostic);
                    if (diagnostic!=null && settled!=null && diagnostic.name().equals(settled.opt("rodinReason")))
                        mapped.rodinReason=diagnostic;
                    receiptSettled = true;
                    throw mapped;
                } catch (Failure failure) {
                    // Never overwrite an already-classified post-2xx PAID_SAVE_FAILED with OUTCOME_UNKNOWN.
                    if ("PAID_SAVE_FAILED".equals(failure.code)) {
                        throw failure;
                    }
                    if (!call.free && attemptTransmitted && ("TIMEOUT".equals(failure.code) || deadlineExpired.get())) {
                        finishPaidReceipt(call, dispatchToken, ownsPrimaryReceipt, "outcome_unknown", status, "OUTCOME_UNKNOWN", null, null, "");
                        receiptSettled = true;
                        throw unknownOutcome(call.requestId, "request timed out");
                    }
                    if (!call.free && attemptTransmitted && "TURN_NOT_ACTIVE".equals(failure.code)) {
                        finishPaidReceipt(call, dispatchToken, ownsPrimaryReceipt, "outcome_unknown", status, "TURN_NOT_ACTIVE", null, null, "");
                        receiptSettled = true;
                    } else if (!call.free && !attemptTransmitted && receiptBegun && !receiptSettled) {
                        finishPaidReceipt(call, dispatchToken, ownsPrimaryReceipt, "failed", status == 401 ? 401 : 0, failure.code, null, null, "");
                        receiptSettled = true;
                    }
                    if (call.free && deadlineExpired.get()
                            && !"TURN_NOT_ACTIVE".equals(failure.code)
                            && !"TIMEOUT".equals(failure.code)) {
                        String msg = failure.getMessage();
                        Failure wrapped = (msg != null && (msg.contains("already published:") || msg.contains("incomplete file(s):")))
                                ? new Failure("TIMEOUT", "Taku service request timed out: " + msg)
                                : new Failure("TIMEOUT", "Taku service request timed out");
                        wrapped.saved = failure.saved;
                        wrapped.incomplete = failure.incomplete;
                        throw wrapped;
                    }
                    throw failure;
                } catch (UnknownHostException | ConnectException preSend) {
                    if (!call.free && receiptBegun && !receiptSettled) {
                        finishPaidReceipt(call, dispatchToken, ownsPrimaryReceipt, "failed", 0, "OFFLINE", null, null, "");
                        receiptSettled = true;
                    }
                    throw new Failure("OFFLINE", "Taku service gateway is unreachable: " + safeMessage(preSend));
                } catch (SocketTimeoutException timeout) {
                    if (!call.free && attemptTransmitted) {
                        finishPaidReceipt(call, dispatchToken, ownsPrimaryReceipt, "outcome_unknown", status, "OUTCOME_UNKNOWN", null, null, "");
                        receiptSettled = true;
                        throw unknownOutcome(call.requestId, "request timed out");
                    }
                    if (!call.free && receiptBegun && !receiptSettled) {
                        finishPaidReceipt(call, dispatchToken, ownsPrimaryReceipt, "failed", status == 401 ? 401 : 0, "TIMEOUT", null, null, "");
                        receiptSettled = true;
                    }
                    throw new Failure("TIMEOUT", "Taku service request timed out");
                } catch (IOException io) {
                    if (deadlineExpired.get()) {
                        if (!call.free && attemptTransmitted) {
                            finishPaidReceipt(call, dispatchToken, ownsPrimaryReceipt, "outcome_unknown", status, "OUTCOME_UNKNOWN", null, null, "");
                            receiptSettled = true;
                            throw unknownOutcome(call.requestId, "request timed out");
                        }
                        if (!call.free && receiptBegun && !receiptSettled) {
                            finishPaidReceipt(call, dispatchToken, ownsPrimaryReceipt, "failed", status == 401 ? 401 : 0, "TIMEOUT", null, null, "");
                            receiptSettled = true;
                        }
                        throw new Failure("TIMEOUT", "Taku service request timed out");
                    }
                    if (!call.free && attemptTransmitted) {
                        finishPaidReceipt(call, dispatchToken, ownsPrimaryReceipt, "outcome_unknown", status, "OUTCOME_UNKNOWN", null, null, "");
                        receiptSettled = true;
                        throw unknownOutcome(call.requestId, io.getMessage());
                    }
                    if (!call.free && receiptBegun && !receiptSettled) {
                        finishPaidReceipt(call, dispatchToken, ownsPrimaryReceipt, "failed", status == 401 ? 401 : 0, "OFFLINE", null, null, "");
                        receiptSettled = true;
                    }
                    throw new Failure("OFFLINE", "Taku service gateway is unreachable: " + safeMessage(io));
                } finally {
                    if (abortTask != null) abortTask.cancel(false);
                    if (conn != null) conn.disconnect();
                }
            }
        } finally {
            if (!call.free && receiptBegun && !receiptSettled) {
                finishPaidReceipt(
                        call,
                        dispatchToken,
                        ownsPrimaryReceipt,
                        attemptTransmitted ? "outcome_unknown" : "failed",
                        0,
                        attemptTransmitted ? "OUTCOME_UNKNOWN" : "INTERNAL_ERROR",
                        null,
                        null,
                        "");
            }
            if (receiptBegun) {
                releaseInFlightDispatch(call, dispatchToken);
            }
        }
    }

    static boolean isGatewayAuthUnauthorized(HttpURLConnection conn, String errText) {
        if (conn != null) {
            if (conn.getHeaderField("X-Upstream-Status") != null
                    || conn.getHeaderField("X-Taku-Credits-Charged") != null
                    || conn.getHeaderField("X-Request-Id") != null) {
                return false;
            }
        }
        String trimmed = errText == null ? "" : errText.trim();
        if (trimmed.isEmpty()) {
            return !isAndroidRuntime() && conn != null;
        }
        if (!trimmed.startsWith("{")) return false;
        try {
            JSONObject obj = new JSONObject(trimmed);
            return obj.length() == 1 && "Unauthorized".equals(obj.optString("error"));
        } catch (Exception ignored) {
            return false;
        }
    }

    private JSONObject handleSuccessResponse(
            PreparedCall call,
            HttpURLConnection conn,
            int status,
            String contentType,
            long deadlineNanos,
            BooleanSupplier cancelled,
            List<SavedFile> partialSaved,
            List<String> incompletePaths,
            String[] capturedTaskUuid, Delivery delivery, String clawSubject) throws Exception {
        boolean vinyl = delivery == Delivery.VINYL;
        boolean artifactEndpoint = isArtifactDownloadEndpoint(call.service, call.method, call.path);
        boolean rodinEndpoint = isRodinEndpoint(call.service, call.method, call.path);
        boolean isStatusEndpoint = "hyper3d".equals(call.service) && "POST".equals(call.method) && "/status".equals(call.path);

        // Unsolicited HTTP 206 / Content-Range is always partial content and must never be accepted as complete.
        if (status == 206 || conn.getHeaderField("Content-Range") != null) {
            throw new Failure("UPSTREAM_ERROR", "Unexpected partial content response (HTTP " + status + ")");
        }

        if (isBinaryResponseContentType(contentType)) {
            if (vinyl || artifactEndpoint || rodinEndpoint || isStatusEndpoint) {
                throw new Failure(
                        "UPSTREAM_ERROR",
                        "Expected JSON response from /service/" + call.service + call.path + ", got " + contentType);
            }
            if (call.saveDir == null) {
                throw new Failure(
                        "UPSTREAM_ERROR",
                        "Service returned binary response (" + contentType + "), which requires saveDir");
            }
            if (status == 204) {
                throw new Failure("DOWNLOAD_FAILED", "Empty HTTP 204 binary response");
            }
            checkDeadlineAndCancelled(deadlineNanos, cancelled, "Timed out before saving response");
            long expectedBytes = expectedIdentityLength(conn);
            if (expectedBytes > MAX_DOWNLOAD_FILE_BYTES) {
                throw new Failure("FILE_TOO_LARGE", "Response exceeds 128 MiB limit");
            }
            String suggested = filenameFromContentDisposition(conn.getHeaderField("Content-Disposition"));
            if (suggested.isEmpty()) suggested = "output" + extensionForContentType(contentType);
            String safeName = sanitizeFilename(suggested, "", 0);
            File stageDir = createStageDirectory("dl-" + UUID.randomUUID());
            try {
                File staged = new File(stageDir, "response.bin");
                StagedCopy stagedCopy = stageStreamToFile(
                        conn.getInputStream(), staged, expectedBytes, deadlineNanos, cancelled);
                SavedFile saved = publishStagedFileToDir(
                        call.saveDir, safeName, staged, stagedCopy, deadlineNanos, cancelled, incompletePaths);
                partialSaved.add(saved);
                return new JSONObject()
                        .put("status", status)
                        .put("requestId", call.requestId)
                        .put("contentType", contentType)
                        .put("saved", toSavedJsonArray(partialSaved));
            } finally {
                deleteTreeQuietly(stageDir);
            }
        }

        long expectedBodyBytes = expectedIdentityLength(conn);
        BoundedBytes body = readBounded(conn.getInputStream(), MAX_JSON_RESPONSE_BYTES, deadlineNanos, cancelled);
        if (expectedBodyBytes >= 0 && !body.truncated && body.bytes.length < expectedBodyBytes) {
            throw new Failure(
                    "UPSTREAM_ERROR",
                    "Service response was truncated (" + body.bytes.length + " of " + expectedBodyBytes + " bytes)");
        }
        String strictUtf8 = decodeStrictUtf8OrNull(body.bytes, body.truncated);
        if (strictUtf8 == null) {
            throw new Failure("UPSTREAM_ERROR", "Service response contains invalid UTF-8 bytes");
        }
        String trimmedText = strictUtf8.trim();
        boolean jsonCt = isJsonContentType(contentType);
        boolean distinctKeys = rodinEndpoint || clawSubject != null;
        Object strictAny = jsonCt || distinctKeys
                ? parseStrictJsonAny(strictUtf8, distinctKeys) : parseStrictJsonContainer(strictUtf8);
        Object parsed = strictAny != null ? strictAny : (trimmedText.isEmpty() ? new JSONObject() : trimmedText);
        String taskUuid = strictAny instanceof JSONObject
                ? sanitizeReceiptUuid(((JSONObject) strictAny).opt("uuid")) : "";
        if (!taskUuid.isEmpty()) capturedTaskUuid[0] = taskUuid;

        if (vinyl) {
            if (!jsonCt || body.truncated) throw new Failure("UPSTREAM_ERROR", "Invalid figure response");
            return saveVinyl(call, strictAny, status, deadlineNanos, cancelled, partialSaved, incompletePaths);
        }
        if (artifactEndpoint) {
            checkDownloadOwner(clawSubject, deadlineNanos, cancelled);
            if (body.truncated || !(strictAny instanceof JSONObject)) {
                throw new Failure("UPSTREAM_ERROR", "Artifact download manifest was truncated or invalid");
            }
            JSONObject manifest = (JSONObject) strictAny;
            if (clawSubject != null) {
                if (rodinError(manifest))
                    throw new Failure("MODEL_FAILED", "The provider reported an unsuccessful model task");
                String requested = new JSONObject(call.jsonBody).getString("task_uuid");
                if ((manifest.has("task_uuid") && !requested.equals(manifest.opt("task_uuid")))
                        || (manifest.has("uuid") && !requested.equals(manifest.opt("uuid"))))
                    throw new Failure("REQUEST_CONFLICT", "Artifact manifest belongs to a different task");
            }
            if (!manifest.has("list") || !(manifest.opt("list") instanceof JSONArray)) {
                throw new Failure("UPSTREAM_ERROR", "Artifact download manifest is missing a valid 'list' array");
            }
            JSONArray list = (JSONArray) manifest.opt("list");
            if (list.length() > MAX_DOWNLOAD_FILES) {
                throw new Failure("UPSTREAM_ERROR", "Artifact download manifest exceeds " + MAX_DOWNLOAD_FILES + " files");
            }
            List<DownloadSpec> specs = new ArrayList<>(list.length());
            for (int i = 0; i < list.length(); i++) {
                JSONObject item = list.optJSONObject(i);
                if (item == null) {
                    throw new Failure("UPSTREAM_ERROR", "Malformed artifact entry at index " + i);
                }
                Object rawUrl = item.opt("url");
                if (!(rawUrl instanceof String)
                        || ((String) rawUrl).trim().isEmpty()
                        || containsControlChars((String) rawUrl)) {
                    throw new Failure("UPSTREAM_ERROR", "Missing artifact URL at index " + i);
                }
                if (clawSubject != null && (rodinError(item)
                        || (item.has("name") && !(item.opt("name") instanceof String))))
                    throw new Failure("UPSTREAM_ERROR", "Invalid model artifact at index " + i);
                String name = item.opt("name") instanceof String ? ((String) item.opt("name")).trim() : "";
                specs.add(new DownloadSpec(name, ((String) rawUrl).trim()));
            }
            JSONObject answer = new JSONObject().put("status", status).put("requestId", call.requestId);
            if (clawSubject != null) specs = clawModels(specs, deadlineNanos, cancelled);
            if (specs.isEmpty()) return answer.put("saved", new JSONArray()).put("ready", false);
            JSONArray saved = downloadSpecs(
                    specs, call.saveDir, call.free, deadlineNanos, cancelled, partialSaved, incompletePaths, clawSubject);
            if (clawSubject != null) answer.put("ready", true);
            return answer.put("saved", saved);
        }

        if (rodinEndpoint) {
            if (body.truncated || !(strictAny instanceof JSONObject)) {
                throw new Failure("UPSTREAM_ERROR", "Hyper3D /rodin returned truncated or malformed JSON response");
            }
            JSONObject rodin = (JSONObject) strictAny;
            if (taskUuid.isEmpty()) {
                throw new Failure("UPSTREAM_ERROR", "Hyper3D /rodin response uuid is "
                        + (rodin.isNull("uuid") ? "missing" : "invalid"));
            }
            JSONObject jobs = rodin.optJSONObject("jobs");
            RodinPollShape shape = rodinPollShape(rodin);
            boolean error = rodinError(rodin) || rodinError(jobs);
            if (error || (delivery == Delivery.RODIN && shape != RodinPollShape.KEY_VALID)) {
                // Preserve paid-save failure classification. Only a verified, settled batch
                // member can convert this marker into instructions for a free download.
                boolean message = rodin.has("message") || (jobs != null && jobs.has("message"));
                if (delivery == Delivery.RODIN && status == 201 && call.saveDir == null && jsonCt && !error
                        && (!message || rodinSubmittedNotice(rodin, jobs, shape))
                        && shape.downloadOnlyCandidate()
                        && RODIN_UUID.matcher(taskUuid).matches()) {
                    throw new RodinPollKeyUnavailable(shape);
                }
                throw new Failure("UPSTREAM_ERROR", "Hyper3D /rodin rejected, poll_key_shape=" + shape.name()
                        + ", error=" + error + ", message=" + message);
            }
            requireSubscriptionKey(jobs == null ? null : jobs.opt("subscription_key"),
                    "UPSTREAM_ERROR", "Hyper3D /rodin response jobs.subscription_key");
        } else if (isStatusEndpoint) {
            if (body.truncated || !(strictAny instanceof JSONObject)) {
                throw new Failure("UPSTREAM_ERROR", "Hyper3D /status returned truncated or malformed JSON response");
            }
        } else if (!call.free && isJsonContentType(contentType) && (body.truncated || strictAny == null)) {
            throw new Failure(
                    "UPSTREAM_ERROR",
                    "Paid service returned truncated, empty, invalid UTF-8, or malformed JSON response");
        }

        if (call.saveDir != null) {
            if (body.truncated) {
                throw new Failure(
                        "UPSTREAM_ERROR",
                        "Service response exceeded 256 KiB inline limit while saveDir was requested");
            }
            boolean looksJson = isJsonContentType(contentType)
                    || trimmedText.startsWith("{")
                    || trimmedText.startsWith("[");
            if (looksJson && strictAny == null) {
                throw new Failure(
                        "UPSTREAM_ERROR",
                        "Empty, invalid UTF-8, or malformed JSON response while saveDir was requested");
            }
            if (strictAny instanceof JSONObject) {
                JSONArray saved = downloadGenericArtifactsFromJson(
                        (JSONObject) strictAny, call.saveDir, call.free, deadlineNanos, cancelled,
                        partialSaved, incompletePaths);
                if (saved.length() > 0) {
                    return new JSONObject()
                            .put("status", status)
                            .put("requestId", call.requestId)
                            .put("saved", saved);
                }
            }
        }

        return new JSONObject()
                .put("status", status)
                .put("requestId", call.requestId)
                .put("contentType", contentType)
                .put("data", scrubResponseValue(parsed))
                .put("truncated", body.truncated);
    }

    private static String buildAlreadyPublishedSuffix(List<SavedFile> partialSaved) {
        if (partialSaved == null || partialSaved.isEmpty()) return "";
        List<String> paths = new ArrayList<>(partialSaved.size());
        for (SavedFile sf : partialSaved) paths.add(sf.displayPath);
        return " (already published: " + String.join(", ", paths) + ")";
    }

    private static String buildFreePathSuffix(List<SavedFile> partialSaved, List<String> incompletePaths) {
        StringBuilder sb = new StringBuilder();
        sb.append(buildAlreadyPublishedSuffix(partialSaved));
        if (incompletePaths != null && !incompletePaths.isEmpty()) {
            sb.append(" (incomplete file(s): ").append(String.join(", ", incompletePaths)).append(')');
        }
        return sb.toString();
    }

    private static JSONArray toSavedJsonArray(List<SavedFile> files) throws Exception {
        JSONArray arr = new JSONArray();
        for (SavedFile file : files) {
            arr.put(new JSONObject()
                    .put("name", file.name)
                    .put("path", file.displayPath)
                    .put("bytes", file.bytes));
        }
        return arr;
    }

    private static JSONArray toStringJsonArray(List<String> values) {
        JSONArray arr = new JSONArray();
        if (values != null) {
            for (String v : values) {
                if (v != null && !v.isEmpty()) arr.put(v);
            }
        }
        return arr;
    }

    private static String parseAssetsArray(JSONArray assets, List<DownloadSpec> specs) throws Failure {
        if (assets.length() > MAX_DOWNLOAD_FILES) {
            throw new Failure(
                    "UPSTREAM_ERROR",
                    "Artifact assets list exceeds maximum of " + MAX_DOWNLOAD_FILES + " files");
        }
        String malformedError = null;
        for (int i = 0; i < assets.length(); i++) {
            JSONObject item = assets.optJSONObject(i);
            if (item == null) {
                if (malformedError == null) malformedError = "Malformed asset entry at index " + i;
                continue;
            }
            Object rawUrl = item.opt("url");
            if (!(rawUrl instanceof String)
                    || ((String) rawUrl).trim().isEmpty()
                    || containsControlChars((String) rawUrl)) {
                if (malformedError == null) malformedError = "Missing asset URL at index " + i;
                continue;
            }
            String url = ((String) rawUrl).trim();
            String name = optStringStrict(item, "name", "").trim();
            if (name.isEmpty()) name = optStringStrict(item, "file_name", "").trim();
            if (name.isEmpty()) name = optStringStrict(item, "filename", "").trim();
            if (name.isEmpty()) {
                String fromUrl = extractPathBasename(stripQueryAndFragment(url));
                String ct = optStringStrict(item, "content_type", "").trim();
                if (fromUrl.isEmpty() && !ct.isEmpty()) {
                    name = "asset_" + i + extensionForContentType(ct);
                } else if (!fromUrl.isEmpty() && !fromUrl.contains(".") && !ct.isEmpty()) {
                    name = fromUrl + extensionForContentType(ct);
                }
            }
            specs.add(new DownloadSpec(name, url));
        }
        return malformedError;
    }

    private JSONArray downloadGenericArtifactsFromJson(
            JSONObject payload,
            ResolvedPath saveDir,
            boolean stageBatchFirst,
            long deadlineNanos,
            BooleanSupplier cancelled,
            List<SavedFile> partialSaved,
            List<String> incompletePaths) throws Exception {
        List<DownloadSpec> specs = new ArrayList<>();
        String malformedError = null;

        JSONObject managedMediaObj = null;
        if ("taku.managed-media-result.v1".equals(optStringStrict(payload, "schema_version", ""))) {
            managedMediaObj = payload;
        } else if (payload.opt("result") instanceof JSONObject) {
            JSONObject resObj = (JSONObject) payload.opt("result");
            if ("taku.managed-media-result.v1".equals(optStringStrict(resObj, "schema_version", ""))) {
                managedMediaObj = resObj;
            }
        }

        if (managedMediaObj != null) {
            Object rawAssets = managedMediaObj.opt("assets");
            if (!(rawAssets instanceof JSONArray) || ((JSONArray) rawAssets).length() == 0) {
                throw new Failure("UPSTREAM_ERROR", "Managed media result is missing a non-empty 'assets' array");
            }
            malformedError = parseAssetsArray((JSONArray) rawAssets, specs);
        } else {
            if (payload.has("list") && !payload.isNull("list")) {
                Object rawList = payload.opt("list");
                if (!(rawList instanceof JSONArray)) {
                    throw new Failure("UPSTREAM_ERROR", "Malformed artifact 'list' field");
                }
                JSONArray list = (JSONArray) rawList;
                if (list.length() > MAX_DOWNLOAD_FILES) {
                    throw new Failure(
                            "UPSTREAM_ERROR",
                            "Artifact list exceeds maximum of " + MAX_DOWNLOAD_FILES + " files");
                }
                for (int i = 0; i < list.length(); i++) {
                    JSONObject item = list.optJSONObject(i);
                    if (item == null) {
                        if (malformedError == null) malformedError = "Malformed artifact entry at index " + i;
                        continue;
                    }
                    Object rawUrl = item.opt("url");
                    if (!(rawUrl instanceof String)
                            || ((String) rawUrl).trim().isEmpty()
                            || containsControlChars((String) rawUrl)) {
                        if (malformedError == null) malformedError = "Missing artifact URL at index " + i;
                        continue;
                    }
                    String name = item.opt("name") instanceof String ? ((String) item.opt("name")).trim() : "";
                    specs.add(new DownloadSpec(name, ((String) rawUrl).trim()));
                }
            }
            // Empty 'list' falls through to 'images'; malformed non-empty 'list' does not.
            if (specs.isEmpty() && malformedError == null && payload.has("images") && !payload.isNull("images")) {
                Object rawImages = payload.opt("images");
                if (!(rawImages instanceof JSONArray)) {
                    throw new Failure("UPSTREAM_ERROR", "Malformed artifact 'images' field");
                }
                JSONArray images = (JSONArray) rawImages;
                if (images.length() > MAX_DOWNLOAD_FILES) {
                    throw new Failure(
                            "UPSTREAM_ERROR",
                            "Artifact image list exceeds maximum of " + MAX_DOWNLOAD_FILES + " files");
                }
                for (int i = 0; i < images.length(); i++) {
                    JSONObject item = images.optJSONObject(i);
                    if (item == null) {
                        if (malformedError == null) malformedError = "Malformed image entry at index " + i;
                        continue;
                    }
                    Object rawUrl = item.opt("url");
                    if (!(rawUrl instanceof String)
                            || ((String) rawUrl).trim().isEmpty()
                            || containsControlChars((String) rawUrl)) {
                        if (malformedError == null) malformedError = "Missing image URL at index " + i;
                        continue;
                    }
                    String name = item.opt("file_name") instanceof String
                            ? ((String) item.opt("file_name")).trim()
                            : "image_" + i;
                    specs.add(new DownloadSpec(name, ((String) rawUrl).trim()));
                }
            }
            // Empty 'list'/'images' falls through to 'assets'; malformed non-empty arrays do not.
            if (specs.isEmpty() && malformedError == null && payload.has("assets") && !payload.isNull("assets")) {
                Object rawAssets = payload.opt("assets");
                if (!(rawAssets instanceof JSONArray)) {
                    throw new Failure("UPSTREAM_ERROR", "Malformed artifact 'assets' field");
                }
                malformedError = parseAssetsArray((JSONArray) rawAssets, specs);
            }

            // Empty 'list'/'images'/'assets' falls through to single-URL keys; malformed non-empty arrays do not.
            // Explicit JSON null falls through; malformed non-null values fail unless a later key supplies a valid URL.
            if (specs.isEmpty() && malformedError == null) {
                String malformedSingleUrl = null;
                for (String key : Arrays.asList("model_url", "file_url", "url")) {
                    if (!payload.has(key) || payload.isNull(key)) continue;
                    Object raw = payload.opt(key);
                    if (raw instanceof String) {
                        String rawStr = (String) raw;
                        String url = rawStr.trim();
                        if (!url.isEmpty() && !containsControlChars(rawStr)) {
                            specs.add(new DownloadSpec("", url));
                            malformedSingleUrl = null;
                            break;
                        }
                    }
                    if (malformedSingleUrl == null) {
                        malformedSingleUrl = "Malformed artifact URL field '" + key + "'";
                    }
                }
                if (specs.isEmpty() && malformedSingleUrl != null) {
                    malformedError = malformedSingleUrl;
                }
            }
        }

        if (malformedError != null) {
            // Free calls fail before touching saveDir; paid calls salvage valid files first so
            // PAID_SAVE_FAILED and save_failed receipts preserve already-paid artifacts.
            if (!stageBatchFirst && !specs.isEmpty()) {
                downloadSpecs(specs, saveDir, false, deadlineNanos, cancelled, partialSaved, incompletePaths, null);
            }
            throw new Failure("UPSTREAM_ERROR", malformedError);
        }
        if (specs.isEmpty()) return new JSONArray();
        return downloadSpecs(specs, saveDir, stageBatchFirst, deadlineNanos, cancelled, partialSaved, incompletePaths, null);
    }

    // Only verified claw retrievals want a single GLB. Never publish a preview or make
    // its GET a prerequisite for the model. Generic /download keeps its all-files contract.
    private List<DownloadSpec> clawModels(List<DownloadSpec> specs, long deadline, BooleanSupplier cancelled)
            throws Exception {
        List<DownloadSpec> models = new ArrayList<>(), unnamed = new ArrayList<>();
        for (DownloadSpec spec : specs) {
            String name = extractPathBasename(stripQueryAndFragment(spec.name)).toLowerCase(Locale.ROOT);
            String path = extractPathBasename(stripQueryAndFragment(spec.url)).toLowerCase(Locale.ROOT);
            // Use the original suffix before generic sanitization can truncate a long name to .bin.
            if (name.endsWith(".glb") || path.endsWith(".glb")) {
                models.add(spec);
            } else if (preview(name) || preview(path)) {
                try (DownloadLease lease = new DownloadLease(deadline, cancelled)) {
                    resolveDownloadTarget(artifactUri(spec.url), ARTIFACT, lease, deadline);
                }
            } else {
                // Opaque links and labels are only candidates. The staged bytes must pass
                // exactly the same size and GLB checks as a named model.
                unnamed.add(spec);
            }
        }
        return models.isEmpty() ? unnamed : models;
    }

    private static boolean preview(String name) {
        return name.equals("preview") || name.equals("thumbnail")
                || name.matches(".*[.](webp|png|jpe?g|gif|avif|mp4|webm)");
    }

    private JSONArray downloadSpecs(
            List<DownloadSpec> specs,
            ResolvedPath saveDir,
            boolean stageBatchFirst,
            long deadlineNanos,
            BooleanSupplier cancelled,
            List<SavedFile> partialSaved,
            List<String> incompletePaths,
            String clawSubject) throws Exception {
        File batchDir = createStageDirectory("dl-" + UUID.randomUUID());
        try {
            if (stageBatchFirst) {
                // Two-phase free batch: download every artifact into broker-exclusive 0700 staging first
                // so network/manifest failures leave saveDir completely untouched with zero deletes needed.
                List<File> stagedFiles = new ArrayList<>(specs.size());
                List<StagedCopy> stagedCopies = new ArrayList<>(specs.size());
                List<String> baseNames = new ArrayList<>(specs.size());
                for (int i = 0; i < specs.size(); i++) {
                    checkDeadlineAndCancelled(deadlineNanos, cancelled, "Artifact download timed out");
                    DownloadSpec spec = specs.get(i);
                    String baseName = sanitizeFilename(spec.name, spec.url, i);
                    File staged = new File(batchDir, "artifact_" + i + ".bin");
                    StagedCopy copy = downloadExternalUrlToFile(spec.url, staged, deadlineNanos, cancelled, clawSubject);
                    if (clawSubject != null) {
                        try {
                            ClawJobs.validateModel(staged.toPath());
                        } catch (IllegalArgumentException bad) {
                            throw new Failure("INVALID_GLB", "Model failed the GLB size or header check");
                        } catch (IOException io) {
                            throw new Failure("STORAGE_ERROR", "Cannot verify staged model");
                        }
                        if (!stagedCopies.isEmpty()) {
                            if (!stagedCopies.get(0).sha256.equals(copy.sha256))
                                throw new Failure("AMBIGUOUS_MODEL", "Multiple distinct GLBs for one task");
                            continue;
                        }
                        baseName = "model.glb";
                    }
                    stagedFiles.add(staged);
                    stagedCopies.add(copy);
                    baseNames.add(baseName);
                }
                try {
                    for (int i = 0; i < stagedFiles.size(); i++) {
                        checkDownloadOwner(clawSubject, deadlineNanos, cancelled);
                        checkDeadlineAndCancelled(deadlineNanos, cancelled, "Timed out publishing downloaded files");
                        SavedFile published = publishStagedFileToDir(
                                saveDir, baseNames.get(i), stagedFiles.get(i), stagedCopies.get(i),
                                deadlineNanos, cancelled, incompletePaths);
                        partialSaved.add(published);
                    }
                    return toSavedJsonArray(partialSaved);
                } catch (Exception publishFailed) {
                    if (!partialSaved.isEmpty() && publishFailed instanceof Failure) {
                        Failure f = (Failure) publishFailed;
                        throw new Failure(
                                f.code,
                                f.getMessage() + buildAlreadyPublishedSuffix(partialSaved));
                    }
                    throw publishFailed;
                }
            }
            for (int i = 0; i < specs.size(); i++) {
                checkDeadlineAndCancelled(deadlineNanos, cancelled, "Artifact download timed out");
                DownloadSpec spec = specs.get(i);
                String baseName = sanitizeFilename(spec.name, spec.url, i);
                File staged = new File(batchDir, "artifact_" + i + ".bin");
                try {
                    StagedCopy copy = downloadExternalUrlToFile(spec.url, staged, deadlineNanos, cancelled);
                    SavedFile file = publishStagedFileToDir(
                            saveDir, baseName, staged, copy, deadlineNanos, cancelled, incompletePaths);
                    partialSaved.add(file);
                } finally {
                    staged.delete();
                }
            }
            return toSavedJsonArray(partialSaved);
        } finally {
            deleteTreeQuietly(batchDir);
        }
    }

    private static StagedCopy stageStreamToFile(
            InputStream input,
            File destFile,
            long expectedBytes,
            long deadlineNanos,
            BooleanSupplier cancelled) throws Exception {
        if (input == null) throw new Failure("DOWNLOAD_FAILED", "Empty response stream");
        createFile0600(destFile);
        StagedCopy copy;
        try (SeekableByteChannel ch = FileChannel.open(destFile.toPath(), StandardOpenOption.WRITE)) {
            copy = copyBoundedToChannelWithDigest(input, ch, MAX_DOWNLOAD_FILE_BYTES, deadlineNanos, cancelled);
        }
        if (copy.bytes == 0) throw new Failure("DOWNLOAD_FAILED", "Downloaded artifact was empty");
        if (expectedBytes >= 0 && copy.bytes != expectedBytes) {
            throw new Failure(
                    "DOWNLOAD_FAILED",
                    "Downloaded artifact was truncated (" + copy.bytes + " of " + expectedBytes + " bytes)");
        }
        return copy;
    }

    private StagedCopy downloadExternalUrlToFile(
            String initialUrl,
            File destFile,
            long deadlineNanos,
            BooleanSupplier cancelled) throws Exception {
        return downloadExternalUrlToFile(initialUrl, destFile, deadlineNanos, cancelled, null);
    }

    private StagedCopy downloadExternalUrlToFile(
            String initialUrl, File destFile, long deadlineNanos, BooleanSupplier cancelled,
            String clawSubject) throws Exception {
        return download(initialUrl, ARTIFACT, deadlineNanos, cancelled, clawSubject, (body, type, expectedBytes) ->
                stageStreamToFile(body, destFile, expectedBytes, deadlineNanos, cancelled));
    }

    /** {@link CardMediaPolicy.Download}: a small public file kept in memory. Refusals are codes that name no address. */
    CardMediaPolicy.Fetched downloadPublic(
            String url, Set<String> types, int maxBytes, long deadlineNanos, BooleanSupplier cancelled) throws Exception {
        DownloadRules rules = new DownloadRules(
                PUBLIC_CONNECT_TIMEOUT_MS, PUBLIC_READ_TIMEOUT_MS, maxBytes, "TakuOS-CardImage/1.0", types);
        try {
            return download(url, rules, deadlineNanos, cancelled, null, (body, type, expectedBytes) -> {
                byte[] bytes = body.readNBytes(maxBytes + 1);
                if (bytes.length > maxBytes) throw new Failure("FILE_TOO_LARGE", "Downloaded file exceeds its limit");
                if (expectedBytes >= 0 && bytes.length != expectedBytes) throw new Failure("DOWNLOAD_FAILED", "Downloaded file was truncated");
                return new CardMediaPolicy.Fetched(type, bytes);
            });
        } catch (Failure refused) {
            throw new IOException(switch (refused.code) {
                case "TURN_NOT_ACTIVE" -> refused.code;
                case "TIMEOUT" -> "IMAGE_FETCH_TIMEOUT";
                case "FILE_TOO_LARGE" -> "IMAGE_SOURCE_TOO_LARGE";
                case "UNEXPECTED_TYPE" -> "IMAGE_SOURCE_TYPE";
                case "DOWNLOAD_BLOCKED" -> "IMAGE_HOST_REFUSED";
                default -> refused.status > 0 ? "IMAGE_SOURCE_HTTP_" + refused.status : "IMAGE_HOST_UNAVAILABLE";
            });
        }
    }

    /** What one kind of download may take. With {@code types}, only a public page or picture of these types is accepted. */
    private record DownloadRules(int connectMs, int readMs, long maxBytes, String userAgent, Set<String> types) {}

    private static final DownloadRules ARTIFACT = new DownloadRules(
            CONNECT_TIMEOUT_MS, DOWNLOAD_TIMEOUT_MS, MAX_DOWNLOAD_FILE_BYTES, "taku-os-service/1", null);

    private interface DownloadSink<T> {
        T take(InputStream body, String type, long expectedBytes) throws Exception;
    }

    /** The one way a file is downloaded from outside: every hop is checked, resolved and pinned anew. */
    private <T> T download(
            String initialUrl, DownloadRules rules, long deadlineNanos, BooleanSupplier cancelled,
            String clawSubject, DownloadSink<T> sink) throws Exception {
        URI current = artifactUri(initialUrl);
        try (DownloadLease lease = new DownloadLease(deadlineNanos, cancelled)) {
            for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
                checkDeadlineAndCancelled(deadlineNanos, cancelled, "Artifact download timed out");
                if (rules.types() != null) requirePublicUrl(current);
                HttpURLConnection conn = null;
                try {
                    InputStream body;
                    String type;
                    long expectedBytes;
                    try {
                        conn = openDownloadConnection(current, rules, lease, deadlineNanos);
                        checkDownloadOwner(clawSubject, deadlineNanos, cancelled);
                        int remainingMs = requireRemainingMs(deadlineNanos, "Artifact download timed out");
                        conn.setConnectTimeout(Math.min(rules.connectMs(), remainingMs));
                        conn.setReadTimeout(Math.min(rules.readMs(), remainingMs));
                        conn.setInstanceFollowRedirects(false);
                        conn.setRequestMethod("GET");
                        conn.setRequestProperty("User-Agent", rules.userAgent());
                        if (rules.types() != null) conn.setRequestProperty("Accept", String.join(", ", new TreeSet<>(rules.types())));
                        int status = conn.getResponseCode();
                        checkDownloadOwner(clawSubject, deadlineNanos, cancelled);
                        if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                            String location = conn.getHeaderField("Location");
                            if (location == null || location.isEmpty() || hop == MAX_REDIRECTS) {
                                throw new Failure("DOWNLOAD_FAILED", "Artifact redirect failed");
                            }
                            current = current.resolve(artifactUri(location));
                            continue;
                        }
                        if (status != 200 || conn.getHeaderField("Content-Range") != null) {
                            Failure failure = new Failure("DOWNLOAD_FAILED",
                                    status == 206 || conn.getHeaderField("Content-Range") != null
                                            ? "Unexpected partial content response (HTTP " + status + ") downloading artifact"
                                            : "Artifact download returned HTTP " + status);
                            if (clawSubject != null || rules.types() != null) failure.status = status;
                            throw failure;
                        }
                        type = CardMediaPolicy.mediaType(conn.getHeaderField("Content-Type"));
                        if (rules.types() != null && !rules.types().contains(type)) {
                            throw new Failure("UNEXPECTED_TYPE", "Downloaded file is of another type");
                        }
                        expectedBytes = expectedIdentityLength(conn);
                        if (expectedBytes > rules.maxBytes()) {
                            throw new Failure("FILE_TOO_LARGE", "Downloaded file exceeds "
                                    + (rules.maxBytes() >> 20) + " MiB limit");
                        }
                        body = lease.network(conn.getInputStream());
                    } catch (IOException network) {
                        throw lease.classify(network, "Artifact download failed");
                    }
                    // Outside the network classification: staging errors keep their storage meaning.
                    return sink.take(body, type, expectedBytes);
                } finally {
                    if (conn != null) conn.disconnect();
                }
            }
        }
        throw new Failure("DOWNLOAD_FAILED", "Too many redirects downloading artifact");
    }

    private static void requirePublicUrl(URI uri) throws Failure {
        try {
            CardMediaPolicy.publicHttps(uri.toString());
        } catch (IOException refused) {
            throw new Failure("DOWNLOAD_BLOCKED", "Refusing a non-public address");
        }
    }

    private static URI artifactUri(String rawUrl) throws Failure {
        try {
            return URI.create(rawUrl);
        } catch (IllegalArgumentException bad) {
            throw new Failure("DOWNLOAD_BLOCKED", "Malformed artifact URL");
        }
    }

    private static boolean isLoopbackHost(String host) {
        return "127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host) || "[::1]".equals(host);
    }

    private record DownloadTarget(List<InetAddress> addresses, LeasedSockets sockets) {}

    private HttpURLConnection openDownloadConnection(
            URI uri, DownloadRules rules, DownloadLease lease, long deadlineNanos) throws Exception {
        DownloadTarget target = resolveDownloadTarget(uri, rules, lease, deadlineNanos);
        HttpURLConnection conn = downloadConnector.open(uri, target.addresses(), target.sockets());
        lease.register(conn::disconnect, 0);
        return conn;
    }

    private DownloadTarget resolveDownloadTarget(
            URI uri, DownloadRules rules, DownloadLease lease, long deadlineNanos) throws Exception {
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        if (host.isEmpty()) throw new Failure("DOWNLOAD_BLOCKED", "Missing artifact host");
        if (uri.getRawUserInfo() != null) {
            throw new Failure("DOWNLOAD_BLOCKED", "Artifact URL must not contain userinfo");
        }
        boolean loopbackTest = allowLoopbackDownloads && isLoopbackHost(host);
        if (!"https".equals(scheme)) {
            if (!(loopbackTest && "http".equals(scheme))) {
                throw new Failure("DOWNLOAD_BLOCKED", "Artifact URL must use https");
            }
        } else if (uri.getPort() != -1 && uri.getPort() != 443) {
            throw new Failure("DOWNLOAD_BLOCKED", "Artifact URL must use standard HTTPS port 443");
        }
        Proxy proxy;
        try {
            proxy = loopbackTest ? null : lease.route(network);
        } catch (IOException invalid) {
            throw new Failure("DOWNLOAD_BLOCKED", safeMessage(invalid));
        }
        LeasedSockets sockets = new LeasedSockets(
                lease, proxy == null ? null : (InetSocketAddress) proxy.address());
        // Behind FlClash, local DNS answers are synthetic 198.18.0.0/15 addresses. The broker then
        // resolves through the proxy itself and asks the proxy to tunnel to the address it validated.
        InetAddress[] resolved = proxy == null
                ? lookupSystemDns(host, deadlineNanos)
                : lookupThroughProxy(host, rules, sockets, lease, deadlineNanos);
        if (resolved == null || resolved.length == 0) {
            throw new Failure("DOWNLOAD_BLOCKED", "Unresolvable artifact host");
        }
        List<InetAddress> addresses = new ArrayList<>(resolved.length);
        for (InetAddress addr : resolved) {
            if (!allowLoopbackDownloads && isPrivateOrLocalAddress(addr)) {
                throw new Failure("DOWNLOAD_BLOCKED", "Refusing non-public artifact host");
            }
            if (allowLoopbackDownloads && !addr.isLoopbackAddress() && isPrivateOrLocalAddress(addr)) {
                throw new Failure("DOWNLOAD_BLOCKED", "Refusing non-public artifact host");
            }
            addresses.add(addr);
        }
        return new DownloadTarget(addresses, sockets);
    }

    /**
     * Looks up IPv4 addresses over DNS-over-HTTPS on the calling thread, through the download's own
     * leased sockets, so the lookup shares its lease and deadline.
     */
    private InetAddress[] lookupThroughProxy(
            String host, DownloadRules rules, LeasedSockets sockets, DownloadLease lease, long deadlineNanos) throws Exception {
        URI query = URI.create(DOH_RESOLVER + "?type=A&name=" + URLEncoder.encode(host, "UTF-8"));
        HttpURLConnection conn = downloadConnector.open(
                query, List.of(InetAddress.getByAddress("1.1.1.1", DOH_RESOLVER_ADDRESS)), sockets);
        try {
            lease.register(conn::disconnect, 0);
            int remainingMs = requireRemainingMs(deadlineNanos, "Artifact DNS lookup timed out");
            conn.setConnectTimeout(Math.min(rules.connectMs(), remainingMs));
            conn.setReadTimeout(Math.min(rules.readMs(), remainingMs));
            conn.setInstanceFollowRedirects(false);
            // Left out, Android names the phone's model and build to the resolver.
            conn.setRequestProperty("User-Agent", rules.userAgent());
            conn.setRequestProperty("Accept", "application/dns-json");
            int status = conn.getResponseCode();
            if (status != 200) throw new Failure("DOWNLOAD_FAILED", "DNS-over-HTTPS lookup returned HTTP " + status);
            byte[] body;
            try (InputStream in = conn.getInputStream()) {
                body = in.readNBytes(MAX_DOH_ANSWER_BYTES + 1);
            }
            if (body.length > MAX_DOH_ANSWER_BYTES) {
                throw new Failure("DOWNLOAD_FAILED", "DNS-over-HTTPS answer is too large");
            }
            JSONObject answer;
            try {
                answer = new JSONObject(new String(body, StandardCharsets.UTF_8));
            } catch (JSONException malformed) {
                throw new Failure("DOWNLOAD_FAILED", "DNS-over-HTTPS answer is malformed");
            }
            int rcode = answer.optInt("Status", -1);
            if (rcode == DNS_NXDOMAIN) throw new Failure("DOWNLOAD_BLOCKED", "Unresolvable artifact host");
            if (rcode != 0) throw new Failure("DOWNLOAD_FAILED", "DNS-over-HTTPS lookup failed with DNS status " + rcode);
            List<InetAddress> addresses = new ArrayList<>();
            JSONArray records = answer.optJSONArray("Answer");
            for (int i = 0; records != null && i < records.length(); i++) {
                JSONObject record = records.optJSONObject(i);
                String data = record == null ? "" : record.optString("data");
                if (record != null && record.optInt("type") == DNS_TYPE_A && DOH_IPV4.matcher(data).matches()) {
                    String[] octets = data.split("\\.");
                    byte[] raw = new byte[4];
                    for (int b = 0; b < 4; b++) raw[b] = (byte) Integer.parseInt(octets[b]);
                    addresses.add(InetAddress.getByAddress(host, raw));
                }
            }
            if (addresses.isEmpty()) throw new Failure("DOWNLOAD_BLOCKED", "Unresolvable artifact host");
            return addresses.toArray(new InetAddress[0]);
        } catch (IOException error) {
            throw lease.classify(error, "Artifact DNS-over-HTTPS lookup failed");
        } finally {
            conn.disconnect();
        }
    }

    /** System DNS cannot be interrupted, so it runs on a helper thread bounded by the deadline. */
    private InetAddress[] lookupSystemDns(String host, long deadlineNanos) throws Failure {
        int remainingMs = requireRemainingMs(deadlineNanos, "Artifact DNS lookup timed out");
        Future<InetAddress[]> dnsFuture = DNS_EXECUTOR.submit(() -> dnsResolver.resolve(host));
        try {
            return dnsFuture.get(remainingMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException timeout) {
            dnsFuture.cancel(true);
            throw new Failure("TIMEOUT", "Artifact DNS lookup timed out");
        } catch (InterruptedException interrupted) {
            dnsFuture.cancel(true);
            Thread.currentThread().interrupt();
            throw new Failure("TURN_NOT_ACTIVE", "The conversation turn stopped during DNS lookup");
        } catch (ExecutionException exec) {
            if (exec.getCause() instanceof UnknownHostException) {
                throw new Failure("DOWNLOAD_BLOCKED", "Unresolvable artifact host");
            }
            throw new Failure("DOWNLOAD_FAILED", "Artifact DNS resolution failed");
        }
    }

    private static HttpURLConnection openPinnedHttps(
            URI uri, List<InetAddress> addresses, SocketFactory sockets) throws Exception {
        try {
            return PinnedHttpsConnection.open(uri, addresses, sockets);
        } catch (ReflectiveOperationException | LinkageError | RuntimeException unavailable) {
            throw new Failure("DOWNLOAD_BLOCKED", "Pinned HTTPS artifact downloader is unavailable on this runtime");
        }
    }

    private static HttpURLConnection openLoopbackDownload(
            URI uri, List<InetAddress> addresses, SocketFactory sockets) throws IOException {
        return (HttpURLConnection) uri.toURL().openConnection(Proxy.NO_PROXY);
    }

    static boolean isPrivateOrLocalAddress(InetAddress addr) {
        return !CardMediaPolicy.publicAddress(addr);
    }

    private static final class MultipartEnvelope {
        final List<byte[]> fieldParts;
        final List<byte[]> fileHeaders;
        final byte[] crlf;
        final byte[] closing;
        final long totalBytes;

        MultipartEnvelope(List<byte[]> fieldParts, List<byte[]> fileHeaders, byte[] crlf, byte[] closing, long totalBytes) {
            this.fieldParts = fieldParts;
            this.fileHeaders = fileHeaders;
            this.crlf = crlf;
            this.closing = closing;
            this.totalBytes = totalBytes;
        }
    }

    private static MultipartEnvelope prepareMultipartEnvelope(
            String boundary,
            Map<String, String> fields,
            List<UploadFile> files) throws Failure {
        byte[] crlf = "\r\n".getBytes(StandardCharsets.US_ASCII);
        byte[] closing = ("--" + boundary + "--\r\n").getBytes(StandardCharsets.US_ASCII);

        List<byte[]> fieldParts = new ArrayList<>();
        long totalBytes = closing.length;
        for (Map.Entry<String, String> entry : fields.entrySet()) {
            String header = "--" + boundary + "\r\n"
                    + "Content-Disposition: form-data; name=\"" + sanitizeQuoted(entry.getKey()) + "\"\r\n\r\n";
            byte[] hb = header.getBytes(StandardCharsets.UTF_8);
            byte[] vb = entry.getValue().getBytes(StandardCharsets.UTF_8);
            fieldParts.add(hb);
            fieldParts.add(vb);
            totalBytes += hb.length + vb.length + crlf.length;
        }

        List<byte[]> fileHeaders = new ArrayList<>();
        for (UploadFile f : files) {
            String header = "--" + boundary + "\r\n"
                    + "Content-Disposition: form-data; name=\"" + sanitizeQuoted(f.field)
                    + "\"; filename=\"" + sanitizeQuoted(f.filename) + "\"\r\n"
                    + "Content-Type: " + f.contentType + "\r\n\r\n";
            byte[] hb = header.getBytes(StandardCharsets.UTF_8);
            fileHeaders.add(hb);
            totalBytes += hb.length + f.length + crlf.length;
        }

        if (totalBytes > MAX_UPLOAD_BYTES + 256 * 1024L) {
            throw new Failure("PAYLOAD_TOO_LARGE", "Multipart payload exceeds 24 MiB limit");
        }
        return new MultipartEnvelope(fieldParts, fileHeaders, crlf, closing, totalBytes);
    }

    private static void writeMultipartBody(
            HttpURLConnection conn,
            String boundary,
            MultipartEnvelope envelope,
            List<UploadFile> files,
            long deadlineNanos,
            BooleanSupplier cancelled) throws Exception {
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
        conn.setFixedLengthStreamingMode(envelope.totalBytes);

        byte[] buffer = new byte[8192];
        try (OutputStream out = conn.getOutputStream()) {
            for (int i = 0; i < envelope.fieldParts.size(); i += 2) {
                out.write(envelope.fieldParts.get(i));
                out.write(envelope.fieldParts.get(i + 1));
                out.write(envelope.crlf);
            }
            for (int i = 0; i < files.size(); i++) {
                UploadFile f = files.get(i);
                out.write(envelope.fileHeaders.get(i));
                long remaining = f.length;
                try (InputStream in = new BufferedInputStream(new FileInputStream(f.stagedFile))) {
                    while (remaining > 0) {
                        checkDeadlineAndCancelled(deadlineNanos, cancelled, "Multipart upload timed out");
                        int n = in.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                        if (n < 0) {
                            throw new IOException("Staged upload snapshot truncated: " + f.filename);
                        }
                        out.write(buffer, 0, n);
                        remaining -= n;
                    }
                }
                out.write(envelope.crlf);
            }
            out.write(envelope.closing);
            out.flush();
        }
    }

    private HttpResult publicGet(String path, int maxBytes) throws Exception {
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(DOCS_TIMEOUT_MS);
        HttpURLConnection conn = openGatewayConnection(workerBase + path, CONNECT_TIMEOUT_MS, DOCS_TIMEOUT_MS);
        AtomicBoolean deadlineExpired = new AtomicBoolean(false);
        ScheduledFuture<?> abortTask = armDeadlineAbort(conn, deadlineNanos, deadlineExpired);
        try {
            conn.setRequestMethod("GET");
            conn.setRequestProperty("Accept", "application/json, text/markdown, text/plain");
            conn.setRequestProperty("User-Agent", "taku-os-service/1");
            int status = conn.getResponseCode();
            BoundedBytes body = readBounded(
                    status >= 400 ? conn.getErrorStream() : conn.getInputStream(),
                    maxBytes,
                    deadlineNanos,
                    () -> false);
            return new HttpResult(status, body.bytes, body.truncated);
        } catch (SocketTimeoutException timeout) {
            throw new Failure("TIMEOUT", "Taku service catalog/docs request timed out");
        } catch (IOException io) {
            if (deadlineExpired.get()) {
                throw new Failure("TIMEOUT", "Taku service catalog/docs request timed out");
            }
            throw new Failure("OFFLINE", "Taku service gateway is unreachable: " + safeMessage(io));
        } finally {
            abortTask.cancel(false);
            conn.disconnect();
        }
    }

    private HttpURLConnection openGatewayConnection(String rawUrl, int connectMs, int readMs) throws IOException {
        HttpURLConnection conn = network.open(URI.create(rawUrl).toURL());
        conn.setConnectTimeout(connectMs);
        conn.setReadTimeout(readMs);
        conn.setInstanceFollowRedirects(false);
        return conn;
    }

    private static boolean hasFiles(Object raw) {
        return raw instanceof JSONArray && ((JSONArray) raw).length() > 0
                || (raw != null && !JSONObject.NULL.equals(raw) && !(raw instanceof JSONArray));
    }

    private List<UploadFile> stageUploadFiles(
            Object raw, File stageDir, long deadlineNanos, BooleanSupplier cancelled) throws Exception {
        if (!(raw instanceof JSONArray)) {
            throw new Failure("INVALID_ARGUMENT", "files must be an array");
        }
        JSONArray arr = (JSONArray) raw;
        if (arr.length() > MAX_UPLOAD_FILES) {
            throw new Failure("INVALID_ARGUMENT", "At most " + MAX_UPLOAD_FILES + " files per request");
        }
        List<UploadFile> out = new ArrayList<>();
        long cumulative = 0;
        for (int i = 0; i < arr.length(); i++) {
            checkDeadlineAndCancelled(deadlineNanos, cancelled, "Timed out staging upload files");
            JSONObject item = arr.optJSONObject(i);
            if (item == null) throw new Failure("INVALID_ARGUMENT", "Each file entry must be an object");
            String field = optStringStrict(item, "field", "images").trim();
            if (!FIELD_NAME.matcher(field).matches()) {
                throw new Failure("INVALID_ARGUMENT", "Invalid upload field name");
            }
            String rawPath = optStringStrict(item, "path", "").trim();
            ResolvedPath resolved = parseUnderRoot(rawPath, true);
            String filename = optStringStrict(item, "filename", "").trim();
            if (filename.isEmpty()) filename = resolved.segments.get(resolved.segments.size() - 1);
            filename = sanitizeFilename(filename, "", i);
            String contentType = optStringStrict(item, "contentType", "").trim();
            if (contentType.isEmpty()) contentType = guessContentType(filename);
            if (contentType.indexOf('\r') >= 0 || contentType.indexOf('\n') >= 0) {
                throw new Failure("INVALID_ARGUMENT", "Invalid contentType");
            }

            File staged = new File(stageDir, "upload_" + i + ".bin");
            StagedCopy copy = copySourceToStage(resolved, staged, MAX_UPLOAD_BYTES - cumulative, deadlineNanos, cancelled);
            if (copy.bytes <= 0) {
                throw new Failure("INVALID_ARGUMENT", "Upload file is empty: " + filename);
            }
            cumulative += copy.bytes;
            out.add(new UploadFile(field, resolved.displayPath, filename, contentType, copy.bytes, copy.sha256, staged,
                    stagedImage(staged)));
        }
        return out;
    }

    private List<UploadFile> reverifyStagedUploads(
            List<UploadFile> staged, long deadlineNanos, BooleanSupplier cancelled) throws Exception {
        List<UploadFile> verified = new ArrayList<>(staged.size());
        for (UploadFile f : staged) {
            checkDeadlineAndCancelled(deadlineNanos, cancelled, "Timed out verifying staged upload");
            if (!f.stagedFile.isFile() || Files.isSymbolicLink(f.stagedFile.toPath())) {
                throw new Failure("STALE_CONFIRMATION", "Staged upload snapshot is missing");
            }
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[8192];
            long len = 0;
            try (InputStream in = new BufferedInputStream(new FileInputStream(f.stagedFile))) {
                int n;
                while ((n = in.read(buf)) != -1) {
                    checkDeadlineAndCancelled(deadlineNanos, cancelled, "Timed out verifying staged upload");
                    md.update(buf, 0, n);
                    len += n;
                }
            }
            String actualHash = toHex(md.digest());
            if (len != f.length || !actualHash.equals(f.sha256)) {
                throw new Failure("STALE_CONFIRMATION", "Staged upload snapshot changed");
            }
            verified.add(f);
        }
        return verified;
    }

    private StagedCopy copySourceToStage(
            ResolvedPath source, File stagedDest, long maxBytes, long deadlineNanos, BooleanSupplier cancelled)
            throws Exception {
        Path root = source.root.canonicalRoot();
        boolean anchored = source.root.anchorDir != null && Files.isDirectory(source.root.anchorDir);
        Path openBase = anchored ? source.root.anchorDir : root;
        Object expectedOpenBaseKey = anchored ? source.root.pinnedAnchorKey : source.root.pinnedFileKey;
        int rootBoundaryIndex = anchored ? source.root.anchorSegments.size() - 1 : -1;
        List<String> fullSegments = new ArrayList<>();
        if (anchored) fullSegments.addAll(source.root.anchorSegments);
        fullSegments.addAll(source.segments);

        try (DirectoryStream<Path> stream = Files.newDirectoryStream(openBase)) {
            if (stream instanceof SecureDirectoryStream) {
                SecureDirectoryStream<Path> sds = (SecureDirectoryStream<Path>) stream;
                Object openedBaseKey = sds.getFileAttributeView(BasicFileAttributeView.class).readAttributes().fileKey();
                if (expectedOpenBaseKey != null && !expectedOpenBaseKey.equals(openedBaseKey)) {
                    throw new Failure("PATH_NOT_ALLOWED", "Allowed root directory identity changed");
                }
                return copyFromSecureDir(
                        sds,
                        fullSegments,
                        0,
                        rootBoundaryIndex,
                        source.root.pinnedFileKey,
                        stagedDest,
                        maxBytes,
                        deadlineNanos,
                        cancelled);
            }
            if (isAndroidRuntime()) {
                throw new Failure("STORAGE_ERROR", "Secure directory traversal unavailable");
            }
        } catch (Failure f) {
            throw f;
        } catch (NoSuchFileException missing) {
            throw new Failure("FILE_NOT_FOUND", "File does not exist: " + source.displayPath);
        } catch (NotDirectoryException notDir) {
            throw new Failure("PATH_NOT_ALLOWED", "Symlink or non-directory in path: " + source.displayPath);
        } catch (IOException io) {
            throw new Failure("PATH_NOT_ALLOWED", "Cannot safely open path: " + source.displayPath);
        }

        // Host JVM (macOS) fallback: verify pinned root identity and walk with NOFOLLOW_LINKS.
        source.root.verifyRootIdentity(root);
        Path current = root;
        for (int i = 0; i < source.segments.size() - 1; i++) {
            current = current.resolve(source.segments.get(i));
            if (Files.isSymbolicLink(current) || !Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) {
                throw new Failure("PATH_NOT_ALLOWED", "Path traversal or symlink not allowed");
            }
        }
        Path filePath = current.resolve(source.segments.get(source.segments.size() - 1));
        if (!Files.exists(filePath, LinkOption.NOFOLLOW_LINKS)) {
            throw new Failure("FILE_NOT_FOUND", "File does not exist: " + source.displayPath);
        }
        if (Files.isSymbolicLink(filePath) || !Files.isRegularFile(filePath, LinkOption.NOFOLLOW_LINKS)) {
            throw new Failure("PATH_NOT_ALLOWED", "Upload target must be a regular file without symlinks");
        }
        if (!filePath.toRealPath().startsWith(root)) {
            throw new Failure("PATH_NOT_ALLOWED", "Upload file resolves outside allowed root");
        }
        Set<OpenOption> opts = new HashSet<>(Arrays.asList(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS));
        try (SeekableByteChannel ch = FileChannel.open(filePath, opts)) {
            return drainChannelToStage(ch, stagedDest, maxBytes, deadlineNanos, cancelled);
        }
    }

    private StagedCopy copyFromSecureDir(
            SecureDirectoryStream<Path> dir,
            List<String> segments,
            int index,
            int rootBoundaryIndex,
            Object expectedRootKey,
            File stagedDest,
            long maxBytes,
            long deadlineNanos,
            BooleanSupplier cancelled) throws Exception {
        Path seg = Paths.get(segments.get(index));
        if (index < segments.size() - 1) {
            try (SecureDirectoryStream<Path> next = dir.newDirectoryStream(seg, LinkOption.NOFOLLOW_LINKS)) {
                if (index == rootBoundaryIndex && expectedRootKey != null) {
                    Object actualKey = next.getFileAttributeView(BasicFileAttributeView.class).readAttributes().fileKey();
                    if (!expectedRootKey.equals(actualKey)) {
                        throw new Failure("PATH_NOT_ALLOWED", "Allowed root directory identity changed");
                    }
                }
                return copyFromSecureDir(
                        next, segments, index + 1, rootBoundaryIndex, expectedRootKey,
                        stagedDest, maxBytes, deadlineNanos, cancelled);
            } catch (NoSuchFileException missing) {
                throw new Failure("FILE_NOT_FOUND", "Parent directory does not exist");
            } catch (NotDirectoryException notDir) {
                throw new Failure("PATH_NOT_ALLOWED", "Symlink or non-directory component rejected");
            }
        }
        BasicFileAttributes attrs;
        try {
            attrs = dir.getFileAttributeView(seg, BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS).readAttributes();
        } catch (NoSuchFileException missing) {
            throw new Failure("FILE_NOT_FOUND", "File does not exist");
        }
        if (attrs.isSymbolicLink() || !attrs.isRegularFile()) {
            throw new Failure("PATH_NOT_ALLOWED", "Upload target must be a regular file without symlinks");
        }
        Set<OpenOption> opts = new HashSet<>(Arrays.asList(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS));
        try (SeekableByteChannel ch = dir.newByteChannel(seg, opts)) {
            return drainChannelToStage(ch, stagedDest, maxBytes, deadlineNanos, cancelled);
        }
    }

    private StagedCopy drainChannelToStage(
            SeekableByteChannel channel,
            File stagedDest,
            long maxBytes,
            long deadlineNanos,
            BooleanSupplier cancelled) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] buf = new byte[8192];
        long total = 0;
        boolean ok = false;
        createFile0600(stagedDest);
        try (InputStream in = Channels.newInputStream(channel);
                OutputStream out = new FileOutputStream(stagedDest)) {
            int n;
            while ((n = in.read(buf)) != -1) {
                checkDeadlineAndCancelled(deadlineNanos, cancelled, "Timed out staging upload file");
                total += n;
                if (total > maxBytes) {
                    throw new Failure("PAYLOAD_TOO_LARGE", "Total uploaded files exceed 24 MiB");
                }
                md.update(buf, 0, n);
                out.write(buf, 0, n);
            }
            out.flush();
            ok = true;
        } finally {
            if (!ok) stagedDest.delete();
        }
        return new StagedCopy(total, toHex(md.digest()));
    }

    private static long expectedIdentityLength(HttpURLConnection conn) {
        if (conn == null) return -1L;
        String encoding = conn.getContentEncoding();
        if (encoding != null && !encoding.isBlank() && !"identity".equalsIgnoreCase(encoding.trim())) {
            return -1L;
        }
        return conn.getContentLengthLong();
    }

    /**
     * Publishes a completed broker-staged file into shared {@code saveDir} via
     * {@code CREATE_NEW | WRITE | NOFOLLOW_LINKS}, creating zero temporary files and performing
     * zero {@code unlink}/{@code delete} calls inside {@code saveDir}.
     */
    private SavedFile publishStagedFileToDir(
            ResolvedPath saveDir,
            String baseName,
            File stagedFile,
            StagedCopy expected,
            long deadlineNanos,
            BooleanSupplier cancelled,
            List<String> incompletePaths) throws Exception {
        Path root = saveDir.root.canonicalRoot();
        boolean anchored = saveDir.root.anchorDir != null && Files.isDirectory(saveDir.root.anchorDir);
        Path openBase = anchored ? saveDir.root.anchorDir : root;
        Object expectedOpenBaseKey = anchored ? saveDir.root.pinnedAnchorKey : saveDir.root.pinnedFileKey;
        int rootBoundaryIndex = anchored ? saveDir.root.anchorSegments.size() - 1 : -1;
        List<String> fullSegments = new ArrayList<>();
        if (anchored) fullSegments.addAll(saveDir.root.anchorSegments);
        fullSegments.addAll(saveDir.segments);

        try (DirectoryStream<Path> stream = Files.newDirectoryStream(openBase)) {
            if (stream instanceof SecureDirectoryStream) {
                SecureDirectoryStream<Path> sds = (SecureDirectoryStream<Path>) stream;
                Object openedBaseKey = sds.getFileAttributeView(BasicFileAttributeView.class).readAttributes().fileKey();
                if (expectedOpenBaseKey != null && !expectedOpenBaseKey.equals(openedBaseKey)) {
                    throw new Failure("PATH_NOT_ALLOWED", "Allowed root directory identity changed");
                }
                return publishIntoSecureDir(
                        sds,
                        openBase,
                        openedBaseKey,
                        fullSegments,
                        0,
                        rootBoundaryIndex,
                        saveDir.root.pinnedFileKey,
                        baseName,
                        stagedFile,
                        expected,
                        deadlineNanos,
                        cancelled,
                        incompletePaths);
            }
            if (isAndroidRuntime()) {
                throw new Failure("STORAGE_ERROR", "Secure directory traversal unavailable");
            }
        } catch (Failure f) {
            throw f;
        } catch (NotDirectoryException notDir) {
            throw new Failure("PATH_NOT_ALLOWED", "Symlink or non-directory in saveDir");
        } catch (IOException io) {
            throw new Failure("STORAGE_ERROR", "Cannot write into saveDir: " + safeMessage(io));
        }

        // Host JVM (macOS) fallback: pinned root + NOFOLLOW_LINKS walk + CREATE_NEW publish (no unlinks).
        saveDir.root.verifyRootIdentity(root);
        Path current = root;
        Object currentKey = fileKeyNoFollow(current);
        for (String seg : saveDir.segments) {
            Path next = current.resolve(seg);
            if (Files.notExists(next, LinkOption.NOFOLLOW_LINKS)) {
                verifyDirIdentity(current, currentKey);
                try {
                    Files.createDirectory(next);
                } catch (FileAlreadyExistsException ignored) {
                }
                verifyDirIdentity(current, currentKey);
            }
            if (Files.isSymbolicLink(next) || !Files.isDirectory(next, LinkOption.NOFOLLOW_LINKS)) {
                throw new Failure("PATH_NOT_ALLOWED", "Symlink or non-directory component in saveDir");
            }
            if (!next.toRealPath().startsWith(root)) {
                throw new Failure("PATH_NOT_ALLOWED", "saveDir escapes allowed root");
            }
            current = next;
            currentKey = fileKeyNoFollow(current);
        }
        checkDeadlineAndCancelled(deadlineNanos, cancelled, "Timed out publishing downloaded file");
        saveDir.root.verifyRootIdentity(root);
        verifyDirIdentity(current, currentKey);
        Path realDir = current.toRealPath();
        if (!realDir.startsWith(root)) {
            throw new Failure("PATH_NOT_ALLOWED", "saveDir changed before publish");
        }
        return publishFallback(
                current, realDir, currentKey, stagedFile, baseName, expected,
                deadlineNanos, cancelled, incompletePaths);
    }

    private static SecureDirectoryStream<Path> openChildNoFollow(
            SecureDirectoryStream<Path> parent, Path name) throws IOException {
        try {
            return parent.newDirectoryStream(name, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException missing) {
            throw missing;
        } catch (IOException failure) {
            // Some hosts report a generic ELOOP for a link. Classify it using the held parent.
            BasicFileAttributes attrs;
            try {
                attrs = parent.getFileAttributeView(
                        name, BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS).readAttributes();
            } catch (IOException unavailable) {
                throw failure;
            }
            if (attrs.isSymbolicLink() || !attrs.isDirectory()) throw new NotDirectoryException(name.toString());
            throw failure;
        }
    }

    private static SecureDirectoryStream<Path> openOrCreateChildSecureDir(
            SecureDirectoryStream<Path> parent, Path parentPath, Object parentKey, String seg)
            throws IOException, Failure {
        Path segPath = Paths.get(seg);
        try {
            return openChildNoFollow(parent, segPath);
        } catch (NoSuchFileException missing) {
            // Verify held directory identity before & after mkdir; mkdir never follows a final symlink.
            verifyDirIdentity(parentPath, parentKey);
            try {
                Files.createDirectory(parentPath.resolve(seg));
            } catch (FileAlreadyExistsException ignored) {
            }
            verifyDirIdentity(parentPath, parentKey);
            return openChildNoFollow(parent, segPath);
        }
    }

    private SavedFile publishIntoSecureDir(
            SecureDirectoryStream<Path> dir,
            Path currentPath,
            Object currentKey,
            List<String> segments,
            int index,
            int rootBoundaryIndex,
            Object expectedRootKey,
            String baseName,
            File stagedFile,
            StagedCopy expected,
            long deadlineNanos,
            BooleanSupplier cancelled,
            List<String> incompletePaths) throws Exception {
        if (index < segments.size()) {
            String seg = segments.get(index);
            Path nextPath = currentPath.resolve(seg);
            try (SecureDirectoryStream<Path> child = openOrCreateChildSecureDir(dir, currentPath, currentKey, seg)) {
                Object childKey = child.getFileAttributeView(BasicFileAttributeView.class).readAttributes().fileKey();
                if (index == rootBoundaryIndex && expectedRootKey != null && !expectedRootKey.equals(childKey)) {
                    throw new Failure("PATH_NOT_ALLOWED", "Allowed root directory identity changed");
                }
                return publishIntoSecureDir(
                        child, nextPath, childKey, segments, index + 1, rootBoundaryIndex, expectedRootKey,
                        baseName, stagedFile, expected, deadlineNanos, cancelled, incompletePaths);
            }
        }
        Set<OpenOption> createOpts = new HashSet<>(Arrays.asList(
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS));
        Set<OpenOption> readOpts = new HashSet<>(Arrays.asList(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS));
        for (int attempt = 0; attempt < 10_000; attempt++) {
            checkDeadlineAndCancelled(deadlineNanos, cancelled, "Timed out publishing downloaded file");
            verifyDirIdentity(currentPath, currentKey);
            String candidateName = candidateWithSuffix(baseName, attempt);
            Path candidateRel = Paths.get(candidateName);
            Path candidateAbs = currentPath.resolve(candidateRel);
            SeekableByteChannel createdOut;
            try {
                createdOut = dir.newByteChannel(candidateRel, createOpts);
            } catch (FileAlreadyExistsException collision) {
                continue;
            }
            long written;
            boolean incomplete = true;
            Object createdFileKey = null;
            try (SeekableByteChannel outCh = createdOut;
                    SeekableByteChannel inCh = FileChannel.open(stagedFile.toPath(), readOpts)) {
                BasicFileAttributes createdAttrs = dir.getFileAttributeView(
                        candidateRel, BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS).readAttributes();
                if (createdAttrs.isRegularFile() && !createdAttrs.isSymbolicLink()) {
                    createdFileKey = createdAttrs.fileKey();
                }
                written = copyChannelToChannel(inCh, outCh, deadlineNanos, cancelled);
                if (written != expected.bytes) {
                    throw new Failure(
                            "STORAGE_ERROR",
                            "Published file size mismatch (" + written + " of " + expected.bytes + " bytes)");
                }
                incomplete = false;
            } catch (Failure f) {
                if (incomplete && incompletePaths != null) incompletePaths.add(candidateAbs.toString());
                throw f;
            } catch (IOException io) {
                if (incomplete && incompletePaths != null) incompletePaths.add(candidateAbs.toString());
                throw new Failure(
                        "STORAGE_ERROR",
                        "Failed writing published file " + candidateAbs + ": " + safeMessage(io));
            }
            Runnable hook = testAfterPublishCopyHook;
            if (hook != null) hook.run();
            // Re-verify directory identity, inode identity, length, and SHA-256 content digest
            // so neither a directory move nor a same-name file replacement can return a mismatched file.
            verifyDirIdentity(currentPath, currentKey);
            try {
                BasicFileAttributes dirEntryBefore = dir.getFileAttributeView(
                        candidateRel, BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS).readAttributes();
                BasicFileAttributes pathAttrsBefore = Files.readAttributes(
                        candidateAbs, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (!dirEntryBefore.isRegularFile() || dirEntryBefore.isSymbolicLink()
                        || !pathAttrsBefore.isRegularFile() || pathAttrsBefore.isSymbolicLink()
                        || dirEntryBefore.size() != expected.bytes
                        || pathAttrsBefore.size() != expected.bytes
                        || (createdFileKey != null && !createdFileKey.equals(dirEntryBefore.fileKey()))
                        || (dirEntryBefore.fileKey() != null && !dirEntryBefore.fileKey().equals(pathAttrsBefore.fileKey()))) {
                    throw new Failure("PATH_NOT_ALLOWED", "Target file or directory changed during publish");
                }
                try (SeekableByteChannel verifyCh = dir.newByteChannel(candidateRel, readOpts)) {
                    verifyPublishedDigest(verifyCh, expected, deadlineNanos, cancelled);
                }
                verifyDirIdentity(currentPath, currentKey);
                BasicFileAttributes dirEntryAfter = dir.getFileAttributeView(
                        candidateRel, BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS).readAttributes();
                BasicFileAttributes pathAttrsAfter = Files.readAttributes(
                        candidateAbs, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (!dirEntryAfter.isRegularFile() || dirEntryAfter.isSymbolicLink()
                        || !pathAttrsAfter.isRegularFile() || pathAttrsAfter.isSymbolicLink()
                        || dirEntryAfter.size() != expected.bytes
                        || pathAttrsAfter.size() != expected.bytes
                        || !dirEntryBefore.lastModifiedTime().equals(dirEntryAfter.lastModifiedTime())
                        || !dirEntryBefore.lastModifiedTime().equals(pathAttrsAfter.lastModifiedTime())
                        || (dirEntryBefore.fileKey() != null
                                && (!dirEntryBefore.fileKey().equals(dirEntryAfter.fileKey())
                                        || !dirEntryBefore.fileKey().equals(pathAttrsAfter.fileKey())))) {
                    throw new Failure("PATH_NOT_ALLOWED", "Target file or directory changed during publish verification");
                }
            } catch (Failure f) {
                if (incompletePaths != null) {
                    boolean recordIncomplete = false;
                    if ("TIMEOUT".equals(f.code) || "TURN_NOT_ACTIVE".equals(f.code)) {
                        recordIncomplete = isSamePublishedFile(currentPath, currentKey, candidateAbs, createdFileKey, true);
                    } else if ("PATH_NOT_ALLOWED".equals(f.code)) {
                        recordIncomplete = isSamePublishedFile(currentPath, currentKey, candidateAbs, createdFileKey, false);
                    }
                    if (recordIncomplete) incompletePaths.add(candidateAbs.toString());
                }
                throw f;
            } catch (IOException io) {
                throw new Failure("PATH_NOT_ALLOWED", "Target path could not be verified after publish: " + safeMessage(io));
            }
            return new SavedFile(candidateName, candidateAbs.toString(), written);
        }
        throw new Failure("STORAGE_ERROR", "Too many existing files with name " + baseName);
    }

    private SavedFile publishFallback(
            Path dir,
            Path realDir,
            Object dirKey,
            File stagedFile,
            String baseName,
            StagedCopy expected,
            long deadlineNanos,
            BooleanSupplier cancelled,
            List<String> incompletePaths) throws Exception {
        Set<OpenOption> createOpts = new HashSet<>(Arrays.asList(
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS));
        Set<OpenOption> readOpts = new HashSet<>(Arrays.asList(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS));
        for (int attempt = 0; attempt < 10_000; attempt++) {
            checkDeadlineAndCancelled(deadlineNanos, cancelled, "Timed out publishing downloaded file");
            verifyDirIdentity(dir, dirKey);
            String candidateName = candidateWithSuffix(baseName, attempt);
            Path candidatePath = dir.resolve(candidateName);
            Path candidateDisplay = realDir.resolve(candidateName);
            SeekableByteChannel createdOut;
            try {
                createdOut = FileChannel.open(candidatePath, createOpts);
            } catch (FileAlreadyExistsException collision) {
                continue;
            }
            long written;
            boolean incomplete = true;
            Object createdFileKey = null;
            try (SeekableByteChannel outCh = createdOut;
                    SeekableByteChannel inCh = FileChannel.open(stagedFile.toPath(), readOpts)) {
                BasicFileAttributes createdAttrs = Files.readAttributes(
                        candidatePath, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (createdAttrs.isRegularFile() && !createdAttrs.isSymbolicLink()) {
                    createdFileKey = createdAttrs.fileKey();
                }
                written = copyChannelToChannel(inCh, outCh, deadlineNanos, cancelled);
                if (written != expected.bytes) {
                    throw new Failure(
                            "STORAGE_ERROR",
                            "Published file size mismatch (" + written + " of " + expected.bytes + " bytes)");
                }
                incomplete = false;
            } catch (Failure f) {
                if (incomplete && incompletePaths != null) incompletePaths.add(candidateDisplay.toString());
                throw f;
            } catch (IOException io) {
                if (incomplete && incompletePaths != null) incompletePaths.add(candidateDisplay.toString());
                throw new Failure(
                        "STORAGE_ERROR",
                        "Failed writing published file " + candidateDisplay + ": " + safeMessage(io));
            }
            Runnable hook = testAfterPublishCopyHook;
            if (hook != null) hook.run();
            verifyDirIdentity(dir, dirKey);
            try {
                if (!dir.toRealPath().equals(realDir)) {
                    throw new Failure("PATH_NOT_ALLOWED", "Target directory changed during publish");
                }
                BasicFileAttributes attrsBefore = Files.readAttributes(
                        candidatePath, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (!attrsBefore.isRegularFile() || attrsBefore.isSymbolicLink()
                        || attrsBefore.size() != expected.bytes
                        || (createdFileKey != null && !createdFileKey.equals(attrsBefore.fileKey()))) {
                    throw new Failure("PATH_NOT_ALLOWED", "Target file changed during publish");
                }
                try (SeekableByteChannel verifyCh = FileChannel.open(candidatePath, readOpts)) {
                    verifyPublishedDigest(verifyCh, expected, deadlineNanos, cancelled);
                }
                verifyDirIdentity(dir, dirKey);
                BasicFileAttributes attrsAfter = Files.readAttributes(
                        candidatePath, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (!dir.toRealPath().equals(realDir)
                        || !attrsAfter.isRegularFile() || attrsAfter.isSymbolicLink()
                        || attrsAfter.size() != expected.bytes
                        || !attrsBefore.lastModifiedTime().equals(attrsAfter.lastModifiedTime())
                        || (attrsBefore.fileKey() != null && !attrsBefore.fileKey().equals(attrsAfter.fileKey()))) {
                    throw new Failure("PATH_NOT_ALLOWED", "Target file changed during publish verification");
                }
            } catch (Failure f) {
                if (incompletePaths != null) {
                    boolean sameRealDir = false;
                    try {
                        sameRealDir = dir.toRealPath().equals(realDir);
                    } catch (Exception ignored) {
                    }
                    boolean recordIncomplete = false;
                    if (sameRealDir && ("TIMEOUT".equals(f.code) || "TURN_NOT_ACTIVE".equals(f.code))) {
                        recordIncomplete = isSamePublishedFile(dir, dirKey, candidatePath, createdFileKey, true);
                    } else if (sameRealDir && "PATH_NOT_ALLOWED".equals(f.code)) {
                        recordIncomplete = isSamePublishedFile(dir, dirKey, candidatePath, createdFileKey, false);
                    }
                    if (recordIncomplete) incompletePaths.add(candidateDisplay.toString());
                }
                throw f;
            } catch (IOException io) {
                throw new Failure("PATH_NOT_ALLOWED", "Target path could not be verified after publish: " + safeMessage(io));
            }
            return new SavedFile(candidateName, candidateDisplay.toString(), written);
        }
        throw new Failure("STORAGE_ERROR", "Too many existing files with name " + baseName);
    }

    private static boolean isSamePublishedFile(
            Path dir,
            Object expectedDirKey,
            Path candidatePath,
            Object expectedFileKey,
            boolean allowUnknownFileKey) {
        try {
            if (expectedDirKey != null && !expectedDirKey.equals(fileKeyNoFollow(dir))) {
                return false;
            }
            BasicFileAttributes attrs = Files.readAttributes(
                    candidatePath, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attrs.isRegularFile() || attrs.isSymbolicLink()) return false;
            if (expectedFileKey == null) return allowUnknownFileKey;
            return expectedFileKey.equals(attrs.fileKey());
        } catch (Exception ignored) {
            return false;
        }
    }

    private void verifyPublishedDigest(
            SeekableByteChannel channel,
            StagedCopy expected,
            long deadlineNanos,
            BooleanSupplier cancelled) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] buf = new byte[8192];
        long total = 0;
        InputStream in = Channels.newInputStream(channel);
        int n;
        while ((n = in.read(buf)) != -1) {
            checkDeadlineAndCancelled(deadlineNanos, cancelled, "Timed out verifying published file");
            total += n;
            if (total > expected.bytes) {
                throw new Failure("PATH_NOT_ALLOWED", "Target file was replaced or modified during publish");
            }
            md.update(buf, 0, n);
        }
        Runnable hook = testBeforeDigestFinalizeHook;
        if (hook != null) hook.run();
        if (channel.size() != expected.bytes
                || total != expected.bytes
                || !expected.sha256.equals(toHex(md.digest()))) {
            throw new Failure("PATH_NOT_ALLOWED", "Target file was replaced or modified during publish");
        }
    }

    private static Object fileKeyNoFollow(Path dir) throws Failure {
        try {
            BasicFileAttributes attrs = Files.readAttributes(dir, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attrs.isDirectory() || attrs.isSymbolicLink()) {
                throw new Failure("PATH_NOT_ALLOWED", "Directory target is a symlink or not a directory");
            }
            return attrs.fileKey();
        } catch (Failure f) {
            throw f;
        } catch (IOException io) {
            throw new Failure("PATH_NOT_ALLOWED", "Cannot inspect directory identity");
        }
    }

    private static void verifyDirIdentity(Path dir, Object expectedKey) throws Failure {
        if (expectedKey == null) return;
        Object actual = fileKeyNoFollow(dir);
        if (!expectedKey.equals(actual)) {
            throw new Failure("PATH_NOT_ALLOWED", "Target directory changed during operation");
        }
    }

    private static StagedCopy copyBoundedToChannelWithDigest(
            InputStream input,
            SeekableByteChannel outCh,
            long maxBytes,
            long deadlineNanos,
            BooleanSupplier cancelled) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] buf = new byte[8192];
        long total = 0;
        try (InputStream in = new BufferedInputStream(input)) {
            int n;
            while ((n = in.read(buf)) != -1) {
                checkDeadlineAndCancelled(deadlineNanos, cancelled, "Artifact download timed out");
                total += n;
                if (total > maxBytes) {
                    throw new Failure("FILE_TOO_LARGE", "Downloaded file exceeds 128 MiB limit");
                }
                md.update(buf, 0, n);
                ByteBuffer bb = ByteBuffer.wrap(buf, 0, n);
                while (bb.hasRemaining()) outCh.write(bb);
            }
        }
        return new StagedCopy(total, toHex(md.digest()));
    }

    private static long copyChannelToChannel(
            SeekableByteChannel in,
            SeekableByteChannel out,
            long deadlineNanos,
            BooleanSupplier cancelled) throws Exception {
        byte[] buf = new byte[8192];
        InputStream src = Channels.newInputStream(in);
        OutputStream dst = Channels.newOutputStream(out);
        long total = 0;
        int n;
        while ((n = src.read(buf)) != -1) {
            checkDeadlineAndCancelled(deadlineNanos, cancelled, "Timed out publishing downloaded file");
            dst.write(buf, 0, n);
            total += n;
        }
        dst.flush();
        return total;
    }

    private ResolvedPath parseUnderRoot(String rawPath, boolean requireFileSegment) throws Failure {
        if (rawPath == null || rawPath.isBlank() || rawPath.indexOf('\0') >= 0 || rawPath.indexOf('\\') >= 0) {
            throw new Failure("INVALID_ARGUMENT", "Path is required");
        }
        for (int i = 0; i < rawPath.length(); i++) {
            if (Character.isISOControl(rawPath.charAt(i))) {
                throw new Failure("INVALID_ARGUMENT", "Control characters are not allowed in path");
            }
        }
        if (!rawPath.startsWith("/")) {
            throw new Failure("INVALID_ARGUMENT", "Path must be absolute: " + rawPath);
        }
        String normalized = rawPath.replaceAll("/+$", "");
        if (normalized.isEmpty()) normalized = "/";

        PinnedRoot bestRoot = null;
        String bestMatchedPrefix = null;
        for (PinnedRoot root : allowedRoots) {
            for (String prefix : Arrays.asList(root.aliasPrefix, root.canonicalPrefix())) {
                if (prefix == null) continue;
                if (normalized.equals(prefix) || normalized.startsWith(prefix + "/")) {
                    if (bestMatchedPrefix == null || prefix.length() > bestMatchedPrefix.length()) {
                        bestRoot = root;
                        bestMatchedPrefix = prefix;
                    }
                }
            }
        }
        if (bestRoot == null) {
            throw new Failure("PATH_NOT_ALLOWED", "Path must be inside an allowed workspace or storage directory");
        }

        String rel = normalized.length() == bestMatchedPrefix.length()
                ? ""
                : normalized.substring(bestMatchedPrefix.length() + 1);
        List<String> segments = new ArrayList<>();
        if (!rel.isEmpty()) {
            for (String part : rel.split("/")) {
                if (part.isEmpty() || ".".equals(part) || "..".equals(part) || part.length() > 160) {
                    throw new Failure("PATH_NOT_ALLOWED", "Invalid path segment in: " + rawPath);
                }
                segments.add(part);
            }
        }
        if (requireFileSegment && segments.isEmpty()) {
            throw new Failure("INVALID_ARGUMENT", "File path must point to a file inside an allowed root");
        }
        Path canonicalRoot = bestRoot.canonicalRoot();
        StringBuilder display = new StringBuilder(canonicalRoot.toString().replaceAll("/+$", ""));
        for (String seg : segments) display.append('/').append(seg);
        return new ResolvedPath(bestRoot, segments, display.toString());
    }

    private void cleanupOrphanedStagesOnStartup() {
        if (stagingRoot == null || !stagingRoot.isDirectory() || Files.isSymbolicLink(stagingRoot.toPath())) return;
        File[] children = stagingRoot.listFiles();
        if (children == null) return;
        for (File child : children) {
            deleteTreeQuietly(child);
        }
    }

    private void ensureStagingRootReady() throws Failure {
        if (stagingRootReady && stagingRoot.isDirectory() && !Files.isSymbolicLink(stagingRoot.toPath())) {
            return;
        }
        synchronized (stagingRootLock) {
            if (stagingRootReady && stagingRoot.isDirectory() && !Files.isSymbolicLink(stagingRoot.toPath())) {
                return;
            }
            File parent = stagingRoot.getParentFile();
            if (parent != null && Files.isSymbolicLink(parent.toPath())) {
                throw new Failure("STORAGE_ERROR", "Broker upload staging parent must not be a symlink");
            }
            if (!stagingRoot.exists() && !stagingRoot.mkdirs()) {
                throw new Failure("STORAGE_ERROR", "Cannot create broker upload staging directory");
            }
            if (Files.isSymbolicLink(stagingRoot.toPath()) || !stagingRoot.isDirectory()) {
                throw new Failure("STORAGE_ERROR", "Broker upload staging root is invalid");
            }
            try {
                setPosixPermissionsAtomic(stagingRoot.toPath(), DIR_0700, true);
            } catch (IOException io) {
                throw new Failure("STORAGE_ERROR", "Cannot secure broker upload staging directory: " + safeMessage(io));
            }
            stagingRootReady = true;
        }
    }

    private File createStageDirectory(String stageId) throws Failure {
        ensureStagingRootReady();
        Path dirPath = stagingRoot.toPath().resolve(stageId);
        try {
            try {
                Files.createDirectory(dirPath, PosixFilePermissions.asFileAttribute(DIR_0700));
            } catch (UnsupportedOperationException nonPosix) {
                Files.createDirectory(dirPath);
            }
            setPosixPermissionsAtomic(dirPath, DIR_0700, true);
            return dirPath.toFile();
        } catch (IOException io) {
            throw new Failure("STORAGE_ERROR", "Cannot create upload staging directory: " + safeMessage(io));
        }
    }

    private static void createFile0600(File file) throws IOException {
        Path path = file.toPath();
        try {
            Files.createFile(path, PosixFilePermissions.asFileAttribute(FILE_0600));
        } catch (UnsupportedOperationException nonPosix) {
            Files.createFile(path);
        }
        setPosixPermissionsAtomic(path, FILE_0600, true);
    }

    private static void setPosixPermissionsAtomic(
            Path path, Set<PosixFilePermission> perms, boolean required) throws IOException {
        try {
            Files.setPosixFilePermissions(path, perms);
        } catch (UnsupportedOperationException nonPosix) {
            if (required && isLinuxOrAndroid()) {
                throw new IOException("POSIX permissions unsupported on staging filesystem", nonPosix);
            }
        } catch (IOException io) {
            if (required) throw io;
        }
    }

    private void pruneExpiredStages() {
        long now = System.nanoTime();
        for (Map.Entry<String, StagedSession> entry : activeStages.entrySet()) {
            StagedSession s = entry.getValue();
            if (!s.inUse && now - s.createdNanos > stageTtlNanos) {
                releaseStage(entry.getKey());
            }
        }
    }

    private static void deleteTreeQuietly(File file) {
        if (file == null || !file.exists()) return;
        if (!Files.isSymbolicLink(file.toPath())) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) deleteTreeQuietly(child);
            }
        }
        file.delete();
    }

    private static boolean isAndroidRuntime() {
        return "Dalvik".equalsIgnoreCase(System.getProperty("java.vm.name", ""));
    }

    private static boolean isLinuxOrAndroid() {
        return isAndroidRuntime()
                || System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux");
    }

    private static Map<String, String> parseStringMap(Object raw, String name, int maxEntries, int maxTotalChars)
            throws Failure {
        Map<String, String> out = new LinkedHashMap<>();
        if (raw == null || JSONObject.NULL.equals(raw)) return out;
        if (!(raw instanceof JSONObject)) {
            throw new Failure("INVALID_ARGUMENT", name + " must be a JSON object");
        }
        JSONObject obj = (JSONObject) raw;
        int totalChars = 0;
        for (Iterator<String> it = obj.keys(); it.hasNext(); ) {
            String key = it.next();
            if (!FIELD_NAME.matcher(key).matches()) {
                throw new Failure("INVALID_ARGUMENT", "Invalid key in " + name + ": " + key);
            }
            Object val = obj.opt(key);
            if (val == null || JSONObject.NULL.equals(val)) continue;
            String str = String.valueOf(val);
            totalChars += key.length() + str.length();
            if (out.size() >= maxEntries || totalChars > maxTotalChars) {
                throw new Failure("PAYLOAD_TOO_LARGE", name + " exceeds size limit");
            }
            out.put(key, str);
        }
        return out;
    }

    private static String requireServiceId(String raw) throws Failure {
        String id = raw == null ? "" : raw.trim();
        if (!SERVICE_ID.matcher(id).matches()) {
            throw new Failure("INVALID_ARGUMENT", "Invalid service id");
        }
        return id;
    }

    static String requireServicePath(String service, String raw) throws Failure {
        String path = raw == null ? "" : raw.trim();
        String expectedPrefix = "/service/" + service + "/";
        if (path.startsWith(expectedPrefix)) {
            path = path.substring(("/service/" + service).length());
        } else if (path.startsWith("/service/")) {
            throw new Failure("INVALID_ARGUMENT", "Service path prefix does not match service '" + service + "'");
        }
        if (path.length() < 2 || path.length() > 200 || !path.startsWith("/") || path.endsWith("/")
                || path.contains("//") || path.contains("..") || path.contains("\\")
                || path.contains("?") || path.contains("#") || path.contains("%") || path.contains(";")) {
            throw new Failure("INVALID_ARGUMENT", "Invalid service endpoint path");
        }
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (c <= 0x20 || c >= 0x7f) {
                throw new Failure("INVALID_ARGUMENT", "Invalid character in service path");
            }
        }
        for (String seg : path.substring(1).split("/", -1)) {
            if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) {
                throw new Failure("INVALID_ARGUMENT", "Non-canonical segment in service path");
            }
        }
        try {
            String fullPath = "/service/" + service + path;
            URI check = new URI("https", "worker.taku.ai", fullPath, null);
            if (!fullPath.equals(check.normalize().getRawPath())) {
                throw new Failure("INVALID_ARGUMENT", "Service endpoint path must be canonical");
            }
        } catch (Failure f) {
            throw f;
        } catch (Exception badUri) {
            throw new Failure("INVALID_ARGUMENT", "Invalid service endpoint path");
        }
        return path;
    }

    private static String computePin(
            String accountSub,
            String service,
            String method,
            String path,
            Map<String, String> query,
            String jsonBody,
            Map<String, String> fields,
            List<UploadFile> files,
            ResolvedPath saveDir,
            String explicitRequestId) throws Exception {
        StringBuilder sb = new StringBuilder();
        appendToken(sb, "taku-service-v4");
        appendToken(sb, accountSub);
        appendToken(sb, service);
        appendToken(sb, method);
        appendToken(sb, path);
        appendCanonicalMap(sb, query);
        appendToken(sb, jsonBody == null ? "" : jsonBody);
        appendCanonicalMap(sb, fields);
        sb.append(files.size()).append(':');
        for (UploadFile f : files) {
            appendToken(sb, f.field);
            appendToken(sb, f.sourcePath);
            appendToken(sb, f.filename);
            appendToken(sb, f.contentType);
            appendToken(sb, Long.toString(f.length));
            appendToken(sb, f.sha256);
        }
        appendToken(sb, saveDir == null ? "" : saveDir.displayPath);
        appendToken(sb, explicitRequestId == null ? "" : explicitRequestId);
        return sha256String(sb.toString());
    }

    private static void appendToken(StringBuilder sb, String value) {
        String s = value == null ? "" : value;
        sb.append(s.length()).append(':').append(s).append(';');
    }

    private static void appendCanonicalMap(StringBuilder sb, Map<String, String> map) {
        sb.append(map.size()).append('{');
        for (String k : new TreeSet<>(map.keySet())) {
            appendToken(sb, k);
            appendToken(sb, map.get(k));
        }
        sb.append('}');
    }

    private static void checkDeadlineAndCancelled(
            long deadlineNanos, BooleanSupplier cancelled, String timeoutMessage) throws Failure {
        if (Thread.currentThread().isInterrupted() || (cancelled != null && cancelled.getAsBoolean())) {
            throw new Failure("TURN_NOT_ACTIVE", "The conversation turn stopped before the request completed");
        }
        if (System.nanoTime() >= deadlineNanos) {
            throw new Failure("TIMEOUT", timeoutMessage);
        }
    }

    private static int requireRemainingMs(long deadlineNanos, String message) throws Failure {
        long remainingNs = deadlineNanos - System.nanoTime();
        if (remainingNs <= 0) throw new Failure("TIMEOUT", message);
        return (int) Math.max(1L, Math.min(Integer.MAX_VALUE, TimeUnit.NANOSECONDS.toMillis(remainingNs)));
    }

    private static Failure signedOut(TakuProxyRelay.TokenResult token) {
        if ("ERR_TRANSIENT_OFFLINE".equals(token.errorCode)) {
            return new Failure("OFFLINE", "Taku account is unreachable");
        }
        return new Failure("SIGN_IN_REQUIRED", "Sign in to your Taku account in Taku AI settings first");
    }

    private static Failure unknownOutcome(String requestId, String detail) {
        return new Failure(
                "OUTCOME_UNKNOWN",
                "Paid request " + requestId + " was sent but no clear response arrived ("
                        + safeDetail(detail) + "). Do not submit the same paid request again without checking status");
    }

    private static Failure mapHttpError(int status, HttpURLConnection conn, String rawBody, PreparedCall call) {
        String msg = extractErrorMessage(rawBody);
        if (status == 401) {
            if (isGatewayAuthUnauthorized(conn, rawBody)) {
                return new Failure("SIGN_IN_REQUIRED", "Sign in to your Taku account in Taku AI settings first");
            }
            Failure f = new Failure("UPSTREAM_ERROR", msg.isEmpty() ? "Upstream authentication failed (HTTP 401)" : msg);
            f.status = 401;
            return f;
        }
        if (status == 402) return new Failure("INSUFFICIENT_CREDITS", msg.isEmpty() ? "Insufficient Taku credits" : msg);
        if (status == 404) return new Failure("ENDPOINT_NOT_FOUND", "Unknown service endpoint /service/" + call.service + call.path);
        if (status == 409) {
            if (isIdempotencyConflict(rawBody)) {
                return new Failure("REQUEST_CONFLICT",
                        "Request " + call.requestId + " conflicted with an existing or in-flight request; do not resubmit unchanged");
            }
            Failure f = new Failure("CONFLICT", msg.isEmpty() ? "Service returned HTTP 409 conflict" : msg);
            f.status = 409;
            return f;
        }
        if (status == 429) return new Failure("RATE_LIMITED", msg.isEmpty() ? "Rate limit exceeded; retry later" : msg);
        if (status == 400 || status == 422) {
            return new Failure("BAD_REQUEST", msg.isEmpty() ? "Service rejected request (HTTP " + status + ")" : msg);
        }
        Failure f = new Failure("UPSTREAM_ERROR", msg.isEmpty() ? "Service failed with HTTP " + status : msg);
        f.status = status;
        return f;
    }

    static boolean isIdempotencyConflict(String rawBody) {
        if (rawBody == null || rawBody.isBlank()) return false;
        try {
            JSONObject obj = new JSONObject(rawBody);
            List<String> tokens = new ArrayList<>();
            if (obj.opt("code") instanceof String) tokens.add(((String) obj.opt("code")).toLowerCase(Locale.ROOT));
            if (obj.opt("error") instanceof String) tokens.add(((String) obj.opt("error")).toLowerCase(Locale.ROOT));
            if (obj.opt("error") instanceof JSONObject) {
                JSONObject nested = (JSONObject) obj.opt("error");
                if (nested.opt("code") instanceof String) tokens.add(((String) nested.opt("code")).toLowerCase(Locale.ROOT));
            }
            for (String t : tokens) {
                if ("idempotency_conflict".equals(t)
                        || "idempotency_key_conflict".equals(t)
                        || "request_id_conflict".equals(t)
                        || "request_conflict".equals(t)
                        || "request_in_progress".equals(t)
                        || "request_already_started".equals(t)
                        || "request_already_completed".equals(t)
                        || "duplicate_request".equals(t)) {
                    return true;
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private static String extractErrorMessage(String rawBody) {
        if (rawBody == null || rawBody.isBlank()) return "";
        String extracted;
        try {
            JSONObject obj = new JSONObject(rawBody);
            String m = obj.opt("message") instanceof String ? (String) obj.opt("message") : "";
            if (m.isEmpty()) {
                Object err = obj.opt("error");
                if (err instanceof String) m = (String) err;
                else if (err instanceof JSONObject) {
                    JSONObject nested = (JSONObject) err;
                    m = nested.opt("message") instanceof String ? (String) nested.opt("message") : "";
                }
            }
            extracted = m.trim();
        } catch (Exception ignored) {
            extracted = rawBody.trim();
        }
        // Always redact URL query parameters BEFORE truncating so long URLs cannot leak tokens.
        return truncate(redactSignedUrls(extracted), 300);
    }

    static String redactSignedUrls(String text) {
        if (text == null || text.isEmpty()) return "";
        Matcher m = ANY_URL_QUERY.matcher(text);
        if (!m.find()) return text;
        StringBuffer sb = new StringBuffer();
        do {
            String fullMatch = m.group(0);
            String base = m.group(1);
            boolean wrappedInSingleQuotes = m.start() > 0
                    && text.charAt(m.start() - 1) == '\''
                    && fullMatch.endsWith("'");
            String replacement = base + "?[redacted]" + (wrappedInSingleQuotes ? "'" : "");
            m.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        } while (m.find());
        m.appendTail(sb);
        return sb.toString();
    }

    private static String optStringStrict(JSONObject obj, String key, String fallback) {
        if (obj == null || !obj.has(key) || obj.isNull(key)) return fallback;
        Object raw = obj.opt(key);
        return raw instanceof String ? (String) raw : fallback;
    }

    private static boolean containsControlChars(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c == 0x7f) return true;
        }
        return false;
    }

    private static String requireSubscriptionKey(Object raw, String code, String field) throws Failure {
        if (raw == null || raw == JSONObject.NULL) throw new Failure(code, field + " is missing");
        if (!(raw instanceof String)) throw new Failure(code, field + " must be a string");
        String token = (String) raw;
        if (token.isEmpty()) throw new Failure(code, field + " is empty");
        if (token.length() > MAX_SUBSCRIPTION_KEY_CHARS) {
            throw new Failure(code, field + " has " + token.length()
                    + " characters, maximum " + MAX_SUBSCRIPTION_KEY_CHARS);
        }
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            if (Character.isISOControl(c)) throw new Failure(code, field + " contains a control character");
            if (Character.isWhitespace(c) || Character.isSpaceChar(c)) {
                throw new Failure(code, field + " contains whitespace");
            }
        }
        return token;
    }

    private static byte[] trimTrailingIncompleteUtf8(byte[] bytes) {
        if (bytes.length == 0) return bytes;
        int i = bytes.length - 1;
        int cont = 0;
        while (i >= 0 && cont < 3 && (bytes[i] & 0xC0) == 0x80) {
            i--;
            cont++;
        }
        if (i < 0) return bytes;
        int lead = bytes[i] & 0xFF;
        int expectedLen;
        if ((lead & 0x80) == 0) expectedLen = 1;
        else if ((lead & 0xE0) == 0xC0) expectedLen = 2;
        else if ((lead & 0xF0) == 0xE0) expectedLen = 3;
        else if ((lead & 0xF8) == 0xF0) expectedLen = 4;
        else return bytes;
        int actualLen = bytes.length - i;
        return actualLen < expectedLen ? Arrays.copyOf(bytes, i) : bytes;
    }

    private static String decodeStrictUtf8OrNull(byte[] bytes, boolean allowTruncatedTail) {
        if (bytes == null) return "";
        byte[] candidate = allowTruncatedTail ? trimTrailingIncompleteUtf8(bytes) : bytes;
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(candidate))
                    .toString();
        } catch (CharacterCodingException invalidUtf8) {
            return null;
        }
    }

    private static Object scrubResponseValue(Object value) throws Exception {
        if (value instanceof String) return redactSignedUrls((String) value);
        if (value instanceof JSONObject) {
            JSONObject in = (JSONObject) value;
            JSONObject out = new JSONObject();
            for (Iterator<String> it = in.keys(); it.hasNext(); ) {
                String rawKey = it.next();
                String cleanKey = redactSignedUrls(rawKey);
                Object cleanVal = scrubResponseValue(in.get(rawKey));
                if (out.has(cleanKey)) {
                    int suffix = 2;
                    while (out.has(cleanKey + "#" + suffix)) suffix++;
                    cleanKey = cleanKey + "#" + suffix;
                }
                out.put(cleanKey, cleanVal);
            }
            return out;
        }
        if (value instanceof JSONArray) {
            JSONArray in = (JSONArray) value;
            JSONArray out = new JSONArray();
            for (int i = 0; i < in.length(); i++) {
                out.put(scrubResponseValue(in.get(i)));
            }
            return out;
        }
        return value;
    }

    static boolean isOnlyJsonWhitespace(String s) {
        if (s == null || s.isEmpty()) return true;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != ' ' && c != '\t' && c != '\r' && c != '\n') return false;
        }
        return true;
    }

    /**
     * Strictly validates RFC 8259 JSON object/array syntax across the entire input string
     * (rejecting embedded NULs, trailing tokens, comments, single-quoted strings, unquoted keys,
     * and trailing commas that Android's {@code org.json.JSONTokener} otherwise accepts).
     */
    static Object parseStrictJsonContainer(String text) {
        if (text == null || !new StrictJsonValidator(text).isValidContainer()) {
            return null;
        }
        String trimmed = text.trim();
        try {
            if (trimmed.startsWith("{")) return new JSONObject(trimmed);
            if (trimmed.startsWith("[")) return new JSONArray(trimmed);
        } catch (Exception ignored) {
        }
        return null;
    }

    /**
     * Strictly validates any RFC 8259 JSON value (object, array, string, number, boolean, or null)
     * across the entire input string. Returns {@link JSONObject#NULL} for JSON {@code null}, or
     * Java {@code null} if invalid.
     */
    private static Object parseStrictJsonAny(String text, boolean requireDistinctKeys) {
        if (text == null || !new StrictJsonValidator(text, requireDistinctKeys).isValidValue()) {
            return null;
        }
        String trimmed = text.trim();
        try {
            if (trimmed.startsWith("{")) return new JSONObject(trimmed);
            if (trimmed.startsWith("[")) return new JSONArray(trimmed);
            return new JSONArray("[" + trimmed + "]").get(0);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static final class StrictJsonValidator {
        private static final int MAX_DEPTH = 64;
        private final String s;
        private final int len;
        private int pos;

        private final boolean requireDistinctKeys;

        StrictJsonValidator(String s) {
            this(s, false);
        }

        StrictJsonValidator(String s, boolean requireDistinctKeys) {
            this.requireDistinctKeys = requireDistinctKeys;
            this.s = s;
            this.len = s.length();
        }

        boolean isValidContainer() {
            skipWs();
            if (pos >= len) return false;
            char c = s.charAt(pos);
            if (c != '{' && c != '[') return false;
            if (!parseValue(0)) return false;
            skipWs();
            return pos == len;
        }

        boolean isValidValue() {
            skipWs();
            if (pos >= len) return false;
            if (!parseValue(0)) return false;
            skipWs();
            return pos == len;
        }

        private void skipWs() {
            while (pos < len) {
                char c = s.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') pos++;
                else break;
            }
        }

        private boolean parseValue(int depth) {
            if (depth > MAX_DEPTH || pos >= len) return false;
            char c = s.charAt(pos);
            switch (c) {
                case '{':
                    return parseObject(depth + 1);
                case '[':
                    return parseArray(depth + 1);
                case '"':
                    return parseString();
                case 't':
                    return consumeLiteral("true");
                case 'f':
                    return consumeLiteral("false");
                case 'n':
                    return consumeLiteral("null");
                default:
                    return parseNumber();
            }
        }

        private boolean parseObject(int depth) {
            pos++;
            skipWs();
            if (pos < len && s.charAt(pos) == '}') {
                pos++;
                return true;
            }
            // Android JSONObject keeps the last duplicate. A later null key must not
            // erase a malformed token or an explicit error in an earlier field.
            Set<String> keys = requireDistinctKeys ? new HashSet<>() : null;
            while (true) {
                if (pos >= len || s.charAt(pos) != '"') return false;
                int start = pos;
                if (!parseString()) return false;
                if (keys != null) {
                    String key = s.substring(start + 1, pos - 1);
                    if (key.indexOf('\\') >= 0) {
                        try {
                            key = new JSONArray("[" + s.substring(start, pos) + "]").getString(0);
                        } catch (Exception invalid) {
                            return false;
                        }
                    }
                    if (!keys.add(key)) return false;
                }
                skipWs();
                if (pos >= len || s.charAt(pos) != ':') return false;
                pos++;
                skipWs();
                if (!parseValue(depth)) return false;
                skipWs();
                if (pos >= len) return false;
                char sep = s.charAt(pos);
                if (sep == '}') {
                    pos++;
                    return true;
                }
                if (sep != ',') return false;
                pos++;
                skipWs();
            }
        }

        private boolean parseArray(int depth) {
            pos++;
            skipWs();
            if (pos < len && s.charAt(pos) == ']') {
                pos++;
                return true;
            }
            while (true) {
                if (!parseValue(depth)) return false;
                skipWs();
                if (pos >= len) return false;
                char sep = s.charAt(pos);
                if (sep == ']') {
                    pos++;
                    return true;
                }
                if (sep != ',') return false;
                pos++;
                skipWs();
            }
        }

        private boolean parseString() {
            if (pos >= len || s.charAt(pos) != '"') return false;
            pos++;
            while (pos < len) {
                char c = s.charAt(pos++);
                if (c == '"') return true;
                if (c < 0x20) return false;
                if (c == '\\') {
                    if (pos >= len) return false;
                    char esc = s.charAt(pos++);
                    switch (esc) {
                        case '"':
                        case '\\':
                        case '/':
                        case 'b':
                        case 'f':
                        case 'n':
                        case 'r':
                        case 't':
                            break;
                        case 'u':
                            if (pos + 4 > len) return false;
                            for (int i = 0; i < 4; i++) {
                                if (!isHexDigit(s.charAt(pos++))) return false;
                            }
                            break;
                        default:
                            return false;
                    }
                }
            }
            return false;
        }

        private boolean parseNumber() {
            if (pos < len && s.charAt(pos) == '-') pos++;
            if (pos >= len) return false;
            char first = s.charAt(pos);
            if (first == '0') {
                pos++;
            } else if (first >= '1' && first <= '9') {
                pos++;
                while (pos < len && isDigit(s.charAt(pos))) pos++;
            } else {
                return false;
            }
            if (pos < len && s.charAt(pos) == '.') {
                pos++;
                if (pos >= len || !isDigit(s.charAt(pos))) return false;
                while (pos < len && isDigit(s.charAt(pos))) pos++;
            }
            if (pos < len && (s.charAt(pos) == 'e' || s.charAt(pos) == 'E')) {
                pos++;
                if (pos < len && (s.charAt(pos) == '+' || s.charAt(pos) == '-')) pos++;
                if (pos >= len || !isDigit(s.charAt(pos))) return false;
                while (pos < len && isDigit(s.charAt(pos))) pos++;
            }
            return true;
        }

        private boolean consumeLiteral(String lit) {
            if (pos + lit.length() > len) return false;
            for (int i = 0; i < lit.length(); i++) {
                if (s.charAt(pos + i) != lit.charAt(i)) return false;
            }
            pos += lit.length();
            return true;
        }

        private static boolean isDigit(char c) {
            return c >= '0' && c <= '9';
        }

        private static boolean isHexDigit(char c) {
            return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
        }
    }

    private static String normalizedMediaType(String contentType) {
        if (contentType == null) return "";
        String lower = contentType.toLowerCase(Locale.ROOT);
        int semi = lower.indexOf(';');
        if (semi >= 0) lower = lower.substring(0, semi);
        return lower.trim();
    }

    private static boolean isJsonContentType(String contentType) {
        String mt = normalizedMediaType(contentType);
        return "application/json".equals(mt) || (mt.startsWith("application/") && mt.endsWith("+json"));
    }

    private static boolean isTextualContentType(String normalizedMediaType) {
        if (normalizedMediaType == null || normalizedMediaType.isEmpty()) return false;
        return normalizedMediaType.startsWith("text/")
                || "application/json".equals(normalizedMediaType)
                || (normalizedMediaType.startsWith("application/") && normalizedMediaType.endsWith("+json"))
                || "application/xml".equals(normalizedMediaType)
                || (normalizedMediaType.startsWith("application/") && normalizedMediaType.endsWith("+xml"))
                || "application/javascript".equals(normalizedMediaType)
                || "application/ecmascript".equals(normalizedMediaType)
                || "application/x-www-form-urlencoded".equals(normalizedMediaType)
                || "application/graphql".equals(normalizedMediaType)
                || "application/ndjson".equals(normalizedMediaType)
                || "application/x-ndjson".equals(normalizedMediaType);
    }

    private static boolean isBinaryResponseContentType(String contentType) {
        String mt = normalizedMediaType(contentType);
        return !mt.isEmpty() && !isTextualContentType(mt);
    }

    private static String extensionForContentType(String contentType) {
        String mt = normalizedMediaType(contentType);
        if (mt.isEmpty()) return ".bin";
        if (mt.equals("audio/mpeg")) return ".mp3";
        if (mt.equals("audio/wav") || mt.equals("audio/x-wav")) return ".wav";
        if (mt.equals("audio/ogg")) return ".ogg";
        if (mt.equals("audio/flac")) return ".flac";
        if (mt.equals("image/png")) return ".png";
        if (mt.equals("image/jpeg")) return ".jpg";
        if (mt.equals("image/webp")) return ".webp";
        if (mt.equals("image/gif")) return ".gif";
        if (mt.equals("image/svg+xml")) return ".svg";
        if (mt.equals("video/mp4")) return ".mp4";
        if (mt.equals("video/webm")) return ".webm";
        if (mt.equals("model/gltf-binary")) return ".glb";
        if (mt.equals("application/pdf")) return ".pdf";
        if (mt.equals("application/zip")) return ".zip";
        if (mt.equals("application/gzip") || mt.equals("application/x-gzip")) return ".gz";
        return ".bin";
    }

    private static String filenameFromContentDisposition(String header) {
        if (header == null || header.isBlank()) return "";
        int idx = header.toLowerCase(Locale.ROOT).indexOf("filename=");
        if (idx < 0) return "";
        String tail = header.substring(idx + 9).trim();
        if (tail.startsWith("\"")) {
            int end = tail.indexOf('"', 1);
            return end > 1 ? tail.substring(1, end) : "";
        }
        int semi = tail.indexOf(';');
        return (semi >= 0 ? tail.substring(0, semi) : tail).trim();
    }

    private static BoundedBytes readBounded(
            InputStream input, int maxBytes, long deadlineNanos, BooleanSupplier cancelled) throws Exception {
        if (input == null) return new BoundedBytes(new byte[0], false);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        boolean truncated = false;
        try (InputStream in = input) {
            int n;
            while ((n = in.read(buf)) != -1) {
                checkDeadlineAndCancelled(deadlineNanos, cancelled, "Timed out reading service response");
                int remaining = maxBytes - out.size();
                if (remaining <= 0) {
                    truncated = true;
                    break;
                }
                if (n > remaining) {
                    out.write(buf, 0, remaining);
                    truncated = true;
                    break;
                }
                out.write(buf, 0, n);
            }
        }
        return new BoundedBytes(out.toByteArray(), truncated);
    }

    private static String candidateWithSuffix(String baseName, int attempt) {
        if (attempt == 0) return baseName;
        int dot = baseName.lastIndexOf('.');
        String stem = dot > 0 ? baseName.substring(0, dot) : baseName;
        String ext = dot > 0 ? baseName.substring(dot) : "";
        return stem + "_" + attempt + ext;
    }

    private static String stripQueryAndFragment(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        int cut = s.length();
        int q = s.indexOf('?');
        if (q >= 0 && q < cut) cut = q;
        int h = s.indexOf('#');
        if (h >= 0 && h < cut) cut = h;
        return s.substring(0, cut).trim();
    }

    private static String extractPathBasename(String value) {
        if (value == null || value.isEmpty()) return "";
        String path = value;
        if (path.contains("://")) {
            try {
                String uriPath = URI.create(path).getPath();
                path = uriPath == null ? "" : uriPath;
            } catch (Exception ignored) {
                int schemeEnd = path.indexOf("://");
                int firstSlash = path.indexOf('/', schemeEnd + 3);
                path = firstSlash >= 0 ? path.substring(firstSlash) : "";
            }
        }
        int slash = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
        return slash >= 0 ? path.substring(slash + 1) : path;
    }

    private static String sanitizeFilename(String rawName, String url, int index) {
        String candidate = extractPathBasename(stripQueryAndFragment(rawName));
        if (candidate.isEmpty() && url != null && !url.isEmpty()) {
            candidate = extractPathBasename(stripQueryAndFragment(url));
        }
        candidate = candidate.replaceAll("[^A-Za-z0-9._-]", "_");
        while (candidate.startsWith(".")) candidate = candidate.substring(1);
        if (candidate.isEmpty() || candidate.length() > 120) {
            candidate = "artifact_" + index + ".bin";
        }
        return candidate;
    }

    private static String sanitizeQuoted(String value) {
        return value.replace("\\", "_").replace("\"", "_").replace("\r", "").replace("\n", "");
    }

    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n'};
    private static final byte[] JPEG = {(byte) 0xff, (byte) 0xd8, (byte) 0xff};
    private static final byte[] RIFF = {'R', 'I', 'F', 'F'}, WEBP = {'W', 'E', 'B', 'P'};

    /**
     * Whether a staged upload starts as a PNG, JPEG or WebP image, the formats {@link #guessContentType}
     * names as images. Read from the staged bytes, which the hash pins and the request sends; anything
     * else is a file, whatever the model named or declared it.
     */
    private static boolean stagedImage(File staged) throws IOException {
        byte[] head;
        try (InputStream in = new FileInputStream(staged)) {
            head = in.readNBytes(12);
        }
        return bytesAt(head, 0, PNG) || bytesAt(head, 0, JPEG) || bytesAt(head, 0, RIFF) && bytesAt(head, 8, WEBP);
    }

    private static boolean bytesAt(byte[] head, int at, byte[] signature) {
        return head.length >= at + signature.length
                && Arrays.equals(head, at, at + signature.length, signature, 0, signature.length);
    }

    private static String guessContentType(String filename) {
        String lower = filename.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".webp")) return "image/webp";
        if (lower.endsWith(".glb")) return "model/gltf-binary";
        if (lower.endsWith(".json")) return "application/json";
        return "application/octet-stream";
    }

    static String requireJwtSubject(String token) throws Failure {
        try {
            String[] parts = token.split("\\.");
            if (parts.length == 3) {
                JSONObject claims = new JSONObject(new String(
                        java.util.Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8));
                Object rawSub = claims.opt("sub");
                if (rawSub instanceof String) {
                    String sub = ((String) rawSub).trim();
                    if (!sub.isEmpty() && sub.length() <= MAX_ACCOUNT_SUB_CHARS) return sub;
                }
            }
        } catch (Exception ignored) {
        }
        throw new Failure("SIGN_IN_REQUIRED", "Taku account token is missing a valid string 'sub' claim");
    }

    private static String jwtEmail(String token) {
        try {
            String[] parts = token.split("\\.");
            if (parts.length == 3) {
                JSONObject claims = new JSONObject(new String(
                        java.util.Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8));
                Object rawEmail = claims.opt("email");
                if (rawEmail instanceof String) {
                    String email = ((String) rawEmail).trim();
                    if (!email.isEmpty()) return email;
                }
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    private static String sha256String(String text) throws Exception {
        return toHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    }

    private static String toHex(byte[] bytes) {
        StringBuilder hex = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            hex.append(Character.forDigit((b >>> 4) & 15, 16)).append(Character.forDigit(b & 15, 16));
        }
        return hex.toString();
    }

    private static String urlEncode(String value) {
        try {
            return URLEncoder.encode(value, "UTF-8").replace("+", "%20");
        } catch (UnsupportedEncodingException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static String truncate(String text, int max) {
        if (text == null) return "";
        return text.length() <= max ? text : text.substring(0, max - 1) + "…";
    }

    private static String safeMessage(IOException io) {
        String m = io.getMessage();
        return m == null || m.isBlank() ? io.getClass().getSimpleName() : truncate(redactSignedUrls(m), 160);
    }

    private static String safeDetail(String detail) {
        return detail == null || detail.isBlank() ? "network error" : truncate(redactSignedUrls(detail), 120);
    }

    private static final class BoundedBytes {
        final byte[] bytes;
        final boolean truncated;

        BoundedBytes(byte[] bytes, boolean truncated) {
            this.bytes = bytes;
            this.truncated = truncated;
        }
    }

    private static final class HttpResult {
        final int status;
        final byte[] body;
        final boolean truncated;

        HttpResult(int status, byte[] body, boolean truncated) {
            this.status = status;
            this.body = body;
            this.truncated = truncated;
        }
    }

    private static final class DownloadSpec {
        final String name;
        final String url;

        DownloadSpec(String name, String url) {
            this.name = name;
            this.url = url;
        }
    }

    /**
     * The single guard for everything one artifact download opens: its connections and every raw
     * socket, all closed when the download ends. Each resource registers right before it connects;
     * registration, like every other step that is about to send, goes through {@link #budgetMs},
     * which reads the cancel flag and the deadline itself, so a stop between two watcher samples
     * still refuses the step. A cancellation or the deadline aborts the lease once:
     * the abort closes every registered resource and refuses later ones, and its reason outranks
     * whatever I/O error it caused.
     */
    private static final class DownloadLease implements AutoCloseable {
        private final long deadlineNanos;
        private final BooleanSupplier cancelled;
        private final List<Closeable> resources = new ArrayList<>();
        private final ScheduledFuture<?> deadlineAbort;
        private final ScheduledFuture<?> cancelWatch;
        private Failure abortedWith;
        private boolean routed;
        private Proxy proxy;

        DownloadLease(long deadlineNanos, BooleanSupplier cancelled) {
            this.deadlineNanos = deadlineNanos;
            this.cancelled = cancelled;
            deadlineAbort = DEADLINE_WATCHER.schedule(() -> abort(timedOut()),
                    Math.max(0L, deadlineNanos - System.nanoTime()), TimeUnit.NANOSECONDS);
            // A blocking cancel flag delays only cancellations, never the deadline abort above. With a
            // fixed delay, the next sample is queued only after the previous one has returned.
            cancelWatch = cancelled == null ? null : LEASE_WATCHER.scheduleWithFixedDelay(() -> {
                if (cancelled.getAsBoolean()) abort(stopped());
            }, LEASE_WATCH_MS, LEASE_WATCH_MS, TimeUnit.MILLISECONDS);
        }

        /** The proxy in effect at the first hop, for every hop: one that stops meanwhile fails the download instead of leaving the rest to go direct. */
        Proxy route(PhoneNetwork network) throws IOException {
            if (!routed) {
                proxy = network.proxy();
                routed = true;
            }
            return proxy;
        }

        /**
         * Registers a resource about to connect and returns its time budget (see {@link #budgetMs});
         * a refused resource is closed.
         */
        int register(Closeable resource, int capMs) throws Failure {
            try {
                int budget = budgetMs(capMs);
                synchronized (this) {
                    refuseIfAborted();
                    resources.add(resource);
                }
                return budget;
            } catch (Failure refused) {
                closeQuietly(resource);
                throw refused;
            }
        }

        /**
         * Reads the cancel flag and the deadline now and refuses once the download is stopped;
         * otherwise returns the milliseconds left, capped at {@code capMs} when it is positive.
         */
        int budgetMs(int capMs) throws Failure {
            if (cancelled != null && cancelled.getAsBoolean()) abort(stopped());
            long remainingNs = deadlineNanos - System.nanoTime();
            if (remainingNs <= 0) abort(timedOut());
            synchronized (this) {
                refuseIfAborted();
            }
            int remainingMs = (int) Math.max(1L, Math.min(Integer.MAX_VALUE, TimeUnit.NANOSECONDS.toMillis(remainingNs)));
            return capMs > 0 ? Math.min(capMs, remainingMs) : remainingMs;
        }

        private void refuseIfAborted() throws Failure {
            if (abortedWith != null) throw new Failure(abortedWith.code, abortedWith.getMessage());
        }

        private static Failure stopped() {
            return new Failure("TURN_NOT_ACTIVE", "The conversation turn stopped before the request completed");
        }

        private static Failure timedOut() {
            return new Failure("TIMEOUT", "Artifact download timed out");
        }

        private synchronized void abort(Failure reason) {
            if (abortedWith != null) return;
            abortedWith = reason;
            for (Closeable resource : resources) closeQuietly(resource);
        }

        /** Names an artifact network error: abort reason first, then timeout, then network failure. */
        synchronized Failure classify(IOException error, String context) {
            if (abortedWith != null) return new Failure(abortedWith.code, abortedWith.getMessage());
            if (error instanceof Failure) return (Failure) error;
            if (error instanceof SocketTimeoutException) return timedOut();
            return new Failure("DOWNLOAD_FAILED", context + ": " + safeMessage(error));
        }

        /** Classifies read errors of an artifact body as network errors. */
        InputStream network(InputStream body) {
            return new FilterInputStream(body) {
                @Override
                public int read() throws IOException {
                    try {
                        return super.read();
                    } catch (IOException error) {
                        throw classify(error, "Artifact download failed");
                    }
                }

                @Override
                public int read(byte[] buffer, int offset, int length) throws IOException {
                    try {
                        return super.read(buffer, offset, length);
                    } catch (IOException error) {
                        throw classify(error, "Artifact download failed");
                    }
                }
            };
        }

        private static void closeQuietly(Closeable resource) {
            try {
                resource.close();
            } catch (IOException ignored) {
            }
        }

        /** Ends the download: stops both timers and closes whatever is still open, e.g. a failed tunnel. */
        @Override
        public synchronized void close() {
            deadlineAbort.cancel(false);
            if (cancelWatch != null) cancelWatch.cancel(false);
            for (Closeable resource : resources) closeQuietly(resource);
        }
    }

    /**
     * Creates every raw socket of an artifact download under its lease. Without a proxy a socket
     * connects to the validated address itself. Behind the loopback HTTP proxy it sends
     * {@code CONNECT <IP literal>:443}, never a name, while TLS still sends and verifies the artifact
     * host name. The proxy is trusted; a proxy configured to rewrite destinations (such as sniffing
     * with override-destination) decides the final address itself.
     */
    private static final class LeasedSockets extends SocketFactory {
        private static final int MAX_PROXY_REPLY_BYTES = 8 * 1024;
        private final DownloadLease lease;
        private final InetSocketAddress proxy;

        LeasedSockets(DownloadLease lease, InetSocketAddress proxy) {
            this.lease = lease;
            this.proxy = proxy;
        }

        @Override
        public Socket createSocket() {
            return new LeasedSocket();
        }

        @Override
        public Socket createSocket(InetAddress address, int port) throws IOException {
            Socket socket = createSocket();
            socket.connect(new InetSocketAddress(address, port));
            return socket;
        }

        @Override
        public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort)
                throws IOException {
            Socket socket = createSocket();
            socket.bind(new InetSocketAddress(localAddress, localPort));
            socket.connect(new InetSocketAddress(address, port));
            return socket;
        }

        @Override
        public Socket createSocket(String host, int port) throws IOException {
            throw new SocketException("Artifact sockets accept only validated addresses");
        }

        @Override
        public Socket createSocket(String host, int port, InetAddress localAddress, int localPort)
                throws IOException {
            throw new SocketException("Artifact sockets accept only validated addresses");
        }

        private final class LeasedSocket extends Socket {
            @Override
            public void connect(SocketAddress endpoint, int timeout) throws IOException {
                if (!(endpoint instanceof InetSocketAddress) || ((InetSocketAddress) endpoint).isUnresolved()) {
                    throw new SocketException("Artifact sockets accept only validated addresses");
                }
                int connectMs = lease.register(this, timeout);
                if (proxy == null) {
                    super.connect(endpoint, connectMs);
                    return;
                }
                InetSocketAddress target = (InetSocketAddress) endpoint;
                String literal = target.getAddress().getHostAddress();
                String authority = (target.getAddress() instanceof Inet6Address ? "[" + literal + "]" : literal)
                        + ":" + target.getPort();
                super.connect(proxy, connectMs);
                // The proxy acts on CONNECT at once, so a stop during the TCP connect must not reach it.
                int replyMs = lease.budgetMs(timeout);
                int readTimeout = getSoTimeout();
                setSoTimeout(replyMs);
                getOutputStream().write(("CONNECT " + authority + " HTTP/1.1\r\nHost: " + authority + "\r\n\r\n")
                        .getBytes(StandardCharsets.US_ASCII));
                String statusLine = readProxyReply(getInputStream());
                if (!statusLine.matches("HTTP/1\\.[01] 200(?: .*)?")) {
                    close();
                    throw new Failure("DOWNLOAD_FAILED", "Proxy refused the tunnel to validated artifact address "
                            + authority + " (" + truncate(statusLine, 80) + ")");
                }
                setSoTimeout(readTimeout);
            }
        }

        /** Reads the CONNECT reply byte by byte so no tunnelled TLS bytes are consumed. */
        private static String readProxyReply(InputStream in) throws IOException {
            ByteArrayOutputStream reply = new ByteArrayOutputStream();
            int matched = 0;
            while (matched < 4) {
                int b = in.read();
                if (b < 0) throw new Failure("DOWNLOAD_FAILED", "Proxy closed the artifact tunnel before replying");
                if (reply.size() == MAX_PROXY_REPLY_BYTES) {
                    throw new Failure("DOWNLOAD_FAILED", "Proxy reply to the artifact tunnel is too large");
                }
                reply.write(b);
                matched = b == (matched % 2 == 0 ? '\r' : '\n') ? matched + 1 : (b == '\r' ? 1 : 0);
            }
            String text = new String(reply.toByteArray(), StandardCharsets.ISO_8859_1);
            return text.substring(0, text.indexOf("\r\n"));
        }
    }

    private static final class StagedCopy {
        final long bytes;
        final String sha256;

        StagedCopy(long bytes, String sha256) {
            this.bytes = bytes;
            this.sha256 = sha256;
        }
    }

    private static final class SavedFile {
        final String name;
        final String displayPath;
        final long bytes;

        SavedFile(String name, String displayPath, long bytes) {
            this.name = name;
            this.displayPath = displayPath;
            this.bytes = bytes;
        }
    }
}
