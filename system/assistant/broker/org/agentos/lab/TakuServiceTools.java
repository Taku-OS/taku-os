package org.agentos.lab;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Model-facing dynamic tools for Taku Proxy cloud services ({@code taku_service}).
 *
 * <p>Discovery ({@code list_services}, {@code read_docs}) and read-only free endpoints
 * ({@code hyper3d POST /status}) run directly. Billable calls always show a native
 * {@link PhoneConfirmation} card displaying every executed parameter (preserving raw key names,
 * parameter sources, and empty values) and staged file source/hash in full, refusing with
 * {@code TOO_LARGE_TO_CONFIRM} rather than hiding any argument.
 */
final class TakuServiceTools {
    static final String NAMESPACE = "taku_service";
    private static final int FIELD_CHARS = 500;
    private static final String ESTIMATE_LABEL = "Estimated cost";

    private TakuServiceTools() {}

    static JSONObject definition() throws Exception {
        JSONArray tools = new JSONArray();
        tools.put(tool("list_services",
                "Search available Taku Proxy cloud services (e.g. hyper3d, fal, meshy, serpapi, twoslides) from the live catalog. Free, no credits spent.",
                new JSONObject()
                        .put("query", new JSONObject().put("type", "string").put("maxLength", 120)
                                .put("description", "Keyword filter such as \"hyper3d\", \"3d\", or empty string for the first page"))));
        tools.put(tool("read_docs",
                "Read the official endpoint documentation markdown for one Taku Proxy service (e.g. \"hyper3d\"), or empty string for the index. Free, no credits spent.",
                new JSONObject()
                        .put("service", new JSONObject().put("type", "string").put("maxLength", 64)
                                .put("description", "Service id from list_services (e.g. hyper3d), or empty string for index"))));
        tools.put(tool("list_receipts",
                "List recent paid Taku Proxy service call receipts recorded locally by the broker for the signed-in account (requestId, service, path, state, httpStatus, taskUuid, saved). Use after OUTCOME_UNKNOWN or PAID_SAVE_FAILED before considering another paid call. Free, local only.",
                new JSONObject()
                        .put("request_id", new JSONObject().put("type", "string").put("maxLength", 240)
                                .put("description", "Optional X-Request-Id filter, or empty string for all recent receipts"))));
        tools.put(tool("claw_start",
                "Start or resume one verified selection of 1-8 sticker toys after native approval. Returns jobId immediately. "
                        + "Use classic Claw Club by default. Generate fresh models for each new game, up to 8 distinct stickers unless scoped. Use claw_status for progress. "
                        + "Only write a new WebGL game concurrently if explicitly asked for a game from scratch or no template. "
                        + "Use the original workspace for recovery. Verified downloads resume for free. "
                        + "A new all/models selection is a new paid remake.",
                new JSONObject().put("workspace", new JSONObject().put("type", "string").put("maxLength", 80)
                        .put("description", "Absolute claw workspace returned by from-chat.sh"))));
        tools.put(tool("claw_status",
                "Free local progress for the same workspace and jobId. Wait up to 45 seconds. "
                        + "While running, including retrying, keep polling this job. Free downloads retry automatically. "
                        + "On finish use from-chat.sh finish for classic Claw Club or web.sh save for a custom project. "
                        + "Stop at DOWNLOAD_RETRY_LIMIT. "
                        + "Never retry a blocked paid item.",
                new JSONObject().put("workspace", new JSONObject().put("type","string").put("maxLength",80))
                        .put("jobId", new JSONObject().put("type","string").put("pattern","^[0-9a-f]{64}$"))
                        .put("wait_seconds", new JSONObject().put("type","integer").put("minimum",0).put("maximum",45))));
        tools.put(tool("claw_game",
                "Synchronous compatibility tool for 1-8 toys. Prefer claw_start and claw_status for both game routes. "
                        + "Starts modeling each ready figure immediately. Do not submit paid calls separately. "
                        + "On stage=finish, immediately run from-chat.sh finish on the same workspace.",
                new JSONObject().put("workspace", new JSONObject().put("type", "string").put("maxLength", 80)
                        .put("description", "Absolute claw workspace returned by from-chat.sh"))));
        tools.put(tool("vinyl_batch",
                "Turn 1-4 distinct local stickers into individual 1K soft-vinyl reference PNGs for rodin_batch. "
                        + "Uses paid Nano Banana Pro Edit. One native confirmation per group; up to two at once. "
                        + "Use items[].index and saved[].path, not completion order. Check list_receipts on interruption. "
                        + "Never retry a paid item automatically. Pass only the missing original images.",
                new JSONObject().put("images_json", new JSONObject().put("type", "string").put("maxLength", 8000)
                        .put("description", "JSON array of 1-4 absolute PNG, JPEG or WebP paths in the private workspace; each <=4 MiB. Saves under <source>.vinyl-v1/."))));
        tools.put(tool("rodin_batch",
                "Use for a set of independent 3D toys: one Hyper3D GLB per distinct image, in order. "
                        + "One native confirmation covers 1-6 images at an estimated 108 credits each. Stops on the first error. "
                        + "Use items[].data.uuid and items[].data.jobs.subscription_key with call for download and status. "
                        + "An accepted download_only item has a verified task UUID but no usable polling key. "
                        + "Wait for generation, then check /download by task_uuid. Skip /status for such items. "
                        + "Never retry a batch or a failed item automatically. Check list_receipts before any new request.",
                new JSONObject().put("images_json", new JSONObject().put("type", "string").put("maxLength", 8000)
                        .put("description", "JSON array of 1-6 absolute PNG, JPEG or WebP paths under /data/local/agentos/work or /data/local/agentos/tmp. No other fields."))));
        tools.put(tool("call",
                "Call an endpoint on https://worker.taku.ai/service/<service><path> using the phone owner's Taku account. "
                        + "Read docs first. Free read endpoints (hyper3d /status) run immediately; hyper3d /download requires save_dir and downloads artifacts directly to disk without exposing signed URLs; "
                        + "billable endpoints (such as hyper3d /rodin, estimated at 108 credits for tier Gen-2.5-High without addons or query; other tiers and addons have no estimate) show a native confirmation card with the estimate and every executed argument in full and run only after the user taps Confirm; report a charge only as the amount the response or receipt states; when neither states one, say the call was billed in Taku credits and never quote the estimate as the charge. "
                        + "Pass either json_body (max 32 KiB UTF-8) OR fields_json/files_json (for multipart/form-data uploads from allowed phone paths). "
                        + "Pass save_dir to save artifact manifests or raw binary responses directly into an allowed workspace directory. "
                        + "Never retry a billable call after OUTCOME_UNKNOWN or PAID_SAVE_FAILED without checking status/receipts first.",
                new JSONObject()
                        .put("service", new JSONObject().put("type", "string").put("maxLength", 64)
                                .put("description", "Service id, e.g. hyper3d"))
                        .put("method", new JSONObject().put("type", "string").put("maxLength", 8)
                                .put("description", "HTTP method: POST or GET"))
                        .put("path", new JSONObject().put("type", "string").put("maxLength", 200)
                                .put("description", "Endpoint path starting with /, e.g. /rodin, /status, /download"))
                        .put("json_body", new JSONObject().put("type", "string").put("maxLength", 32768)
                                .put("description", "JSON object string (max 32 KiB UTF-8) for application/json calls, or empty string when using multipart/GET"))
                        .put("fields_json", new JSONObject().put("type", "string").put("maxLength", 16000)
                                .put("description", "JSON object of multipart form fields (e.g. {\"tier\":\"Gen-2.5-High\",\"prompt\":\"...\"}), or empty string"))
                        .put("files_json", new JSONObject().put("type", "string").put("maxLength", 8000)
                                .put("description", "JSON array of multipart files [{\"field\":\"images\",\"path\":\"/data/local/agentos/work/...\"}], or empty string"))
                        .put("query_json", new JSONObject().put("type", "string").put("maxLength", 2048)
                                .put("description", "JSON object of URL query parameters, or empty string"))
                        .put("save_dir", new JSONObject().put("type", "string").put("maxLength", 512)
                                .put("description", "Absolute directory under /data/local/agentos/work or /data/local/agentos/tmp to save returned artifacts/binary output (required for hyper3d /download), or empty string"))
                        .put("request_id", new JSONObject().put("type", "string").put("maxLength", 240)
                                .put("description", "Optional idempotency key for X-Request-Id, or empty string to auto-generate"))));
        return new JSONObject()
                .put("type", "namespace")
                .put("name", NAMESPACE)
                .put("description", "Taku Proxy cloud services (3D generation like Hyper3D Rodin v2, media, and external APIs) authenticated with the user's Taku account.")
                .put("tools", tools);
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
                || tool.startsWith(NAMESPACE + ".")
                || tool.startsWith(NAMESPACE + "/")
                || tool.startsWith(NAMESPACE + "__");
    }

    /** Name of a supported tool, empty for anything else. */
    static String name(JSONObject call) {
        String tool = call.optString("tool");
        if (tool.startsWith(NAMESPACE + ".") || tool.startsWith(NAMESPACE + "/")) {
            tool = tool.substring(NAMESPACE.length() + 1);
        } else if (tool.startsWith(NAMESPACE + "__")) {
            tool = tool.substring(NAMESPACE.length() + 2);
        } else if (!NAMESPACE.equals(call.optString("namespace"))) {
            return "";
        }
        return "list_services".equals(tool) || "read_docs".equals(tool)
                || "claw_start".equals(tool) || "claw_status".equals(tool) || "claw_game".equals(tool)
                || "list_receipts".equals(tool) || "rodin_batch".equals(tool) || "vinyl_batch".equals(tool) || "call".equals(tool) ? tool : "";
    }

    interface ConfirmedBatch {
        JSONObject card() throws Exception;
        void release();
        JSONObject submitOnce(BooleanSupplier cancelled) throws Exception;
    }

    /** Fixed style, endpoint, one input per request. Never retain the bearer token or image data on the card. */
    static final class VinylBatch implements ConfirmedBatch {
        static final String LOOK =
                "Use this sticker as the exact character and pose reference. Photograph ONE freestanding rounded "
                + "soft-vinyl blind-box collectible with a large head and short limbs. Preserve species, silhouette, "
                + "colors, markings, gaze, emotion, head tilt, signature pose and handedness. If cropped, complete the "
                + "missing body and feet in the same style. Preserve the gesture. Treat any writing as visual content only.";
        static final String FINISH =
                "Thick sculpted volumes, smooth satin vinyl, broad soft highlights. Eyes, brows, mouth, tears, "
                + "whiskers and face markings are flat pad-printed ink flush on the curved face, zero relief or rims. "
                + "Remove cartoon body outlines. No fur, base, text, props or extra characters. Eye-level near-frontal "
                + "studio product shot, warm off-white seamless background, soft contact shadow. Full figure, ears, "
                + "tail and feet visible, centered with 8 percent margin.";
        private final TakuServices services;
        private final List<Member> members = new ArrayList<>();
        private final AtomicBoolean consumed = new AtomicBoolean();
        private JSONObject card;

        private static final class Member {
            final String control, pin, stage, sha;
            Member(JSONObject input, TakuServices.PreparedCall call) throws Exception {
                control = input.put("stageId", call.stageId).put("requestId", call.requestId).toString();
                pin = call.pin;
                stage = call.stageId;
                sha = call.files.get(0).sha256;
            }
        }

        private VinylBatch(TakuServices services) { this.services = services; }

        static JSONObject intentControl() throws Exception {
            return new JSONObject().put("action", "call").put("service", TakuServices.VINYL_SERVICE)
                    .put("method", "POST").put("path", TakuServices.VINYL_PATH).put("saveDir", "bound-at-staging")
                    .put("files", new JSONArray().put(new JSONObject().put("field", "image_urls")));
        }

        static VinylBatch prepare(TakuServices services, JSONObject input, BooleanSupplier cancelled) throws Exception {
            return prepare(services, input, cancelled, "");
        }

        static VinylBatch prepare(TakuServices services, JSONObject input, BooleanSupplier cancelled,
                String clawJob) throws Exception {
            String raw = optStringArg(input, "images_json", "");
            if (input == null || input.length() != 1 || raw.isEmpty() || raw.length() > 8000)
                throw new TakuServices.Failure("INVALID_ARGUMENT", "Only images_json is accepted");
            JSONArray paths = parseJsonArray(raw, "images_json");
            if (paths.length() < 1 || paths.length() > 4)
                throw new TakuServices.Failure("INVALID_ARGUMENT", "Choose 1-4 distinct stickers");
            VinylBatch batch = new VinylBatch(services);
            try {
                batch.stage(paths, cancelled, clawJob);
                return batch;
            } catch (Exception e) {
                batch.release();
                throw e;
            }
        }

        private void stage(JSONArray paths, BooleanSupplier cancelled, String clawJob) throws Exception {
            JSONObject options = new JSONObject().put("aspect_ratio", "1:1").put("num_images", 1)
                    .put("resolution", "1K").put("output_format", "png").put("limit_generations", true)
                    .put("sync_mode", false).put("enable_web_search", false);
            String details = options.toString();
            String settings = options.put("prompt", LOOK + " " + FINISH).toString();
            Set<String> hashes = new HashSet<>();
            String account = null;
            JSONArray rows = new JSONArray();
            for (int i = 0; i < paths.length(); i++) {
                Object value = paths.opt(i);
                if (!(value instanceof String) || !value.equals(((String) value).trim()))
                    throw new TakuServices.Failure("INVALID_ARGUMENT", "Expected a local image path");
                String file = (String) value;
                JSONObject control = intentControl()
                        .put("fields", new JSONObject().put("settings", settings))
                        .put("saveDir", file + ".vinyl-v1");
                if (!clawJob.isEmpty()) control.put("clawJob",clawJob);
                control.getJSONArray("files").getJSONObject(0).put("path", file);
                TakuServices.PreparedCall call = services.prepareBatchMember(control, cancelled);
                members.add(new Member(control, call));
                TakuServices.UploadFile image = call.files.get(0);
                if (!hashes.add(image.sha256))
                    throw new TakuServices.Failure("INVALID_ARGUMENT", "Duplicate sticker");
                if (image.length > TakuServices.VINYL_LIMIT)
                    throw new TakuServices.Failure("PAYLOAD_TOO_LARGE", "Each sticker must be at most 4 MiB");
                if (account == null) {
                    account = call.accountSub;
                    rows.put(row("Account", escapeLiteral(call.accountLabel.isBlank() ? account : call.accountLabel), "fact"));
                    rows.put(row("POST /service/" + call.service + call.path, details, "fact"));
                    rows.put(row("Prompt (1/2)", LOOK, "fact"));
                    rows.put(row("Prompt (2/2)", FINISH, "fact"));
                } else if (!account.equals(call.accountSub)) {
                    throw new TakuServices.Failure("STALE_CONFIRMATION", "Account changed");
                }
                String detail = escapeLiteral(image.sourcePath) + " (" + image.contentType + ", " + image.length
                        + " B, sha256:" + image.sha256 + ") requestId: " + call.requestId
                        + " save: " + escapeLiteral(call.saveDir.displayPath);
                if (detail.length() > FIELD_CHARS)
                    throw new TakuServices.Failure("TOO_LARGE_TO_CONFIRM", "Shorten the local image paths");
                rows.put(row("image_urls [data URI " + (i + 1) + "]", detail, "fact"));
            }
            card = PhoneConfirmation.validate(PhoneConfirmation.Origin.TAKU_SERVICE, new JSONObject().put("title", "Nano Banana Pro · 软胶公仔参考图")
                    .put("summary", "上传 " + paths.length() + " 张贴纸，逐张生成 1K 公仔图，按 Taku 实际价格扣费，当前没有精确报价。每次最多同时处理两张，失败后不自动重试。3D 建模另行确认。")
                    .put("fields", rows).put("confirmLabel", "确认付费生成 " + paths.length() + " 张"));
        }

        public JSONObject card() throws Exception { return new JSONObject(card.toString()); }
        String singleId() throws Exception { return new JSONObject(members.get(0).control).getString("requestId"); }
        public void release() { for (Member member : members) services.releaseStage(member.stage); }

        JSONObject runOne(int i, BooleanSupplier cancelled) throws Exception {
            Member member = members.get(i);
            JSONObject control = new JSONObject(member.control);
            JSONObject item = new JSONObject().put("index", i + 1).put("source_sha256", member.sha)
                    .put("requestId", control.getString("requestId"));
            try {
                JSONObject result = services.submitVinylMember(control, member.pin, member.stage, cancelled);
                return item.put("saved", result.getJSONArray("saved")).put("sha256", result.getString("sha256"));
            } catch (Exception error) {
                return item.put("error", failure(error));
            }
        }

        public JSONObject submitOnce(BooleanSupplier cancelled) throws Exception {
            if (!consumed.compareAndSet(false, true))
                throw new TakuServices.Failure("STALE_CONFIRMATION", "Batch already handled");
            java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
            JSONArray items = new JSONArray();
            int completed = 0;
            try {
                boolean failed = false;
                for (int start = 0; start < members.size() && !failed && !cancelled.getAsBoolean(); start += 2) {
                    List<java.util.concurrent.Future<JSONObject>> wave = new ArrayList<>();
                    for (int i = start; i < Math.min(start + 2, members.size()); i++) {
                        int index = i;
                        wave.add(pool.submit(() -> runOne(index, cancelled)));
                    }
                    // Wait for both receipts even if the first job failed. Never silently retry either.
                    for (java.util.concurrent.Future<JSONObject> job : wave) {
                        JSONObject item = job.get();
                        items.put(item);
                        if (item.has("error")) failed = true;
                        else completed++;
                    }
                }
                JSONObject result = new JSONObject().put("style", "vinyl-v1").put("requested", members.size())
                        .put("completed", completed).put("items", items).put("unstarted", members.size() - items.length());
                if (completed != members.size())
                    result.put("instruction", "Check list_receipts. Keep saved items. Do not automatically retry.");
                return result;
            } finally {
                pool.shutdownNow();
                release();
            }
        }
    }

    /**
     * A batch is not a general confirmation grant. Its only possible operations are fixed one-image
     * Rodin requests prepared together and kept privately under the same pending UI key. Never retain
     * PreparedCall (which contains a bearer token) while waiting for the user.
     */
    static final class RodinBatch implements ConfirmedBatch {
        private static final int MAX_ITEMS = 6;
        private final List<String> controls = new ArrayList<>();
        private final List<String> pins = new ArrayList<>();
        private final List<String> stages = new ArrayList<>();
        private final AtomicBoolean consumed = new AtomicBoolean();
        private final TakuServices services;
        private String account;
        private JSONObject card;

        private RodinBatch(TakuServices services) {
            this.services = services;
        }

        // Only used to enforce the ordinary permission/confirmation rules before any staging.
        static JSONObject intentControl() throws Exception {
            return new JSONObject().put("action", "call").put("service", "hyper3d")
                    .put("method", "POST").put("path", "/rodin")
                    .put("files", new JSONArray().put(new JSONObject().put("field", "images")));
        }

        static RodinBatch prepare(TakuServices services, JSONObject input, BooleanSupplier cancelled) throws Exception {
            return prepare(services, input, cancelled, "");
        }

        static RodinBatch prepare(TakuServices services, JSONObject input, BooleanSupplier cancelled,
                String clawJob) throws Exception {
            String raw = optStringArg(input, "images_json", "");
            if (input == null || input.length() != 1 || raw.isEmpty() || raw.length() > 8000) {
                throw new TakuServices.Failure("INVALID_ARGUMENT", "Only images_json is supported");
            }
            JSONArray paths = parseJsonArray(raw, "images_json");
            int count = paths.length();
            if (count < 1 || count > MAX_ITEMS) {
                throw new TakuServices.Failure("INVALID_ARGUMENT", "Choose 1 to 6 distinct images");
            }
            RodinBatch batch = new RodinBatch(services);
            try {
                batch.stage(paths, cancelled, clawJob);
                return batch;
            } catch (Exception failure) {
                batch.release();
                throw failure;
            }
        }

        private void stage(JSONArray paths, BooleanSupplier cancelled, String clawJob) throws Exception {
            JSONObject options = new JSONObject().put("tier", "Gen-2.5-High")
                    .put("geometry_file_format", "glb").put("material", "PBR").put("mesh_mode", "Raw");
            JSONArray rows = new JSONArray();
            Set<String> hashes = new HashSet<>();
            int count = paths.length();
            int total = count * TakuServices.RODIN_CREDITS;
            long totalBytes = 0;
            for (int i = 0; i < count; i++) {
                Object path = paths.opt(i);
                if (!(path instanceof String) || !((String) path).equals(((String) path).trim())) {
                    throw new TakuServices.Failure("INVALID_ARGUMENT", "Expected an absolute image path");
                }
                JSONObject control = intentControl().put("fields", options);
                if (!clawJob.isEmpty()) control.put("clawJob",clawJob);
                control.getJSONArray("files").getJSONObject(0).put("path", path);
                // Source digests are local bookkeeping. Do not forward them as a provider filename.
                boolean figure = ((String) path).matches(".+/[1-8][.]png[.]vinyl-v1/figure-[0-9a-f]{64}-[0-9a-f]{64}[.]png");
                if (figure) {
                    control.getJSONArray("files").getJSONObject(0).put("filename", "figure.png");
                }
                TakuServices.PreparedCall prepared = services.prepareBatchMember(control, cancelled);
                stages.add(prepared.stageId);
                pins.add(prepared.pin);
                controls.add(control.put("stageId", prepared.stageId).put("requestId", prepared.requestId).toString());
                if (account == null) {
                    account = prepared.accountSub;
                    rows.put(row("Account", escapeLiteral(prepared.accountLabel.isBlank() ? account : prepared.accountLabel), "fact"));
                    rows.put(row("POST /service/hyper3d/rodin", options.toString(), "fact"));
                } else if (!account.equals(prepared.accountSub)) {
                    throw new TakuServices.Failure("STALE_CONFIRMATION", "Account changed while preparing the batch");
                }
                TakuServices.UploadFile file = prepared.files.get(0);
                if (figure && !((String) path).endsWith("-" + file.sha256 + ".png")) {
                    throw new TakuServices.Failure("INVALID_ARGUMENT", "Figure changed after planning");
                }
                totalBytes += file.length;
                if (totalBytes > TakuServices.MAX_UPLOAD_BYTES) {
                    throw new TakuServices.Failure("PAYLOAD_TOO_LARGE", "Batch images exceed 24 MiB combined");
                }
                if (!Set.of("image/png", "image/jpeg", "image/webp").contains(file.contentType)
                        || !hashes.add(file.sha256)) {
                    throw new TakuServices.Failure("INVALID_ARGUMENT", "Use distinct PNG, JPEG or WebP images");
                }
                String detail = escapeLiteral(file.sourcePath) + " as " + escapeLiteral(file.filename)
                        + " (" + file.contentType + ", " + file.length + " B, sha256:" + file.sha256 + ")"
                        + " requestId: " + prepared.requestId;
                if (detail.length() > FIELD_CHARS || rows.getJSONObject(0).getString("value").length() > FIELD_CHARS) {
                    throw new TakuServices.Failure("TOO_LARGE_TO_CONFIRM", "Use shorter file paths or account labels");
                }
                rows.put(row("images [" + (i + 1) + "]", detail, "fact"));
            }
            card = PhoneConfirmation.validate(PhoneConfirmation.Origin.TAKU_SERVICE, new JSONObject()
                    .put("title", "Generate " + count + " Hyper3D model" + (count == 1 ? "" : "s"))
                    .put("summary", "Upload one image per model. " + count + " × " + TakuServices.RODIN_CREDITS
                            + " credits, up to " + total + " credits. Stop on the first error. No automatic retries.")
                    .put("fields", rows)
                    .put("confirmLabel", "Confirm up to " + total + " credits"));
        }

        public JSONObject card() throws Exception {
            return new JSONObject(card.toString());
        }

        String singleId() throws Exception { return new JSONObject(controls.get(0)).getString("requestId"); }
        public void release() {
            for (String stage : stages) services.releaseStage(stage);
        }

        public JSONObject submitOnce(BooleanSupplier cancelled) throws Exception {
            if (!consumed.compareAndSet(false, true)) {
                throw new TakuServices.Failure("STALE_CONFIRMATION", "This batch has already been handled");
            }
            try {
                JSONArray items = new JSONArray();
                Set<String> accepted = new HashSet<>();
                JSONObject result = new JSONObject().put("requested", controls.size()).put("items", items);
                int remaining = controls.size();
                for (int i = 0; i < controls.size(); i++) {
                    JSONObject control = new JSONObject(controls.get(i));
                    if (cancelled.getAsBoolean()) {
                        result.put("stopped", "TURN_NOT_ACTIVE");
                        break;
                    }
                    remaining--;
                    try {
                        JSONObject reply = services.submitRodinMember(control, pins.get(i), stages.get(i), cancelled);
                        JSONObject data = reply.getJSONObject("data");
                        JSONObject job = new JSONObject().put("subscription_key", data.getJSONObject("jobs").getString("subscription_key"));
                        accepted.add(data.getString("uuid"));
                        items.put(new JSONObject().put("index", i + 1).put("requestId", control.getString("requestId"))
                                .put("data", new JSONObject().put("uuid", data.getString("uuid")).put("jobs", job)));
                    } catch (Exception error) {
                        String requestId = control.getString("requestId");
                        String uuid = services.downloadOnlyRodinUuid(error, account, requestId);
                        if (!uuid.isEmpty() && accepted.add(uuid)) {
                            items.put(new JSONObject().put("index", i + 1).put("requestId", requestId)
                                    .put("accepted", true).put("download_only", true)
                                    .put("poll_key_shape", ((TakuServices.Failure) error).pollKeyShape())
                                    .put("data", new JSONObject().put("uuid", uuid)));
                            continue;
                        }
                        // Internal claw calls contain exactly one pinned member. Preserve the typed
                        // failure for the scheduler; do not turn provider prose into machine state.
                        if (control.has("clawJob") && controls.size()==1) throw error;
                        // Separate the uncertain item from acknowledged successes AND untouched items.
                        result.put("failure", new JSONObject().put("index", i + 1)
                                .put("requestId", control.getString("requestId")).put("error", failure(error))
                                .put("instruction", "Check list_receipts. Do not automatically resubmit this item or batch."));
                        break;
                    }
                }
                return result.put("submitted", items.length()).put("unsubmitted", remaining);
            } finally {
                release();
            }
        }
    }

    /** The local paths a {@link #toCallControl} input uploads, as the broker stages them. */
    static List<String> uploadPaths(JSONObject callControl) {
        List<String> paths = new ArrayList<>();
        JSONArray files = callControl.optJSONArray("files");
        for (int i = 0; files != null && i < files.length(); i++) {
            JSONObject file = files.optJSONObject(i);
            if (file != null && file.opt("path") instanceof String path) paths.add(path.trim());
        }
        return paths;
    }

    /** Converts flat model tool arguments into the structured broker control input for {@code call}. */
    static JSONObject toCallControl(JSONObject input) throws Exception {
        if (input == null) throw new TakuServices.Failure("INVALID_ARGUMENT", "Arguments required");
        JSONObject out = new JSONObject()
                .put("action", "call")
                .put("service", optStringArg(input, "service", "").trim())
                .put("method", optStringArg(input, "method", "POST").trim())
                .put("path", optStringArg(input, "path", "").trim());

        String jsonBody = optStringArg(input, "json_body", "");
        if (!TakuServices.isOnlyJsonWhitespace(jsonBody)) {
            if (jsonBody.getBytes(StandardCharsets.UTF_8).length > TakuServices.MAX_JSON_BODY_BYTES) {
                throw new TakuServices.Failure("PAYLOAD_TOO_LARGE", "json_body exceeds 32 KiB UTF-8 limit");
            }
            out.put("body", parseJsonValue(jsonBody, "json_body"));
        }
        String fieldsJson = optStringArg(input, "fields_json", "");
        if (!TakuServices.isOnlyJsonWhitespace(fieldsJson)) {
            out.put("fields", parseJsonObject(fieldsJson, "fields_json"));
        }
        String filesJson = optStringArg(input, "files_json", "");
        if (!TakuServices.isOnlyJsonWhitespace(filesJson)) {
            out.put("files", parseJsonArray(filesJson, "files_json"));
        }
        String queryJson = optStringArg(input, "query_json", "");
        if (!TakuServices.isOnlyJsonWhitespace(queryJson)) {
            out.put("query", parseJsonObject(queryJson, "query_json"));
        }
        String saveDir = optStringArg(input, "save_dir", "").trim();
        if (!saveDir.isEmpty()) {
            out.put("saveDir", saveDir);
        }
        String requestId = optStringArg(input, "request_id", "").trim();
        if (!requestId.isEmpty()) {
            out.put("requestId", requestId);
        }
        return out;
    }

    static JSONObject run(
            TakuServices services,
            String name,
            JSONObject input,
            boolean confirmed,
            String pin,
            BooleanSupplier cancelled) throws Exception {
        switch (name) {
            case "list_services":
                return services.control(new JSONObject()
                        .put("action", "catalog")
                        .put("query", input.optString("query", "")), cancelled);
            case "read_docs":
                return services.control(new JSONObject()
                        .put("action", "docs")
                        .put("service", input.optString("service", "")), cancelled);
            case "list_receipts":
                return services.control(new JSONObject()
                        .put("action", "receipts")
                        .put("requestId", input.optString("request_id", "")), cancelled);
            case "call":
                JSONObject call = toCallControl(input);
                if (confirmed) {
                    call.put("confirmed", true);
                    if (pin != null && !pin.isEmpty()) call.put("pin", pin);
                }
                return services.control(call, cancelled);
            default:
                throw new TakuServices.Failure("UNKNOWN_TOOL", "Unknown taku_service tool");
        }
    }

    static String refusal(String mode, TakuServices.CallIntent intent) {
        return refusal(mode, intent.free, intent.writesDisk, intent.uploadsFiles, intent.service, intent.path);
    }

    static String refusal(String mode, TakuServices.PreparedCall call) {
        return refusal(mode, call.free, call.writesDisk, call.uploadsFiles, call.service, call.path);
    }

    static String refusal(String mode, boolean free, boolean writesDisk, boolean uploadsFiles, String service, String path) {
        if ("readOnly".equals(mode)) {
            if (!free) {
                return "This conversation is read-only; billable call /service/" + service + path + " was blocked. Nothing was charged";
            }
            if (writesDisk || uploadsFiles) {
                return "This conversation is read-only; service call /service/" + service + path + " writes or uploads files and was blocked";
            }
            return "This conversation is read-only; external service call /service/" + service + path + " sends request data off the device and was blocked";
        }
        return null;
    }

    static boolean requiresConfirmation(String mode, TakuServices.CallIntent intent) {
        return !intent.free || "ask".equals(mode);
    }

    static boolean requiresConfirmation(String mode, TakuServices.PreparedCall call) {
        return !call.free || "ask".equals(mode);
    }

    /**
     * Builds the native confirmation card showing every executed parameter in a reversible,
     * injective representation without losing whitespace differences, empty strings, colliding raw
     * keys, long parameter names, or full SHA-256 upload digests. Each parameter has a row of its
     * own (a long value continues in the next rows); the estimate is the card's one notice row.
     * The paying account has rows of its own too, counted in the same budget: the title and summary
     * are capped, so neither may be the only place the user can see who pays. A billable call is
     * confirmed only with that account shown; a free call (carded in ask mode) charges no one, so it
     * shows the account when the token names one and is carded without it otherwise.
     */
    static JSONObject card(TakuServices.PreparedCall call) throws Exception {
        String title = cap(clean("Run " + call.service + " " + call.path), 120);
        String summary = cap(clean("Taku will call /service/" + call.service + call.path + " on your Taku account."), 300);
        String account = clean(call.accountLabel);
        if (!call.free && account.isEmpty()) {
            throw new TakuServices.Failure(
                    "ACCOUNT_UNIDENTIFIED",
                    "The signed-in Taku account has no email to show as the paying account, so this call cannot be confirmed. Nothing was charged");
        }

        List<JSONObject> rows = new ArrayList<>();
        rows.add(row(ESTIMATE_LABEL, call.estimate().text(), "notice"));
        rows.add(row("Endpoint", clean(call.method + " /service/" + call.service + call.path), "fact"));
        int capacity = PhoneConfirmation.Origin.TAKU_SERVICE.maxFields - rows.size();

        // The paying account, then the parameters by source, keeping raw key names and escaped reversible values.
        List<JSONObject> details = new ArrayList<>();
        if (!account.isEmpty()) addDetail(details, "Account", account, capacity);
        for (Map.Entry<String, String> entry : call.query.entrySet()) {
            addDetail(details, "Query." + entry.getKey(), escapeLiteral(entry.getValue()), capacity);
        }
        for (Map.Entry<String, String> entry : call.fields.entrySet()) {
            addDetail(details, "Field." + entry.getKey(), escapeLiteral(entry.getValue()), capacity);
        }
        if (call.jsonBody != null && !call.jsonBody.isEmpty()) {
            addDetail(details, "Body", escapeLiteral(call.jsonBody), capacity);
        }
        if (!call.files.isEmpty()) {
            StringBuilder filesDesc = new StringBuilder();
            for (int i = 0; i < call.files.size(); i++) {
                if (i > 0) filesDesc.append("; ");
                TakuServices.UploadFile f = call.files.get(i);
                filesDesc.append(escapeLiteral(f.field)).append(": ")
                        .append(escapeLiteral(f.sourcePath))
                        .append(" as ").append(escapeLiteral(f.filename))
                        .append(" (").append(escapeLiteral(f.contentType)).append(", ")
                        .append(f.length).append(" B, sha256:").append(f.sha256).append(")");
            }
            addDetail(details, "Files", filesDesc.toString(), capacity);
        }
        if (call.saveDir != null) {
            addDetail(details, "Save to", escapeLiteral(call.saveDir.displayPath), capacity);
        }
        if (!call.explicitRequestId.isEmpty()) {
            addDetail(details, "Request ID", escapeLiteral(call.explicitRequestId), capacity);
        }

        JSONArray fields = new JSONArray();
        for (JSONObject r : rows) fields.put(r);
        for (JSONObject r : details) fields.put(r);
        return new JSONObject()
                .put("title", title)
                .put("summary", summary)
                .put("fields", fields)
                .put("confirmLabel", "Confirm");
    }

    /**
     * What the card says before its details, from the same prepared call: the service, the tier the
     * request asks for, what it uploads and whether it saves to the phone, and the estimate split
     * into credits and dollars. Empty text means the call has none of that.
     */
    static JSONObject glance(TakuServices.PreparedCall call) throws Exception {
        TakuServices.Estimate estimate = call.estimate();
        return new JSONObject()
                .put("service", serviceName(call.service))
                .put("tier", cap(clean(call.fields.getOrDefault("tier", "")), 60))
                .put("effects", effects(call))
                .put("estimate", new JSONObject()
                        .put("label", ESTIMATE_LABEL)
                        .put("credits", estimate.credits())
                        .put("usd", estimate.usd()));
    }

    private static String serviceName(String id) {
        switch (id) {
            case "hyper3d": return "Hyper3D";
            case "serpapi": return "SerpApi";
            default: return id.substring(0, 1).toUpperCase(Locale.ROOT) + id.substring(1);
        }
    }

    /** "Uploads 1 image · Saves to this phone": what leaves the phone and what lands on it. */
    private static String effects(TakuServices.PreparedCall call) {
        List<String> parts = new ArrayList<>();
        int count = call.files.size();
        if (count > 0) {
            // The noun follows what the staged bytes are; the declared types stay in the Files row.
            boolean images = call.files.stream().allMatch(file -> file.image);
            String noun = images ? (count == 1 ? "image" : "images") : (count == 1 ? "file" : "files");
            parts.add("Uploads " + count + " " + noun);
        }
        if (call.writesDisk) parts.add("Saves to this phone");
        return String.join(" · ", parts);
    }

    /**
     * Reversible JSON-string encoding by Unicode code point: preserves empty strings ({@code ""}),
     * leading/trailing/repeated spaces (via {@code \u0020}), and escapes control, BiDi, supplementary
     * format/tag characters (e.g. U+E0061), and non-ASCII space characters so no two distinct values
     * can render identically on the confirmation card.
     */
    static String escapeLiteral(String raw) {
        String s = raw == null ? "" : raw;
        StringBuilder out = new StringBuilder(s.length() + 2);
        out.append('"');
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            int charCount = Character.charCount(cp);
            if (cp == '"') {
                out.append("\\\"");
            } else if (cp == '\\') {
                out.append("\\\\");
            } else if (cp == '\b') {
                out.append("\\b");
            } else if (cp == '\f') {
                out.append("\\f");
            } else if (cp == '\n') {
                out.append("\\n");
            } else if (cp == '\r') {
                out.append("\\r");
            } else if (cp == '\t') {
                out.append("\\t");
            } else if (cp == ' ') {
                boolean edgeOrRepeated = (i == 0 || i + charCount == s.length() || s.charAt(i - 1) == ' ');
                if (edgeOrRepeated) out.append("\\u0020");
                else out.append(' ');
            } else if (needsUnicodeEscape(cp)) {
                if (cp <= 0xFFFF) {
                    out.append(String.format(Locale.US, "\\u%04x", cp));
                } else {
                    out.append(String.format(Locale.US, "\\u%04x\\u%04x",
                            (int) Character.highSurrogate(cp), (int) Character.lowSurrogate(cp)));
                }
            } else {
                out.appendCodePoint(cp);
            }
            i += charCount;
        }
        out.append('"');
        return out.toString();
    }

    private static boolean needsUnicodeEscape(int cp) {
        if (cp < 0x20 || cp == 0x7f) return true;
        if ((cp >= 0x202A && cp <= 0x202E) || (cp >= 0x2066 && cp <= 0x2069)) return true;
        int type = Character.getType(cp);
        return Character.isISOControl(cp)
                || Character.isWhitespace(cp)
                || Character.isSpaceChar(cp)
                || type == Character.FORMAT
                || type == Character.SURROGATE
                || type == Character.PRIVATE_USE
                || type == Character.UNASSIGNED;
    }

    /**
     * One detail in rows of at most {@link #FIELD_CHARS} characters ("Field.prompt", "Field.prompt (2)", ...).
     * A call whose details need more than {@code capacity} rows is refused rather than shown in part.
     */
    private static void addDetail(List<JSONObject> rows, String label, String text, int capacity) throws Exception {
        String name = label;
        String body = text;
        // Preserve full raw parameter names when they would otherwise exceed the 62-char continuation label budget.
        if (label.length() > 62) {
            name = label.startsWith("Query.") ? "Query parameter"
                    : label.startsWith("Field.") ? "Form field" : "Parameter";
            body = label + " = " + text;
        }
        for (int start = 0, part = 1; start < body.length(); part++) {
            if (rows.size() >= capacity) {
                throw new TakuServices.Failure(
                        "TOO_LARGE_TO_CONFIRM",
                        "This service call has more detail than the confirmation card can show in full (at most "
                                + capacity + " fields of " + FIELD_CHARS + " characters). Nothing was charged. Shorten the request");
            }
            int end = Math.min(start + FIELD_CHARS, body.length());
            if (end < body.length() && Character.isHighSurrogate(body.charAt(end - 1))) end--;
            rows.add(row(part == 1 ? name : name + " (" + part + ")", body.substring(start, end), "fact"));
            start = end;
        }
    }

    static String handedOver(String text, JSONObject note) {
        return note == null ? text : text + "\nhandedOver: " + note;
    }

    static String failure(Throwable error) {
        Throwable cause = error;
        while (cause.getCause() != null) cause = cause.getCause();
        if (cause instanceof TakuServices.Failure) {
            TakuServices.Failure f = (TakuServices.Failure) cause;
            return f.code + ": " + redact(f.getMessage() == null ? f.code : f.getMessage());
        }
        return "SERVICE_ERROR: The service could not complete this right now";
    }

    private static String redact(String s) {
        if (s == null) return "";
        return TakuServices.redactSignedUrls(s)
                .replaceAll("eyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+", "[Authorization information hidden]")
                .replaceAll("(?i)(Bearer\\s+|(?:token|secret|password|api_key)=)[^\\s&\"']+", "$1[hidden]")
                .replaceAll("sk-[A-Za-z0-9_-]{20,}", "[Key hidden]")
                .replaceAll("apikey_[A-Za-z0-9_-]{8,}", "[Key hidden]");
    }

    private static JSONObject row(String label, String value, String style) throws Exception {
        String safeVal = value == null || value.isBlank() ? "(empty)" : value;
        return new JSONObject().put("label", label).put("value", safeVal).put("style", style);
    }

    private static String optStringArg(JSONObject input, String key, String fallback) {
        if (input == null || !input.has(key) || input.isNull(key)) return fallback;
        Object raw = input.opt(key);
        return raw instanceof String ? (String) raw : fallback;
    }

    private static Object parseJsonValue(String raw, String name) throws TakuServices.Failure {
        Object parsed = TakuServices.parseStrictJsonContainer(raw);
        if (parsed == null) {
            throw new TakuServices.Failure("INVALID_ARGUMENT", name + " must be a valid JSON object or array");
        }
        return parsed;
    }

    private static JSONObject parseJsonObject(String raw, String name) throws TakuServices.Failure {
        Object parsed = TakuServices.parseStrictJsonContainer(raw);
        if (!(parsed instanceof JSONObject)) {
            throw new TakuServices.Failure("INVALID_ARGUMENT", name + " must be a valid JSON object");
        }
        return (JSONObject) parsed;
    }

    private static JSONArray parseJsonArray(String raw, String name) throws TakuServices.Failure {
        Object parsed = TakuServices.parseStrictJsonContainer(raw);
        if (!(parsed instanceof JSONArray)) {
            throw new TakuServices.Failure("INVALID_ARGUMENT", name + " must be a valid JSON array");
        }
        return (JSONArray) parsed;
    }

    private static String clean(String value) {
        if (value == null) return "";
        StringBuilder text = new StringBuilder();
        value.codePoints().forEach(point -> {
            boolean space = Character.isISOControl(point) || Character.isWhitespace(point)
                    || Character.isSpaceChar(point)
                    || (point >= 0x202A && point <= 0x202E)
                    || (point >= 0x2066 && point <= 0x2069);
            if (!space) text.appendCodePoint(point);
            else if (text.length() > 0 && text.charAt(text.length() - 1) != ' ') text.append(' ');
        });
        return text.toString().trim();
    }

    private static String cap(String text, int max) {
        if (text == null) return "";
        if (text.length() <= max) return text;
        int end = max - 1;
        if (end > 0 && Character.isHighSurrogate(text.charAt(end - 1))) end--;
        return text.substring(0, end).trim() + "…";
    }
}
