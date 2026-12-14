package org.agentos.lab;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Broker-owned gateway client for Taku Proxy services ({@code https://worker.taku.ai/service/...}).
 *
 * <p>Uses {@link TakuProxyRelay#socketTokens()} so the user's Supabase JWT stays inside
 * {@code taku_broker} and never crosses the SELinux boundary into {@code taku_agent_worker}.
 * Supports JSON bodies, streaming {@code multipart/form-data} file uploads from sandboxed
 * workspace roots, and SSRF-guarded direct artifact downloads to disk.
 */
final class TakuServices {
    private static final int CONNECT_TIMEOUT_MS = 15_000;
    private static final int READ_TIMEOUT_MS = 150_000;
    private static final int DOCS_TIMEOUT_MS = 30_000;
    private static final int DOWNLOAD_TIMEOUT_MS = 120_000;
    private static final int MAX_JSON_RESPONSE_BYTES = 256 * 1024;
    private static final int MAX_DOCS_BYTES = 64 * 1024;
    private static final int MAX_JSON_BODY_BYTES = 64 * 1024;
    private static final long MAX_UPLOAD_BYTES = 24L * 1024 * 1024;
    private static final long MAX_DOWNLOAD_FILE_BYTES = 128L * 1024 * 1024;
    private static final int MAX_UPLOAD_FILES = 8;
    private static final int MAX_DOWNLOAD_FILES = 10;
    private static final int MAX_REDIRECTS = 3;

    private static final Pattern SERVICE_ID = Pattern.compile("[a-z0-9][a-z0-9_-]{0,63}");
    private static final Pattern REQUEST_ID = Pattern.compile("[A-Za-z0-9._:~-]{1,240}");
    private static final Pattern FIELD_NAME = Pattern.compile("[A-Za-z0-9_.-]{1,80}");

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
        final File canonicalFile;
        final String filename;
        final String contentType;
        final long length;
        final String sha256;

        UploadFile(String field, File canonicalFile, String filename, String contentType, long length, String sha256) {
            this.field = field;
            this.canonicalFile = canonicalFile;
            this.filename = filename;
            this.contentType = contentType;
            this.length = length;
            this.sha256 = sha256;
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
        final File saveDir;
        final File saveTo;
        final String requestId;
        final boolean free;
        final String estimatedCost;
        final String pin;
        final String accountLabel;

        PreparedCall(
                String service,
                String method,
                String path,
                Map<String, String> query,
                String jsonBody,
                Map<String, String> fields,
                List<UploadFile> files,
                File saveDir,
                File saveTo,
                String requestId,
                boolean free,
                String estimatedCost,
                String pin,
                String accountLabel) {
            this.service = service;
            this.method = method;
            this.path = path;
            this.query = query;
            this.jsonBody = jsonBody;
            this.fields = fields;
            this.files = files;
            this.saveDir = saveDir;
            this.saveTo = saveTo;
            this.requestId = requestId;
            this.free = free;
            this.estimatedCost = estimatedCost;
            this.pin = pin;
            this.accountLabel = accountLabel;
        }
    }

    private final String workerBase;
    private final TakuProxyRelay.TokenSupplier tokens;
    private final List<File> allowedRoots;
    private final boolean allowLoopbackDownloads;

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
                            false);
                }
            }
        }
        return current;
    }

    static List<File> defaultAllowedRoots() {
        return Arrays.asList(
                new File("/data/local/agentos/work"),
                new File("/sdcard"),
                new File("/storage/emulated/0"),
                new File("/data/local/tmp"));
    }

    TakuServices(
            String workerBase,
            TakuProxyRelay.TokenSupplier tokens,
            List<File> allowedRoots,
            boolean allowLoopbackDownloads) {
        this.workerBase = workerBase.replaceAll("/+$", "");
        this.tokens = tokens;
        this.allowedRoots = new ArrayList<>(allowedRoots);
        this.allowLoopbackDownloads = allowLoopbackDownloads;
    }

    /** Endpoints on worker.taku.ai that carry zero Taku credit charge. */
    static boolean isFreeEndpoint(String service, String method, String path) {
        if ("hyper3d".equals(service) && "POST".equals(method)) {
            return "/status".equals(path) || "/download".equals(path);
        }
        return false;
    }

    static String estimatedCost(String service, String method, String path) {
        if (isFreeEndpoint(service, method, path)) return "Free (0 credits)";
        if ("hyper3d".equals(service) && "POST".equals(method) && "/rodin".equals(path)) {
            return "108 credits (~$0.30)";
        }
        return "Billed in Taku credits";
    }

    JSONObject control(JSONObject input) throws Exception {
        if (input == null) throw new Failure("INVALID_ARGUMENT", "Input object required");
        String action = input.optString("action").trim();
        switch (action) {
            case "catalog":
                return catalog(input.optString("query", ""), input.optInt("limit", 25));
            case "docs":
                return docs(input.optString("service", ""));
            case "call":
                return executeCall(input, input.optBoolean("confirmed", false), input.optString("pin", ""));
            default:
                throw new Failure("UNSUPPORTED_SERVICE_ACTION", "Unknown takuService action: " + action);
        }
    }

    /** Validates inputs, hashes attached files, and computes an immutable confirmation pin. */
    PreparedCall prepareCall(JSONObject input) throws Exception {
        String service = requireServiceId(input.optString("service", ""));
        String method = input.optString("method", "POST").trim().toUpperCase(Locale.ROOT);
        if (!"POST".equals(method) && !"GET".equals(method)) {
            throw new Failure("INVALID_ARGUMENT", "method must be GET or POST");
        }
        String path = requireServicePath(input.optString("path", ""));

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
                throw new Failure("PAYLOAD_TOO_LARGE", "JSON body exceeds 64 KiB");
            }
        }

        Map<String, String> fields = parseStringMap(input.opt("fields"), "fields", 64, 16_384);
        List<UploadFile> files = parseUploadFiles(input.opt("files"));

        if ("GET".equals(method) && (jsonBody != null || !fields.isEmpty() || !files.isEmpty())) {
            throw new Failure("INVALID_ARGUMENT", "GET requests cannot include body, fields, or files");
        }
        if (jsonBody != null && (!fields.isEmpty() || !files.isEmpty())) {
            throw new Failure("INVALID_ARGUMENT", "body cannot be combined with multipart fields or files");
        }

        String rawSaveDir = input.optString("saveDir", "").trim();
        String rawSaveTo = input.optString("saveTo", "").trim();
        if (!rawSaveDir.isEmpty() && !rawSaveTo.isEmpty()) {
            throw new Failure("INVALID_ARGUMENT", "Specify either saveDir or saveTo, not both");
        }
        File saveDir = rawSaveDir.isEmpty() ? null : resolveAllowedPath(rawSaveDir, false);
        File saveTo = rawSaveTo.isEmpty() ? null : resolveAllowedPath(rawSaveTo, false);

        String requestId = input.optString("requestId", "").trim();
        if (requestId.isEmpty()) {
            requestId = "taku-os-" + UUID.randomUUID();
        } else if (!REQUEST_ID.matcher(requestId).matches()) {
            throw new Failure("INVALID_ARGUMENT", "Invalid requestId");
        }

        boolean free = isFreeEndpoint(service, method, path);
        String cost = estimatedCost(service, method, path);

        String accountSub = "";
        String accountLabel = "";
        if (!free) {
            TakuProxyRelay.TokenResult tok = tokens.getAccessToken(false);
            if (tok.accessToken == null) throw signedOut(tok);
            accountSub = jwtSubject(tok.accessToken);
            accountLabel = jwtEmail(tok.accessToken);
        }

        String pin = computePin(accountSub, service, method, path, query, jsonBody, fields, files, saveDir, saveTo);
        return new PreparedCall(
                service, method, path, query, jsonBody, fields, files, saveDir, saveTo,
                requestId, free, cost, pin, accountLabel);
    }

    private JSONObject executeCall(JSONObject input, boolean confirmed, String expectedPin) throws Exception {
        PreparedCall call = prepareCall(input);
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
                        "The confirmed service parameters or attached files changed; ask the user to confirm again");
            }
        }
        return dispatch(call);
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
                JSONObject row = new JSONObject()
                        .put("id", svc.optString("id"))
                        .put("title", svc.optString("title"))
                        .put("description", truncate(svc.optString("description"), 240))
                        .put("basePath", svc.optString("base_path"))
                        .put("docsPath", svc.optString("docs_path"));
                JSONArray eps = svc.optJSONArray("endpoints");
                JSONArray outEps = new JSONArray();
                if (eps != null) {
                    for (int j = 0; j < eps.length() && j < 12; j++) {
                        JSONObject ep = eps.optJSONObject(j);
                        if (ep == null) continue;
                        outEps.put(new JSONObject()
                                .put("id", ep.optString("id"))
                                .put("method", ep.optString("method"))
                                .put("path", ep.optString("path"))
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

    private static boolean serviceMatches(JSONObject svc, String needle) {
        if (svc.optString("id").toLowerCase(Locale.ROOT).contains(needle)) return true;
        if (svc.optString("title").toLowerCase(Locale.ROOT).contains(needle)) return true;
        if (svc.optString("description").toLowerCase(Locale.ROOT).contains(needle)) return true;
        JSONArray eps = svc.optJSONArray("endpoints");
        if (eps != null) {
            for (int i = 0; i < eps.length(); i++) {
                JSONObject ep = eps.optJSONObject(i);
                if (ep == null) continue;
                if (ep.optString("path").toLowerCase(Locale.ROOT).contains(needle)
                        || ep.optString("summary").toLowerCase(Locale.ROOT).contains(needle)) {
                    return true;
                }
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

    private JSONObject dispatch(PreparedCall call) throws Exception {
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
        TakuProxyRelay.TokenResult token = tokens.getAccessToken(false);

        for (int attempt = 0; ; attempt++) {
            if (token.accessToken == null) throw signedOut(token);
            HttpURLConnection conn = null;
            int status = 0;
            String contentType = "";
            boolean sent = false;
            try {
                conn = openConnection(target.toString(), CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS);
                conn.setRequestMethod(call.method);
                conn.setRequestProperty("Authorization", "Bearer " + token.accessToken);
                conn.setRequestProperty("Accept", "*/*");
                conn.setRequestProperty("X-Request-Id", call.requestId);
                conn.setRequestProperty("User-Agent", "taku-os-service/1");

                if (multipart) {
                    writeMultipartBody(conn, call.fields, call.files);
                    sent = true;
                } else if (call.jsonBody != null) {
                    byte[] bytes = call.jsonBody.getBytes(StandardCharsets.UTF_8);
                    conn.setDoOutput(true);
                    conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                    conn.setFixedLengthStreamingMode(bytes.length);
                    try (OutputStream out = conn.getOutputStream()) {
                        out.write(bytes);
                        out.flush();
                    }
                    sent = true;
                } else if ("POST".equals(call.method)) {
                    conn.setDoOutput(true);
                    conn.setFixedLengthStreamingMode(0);
                    sent = true;
                }

                status = conn.getResponseCode();
                contentType = conn.getContentType() == null ? "" : conn.getContentType();

                if (status == 401 && attempt == 0) {
                    drainQuietly(conn);
                    token = tokens.getAccessToken(true);
                    continue;
                }

                if (status >= 200 && status < 300) {
                    return handleSuccessResponse(call, conn, status, contentType);
                }

                BoundedBytes err = readBounded(
                        status >= 400 ? conn.getErrorStream() : conn.getInputStream(),
                        MAX_JSON_RESPONSE_BYTES);
                if (!call.free && sent && status >= 500 && status != 501) {
                    throw unknownOutcome(call.requestId, "Upstream returned HTTP " + status);
                }
                throw mapHttpError(status, new String(err.bytes, StandardCharsets.UTF_8), call);
            } catch (Failure failure) {
                throw failure;
            } catch (IOException io) {
                if (!call.free && sent) {
                    throw unknownOutcome(call.requestId, io.getMessage());
                }
                throw new Failure("OFFLINE", "Taku service gateway is unreachable: " + safeMessage(io));
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
    }

    private JSONObject handleSuccessResponse(
            PreparedCall call,
            HttpURLConnection conn,
            int status,
            String contentType) throws Exception {
        if (call.saveTo != null) {
            long written = streamToFile(conn.getInputStream(), call.saveTo, MAX_DOWNLOAD_FILE_BYTES);
            return new JSONObject()
                    .put("status", status)
                    .put("requestId", call.requestId)
                    .put("contentType", contentType)
                    .put("saved", new JSONObject()
                            .put("path", call.saveTo.getCanonicalPath())
                            .put("bytes", written));
        }

        BoundedBytes body = readBounded(conn.getInputStream(), MAX_JSON_RESPONSE_BYTES);
        String text = new String(body.bytes, StandardCharsets.UTF_8);
        Object parsed = parseJsonOrString(text);

        if (call.saveDir != null && parsed instanceof JSONObject) {
            JSONArray saved = downloadArtifactsFromJson((JSONObject) parsed, call.saveDir);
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
                .put("data", parsed)
                .put("truncated", body.truncated);
    }

    /**
     * Downloads files referenced by common response shapes (Hyper3D {@code list:[{name,url}]},
     * FAL {@code images:[{url}]}, or top-level {@code url}/{@code file_url}/{@code model_url})
     * directly into {@code saveDir} so signed CDN URLs never enter model context or logs.
     */
    private JSONArray downloadArtifactsFromJson(JSONObject payload, File saveDir) throws Exception {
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

        if (!saveDir.exists() && !saveDir.mkdirs()) {
            throw new Failure("STORAGE_ERROR", "Cannot create saveDir: " + saveDir.getPath());
        }
        File canonicalDir = resolveAllowedPath(saveDir.getPath(), false);

        java.util.Set<String> usedNames = new java.util.HashSet<>();
        for (int i = 0; i < specs.size(); i++) {
            DownloadSpec spec = specs.get(i);
            String safeName = uniqueFilename(sanitizeFilename(spec.name, spec.url, i), usedNames);
            File target = new File(canonicalDir, safeName);
            String canonicalTarget = target.getCanonicalPath();
            String dirPrefix = canonicalDir.getCanonicalPath() + File.separator;
            if (!canonicalTarget.startsWith(dirPrefix)) {
                throw new Failure("INVALID_ARGUMENT", "Unsafe download filename");
            }
            long bytes = downloadExternalUrl(spec.url, target);
            saved.put(new JSONObject()
                    .put("name", safeName)
                    .put("path", canonicalTarget)
                    .put("bytes", bytes));
        }
        return saved;
    }

    private long downloadExternalUrl(String initialUrl, File destination) throws Exception {
        String current = initialUrl;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            URI uri = validateExternalDownloadUri(current);
            HttpURLConnection conn = openConnection(uri.toString(), CONNECT_TIMEOUT_MS, DOWNLOAD_TIMEOUT_MS);
            try {
                conn.setRequestMethod("GET");
                conn.setRequestProperty("User-Agent", "taku-os-service/1");
                int status = conn.getResponseCode();
                if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                    String location = conn.getHeaderField("Location");
                    if (location == null || location.isEmpty() || hop == MAX_REDIRECTS) {
                        throw new Failure("DOWNLOAD_FAILED", "Artifact redirect failed");
                    }
                    current = uri.resolve(location).toString();
                    continue;
                }
                if (status < 200 || status >= 300) {
                    throw new Failure("DOWNLOAD_FAILED", "Artifact download returned HTTP " + status);
                }
                return streamToFile(conn.getInputStream(), destination, MAX_DOWNLOAD_FILE_BYTES);
            } finally {
                conn.disconnect();
            }
        }
        throw new Failure("DOWNLOAD_FAILED", "Too many redirects downloading artifact");
    }

    private URI validateExternalDownloadUri(String rawUrl) throws Exception {
        URI uri;
        try {
            uri = URI.create(rawUrl);
        } catch (Exception bad) {
            throw new Failure("DOWNLOAD_BLOCKED", "Malformed artifact URL");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        if (host.isEmpty()) throw new Failure("DOWNLOAD_BLOCKED", "Missing artifact host");
        if (!"https".equals(scheme)) {
            if (!(allowLoopbackDownloads && "http".equals(scheme)
                    && ("127.0.0.1".equals(host) || "localhost".equals(host)))) {
                throw new Failure("DOWNLOAD_BLOCKED", "Artifact URL must use https");
            }
        }
        if (!allowLoopbackDownloads) {
            InetAddress[] addresses = InetAddress.getAllByName(host);
            if (addresses.length == 0) throw new Failure("DOWNLOAD_BLOCKED", "Unresolvable artifact host");
            for (InetAddress addr : addresses) {
                if (isPrivateOrLocalAddress(addr)) {
                    throw new Failure("DOWNLOAD_BLOCKED", "Refusing non-public artifact host");
                }
            }
        }
        return uri;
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
            // 100.64.0.0/10 carrier-grade NAT (Tailscale / private mesh)
            if (b0 == 100 && (b1 & 0xc0) == 64) return true;
            if (b0 == 0) return true;
        } else if (raw.length == 16) {
            // fc00::/7 Unique Local IPv6
            if ((raw[0] & 0xfe) == 0xfc) return true;
        }
        return false;
    }

    private static void writeMultipartBody(
            HttpURLConnection conn,
            Map<String, String> fields,
            List<UploadFile> files) throws IOException {
        String boundary = "----TakuOSService" + UUID.randomUUID().toString().replace("-", "");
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
                try (InputStream in = new BufferedInputStream(new FileInputStream(f.canonicalFile))) {
                    while (remaining > 0) {
                        int n = in.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                        if (n < 0) {
                            throw new IOException("Upload file shrank during read: " + f.filename);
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
        HttpURLConnection conn = openConnection(workerBase + path, CONNECT_TIMEOUT_MS, DOCS_TIMEOUT_MS);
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

    private HttpURLConnection openConnection(String rawUrl, int connectMs, int readMs) throws IOException {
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

    private List<UploadFile> parseUploadFiles(Object raw) throws Exception {
        List<UploadFile> out = new ArrayList<>();
        if (raw == null || JSONObject.NULL.equals(raw)) return out;
        if (!(raw instanceof JSONArray)) {
            throw new Failure("INVALID_ARGUMENT", "files must be an array");
        }
        JSONArray arr = (JSONArray) raw;
        if (arr.length() > MAX_UPLOAD_FILES) {
            throw new Failure("INVALID_ARGUMENT", "At most " + MAX_UPLOAD_FILES + " files per request");
        }
        long total = 0;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject item = arr.optJSONObject(i);
            if (item == null) throw new Failure("INVALID_ARGUMENT", "Each file entry must be an object");
            String field = item.optString("field", "images").trim();
            if (!FIELD_NAME.matcher(field).matches()) {
                throw new Failure("INVALID_ARGUMENT", "Invalid upload field name");
            }
            String rawPath = item.optString("path", "").trim();
            File canonical = resolveAllowedPath(rawPath, true);
            if (!canonical.isFile() || !canonical.canRead()) {
                throw new Failure("FILE_NOT_FOUND", "Readable file not found: " + rawPath);
            }
            long len = canonical.length();
            if (len <= 0) throw new Failure("INVALID_ARGUMENT", "Upload file is empty: " + canonical.getName());
            total += len;
            if (total > MAX_UPLOAD_BYTES) {
                throw new Failure("PAYLOAD_TOO_LARGE", "Total uploaded files exceed 24 MiB");
            }
            String filename = item.optString("filename", "").trim();
            if (filename.isEmpty()) filename = canonical.getName();
            filename = sanitizeFilename(filename, "", i);
            String contentType = item.optString("contentType", "").trim();
            if (contentType.isEmpty()) contentType = guessContentType(filename);
            if (contentType.indexOf('\r') >= 0 || contentType.indexOf('\n') >= 0) {
                throw new Failure("INVALID_ARGUMENT", "Invalid contentType");
            }
            out.add(new UploadFile(field, canonical, filename, contentType, len, sha256File(canonical)));
        }
        return out;
    }

    private File resolveAllowedPath(String rawPath, boolean mustExist) throws Exception {
        if (rawPath == null || rawPath.isBlank() || rawPath.indexOf('\0') >= 0) {
            throw new Failure("INVALID_ARGUMENT", "Path is required");
        }
        File file = new File(rawPath);
        if (!file.isAbsolute()) {
            throw new Failure("INVALID_ARGUMENT", "Path must be absolute: " + rawPath);
        }
        File canonical = file.getCanonicalFile();
        if (mustExist && !canonical.exists()) {
            throw new Failure("FILE_NOT_FOUND", "File does not exist: " + rawPath);
        }
        String canonicalPath = canonical.getPath();
        for (File root : allowedRoots) {
            String rootPath = root.getCanonicalPath();
            if (canonicalPath.equals(rootPath) || canonicalPath.startsWith(rootPath + File.separator)) {
                return canonical;
            }
        }
        throw new Failure("PATH_NOT_ALLOWED", "Path must be inside an allowed workspace or storage directory");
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

    private static String requireServicePath(String raw) throws Failure {
        String path = raw == null ? "" : raw.trim();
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
            File saveDir,
            File saveTo) throws Exception {
        StringBuilder sb = new StringBuilder();
        sb.append("taku-service-v1\0")
                .append(accountSub).append('\0')
                .append(service).append('\0')
                .append(method).append('\0')
                .append(path).append('\0');
        appendCanonicalMap(sb, query);
        sb.append('\0').append(jsonBody == null ? "" : jsonBody).append('\0');
        appendCanonicalMap(sb, fields);
        sb.append('\0');
        for (UploadFile f : files) {
            sb.append(f.field).append('=').append(f.filename).append(':').append(f.sha256).append(';');
        }
        sb.append('\0').append(saveDir == null ? "" : saveDir.getCanonicalPath());
        sb.append('\0').append(saveTo == null ? "" : saveTo.getCanonicalPath());
        return sha256String(sb.toString());
    }

    private static void appendCanonicalMap(StringBuilder sb, Map<String, String> map) {
        for (String k : new TreeSet<>(map.keySet())) {
            sb.append(k).append('=').append(map.get(k)).append('\n');
        }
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

    private static Failure mapHttpError(int status, String rawBody, PreparedCall call) {
        String msg = extractErrorMessage(rawBody);
        if (status == 401) return new Failure("SIGN_IN_REQUIRED", "Sign in to your Taku account in Taku AI settings first");
        if (status == 402) return new Failure("INSUFFICIENT_CREDITS", msg.isEmpty() ? "Insufficient Taku credits" : msg);
        if (status == 404) return new Failure("ENDPOINT_NOT_FOUND", "Unknown service endpoint /service/" + call.service + call.path);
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

    private static long streamToFile(InputStream input, File destination, long maxBytes) throws Exception {
        if (input == null) throw new Failure("DOWNLOAD_FAILED", "Empty response stream");
        File parent = destination.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new Failure("STORAGE_ERROR", "Cannot create destination directory");
        }
        File temp = new File(parent, "." + destination.getName() + ".part-" + UUID.randomUUID());
        long total = 0;
        byte[] buf = new byte[8192];
        boolean ok = false;
        try (InputStream in = new BufferedInputStream(input);
                OutputStream out = new FileOutputStream(temp)) {
            int n;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > maxBytes) {
                    throw new Failure("FILE_TOO_LARGE", "Downloaded file exceeds 128 MiB limit");
                }
                out.write(buf, 0, n);
            }
            out.flush();
            ok = true;
        } finally {
            if (!ok) temp.delete();
        }
        if (total == 0) {
            temp.delete();
            throw new Failure("DOWNLOAD_FAILED", "Downloaded artifact was empty");
        }
        if (destination.exists() && !destination.delete()) {
            temp.delete();
            throw new Failure("STORAGE_ERROR", "Cannot replace existing file: " + destination.getName());
        }
        if (!temp.renameTo(destination)) {
            temp.delete();
            throw new Failure("STORAGE_ERROR", "Cannot finalize file: " + destination.getName());
        }
        return total;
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

    private static void drainQuietly(HttpURLConnection conn) {
        try {
            InputStream s = conn.getErrorStream() != null ? conn.getErrorStream() : conn.getInputStream();
            if (s != null) {
                byte[] buf = new byte[1024];
                while (s.read(buf) != -1) {
                    // drain
                }
                s.close();
            }
        } catch (Exception ignored) {
        }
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

    private static String uniqueFilename(String candidate, java.util.Set<String> usedNames) {
        if (usedNames.add(candidate)) return candidate;
        int dot = candidate.lastIndexOf('.');
        String stem = dot > 0 ? candidate.substring(0, dot) : candidate;
        String ext = dot > 0 ? candidate.substring(dot) : "";
        for (int n = 1; ; n++) {
            String next = stem + "_" + n + ext;
            if (usedNames.add(next)) return next;
        }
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

    private static String jwtSubject(String token) {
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
        return "";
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

    private static String sha256File(File file) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] buf = new byte[8192];
        try (InputStream in = new BufferedInputStream(new FileInputStream(file))) {
            int n;
            while ((n = in.read(buf)) != -1) md.update(buf, 0, n);
        }
        return toHex(md.digest());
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
        } catch (java.io.UnsupportedEncodingException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static String truncate(String text, int max) {
        if (text == null) return "";
        return text.length() <= max ? text : text.substring(0, max - 1) + "…";
    }

    private static String safeMessage(IOException io) {
        String m = io.getMessage();
        return m == null || m.isBlank() ? io.getClass().getSimpleName() : truncate(m, 160);
    }

    private static String safeDetail(String detail) {
        return detail == null || detail.isBlank() ? "network error" : truncate(detail, 120);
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
}
