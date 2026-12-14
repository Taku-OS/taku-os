package org.agentos.lab;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.net.ConnectException;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URL;
import java.net.URLEncoder;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.channels.SeekableByteChannel;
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
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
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
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;
import javax.net.SocketFactory;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Broker-owned gateway client for Taku Proxy services ({@code https://worker.taku.ai/service/...}).
 *
 * <p>Uses {@link TakuProxyRelay#socketTokens()} so the user's Supabase JWT stays inside
 * {@code taku_broker} and never crosses the SELinux boundary into {@code taku_agent_worker}.
 * Upload files are staged into broker-exclusive storage ({@code taku_secret_file}) prior to user
 * confirmation so hashes cannot diverge from transmitted bytes. Artifact writes use FD-relative
 * {@link SecureDirectoryStream} traversal (on Android/Linux) with atomic {@code CREATE_NEW}
 * publishing and DNS-pinned HTTPS downloads.
 */
final class TakuServices {
    static final int MAX_JSON_BODY_BYTES = 32 * 1024;
    static final long DEFAULT_CALL_DEADLINE_MS = 180_000L;
    private static final long MIN_CALL_DEADLINE_MS = 1_000L;
    private static final int CONNECT_TIMEOUT_MS = 15_000;
    private static final int READ_TIMEOUT_MS = 150_000;
    private static final int DOCS_TIMEOUT_MS = 30_000;
    private static final int DOWNLOAD_TIMEOUT_MS = 120_000;
    private static final int MAX_JSON_RESPONSE_BYTES = 256 * 1024;
    private static final int MAX_DOCS_BYTES = 64 * 1024;
    private static final long MAX_UPLOAD_BYTES = 24L * 1024 * 1024;
    private static final long MAX_DOWNLOAD_FILE_BYTES = 128L * 1024 * 1024;
    private static final int MAX_UPLOAD_FILES = 8;
    private static final int MAX_DOWNLOAD_FILES = 10;
    private static final int MAX_REDIRECTS = 3;
    private static final int MAX_ACTIVE_STAGES = 32;
    private static final long STAGE_TTL_NANOS = TimeUnit.MINUTES.toNanos(15);

    private static final Pattern SERVICE_ID = Pattern.compile("[a-z0-9][a-z0-9_-]{0,63}");
    private static final Pattern REQUEST_ID = Pattern.compile("[A-Za-z0-9._:~-]{1,240}");
    private static final Pattern FIELD_NAME = Pattern.compile("[A-Za-z0-9_.-]{1,80}");
    private static final Pattern SIGNED_QUERY = Pattern.compile(
            "(?i)(https?://[^\\s\"'<>]+?\\?)([^\\s\"'<>]*(?:sig|signature|token|x-amz-signature|x-amz-credential|ossaccesskeyid|key-pair-id|policy|expires|auth|se=|sp=|sv=)[^\\s\"'<>]*)");

    interface DnsResolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    interface DownloadConnector {
        HttpURLConnection open(URI uri, List<InetAddress> addresses) throws Exception;
    }

    static final class Failure extends IOException {
        final String code;
        int status;

        Failure(String code, String message) {
            super(message);
            this.code = code;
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

        UploadFile(
                String field,
                String sourcePath,
                String filename,
                String contentType,
                long length,
                String sha256,
                File stagedFile) {
            this.field = field;
            this.sourcePath = sourcePath;
            this.filename = filename;
            this.contentType = contentType;
            this.length = length;
            this.sha256 = sha256;
            this.stagedFile = stagedFile;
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
        final String multipartBoundary;
        final boolean free;
        final boolean writesDisk;
        final boolean uploadsFiles;
        final String estimatedCost;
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
                String multipartBoundary,
                boolean free,
                String estimatedCost,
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
            this.multipartBoundary = multipartBoundary;
            this.free = free;
            this.writesDisk = saveDir != null;
            this.uploadsFiles = !files.isEmpty();
            this.estimatedCost = estimatedCost;
            this.pin = pin;
            this.accountSub = accountSub;
            this.accountLabel = accountLabel;
            this.initialAccessToken = initialAccessToken;
            this.stageId = stageId;
            this.deadlineMs = deadlineMs;
        }
    }

    private static final class PinnedRoot {
        final String aliasPrefix;
        final Path configuredPath;
        volatile Path resolvedCanonical;

        PinnedRoot(File dir) {
            String raw = dir.getPath().replaceAll("/+$", "");
            this.aliasPrefix = raw.isEmpty() ? "/" : raw;
            this.configuredPath = Paths.get(this.aliasPrefix);
            try {
                if (Files.isDirectory(this.configuredPath)) {
                    this.resolvedCanonical = this.configuredPath.toRealPath();
                }
            } catch (IOException ignored) {
            }
        }

        Path canonicalRoot() throws Failure {
            Path cached = resolvedCanonical;
            if (cached != null) return cached;
            try {
                if (Files.isDirectory(configuredPath)) {
                    cached = configuredPath.toRealPath();
                    resolvedCanonical = cached;
                    return cached;
                }
            } catch (IOException ignored) {
            }
            throw new Failure("PATH_NOT_ALLOWED", "Allowed root directory is unavailable: " + aliasPrefix);
        }

        String canonicalPrefix() {
            Path cached = resolvedCanonical;
            if (cached == null) {
                try {
                    if (Files.isDirectory(configuredPath)) {
                        cached = configuredPath.toRealPath();
                        resolvedCanonical = cached;
                    }
                } catch (IOException ignored) {
                }
            }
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
    private final boolean allowLoopbackDownloads;
    private final DnsResolver dnsResolver;
    private final DownloadConnector downloadConnector;
    private final Map<String, StagedSession> activeStages = new ConcurrentHashMap<>();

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
                new File("/sdcard"),
                new File("/storage/emulated/0"),
                new File("/data/local/tmp"));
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
        this.workerBase = workerBase.replaceAll("/+$", "");
        this.tokens = tokens;
        this.allowedRoots = new ArrayList<>();
        for (File root : allowedRoots) {
            this.allowedRoots.add(new PinnedRoot(root));
        }
        this.stagingRoot = stagingRoot;
        this.allowLoopbackDownloads = allowLoopbackDownloads;
        this.dnsResolver = dnsResolver != null ? dnsResolver : InetAddress::getAllByName;
        this.downloadConnector = downloadConnector != null
                ? downloadConnector
                : (allowLoopbackDownloads ? TakuServices::openLoopbackDownload : TakuServices::openPinnedHttps);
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

    static String estimatedCost(String service, String method, String path) {
        if (isFreeEndpoint(service, method, path)) return "Free (0 credits)";
        if ("hyper3d".equals(service) && "POST".equals(method) && "/rodin".equals(path)) {
            return "108 credits (~$0.30)";
        }
        return "Billed in Taku credits";
    }

    JSONObject control(JSONObject input) throws Exception {
        return control(input, () -> false);
    }

    JSONObject control(JSONObject input, BooleanSupplier cancelled) throws Exception {
        if (input == null) throw new Failure("INVALID_ARGUMENT", "Input object required");
        String action = input.optString("action").trim();
        switch (action) {
            case "catalog":
                return catalog(input.optString("query", ""), input.optInt("limit", 25));
            case "docs":
                return docs(input.optString("service", ""));
            case "call":
                return executeCall(
                        input,
                        input.optBoolean("confirmed", false),
                        input.optString("pin", ""),
                        input.optString("stageId", ""),
                        cancelled);
            default:
                throw new Failure("UNSUPPORTED_SERVICE_ACTION", "Unknown takuService action: " + action);
        }
    }

    /**
     * Validates inputs, stages attached upload files into broker-exclusive storage, computes exact
     * digests, and binds an immutable confirmation {@code pin}.
     *
     * <p>When {@code retainStage} is true, the caller owns {@link #releaseStage(String)} (either by
     * passing {@code stageId} to {@link #control} or calling {@link #releaseStage} on cancel/drop).
     */
    PreparedCall prepareCall(JSONObject input, boolean retainStage, BooleanSupplier cancelled) throws Exception {
        checkCancelled(cancelled);
        String service = requireServiceId(input.optString("service", ""));
        String method = input.optString("method", "POST").trim().toUpperCase(Locale.ROOT);
        if (!"POST".equals(method) && !"GET".equals(method)) {
            throw new Failure("INVALID_ARGUMENT", "method must be GET or POST");
        }
        String path = requireServicePath(service, input.optString("path", ""));
        if (input.has("saveTo") && !input.isNull("saveTo") && !input.optString("saveTo", "").isBlank()) {
            throw new Failure("UNSUPPORTED_PARAMETER", "Use saveDir instead of saveTo");
        }

        Map<String, String> query = parseStringMap(input.opt("query"), "query", 32, 2048);
        String jsonBody = null;
        if (input.has("body") && !input.isNull("body")) {
            Object rawBody = input.get("body");
            if (rawBody instanceof JSONObject || rawBody instanceof JSONArray) {
                jsonBody = rawBody.toString();
            } else if (rawBody instanceof String) {
                String trimmed = ((String) rawBody).trim();
                if (!trimmed.isEmpty()) jsonBody = trimmed;
            } else {
                throw new Failure("INVALID_ARGUMENT", "body must be a JSON object, array, or string");
            }
            if (jsonBody != null && jsonBody.getBytes(StandardCharsets.UTF_8).length > MAX_JSON_BODY_BYTES) {
                throw new Failure("PAYLOAD_TOO_LARGE", "JSON body exceeds 32 KiB");
            }
        }

        Map<String, String> fields = parseStringMap(input.opt("fields"), "fields", 64, 16_384);
        String rawSaveDir = input.optString("saveDir", "").trim();
        ResolvedPath saveDir = rawSaveDir.isEmpty() ? null : parseUnderRoot(rawSaveDir, false);

        String requestId = input.optString("requestId", "").trim();
        if (requestId.isEmpty()) {
            requestId = "taku-os-" + UUID.randomUUID();
        } else if (!REQUEST_ID.matcher(requestId).matches()) {
            throw new Failure("INVALID_ARGUMENT", "Invalid requestId");
        }

        long deadlineMs = DEFAULT_CALL_DEADLINE_MS;
        if (input.has("deadlineMs") && !input.isNull("deadlineMs")) {
            long requested = input.optLong("deadlineMs", DEFAULT_CALL_DEADLINE_MS);
            deadlineMs = Math.max(MIN_CALL_DEADLINE_MS, Math.min(DEFAULT_CALL_DEADLINE_MS, requested));
        }

        boolean free = isFreeEndpoint(service, method, path);
        if (free) {
            validateFreeEndpointContract(service, path, query, jsonBody, fields, input.opt("files"), saveDir);
        }

        if ("GET".equals(method) && (jsonBody != null || !fields.isEmpty() || hasFiles(input.opt("files")))) {
            throw new Failure("INVALID_ARGUMENT", "GET requests cannot include body, fields, or files");
        }
        if (jsonBody != null && (!fields.isEmpty() || hasFiles(input.opt("files")))) {
            throw new Failure("INVALID_ARGUMENT", "body cannot be combined with multipart fields or files");
        }

        String existingStageId = input.optString("stageId", "").trim();
        List<UploadFile> files;
        String stageId = "";
        File ownedStageDir = null;

        if (!existingStageId.isEmpty()) {
            StagedSession staged = activeStages.get(existingStageId);
            if (staged == null) {
                throw new Failure("STALE_CONFIRMATION", "Staged upload snapshot expired; ask the user to confirm again");
            }
            files = reverifyStagedUploads(staged.files, cancelled);
            stageId = existingStageId;
        } else if (hasFiles(input.opt("files"))) {
            pruneExpiredStages();
            String newStageId = UUID.randomUUID().toString();
            File dir = createStageDirectory(newStageId);
            ownedStageDir = dir;
            try {
                files = stageUploadFiles(input.opt("files"), dir, cancelled);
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
            checkCancelled(cancelled);
            TakuProxyRelay.TokenResult tok = tokens.getAccessToken(false);
            if (tok.accessToken == null) throw signedOut(tok);
            String accountSub = requireJwtSubject(tok.accessToken);
            String accountLabel = jwtEmail(tok.accessToken);
            String cost = estimatedCost(service, method, path);
            String pin = computePin(accountSub, service, method, path, query, jsonBody, fields, files, saveDir);
            String boundary = "----TakuOSService" + UUID.randomUUID().toString().replace("-", "");
            if (ownedStageDir != null) {
                // Non-retained call carries a temporary stageId that executeCall removes in finally.
                String transientId = "tmp-" + UUID.randomUUID();
                activeStages.put(transientId, new StagedSession(ownedStageDir, files));
                stageId = transientId;
                ownedStageDir = null;
            }
            return new PreparedCall(
                    service, method, path, query, jsonBody, fields, files, saveDir,
                    requestId, boundary, free, cost, pin, accountSub, accountLabel,
                    tok.accessToken, stageId, deadlineMs);
        } catch (Exception e) {
            if (ownedStageDir != null) deleteTreeQuietly(ownedStageDir);
            if (retainStage && !stageId.isEmpty() && existingStageId.isEmpty()) releaseStage(stageId);
            throw e;
        }
    }

    PreparedCall prepareCall(JSONObject input) throws Exception {
        return prepareCall(input, false, () -> false);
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

    private JSONObject executeCall(
            JSONObject input,
            boolean confirmed,
            String expectedPin,
            String suppliedStageId,
            BooleanSupplier cancelled) throws Exception {
        PreparedCall call = null;
        String stageToClean = suppliedStageId == null ? "" : suppliedStageId.trim();
        try {
            call = prepareCall(input, false, cancelled);
            if (!call.stageId.isEmpty()) stageToClean = call.stageId;
            if (!call.free) {
                if (!confirmed) {
                    throw new Failure(
                            "CONFIRMATION_REQUIRED",
                            "Calling /service/" + call.service + call.path + " (" + call.estimatedCost
                                    + ") spends Taku credits and requires user confirmation via the taku_service tool");
                }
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
            return dispatch(call, cancelled);
        } finally {
            if (!stageToClean.isEmpty()) releaseStage(stageToClean);
        }
    }

    private static void validateFreeEndpointContract(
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
        if (jsonBody == null || !jsonBody.startsWith("{")) {
            throw new Failure("INVALID_ARGUMENT", "Free endpoint /service/" + service + path + " requires a JSON object body");
        }
        JSONObject obj;
        try {
            obj = new JSONObject(jsonBody);
        } catch (Exception bad) {
            throw new Failure("INVALID_ARGUMENT", "Malformed JSON body");
        }
        if ("hyper3d".equals(service) && "/status".equals(path)) {
            if (saveDir != null) {
                throw new Failure("INVALID_ARGUMENT", "/service/hyper3d/status does not accept saveDir");
            }
            requireSingleStringField(obj, "subscription_key");
            return;
        }
        if ("hyper3d".equals(service) && "/download".equals(path)) {
            if (saveDir == null) {
                throw new Failure("INVALID_ARGUMENT", "saveDir is required for /service/hyper3d/download");
            }
            requireSingleStringField(obj, "task_uuid");
            return;
        }
        throw new Failure("INVALID_ARGUMENT", "Unsupported free endpoint contract");
    }

    private static void requireSingleStringField(JSONObject obj, String key) throws Failure {
        if (obj.length() != 1 || !obj.has(key)) {
            throw new Failure("INVALID_ARGUMENT", "Body must contain only '" + key + "'");
        }
        Object val = obj.opt(key);
        if (!(val instanceof String)) {
            throw new Failure("INVALID_ARGUMENT", "'" + key + "' must be a non-empty string");
        }
        String str = ((String) val).trim();
        if (str.isEmpty() || str.length() > 256) {
            throw new Failure("INVALID_ARGUMENT", "'" + key + "' must be 1..256 characters");
        }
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

    private JSONObject dispatch(PreparedCall call, BooleanSupplier cancelled) throws Exception {
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(call.deadlineMs);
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

        boolean multipart = !call.fields.isEmpty() || !call.files.isEmpty();
        String activeToken = call.initialAccessToken;

        for (int attempt = 0; ; attempt++) {
            checkCancelled(cancelled);
            int remainingMs = requireRemainingMs(deadlineNanos, "Timed out before contacting Taku service gateway");
            HttpURLConnection conn = null;
            boolean transmitted = false;
            try {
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

                if (multipart) {
                    transmitted = true;
                    writeMultipartBody(conn, call.multipartBoundary, call.fields, call.files, cancelled);
                } else if (call.jsonBody != null) {
                    byte[] bytes = call.jsonBody.getBytes(StandardCharsets.UTF_8);
                    conn.setDoOutput(true);
                    conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                    conn.setFixedLengthStreamingMode(bytes.length);
                    transmitted = true;
                    try (OutputStream out = conn.getOutputStream()) {
                        out.write(bytes);
                        out.flush();
                    }
                } else if ("POST".equals(call.method)) {
                    conn.setDoOutput(true);
                    conn.setFixedLengthStreamingMode(0);
                    transmitted = true;
                } else {
                    transmitted = true;
                }

                int status = conn.getResponseCode();
                String contentType = conn.getContentType() == null ? "" : conn.getContentType();

                if (status >= 200 && status < 300) {
                    return handleSuccessResponse(call, conn, status, contentType, deadlineNanos, cancelled);
                }

                BoundedBytes err = readBounded(
                        status >= 400 ? conn.getErrorStream() : conn.getInputStream(),
                        MAX_JSON_RESPONSE_BYTES);
                String errText = new String(err.bytes, StandardCharsets.UTF_8);

                if (status == 401 && attempt == 0 && isGatewayAuthUnauthorized(conn, errText)) {
                    checkCancelled(cancelled);
                    TakuProxyRelay.TokenResult refreshed = tokens.getAccessToken(true);
                    if (refreshed.accessToken == null) throw signedOut(refreshed);
                    String refreshedSub = requireJwtSubject(refreshed.accessToken);
                    if (!call.accountSub.equals(refreshedSub)) {
                        throw new Failure(
                                "STALE_CONFIRMATION",
                                "Taku account changed during authentication refresh; ask the user to confirm again");
                    }
                    activeToken = refreshed.accessToken;
                    continue;
                }

                if (!call.free && transmitted && status >= 500 && status != 501) {
                    throw unknownOutcome(call.requestId, "Upstream returned HTTP " + status);
                }
                throw mapHttpError(status, conn, errText, call);
            } catch (Failure failure) {
                throw failure;
            } catch (UnknownHostException | ConnectException preSend) {
                throw new Failure("OFFLINE", "Taku service gateway is unreachable: " + safeMessage(preSend));
            } catch (SocketTimeoutException timeout) {
                if (!call.free && transmitted) {
                    throw unknownOutcome(call.requestId, "request timed out");
                }
                throw new Failure("TIMEOUT", "Taku service request timed out");
            } catch (IOException io) {
                if (!call.free && transmitted) {
                    throw unknownOutcome(call.requestId, io.getMessage());
                }
                throw new Failure("OFFLINE", "Taku service gateway is unreachable: " + safeMessage(io));
            } finally {
                if (conn != null) conn.disconnect();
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
            // OpenJDK's streaming HttpURLConnection drops errorStream on HTTP 401 without
            // upstream headers; on Android ART (OkHttp) the body is always readable, so fail closed.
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
            BooleanSupplier cancelled) throws Exception {
        boolean artifactEndpoint = isArtifactDownloadEndpoint(call.service, call.method, call.path);

        if (call.saveDir != null && !artifactEndpoint && isBinaryContentType(contentType)) {
            checkCancelled(cancelled);
            String suggested = filenameFromContentDisposition(conn.getHeaderField("Content-Disposition"));
            if (suggested.isEmpty()) suggested = "output" + extensionForContentType(contentType);
            String safeName = sanitizeFilename(suggested, "", 0);
            SavedFile saved = saveStreamToDir(call.saveDir, safeName, conn.getInputStream(), cancelled);
            return new JSONObject()
                    .put("status", status)
                    .put("requestId", call.requestId)
                    .put("contentType", contentType)
                    .put("saved", new JSONArray().put(new JSONObject()
                            .put("name", saved.name)
                            .put("path", saved.displayPath)
                            .put("bytes", saved.bytes)));
        }

        BoundedBytes body = readBounded(conn.getInputStream(), MAX_JSON_RESPONSE_BYTES);
        String text = new String(body.bytes, StandardCharsets.UTF_8);
        Object parsed = parseJsonOrString(text);

        if (artifactEndpoint) {
            if (body.truncated || !(parsed instanceof JSONObject)) {
                throw new Failure("UPSTREAM_ERROR", "Artifact download manifest was truncated or invalid");
            }
            JSONArray saved = downloadArtifactsFromJson((JSONObject) parsed, call.saveDir, deadlineNanos, cancelled);
            JSONObject out = new JSONObject()
                    .put("status", status)
                    .put("requestId", call.requestId)
                    .put("saved", saved);
            if (saved.length() == 0) out.put("ready", false);
            return out;
        }

        if (call.saveDir != null && parsed instanceof JSONObject) {
            JSONArray saved = downloadArtifactsFromJson((JSONObject) parsed, call.saveDir, deadlineNanos, cancelled);
            if (saved.length() > 0) {
                return new JSONObject()
                        .put("status", status)
                        .put("requestId", call.requestId)
                        .put("saved", saved);
            }
        }

        return new JSONObject()
                .put("status", status)
                .put("requestId", call.requestId)
                .put("contentType", contentType)
                .put("data", scrubResponseValue(parsed))
                .put("truncated", body.truncated);
    }

    private JSONArray downloadArtifactsFromJson(
            JSONObject payload,
            ResolvedPath saveDir,
            long deadlineNanos,
            BooleanSupplier cancelled) throws Exception {
        List<DownloadSpec> specs = new ArrayList<>();
        JSONArray list = payload.optJSONArray("list");
        if (list != null) {
            for (int i = 0; i < list.length() && specs.size() < MAX_DOWNLOAD_FILES; i++) {
                JSONObject item = list.optJSONObject(i);
                if (item == null) continue;
                String url = item.optString("url", "").trim();
                String name = item.optString("name", "").trim();
                if (!url.isEmpty()) specs.add(new DownloadSpec(name, url));
            }
        }
        if (specs.isEmpty()) {
            JSONArray images = payload.optJSONArray("images");
            if (images != null) {
                for (int i = 0; i < images.length() && specs.size() < MAX_DOWNLOAD_FILES; i++) {
                    JSONObject item = images.optJSONObject(i);
                    if (item == null) continue;
                    String url = item.optString("url", "").trim();
                    if (!url.isEmpty()) specs.add(new DownloadSpec(item.optString("file_name", "image_" + i), url));
                }
            }
        }
        if (specs.isEmpty()) {
            for (String key : Arrays.asList("model_url", "file_url", "url")) {
                String url = payload.optString(key, "").trim();
                if (!url.isEmpty()) {
                    specs.add(new DownloadSpec("", url));
                    break;
                }
            }
        }

        JSONArray saved = new JSONArray();
        if (specs.isEmpty()) return saved;

        for (int i = 0; i < specs.size(); i++) {
            checkCancelled(cancelled);
            DownloadSpec spec = specs.get(i);
            String baseName = sanitizeFilename(spec.name, spec.url, i);
            SavedFile file = downloadExternalUrl(spec.url, saveDir, baseName, deadlineNanos, cancelled);
            saved.put(new JSONObject()
                    .put("name", file.name)
                    .put("path", file.displayPath)
                    .put("bytes", file.bytes));
        }
        return saved;
    }

    private SavedFile downloadExternalUrl(
            String initialUrl,
            ResolvedPath saveDir,
            String baseName,
            long deadlineNanos,
            BooleanSupplier cancelled) throws Exception {
        String current = initialUrl;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            checkCancelled(cancelled);
            int remainingMs = requireRemainingMs(deadlineNanos, "Artifact download timed out");
            ValidatedTarget target = validateExternalDownloadUri(current);
            HttpURLConnection conn = downloadConnector.open(target.uri, target.addresses);
            conn.setConnectTimeout(Math.min(CONNECT_TIMEOUT_MS, remainingMs));
            conn.setReadTimeout(Math.min(DOWNLOAD_TIMEOUT_MS, remainingMs));
            conn.setInstanceFollowRedirects(false);
            try {
                conn.setRequestMethod("GET");
                conn.setRequestProperty("User-Agent", "taku-os-service/1");
                int status = conn.getResponseCode();
                if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                    String location = conn.getHeaderField("Location");
                    if (location == null || location.isEmpty() || hop == MAX_REDIRECTS) {
                        throw new Failure("DOWNLOAD_FAILED", "Artifact redirect failed");
                    }
                    current = target.uri.resolve(location).toString();
                    continue;
                }
                if (status < 200 || status >= 300) {
                    throw new Failure("DOWNLOAD_FAILED", "Artifact download returned HTTP " + status);
                }
                return saveStreamToDir(saveDir, baseName, conn.getInputStream(), cancelled);
            } catch (SocketTimeoutException timeout) {
                throw new Failure("TIMEOUT", "Artifact download timed out");
            } finally {
                conn.disconnect();
            }
        }
        throw new Failure("DOWNLOAD_FAILED", "Too many redirects downloading artifact");
    }

    private ValidatedTarget validateExternalDownloadUri(String rawUrl) throws Exception {
        URI uri;
        try {
            uri = URI.create(rawUrl);
        } catch (Exception bad) {
            throw new Failure("DOWNLOAD_BLOCKED", "Malformed artifact URL");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        if (host.isEmpty()) throw new Failure("DOWNLOAD_BLOCKED", "Missing artifact host");
        boolean loopbackHost = "127.0.0.1".equals(host) || "localhost".equals(host);
        if (!"https".equals(scheme)) {
            if (!(allowLoopbackDownloads && "http".equals(scheme) && loopbackHost)) {
                throw new Failure("DOWNLOAD_BLOCKED", "Artifact URL must use https");
            }
        }
        InetAddress[] resolved;
        try {
            resolved = dnsResolver.resolve(host);
        } catch (UnknownHostException missing) {
            throw new Failure("DOWNLOAD_BLOCKED", "Unresolvable artifact host");
        }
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
        return new ValidatedTarget(uri, addresses);
    }

    private static HttpURLConnection openPinnedHttps(URI uri, List<InetAddress> addresses) throws Exception {
        try {
            Class<?> factoryClass = Class.forName("libcore.net.http.HttpURLConnectionFactory");
            Class<?> dnsClass = Class.forName("libcore.net.http.Dns");
            Object factory = factoryClass.getMethod("createInstance").invoke(null);
            String expectedHost = uri.getHost().toLowerCase(Locale.ROOT);
            Object dns = java.lang.reflect.Proxy.newProxyInstance(
                    dnsClass.getClassLoader(),
                    new Class<?>[]{dnsClass},
                    (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "lookup":
                                if (!(args[0] instanceof String)
                                        || !expectedHost.equals(((String) args[0]).toLowerCase(Locale.ROOT))) {
                                    throw new UnknownHostException();
                                }
                                return addresses;
                            case "equals":
                                return proxy == args[0];
                            case "hashCode":
                                return System.identityHashCode(proxy);
                            case "toString":
                                return "TakuServicePinnedDns";
                            default:
                                throw new UnsupportedOperationException();
                        }
                    });
            factoryClass.getMethod("setDns", dnsClass).invoke(factory, dns);
            factoryClass.getMethod("setNewConnectionPool", int.class, long.class, TimeUnit.class)
                    .invoke(factory, 0, 1L, TimeUnit.SECONDS);
            return (HttpURLConnection) factoryClass.getMethod(
                            "openConnection", URL.class, SocketFactory.class, Proxy.class)
                    .invoke(factory, uri.toURL(), SocketFactory.getDefault(), Proxy.NO_PROXY);
        } catch (ReflectiveOperationException | LinkageError | RuntimeException unavailable) {
            throw new Failure("DOWNLOAD_BLOCKED", "Pinned HTTPS artifact downloader is unavailable on this runtime");
        }
    }

    private static HttpURLConnection openLoopbackDownload(URI uri, List<InetAddress> addresses) throws IOException {
        return (HttpURLConnection) uri.toURL().openConnection(Proxy.NO_PROXY);
    }

    static boolean isPrivateOrLocalAddress(InetAddress addr) {
        if (addr.isAnyLocalAddress()
                || addr.isLoopbackAddress()
                || addr.isLinkLocalAddress()
                || addr.isSiteLocalAddress()
                || addr.isMulticastAddress()) {
            return true;
        }
        byte[] raw = addr.getAddress();
        if (raw.length == 4) {
            int b0 = raw[0] & 0xff;
            int b1 = raw[1] & 0xff;
            if (b0 == 100 && (b1 & 0xc0) == 64) return true;
            if (b0 == 0) return true;
        } else if (raw.length == 16) {
            if ((raw[0] & 0xfe) == 0xfc) return true;
        }
        return false;
    }

    private static void writeMultipartBody(
            HttpURLConnection conn,
            String boundary,
            Map<String, String> fields,
            List<UploadFile> files,
            BooleanSupplier cancelled) throws Exception {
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

        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
        conn.setFixedLengthStreamingMode(totalBytes);

        byte[] buffer = new byte[8192];
        try (OutputStream out = conn.getOutputStream()) {
            for (int i = 0; i < fieldParts.size(); i += 2) {
                out.write(fieldParts.get(i));
                out.write(fieldParts.get(i + 1));
                out.write(crlf);
            }
            for (int i = 0; i < files.size(); i++) {
                UploadFile f = files.get(i);
                out.write(fileHeaders.get(i));
                long remaining = f.length;
                try (InputStream in = new BufferedInputStream(new FileInputStream(f.stagedFile))) {
                    while (remaining > 0) {
                        checkCancelled(cancelled);
                        int n = in.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                        if (n < 0) {
                            throw new IOException("Staged upload snapshot truncated: " + f.filename);
                        }
                        out.write(buffer, 0, n);
                        remaining -= n;
                    }
                }
                out.write(crlf);
            }
            out.write(closing);
            out.flush();
        }
    }

    private HttpResult publicGet(String path, int maxBytes) throws Exception {
        HttpURLConnection conn = openGatewayConnection(workerBase + path, CONNECT_TIMEOUT_MS, DOCS_TIMEOUT_MS);
        try {
            conn.setRequestMethod("GET");
            conn.setRequestProperty("Accept", "application/json, text/markdown, text/plain");
            conn.setRequestProperty("User-Agent", "taku-os-service/1");
            int status = conn.getResponseCode();
            BoundedBytes body = readBounded(
                    status >= 400 ? conn.getErrorStream() : conn.getInputStream(),
                    maxBytes);
            return new HttpResult(status, body.bytes, body.truncated);
        } catch (IOException io) {
            throw new Failure("OFFLINE", "Taku service gateway is unreachable: " + safeMessage(io));
        } finally {
            conn.disconnect();
        }
    }

    private HttpURLConnection openGatewayConnection(String rawUrl, int connectMs, int readMs) throws IOException {
        URI uri = URI.create(rawUrl);
        String host = uri.getHost() == null ? "" : uri.getHost();
        boolean loopback = "127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host);
        HttpURLConnection conn = (HttpURLConnection) (loopback
                ? uri.toURL().openConnection(Proxy.NO_PROXY)
                : uri.toURL().openConnection());
        conn.setConnectTimeout(connectMs);
        conn.setReadTimeout(readMs);
        conn.setInstanceFollowRedirects(false);
        return conn;
    }

    private static boolean hasFiles(Object raw) {
        return raw instanceof JSONArray && ((JSONArray) raw).length() > 0
                || (raw != null && !JSONObject.NULL.equals(raw) && !(raw instanceof JSONArray));
    }

    private List<UploadFile> stageUploadFiles(Object raw, File stageDir, BooleanSupplier cancelled) throws Exception {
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
            checkCancelled(cancelled);
            JSONObject item = arr.optJSONObject(i);
            if (item == null) throw new Failure("INVALID_ARGUMENT", "Each file entry must be an object");
            String field = item.optString("field", "images").trim();
            if (!FIELD_NAME.matcher(field).matches()) {
                throw new Failure("INVALID_ARGUMENT", "Invalid upload field name");
            }
            String rawPath = item.optString("path", "").trim();
            ResolvedPath resolved = parseUnderRoot(rawPath, true);
            String filename = item.optString("filename", "").trim();
            if (filename.isEmpty()) filename = resolved.segments.get(resolved.segments.size() - 1);
            filename = sanitizeFilename(filename, "", i);
            String contentType = item.optString("contentType", "").trim();
            if (contentType.isEmpty()) contentType = guessContentType(filename);
            if (contentType.indexOf('\r') >= 0 || contentType.indexOf('\n') >= 0) {
                throw new Failure("INVALID_ARGUMENT", "Invalid contentType");
            }

            File staged = new File(stageDir, "upload_" + i + ".bin");
            StagedCopy copy = copySourceToStage(resolved, staged, MAX_UPLOAD_BYTES - cumulative, cancelled);
            if (copy.bytes <= 0) {
                throw new Failure("INVALID_ARGUMENT", "Upload file is empty: " + filename);
            }
            cumulative += copy.bytes;
            out.add(new UploadFile(field, resolved.displayPath, filename, contentType, copy.bytes, copy.sha256, staged));
        }
        return out;
    }

    private List<UploadFile> reverifyStagedUploads(List<UploadFile> staged, BooleanSupplier cancelled) throws Exception {
        List<UploadFile> verified = new ArrayList<>(staged.size());
        for (UploadFile f : staged) {
            checkCancelled(cancelled);
            if (!f.stagedFile.isFile() || Files.isSymbolicLink(f.stagedFile.toPath())) {
                throw new Failure("STALE_CONFIRMATION", "Staged upload snapshot is missing");
            }
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[8192];
            long len = 0;
            try (InputStream in = new BufferedInputStream(new FileInputStream(f.stagedFile))) {
                int n;
                while ((n = in.read(buf)) != -1) {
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
            ResolvedPath source, File stagedDest, long maxBytes, BooleanSupplier cancelled) throws Exception {
        Path root = source.root.canonicalRoot();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(root)) {
            if (stream instanceof SecureDirectoryStream) {
                return copyFromSecureDir((SecureDirectoryStream<Path>) stream, source.segments, 0, stagedDest, maxBytes, cancelled);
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

        // Host JVM (macOS) fallback: walk segment-by-segment checking NOFOLLOW_LINKS and realPath confinement.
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
        Path realFile = filePath.toRealPath();
        if (!realFile.startsWith(root)) {
            throw new Failure("PATH_NOT_ALLOWED", "Upload file resolves outside allowed root");
        }
        Set<OpenOption> opts = new HashSet<>(Arrays.asList(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS));
        try (SeekableByteChannel ch = FileChannel.open(filePath, opts)) {
            return drainChannelToStage(ch, stagedDest, maxBytes, cancelled);
        }
    }

    private StagedCopy copyFromSecureDir(
            SecureDirectoryStream<Path> dir,
            List<String> segments,
            int index,
            File stagedDest,
            long maxBytes,
            BooleanSupplier cancelled) throws Exception {
        Path seg = Paths.get(segments.get(index));
        if (index < segments.size() - 1) {
            try (SecureDirectoryStream<Path> next = dir.newDirectoryStream(seg, LinkOption.NOFOLLOW_LINKS)) {
                return copyFromSecureDir(next, segments, index + 1, stagedDest, maxBytes, cancelled);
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
            return drainChannelToStage(ch, stagedDest, maxBytes, cancelled);
        }
    }

    private StagedCopy drainChannelToStage(
            SeekableByteChannel channel, File stagedDest, long maxBytes, BooleanSupplier cancelled) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] buf = new byte[8192];
        long total = 0;
        boolean ok = false;
        try (InputStream in = Channels.newInputStream(channel);
                OutputStream out = new FileOutputStream(stagedDest)) {
            restrictFile0600(stagedDest);
            int n;
            while ((n = in.read(buf)) != -1) {
                checkCancelled(cancelled);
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

    private SavedFile saveStreamToDir(
            ResolvedPath saveDir,
            String baseName,
            InputStream input,
            BooleanSupplier cancelled) throws Exception {
        if (input == null) throw new Failure("DOWNLOAD_FAILED", "Empty response stream");
        Path root = saveDir.root.canonicalRoot();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(root)) {
            if (stream instanceof SecureDirectoryStream) {
                return saveIntoSecureDir(
                        (SecureDirectoryStream<Path>) stream, root, saveDir.segments, 0, baseName, input, cancelled);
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

        // Host JVM (macOS) fallback with strict NOFOLLOW_LINKS walk & atomic CREATE_NEW claim.
        Path current = root;
        for (String seg : saveDir.segments) {
            current = current.resolve(seg);
            if (Files.notExists(current, LinkOption.NOFOLLOW_LINKS)) {
                try {
                    Files.createDirectory(current);
                } catch (FileAlreadyExistsException ignored) {
                }
            }
            if (Files.isSymbolicLink(current) || !Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) {
                throw new Failure("PATH_NOT_ALLOWED", "Symlink or non-directory component in saveDir");
            }
            if (!current.toRealPath().startsWith(root)) {
                throw new Failure("PATH_NOT_ALLOWED", "saveDir escapes allowed root");
            }
        }
        Path partName = Paths.get("." + baseName + ".part-" + UUID.randomUUID());
        Path partPath = current.resolve(partName);
        Set<OpenOption> createOpts = new HashSet<>(Arrays.asList(
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS));
        long total = 0;
        try {
            try (SeekableByteChannel partCh = FileChannel.open(partPath, createOpts)) {
                total = copyBoundedToChannel(input, partCh, MAX_DOWNLOAD_FILE_BYTES, cancelled);
            }
            if (total == 0) throw new Failure("DOWNLOAD_FAILED", "Downloaded artifact was empty");
            checkCancelled(cancelled);
            // Re-verify parent directory confinement immediately before publish.
            if (Files.isSymbolicLink(current) || !current.toRealPath().startsWith(root)) {
                throw new Failure("PATH_NOT_ALLOWED", "saveDir changed during download");
            }
            for (int attempt = 0; attempt < 10_000; attempt++) {
                String candidateName = candidateWithSuffix(baseName, attempt);
                Path candidatePath = current.resolve(candidateName);
                try (SeekableByteChannel outCh = FileChannel.open(candidatePath, createOpts);
                        SeekableByteChannel inCh = FileChannel.open(
                                partPath, new HashSet<>(Arrays.asList(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)))) {
                    copyChannelToChannel(inCh, outCh);
                    return new SavedFile(candidateName, candidatePath.toRealPath().toString(), total);
                } catch (FileAlreadyExistsException collision) {
                    continue;
                }
            }
            throw new Failure("STORAGE_ERROR", "Too many existing files with name " + baseName);
        } finally {
            try {
                Files.deleteIfExists(partPath);
            } catch (IOException ignored) {
            }
        }
    }

    private SavedFile saveIntoSecureDir(
            SecureDirectoryStream<Path> dir,
            Path currentPath,
            List<String> segments,
            int index,
            String baseName,
            InputStream input,
            BooleanSupplier cancelled) throws Exception {
        if (index < segments.size()) {
            String seg = segments.get(index);
            Path segPath = Paths.get(seg);
            Path nextPath = currentPath.resolve(seg);
            SecureDirectoryStream<Path> next;
            try {
                next = dir.newDirectoryStream(segPath, LinkOption.NOFOLLOW_LINKS);
            } catch (NoSuchFileException missing) {
                try {
                    Files.createDirectory(nextPath);
                } catch (FileAlreadyExistsException ignored) {
                }
                next = dir.newDirectoryStream(segPath, LinkOption.NOFOLLOW_LINKS);
            }
            try (SecureDirectoryStream<Path> child = next) {
                return saveIntoSecureDir(child, nextPath, segments, index + 1, baseName, input, cancelled);
            }
        }
        Path partName = Paths.get("." + baseName + ".part-" + UUID.randomUUID());
        Set<OpenOption> createOpts = new HashSet<>(Arrays.asList(
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS));
        Set<OpenOption> readOpts = new HashSet<>(Arrays.asList(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS));
        long total = 0;
        try {
            try (SeekableByteChannel partCh = dir.newByteChannel(partName, createOpts)) {
                total = copyBoundedToChannel(input, partCh, MAX_DOWNLOAD_FILE_BYTES, cancelled);
            }
            if (total == 0) throw new Failure("DOWNLOAD_FAILED", "Downloaded artifact was empty");
            checkCancelled(cancelled);
            for (int attempt = 0; attempt < 10_000; attempt++) {
                String candidateName = candidateWithSuffix(baseName, attempt);
                Path candidatePath = Paths.get(candidateName);
                try (SeekableByteChannel outCh = dir.newByteChannel(candidatePath, createOpts);
                        SeekableByteChannel inCh = dir.newByteChannel(partName, readOpts)) {
                    copyChannelToChannel(inCh, outCh);
                    return new SavedFile(candidateName, currentPath.resolve(candidateName).toString(), total);
                } catch (FileAlreadyExistsException collision) {
                    continue;
                }
            }
            throw new Failure("STORAGE_ERROR", "Too many existing files with name " + baseName);
        } finally {
            try {
                dir.deleteFile(partName);
            } catch (IOException ignored) {
            }
        }
    }

    private static long copyBoundedToChannel(
            InputStream input, SeekableByteChannel outCh, long maxBytes, BooleanSupplier cancelled) throws Exception {
        byte[] buf = new byte[8192];
        long total = 0;
        try (InputStream in = new BufferedInputStream(input)) {
            int n;
            while ((n = in.read(buf)) != -1) {
                checkCancelled(cancelled);
                total += n;
                if (total > maxBytes) {
                    throw new Failure("FILE_TOO_LARGE", "Downloaded file exceeds 128 MiB limit");
                }
                ByteBuffer bb = ByteBuffer.wrap(buf, 0, n);
                while (bb.hasRemaining()) outCh.write(bb);
            }
        }
        return total;
    }

    private static void copyChannelToChannel(SeekableByteChannel in, SeekableByteChannel out) throws IOException {
        byte[] buf = new byte[8192];
        InputStream src = Channels.newInputStream(in);
        OutputStream dst = Channels.newOutputStream(out);
        int n;
        while ((n = src.read(buf)) != -1) {
            dst.write(buf, 0, n);
        }
        dst.flush();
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

    private File createStageDirectory(String stageId) throws Failure {
        File parent = stagingRoot.getParentFile();
        if (parent != null && Files.isSymbolicLink(parent.toPath())) {
            throw new Failure("STORAGE_ERROR", "Broker upload staging parent must not be a symlink");
        }
        if (!stagingRoot.exists() && !stagingRoot.mkdirs()) {
            throw new Failure("STORAGE_ERROR", "Cannot create broker upload staging directory");
        }
        restrictDir0700(stagingRoot);
        if (Files.isSymbolicLink(stagingRoot.toPath()) || !stagingRoot.isDirectory()) {
            throw new Failure("STORAGE_ERROR", "Broker upload staging root is invalid");
        }
        File dir = new File(stagingRoot, stageId);
        if (!dir.mkdir()) {
            throw new Failure("STORAGE_ERROR", "Cannot create upload staging directory");
        }
        restrictDir0700(dir);
        return dir;
    }

    private void pruneExpiredStages() {
        long now = System.nanoTime();
        for (Map.Entry<String, StagedSession> entry : activeStages.entrySet()) {
            if (now - entry.getValue().createdNanos > STAGE_TTL_NANOS) {
                releaseStage(entry.getKey());
            }
        }
    }

    private static void deleteTreeQuietly(File file) {
        if (file == null || !file.exists()) return;
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) deleteTreeQuietly(child);
        }
        file.delete();
    }

    private static void restrictDir0700(File dir) {
        dir.setReadable(false, false);
        dir.setWritable(false, false);
        dir.setExecutable(false, false);
        dir.setReadable(true, true);
        dir.setWritable(true, true);
        dir.setExecutable(true, true);
    }

    private static void restrictFile0600(File file) {
        file.setReadable(false, false);
        file.setWritable(false, false);
        file.setExecutable(false, false);
        file.setReadable(true, true);
        file.setWritable(true, true);
    }

    private static boolean isAndroidRuntime() {
        return "Dalvik".equalsIgnoreCase(System.getProperty("java.vm.name", ""));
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
        if (path.isEmpty() || path.length() > 200 || !path.startsWith("/")
                || path.contains("..") || path.contains("\\") || path.contains("?") || path.contains("#")) {
            throw new Failure("INVALID_ARGUMENT", "Invalid service endpoint path");
        }
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (c <= 0x20 || c >= 0x7f) {
                throw new Failure("INVALID_ARGUMENT", "Invalid character in service path");
            }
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
            ResolvedPath saveDir) throws Exception {
        StringBuilder sb = new StringBuilder();
        sb.append("taku-service-v2\0")
                .append(accountSub).append('\0')
                .append(service).append('\0')
                .append(method).append('\0')
                .append(path).append('\0');
        appendCanonicalMap(sb, query);
        sb.append('\0').append(jsonBody == null ? "" : jsonBody).append('\0');
        appendCanonicalMap(sb, fields);
        sb.append('\0');
        for (UploadFile f : files) {
            sb.append(f.field).append('|')
                    .append(f.sourcePath).append('|')
                    .append(f.filename).append('|')
                    .append(f.contentType).append('|')
                    .append(f.length).append('|')
                    .append(f.sha256).append(';');
        }
        sb.append('\0').append(saveDir == null ? "" : saveDir.displayPath);
        return sha256String(sb.toString());
    }

    private static void appendCanonicalMap(StringBuilder sb, Map<String, String> map) {
        for (String k : new TreeSet<>(map.keySet())) {
            sb.append(k).append('=').append(map.get(k)).append('\n');
        }
    }

    private static void checkCancelled(BooleanSupplier cancelled) throws Failure {
        if (Thread.currentThread().isInterrupted() || (cancelled != null && cancelled.getAsBoolean())) {
            throw new Failure("TURN_NOT_ACTIVE", "The conversation turn stopped before the request ran");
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
        String msg = redactSignedUrls(extractErrorMessage(rawBody));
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
            return new Failure("REQUEST_CONFLICT",
                    "Request " + call.requestId + " conflicted with an existing or in-flight request; do not resubmit unchanged");
        }
        if (status == 429) return new Failure("RATE_LIMITED", msg.isEmpty() ? "Rate limit exceeded; retry later" : msg);
        if (status == 400 || status == 422) {
            return new Failure("BAD_REQUEST", msg.isEmpty() ? "Service rejected request (HTTP " + status + ")" : msg);
        }
        Failure f = new Failure("UPSTREAM_ERROR", msg.isEmpty() ? "Service failed with HTTP " + status : msg);
        f.status = status;
        return f;
    }

    private static String extractErrorMessage(String rawBody) {
        if (rawBody == null || rawBody.isBlank()) return "";
        try {
            JSONObject obj = new JSONObject(rawBody);
            String m = obj.optString("message", "");
            if (m.isEmpty()) {
                Object err = obj.opt("error");
                if (err instanceof String) m = (String) err;
                else if (err instanceof JSONObject) m = ((JSONObject) err).optString("message", "");
            }
            return truncate(m.trim(), 300);
        } catch (Exception ignored) {
            return truncate(rawBody.trim(), 300);
        }
    }

    static String redactSignedUrls(String text) {
        if (text == null || text.isEmpty()) return "";
        return SIGNED_QUERY.matcher(text).replaceAll("$1[redacted]");
    }

    private static Object scrubResponseValue(Object value) throws Exception {
        if (value instanceof String) return redactSignedUrls((String) value);
        if (value instanceof JSONObject) {
            JSONObject in = (JSONObject) value;
            JSONObject out = new JSONObject();
            for (Iterator<String> it = in.keys(); it.hasNext(); ) {
                String k = it.next();
                out.put(k, scrubResponseValue(in.get(k)));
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

    private static Object parseJsonOrString(String text) {
        String trimmed = text.trim();
        if (trimmed.isEmpty()) return new JSONObject();
        try {
            if (trimmed.startsWith("{")) return new JSONObject(trimmed);
            if (trimmed.startsWith("[")) return new JSONArray(trimmed);
        } catch (Exception ignored) {
        }
        return trimmed;
    }

    private static boolean isBinaryContentType(String contentType) {
        if (contentType == null) return false;
        String lower = contentType.toLowerCase(Locale.ROOT);
        int semi = lower.indexOf(';');
        if (semi >= 0) lower = lower.substring(0, semi).trim();
        return lower.startsWith("image/")
                || lower.startsWith("audio/")
                || lower.startsWith("video/")
                || lower.startsWith("model/")
                || "application/octet-stream".equals(lower)
                || "application/pdf".equals(lower)
                || "application/zip".equals(lower);
    }

    private static String extensionForContentType(String contentType) {
        if (contentType == null) return ".bin";
        String lower = contentType.toLowerCase(Locale.ROOT);
        if (lower.contains("audio/mpeg")) return ".mp3";
        if (lower.contains("audio/wav")) return ".wav";
        if (lower.contains("image/png")) return ".png";
        if (lower.contains("image/jpeg")) return ".jpg";
        if (lower.contains("image/webp")) return ".webp";
        if (lower.contains("model/gltf-binary")) return ".glb";
        if (lower.contains("application/pdf")) return ".pdf";
        if (lower.contains("application/zip")) return ".zip";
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

    private static BoundedBytes readBounded(InputStream input, int maxBytes) throws IOException {
        if (input == null) return new BoundedBytes(new byte[0], false);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        boolean truncated = false;
        try (InputStream in = input) {
            int n;
            while ((n = in.read(buf)) != -1) {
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

    private static String sanitizeFilename(String rawName, String url, int index) {
        String candidate = rawName == null ? "" : rawName.trim();
        if (candidate.isEmpty() && url != null && !url.isEmpty()) {
            try {
                String path = URI.create(url).getPath();
                if (path != null && !path.isEmpty()) {
                    int slash = path.lastIndexOf('/');
                    candidate = slash >= 0 ? path.substring(slash + 1) : path;
                }
            } catch (Exception ignored) {
            }
        }
        candidate = new File(candidate).getName().replaceAll("[^A-Za-z0-9._-]", "_");
        while (candidate.startsWith(".")) candidate = candidate.substring(1);
        if (candidate.isEmpty() || candidate.length() > 120) {
            candidate = "artifact_" + index + ".bin";
        }
        return candidate;
    }

    private static String sanitizeQuoted(String value) {
        return value.replace("\\", "_").replace("\"", "_").replace("\r", "").replace("\n", "");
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

    private static String requireJwtSubject(String token) throws Failure {
        try {
            String[] parts = token.split("\\.");
            if (parts.length == 3) {
                JSONObject claims = new JSONObject(new String(
                        java.util.Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8));
                String sub = claims.optString("sub", "").trim();
                if (!sub.isEmpty()) return sub;
            }
        } catch (Exception ignored) {
        }
        throw new Failure("SIGN_IN_REQUIRED", "Taku account token is missing account identity");
    }

    private static String jwtEmail(String token) {
        try {
            String[] parts = token.split("\\.");
            if (parts.length == 3) {
                JSONObject claims = new JSONObject(new String(
                        java.util.Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8));
                String email = claims.optString("email", "").trim();
                if (!email.isEmpty()) return email;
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

    private static final class ValidatedTarget {
        final URI uri;
        final List<InetAddress> addresses;

        ValidatedTarget(URI uri, List<InetAddress> addresses) {
            this.uri = uri;
            this.addresses = addresses;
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
