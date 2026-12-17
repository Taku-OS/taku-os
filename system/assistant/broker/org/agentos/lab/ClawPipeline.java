package org.agentos.lab;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.agentos.assistant.ClawJobs;
import org.agentos.lab.TakuServiceTools.RodinBatch;
import org.agentos.lab.TakuServiceTools.VinylBatch;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * One native approval, limited to this account, the selected bytes and two fixed recipes.
 * No caller-supplied provider parameters, approval flag, download destination or task IDs.
 * Payments always go through the existing staged member and durable receipt checks.
 */
final class ClawPipeline implements TakuServiceTools.ConfirmedBatch {
    private static final ConcurrentHashMap<String,ClawPipeline> ACTIVE = new ConcurrentHashMap<>();
    // A small error summary is advisory. Completion is always re-verified from the workspace.
    private record Stop(String issues, boolean retryLimit) {
        JSONObject describe(JSONObject out) throws Exception {
            out.put("issues",new JSONArray(issues));
            if (retryLimit) return out.put("stage","paused").put("reason","DOWNLOAD_RETRY_LIMIT")
                    .put("instruction","Download window exhausted. Keep this workspace. No new paid request.");
            return out.put("stage","blocked")
                    .put("instruction","Retain this workspace. Check receipts. Never auto-repeat a paid request.");
        }
    }
    private static final java.util.Map<String,Stop> STOPPED = java.util.Collections.synchronizedMap(
            new java.util.LinkedHashMap<String,Stop>() {
                @Override protected boolean removeEldestEntry(java.util.Map.Entry<String,Stop> e) {
                    return size() > 16;
                }
            });
    private static final int EDITORS = 4, SUBMISSIONS = 3, DOWNLOADS = 3;
    private final TakuServices services;
    private final Path root, workspace;
    private final String owner, manifest;
    private final ClawJobs.Generation generation;
    private final CountDownLatch stopped = new CountDownLatch(1);
    private boolean asynchronous;
    // The host suite advances this per-job clock. Network deadlines use the real monotonic clock.
    static class DownloadClock {
        long now() { return System.nanoTime(); }
        void sleepSecond() throws InterruptedException { Thread.sleep(1000); }
    }
    private static final DownloadClock REAL_TIME = new DownloadClock();
    private DownloadClock clock = REAL_TIME;
    private record Retry(String reason, int seconds, int extension) {}
    private static final int EXTRA_ATTEMPTS = 3;
    private volatile boolean ownsStages;
    private final List<Toy> toys = new ArrayList<>();
    private final Set<String> tasks = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean consumed = new AtomicBoolean(), failed = new AtomicBoolean();
    private final AtomicBoolean isolatedRejection = new AtomicBoolean();
    private final Semaphore transfers = new Semaphore(DOWNLOADS, true);
    private JSONObject review;
    private int edits, models;

    // Compact counters only. A slow SystemUI must never hold up a paid job or a download.
    static final class Progress implements AutoCloseable {
        private final String run = java.util.UUID.randomUUID().toString().substring(0, 8);
        private final int total;
        private int figures, submitted, ready;
        private boolean closed;
        private final ThreadPoolExecutor writer = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(1), task -> {
                    Thread t = new Thread(task, "claw-progress");
                    t.setDaemon(true);
                    return t;
                }, new ThreadPoolExecutor.DiscardOldestPolicy());
        private final java.util.function.Consumer<String> send;

        Progress(int size, java.util.function.Consumer<String> send) {
            total = size;
            this.send = send;
        }

        synchronized void update(int index, boolean figure, boolean task, boolean complete) {
            if (closed) return;
            int bit = 1 << (index - 1);
            int f = figures, s = submitted, r = ready;
            if (figure) figures |= bit;
            if (task) submitted |= bit;
            if (complete) ready |= bit;
            if (f != figures || s != submitted || r != ready) report();
        }

        synchronized void report() {
            if (closed) return;
            String snapshot = run + ":" + Integer.bitCount(figures) + ":" + Integer.bitCount(submitted)
                    + ":" + Integer.bitCount(ready) + ":" + total;
            writer.execute(() -> send.accept(snapshot));
        }

        synchronized JSONObject counts(JSONObject result) throws Exception {
            return result.put("figures", Integer.bitCount(figures)).put("submitted", Integer.bitCount(submitted))
                    .put("models", Integer.bitCount(ready));
        }

        @Override public synchronized void close() {
            if (closed) return;
            closed = true;
            // Keep the last 100% frame briefly. Interruptions must drop stale progress instead.
            if (Integer.bitCount(ready) != total) writer.execute(() -> send.accept(run + ":clear"));
            writer.shutdown();
            // Give the last update a bounded chance to reach Android even when the
            // process exits with this job. A stalled provider cannot hold the turn.
            try { writer.awaitTermination(1500, TimeUnit.MILLISECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }

        static void post(String snapshot) {
            if (!Files.isExecutable(Path.of("/system/bin/content"))) return;
            Process process = null;
            try {
                process = new ProcessBuilder("/system/bin/content", "call", "--user", "0", "--uri",
                        "content://org.agentos.assistant.claw", "--method", "modelProgress", "--arg", snapshot)
                        .redirectErrorStream(true).start();
                if (!process.waitFor(3, TimeUnit.SECONDS)) process.destroyForcibly();
            } catch (Exception ignored) {
                if (process != null) process.destroyForcibly();
            }
        }
    }

    private volatile Progress progress;
    private static final class Toy {
        final int index;
        final Path png;
        final String source;
        VinylBatch edit;
        Path figure;
        String figureSha, task, receiptId, problem;
        boolean complete, exhausted;
        int httpStatus;
        TakuServices.RodinReason rodinReason;
        volatile Retry retry;

        Toy(int i, Path workspace, String sha) {
            index = i;
            png = workspace.resolve("input/" + i + ".png");
            source = sha;
        }
    }

    static ClawPipeline prepare(TakuServices services, Path root, JSONObject input,
            BooleanSupplier cancelled) throws Exception {
        if (input == null || input.length() != 1 || !(input.opt("workspace") instanceof String))
            throw invalid("Only the workspace returned by from-chat.sh is accepted");
        ClawPipeline job = open(services,root,input);
        try {
            job.plan(cancelled);
            return job;
        } catch (Exception error) {
            job.release();
            throw error;
        }
    }

    static ClawPipeline prepareAsync(TakuServices services, Path root, JSONObject input,
            BooleanSupplier cancelled) throws Exception {
        return prepareAsync(services,root,input,cancelled,REAL_TIME);
    }

    static ClawPipeline prepareAsync(TakuServices services, Path root, JSONObject input,
            BooleanSupplier cancelled, DownloadClock clock) throws Exception {
        ClawPipeline job = prepare(services,root,input,cancelled);
        job.clock = clock;
        job.asynchronous = true;
        return job;
    }

    private static ClawPipeline open(TakuServices services, Path root, JSONObject input) throws Exception {
        String raw = input.getString("workspace");
        if (!raw.startsWith(root + "/") || !raw.substring(root.toString().length()+1).matches("claw[.][a-zA-Z0-9]{8}"))
            throw invalid("Expected a local sticker workspace");
        return new ClawPipeline(services, root, Path.of(raw));
    }

    private ClawPipeline(TakuServices services, Path root, Path workspace) throws Exception {
        this.services = services;
        this.root = root;
        this.workspace = workspace;
        owner = services.clawOwnerHash();
        manifest = ClawJobs.checkedText(workspace.resolve("input.tsv"));
        generation = ClawJobs.generation(workspace, owner, manifest);
        requireCurrent();
    }

    private static TakuServices.Failure invalid(String message) {
        return new TakuServices.Failure("INVALID_ARGUMENT", message);
    }

    private static void require(boolean ok) throws Exception {
        if (!ok) throw new TakuServices.Failure("STALE_CONFIRMATION", "Claw account, selection or receipt changed");
    }

    private static void active(BooleanSupplier cancelled) throws Exception {
        if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean())
            throw new TakuServices.Failure("TURN_NOT_ACTIVE", "Generation paused");
    }

    private void requireCurrent() throws Exception {
        require(workspace.equals(workspace.toRealPath()) && owner.equals(services.clawOwnerHash())
                && owner.equals(ClawJobs.checkedText(workspace.resolve("owner")))
                && manifest.equals(ClawJobs.checkedText(workspace.resolve("input.tsv")))
                && generation.jobId.equals(ClawJobs.generation(workspace, owner, manifest).jobId)
                && workspace.resolve("models").equals(workspace.resolve("models").toRealPath()));
    }

    private static JSONObject single(Path png) throws Exception {
        return new JSONObject().put("images_json", new JSONArray().put(png.toString()).toString());
    }

    private static JSONObject fact(String key, String text) throws Exception {
        return new JSONObject().put("style", "fact").put("label", key).put("value", text);
    }

    private JSONObject reconcile() throws Exception {
        List<String> accepted = new ArrayList<>();
        for (Toy t : toys) if (t.task != null) accepted.add(t.index + ":" + t.task);
        JSONObject out = ClawJobs.reconcile(root, workspace, owner, accepted.toArray(new String[0]), services::clawOwnerHash);
        require(generation.jobId.equals(out.getString("jobId")));
        return out;
    }

    private String rodinId(Toy t) throws Exception {
        return generation.modelReceipt(root,t.figureSha,t.task);
    }

    private void bind(Toy t, String uuid) throws Exception {
        require(uuid.matches("[a-zA-Z0-9_-][a-zA-Z0-9._-]{0,159}") && tasks.add(uuid));
        t.task = uuid;
    }

    // Informational only: a rejected payment never becomes a task or an authorization to retry.
    private static String receiptProblem(JSONArray receipts) {
        JSONObject r = receipts.length() == 1 ? receipts.optJSONObject(0) : null;
        if (r != null && "failed".equals(r.opt("state")) && r.optInt("httpStatus") == 402
                && "INSUFFICIENT_CREDITS".equals(r.opt("errorCode")) && !r.has("taskUuid")
                && !r.has("duplicateAttempts") && !r.has("saved") && !r.has("incomplete"))
            return "INSUFFICIENT_CREDITS";
        return "CHECK_PAID_RECEIPT";
    }

    private boolean hasVerifiedDownload() {
        for (Toy t : toys) if (t.problem == null && !t.complete && t.task != null) return true;
        return false;
    }

    private void plan(BooleanSupplier cancelled) throws Exception {
        active(cancelled);
        if (ACTIVE.containsKey(owner)) throw new TakuServices.Failure("BUSY", "A claw job is already running");
        reconcile(); // verifies all input bytes and restores completed toys by recipe and digest
        String[] rows = manifest.split("\n");
        JSONArray facts = new JSONArray();
        StringBuilder pair = new StringBuilder();
        String account = null;
        for (int i=1; i<=rows.length; i++) {
            active(cancelled);
            Toy t = new Toy(i, workspace, rows[i-1].split("\t")[1]);
            toys.add(t);
            t.figure = ClawJobs.checkedFigure(t.png, t.source);
            if (t.figure == null) {
                String key = generation.requestId(false, t.source);
                JSONArray existing = services.listReceipts(key).getJSONArray("receipts");
                if (existing.length() != 0) {
                    t.problem = receiptProblem(existing);
                    failed.set(true);
                } else {
                    t.edit = VinylBatch.prepare(services, single(t.png), cancelled, generation.jobId);
                    require(t.edit.singleId().equals(key));
                    account = t.edit.card().getJSONArray("fields").getJSONObject(0).getString("value");
                    edits++;
                }
            } else {
                t.figureSha = figureSha(t.figure);
                Path binding = workspace.resolve("vinyl-" + i + ".tsv");
                if (Files.exists(binding, LinkOption.NOFOLLOW_LINKS)) {
                    String[] saved = ClawJobs.checkedText(binding).split("\t");
                    require(saved.length == 2 && saved[0].equals(t.figureSha));
                    bind(t, saved[1]);
                    t.complete = ClawJobs.model(workspace.resolve("models/" + t.task)) != null;
                }
                if (!t.complete) {
                    t.receiptId = rodinId(t);
                    JSONArray receipts = services.listReceipts(t.receiptId).getJSONArray("receipts");
                    if (receipts.length() == 1 && services.mayResumeClaw(t.receiptId,
                            receipts.getJSONObject(0).optString("taskUuid"))) {
                        String uuid = receipts.getJSONObject(0).getString("taskUuid");
                        if (t.task == null) bind(t, uuid);
                        else require(t.task.equals(uuid));
                    } else if (receipts.length() > 0 || t.task != null) {
                        t.problem = t.task == null ? receiptProblem(receipts) : "CHECK_PAID_RECEIPT";
                        failed.set(true);
                    } else {
                        // A previously saved figure is an explicit, pinned input on the card.
                        RodinBatch staged = RodinBatch.prepare(services, single(t.figure), cancelled, generation.jobId);
                        try {
                            require(staged.singleId().equals(rodinId(t)));
                            account = staged.card().getJSONArray("fields").getJSONObject(0).getString("value");
                        } finally { staged.release(); }
                    }
                }
            }
            if (t.task == null && t.problem == null) models++;
        }
        requireCurrent();
        if (failed.get()) {
            if (!hasVerifiedDownload()) throw new TakuServices.Failure("REQUEST_CONFLICT",
                    "Check existing receipts before resuming. No paid submission will be repeated.");
            edits = models = 0;
            facts.put(fact("仅恢复下载", "部分回执需要核查，本次只取回已经核实的模型，暂停所有付费操作。"));
        }
        for (Toy t : toys) {
            if (failed.get() && t.task == null && t.problem == null) t.problem = "NOT_STARTED";
            pair.append(t.index).append(".png SHA256 ").append(t.source)
                    .append("INSUFFICIENT_CREDITS".equals(t.problem) ? " 积分不足，无任务编号，不重投" :
                            "NOT_STARTED".equals(t.problem) ? " 未提交，本次跳过" :
                            t.problem != null ? " 需核对回执" : t.complete ? " 已完成" : t.task != null ? " 仅下载" :
                            t.edit != null ? " 公仔图 + 模型" : " 模型，公仔图 SHA256 " + t.figureSha).append("\n");
            if (t.index%2==0 || t.index==toys.size()) {
                facts.put(fact("原图与用途", pair.toString().trim()));
                pair.setLength(0);
            }
        }
        facts.put(fact("账号、工作区与本轮编号", (account==null ? "当前账户" : account) + "\n" + workspace
                + "\n" + generation.jobId));
        facts.put(fact("每张最多各一次", "Nano Banana Pro Edit POST /edit/generate · image_urls，单图、1:1、1K、PNG，"
                + "num_images=1, limit_generations=true, sync_mode=false, enable_web_search=false。"
                + "仅将对应的公仔图交给 Hyper3D POST /rodin · images，Gen-2.5-High，GLB、PBR、Raw。下载到当前作品。"));
        if (edits>0) {
            facts.put(fact("公仔图提示词 1/2", VinylBatch.LOOK));
            facts.put(fact("公仔图提示词 2/2", VinylBatch.FINISH));
        }
        String policy = "all".equals(generation.mode) ? "全部重做公仔图和模型" :
                "models".equals(generation.mode) ? "保留公仔图，只重做模型" : "优先复用";
        review = PhoneConfirmation.validate(PhoneConfirmation.Origin.TAKU_SERVICE, new JSONObject().put("title","表情娃娃机 · " + policy)
                .put("summary", "本轮 " + toys.size() + " 只。新增公仔图 " + edits + " 张，按实际价格扣费，暂无精确报价。"
                        + "新增 3D 模型 " + models + " 个，每个 " + TakuServices.RODIN_CREDITS + " Credits，建模最多 "
                        + (models*TakuServices.RODIN_CREDITS) + " Credits。只授权这一次，明确单图错误时其他项可继续，不自动重投付费任务，不发布。")
                .put("fields",facts).put("confirmLabel",models>0 ? "确认本次生成与扣费" : "恢复已受理的任务"));
    }

    private static String figureSha(Path path) {
        String file = path.getFileName().toString();
        return file.substring(file.length()-68, file.length()-4);
    }

    public JSONObject card() throws Exception { return new JSONObject(review.toString()); }
    private void releaseStages() { for (Toy t:toys) if (t.edit!=null) t.edit.release(); }
    // Once the confirmation worker has returned the handle, staging belongs to the job.
    public void release() { if (!ownsStages) releaseStages(); }

    private void edit(Toy t, BooleanSupplier cancelled) throws Exception {
        if (t.edit==null) return;
        requireCurrent();
        JSONObject item = t.edit.runOne(0, cancelled);
        if (item.has("error")) throw new TakuServices.Failure("VINYL_FAILED", item.getString("error"));
        t.figure = ClawJobs.checkedFigure(t.png, t.source);
        require(t.figure!=null && item.getString("sha256").equals(figureSha(t.figure)));
        t.figureSha = item.getString("sha256");
    }

    private void submit(Toy t, BooleanSupplier cancelled) throws Exception {
        if (t.task!=null) return;
        requireCurrent();
        require(t.figure.equals(ClawJobs.checkedFigure(t.png, t.source)));
        RodinBatch batch = RodinBatch.prepare(services, single(t.figure), cancelled, generation.jobId);
        try {
            require(rodinId(t).equals(batch.singleId()));
            if (failed.get()) { t.problem="NOT_STARTED"; return; }
            JSONObject answer = batch.submitOnce(cancelled);
            if (answer.has("failure")) throw new TakuServices.Failure("RODIN_FAILED",
                    answer.getJSONObject("failure").optString("error"));
            JSONObject item = answer.getJSONArray("items").getJSONObject(0);
            t.receiptId = rodinId(t);
            require(t.receiptId.equals(item.getString("requestId")));
            bind(t, item.getJSONObject("data").getString("uuid"));
        } finally { batch.release(); }
    }

    // This loop can only reach the typed free /download endpoint. Keep retrying in the
    // approved job, never restart the paid stages or hold a transfer slot while sleeping.
    private void download(Toy t, BooleanSupplier cancelled) throws Exception {
        if (t.complete) return;
        Path dest = workspace.resolve("models/" + t.task);
        long until = clock.now() + TimeUnit.MINUTES.toNanos(10);
        int extension = 0, consecutiveErrors = 0;
        String reason = "MODEL_NOT_READY";
        for (;;) {
            active(cancelled);
            requireCurrent();
            if (ClawJobs.model(dest)!=null) { t.complete=true; return; }
            while (!transfers.tryAcquire(1, TimeUnit.SECONDS)) active(cancelled);
            try {
                active(cancelled);
                long left = extension == 0 ? TimeUnit.NANOSECONDS.toMillis(until - clock.now()) : 180000L;
                if (left >= 1000) {
                    requireCurrent();
                    require(t.figure.equals(ClawJobs.checkedFigure(t.png, t.source)));
                    Path binding = workspace.resolve("vinyl-" + t.index + ".tsv");
                    if (Files.exists(binding,LinkOption.NOFOLLOW_LINKS))
                        require(ClawJobs.checkedText(binding).equals(t.figureSha + "\t" + t.task));
                    JSONObject answer = services.downloadClaw(owner,t.receiptId,t.task,dest,
                            Math.min(180000L,left),cancelled);
                    active(cancelled);
                    requireCurrent();
                    if (ClawJobs.model(dest)!=null) { t.complete=true; return; }
                    // Only a validated empty or preview-only manifest may keep polling.
                    if (!Boolean.FALSE.equals(answer.opt("ready")))
                        throw new TakuServices.Failure("MISSING_MODEL","Published model is missing.");
                    consecutiveErrors = 0;
                    reason = "MODEL_NOT_READY";
                }
            } catch (TakuServices.Failure e) {
                // Do not treat ambiguous receipts, bad manifests, partial writes or permission
                // failures as transport errors. Only a verified retrieval can enter backoff.
                if (e.incomplete!=null || e.saved!=null) throw e;
                if ("OFFLINE".equals(e.code) || "TIMEOUT".equals(e.code)) reason = e.code;
                else if (("UPSTREAM_ERROR".equals(e.code) || "DOWNLOAD_FAILED".equals(e.code))
                        && (e.status == 408 || e.status == 504)) reason = "TIMEOUT";
                else throw e;
                consecutiveErrors++;
            } finally { transfers.release(); }
            active(cancelled);
            requireCurrent();
            if (extension > 0 || until - clock.now() < TimeUnit.SECONDS.toNanos(1)) {
                if (extension == EXTRA_ATTEMPTS) {
                    t.exhausted = true;
                    throw new TakuServices.Failure(reason,"Free download retries exhausted. Preserve the original UUID.");
                }
                extension++;
            }
            int delay = 15 << (extension > 0 ? extension-1 : Math.min(2, Math.max(0,consecutiveErrors-1)));
            t.retry = new Retry(reason,delay,extension);
            try {
                for (int i=0;i<delay;i++) { active(cancelled); clock.sleepSecond(); }
            } finally { t.retry = null; }
        }
    }

    private interface Step { void run(Toy t, BooleanSupplier cancelled) throws Exception; }
    private void step(Toy t, Step step, BooleanSupplier cancelled, boolean paid) {
        if (t.problem!=null) return;
        try {
            active(cancelled);
            if (paid && failed.get()) { t.problem="NOT_STARTED"; return; }
            step.run(t,cancelled);
            progress.update(t.index, t.figure != null, t.task != null, t.complete);
        } catch (Exception failure) {
            // A local failure or unknown outcome never authorizes more spending. One
            // committed, non-systemic 400 can isolate this item only; never retry it.
            boolean isolated=false;
            if (failure instanceof TakuServices.Failure f) {
                t.problem=f.code;
                t.httpStatus=f.status;
                t.rodinReason=f.rodinReason;
                boolean local="INVALID_FIGURE_DATA".equals(f.code);
                boolean image=f.status==400 && "BAD_REQUEST".equals(f.code)
                        && f.rodinReason==TakuServices.RodinReason.IMAGE;
                if (paid && t.figureSha!=null && t.task==null && (local || image))
                    isolated=isolatedRejection.compareAndSet(false,true);
            } else t.problem="SERVICE_ERROR";
            // An exhausted or broken download does not prove its provider slot is free.
            // Pause further spending, but keep retrieving every verified acceptance.
            if (!isolated) failed.set(true);
        }
    }

    private JSONObject handle(JSONObject value) throws Exception {
        return value.put("workspace",workspace.toString()).put("jobId",generation.jobId).put("mode",generation.mode);
    }

    private JSONObject running() throws Exception {
        JSONObject out = handle(new JSONObject().put("stage","running").put("count",toys.size()));
        JSONArray waiting = new JSONArray();
        for (Toy t : toys) {
            Retry retry = t.retry;
            if (retry != null) waiting.put(new JSONObject().put("index",t.index).put("reason",retry.reason)
                    .put("after_seconds",retry.seconds).put("extension",retry.extension));
        }
        if (waiting.length()>0) out.put("retrying",waiting);
        return progress.counts(out);
    }

    static JSONObject status(TakuServices services, Path root, JSONObject input, BooleanSupplier cancelled)
            throws Exception {
        if (input == null || input.length() != 3 || !(input.opt("workspace") instanceof String)
                || !(input.opt("jobId") instanceof String) || !input.getString("jobId").matches("[0-9a-f]{64}")
                || !(input.opt("wait_seconds") instanceof Number)
                || !input.opt("wait_seconds").toString().matches("[0-9]|[1-3][0-9]|4[0-5]"))
            throw invalid("Expected workspace, jobId and wait_seconds (integer 0-45)");
        active(cancelled);
        ClawPipeline view = open(services,root,input);
        String id = input.getString("jobId");
        require(id.equals(view.generation.jobId));
        ClawPipeline live = ACTIVE.get(view.owner);
        if (live != null && id.equals(live.generation.jobId)) {
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(input.getInt("wait_seconds"));
            while (live.stopped.getCount() != 0 && System.nanoTime() < until) {
                active(cancelled);
                live.stopped.await(Math.min(Math.max(until - System.nanoTime(),0),500_000_000L),TimeUnit.NANOSECONDS);
            }
            view.requireCurrent();
            if (live.stopped.getCount() != 0) return live.running();
        }
        JSONObject result = ClawJobs.inspect(view.workspace, view.generation, view.manifest);
        Stop cause = STOPPED.get(id);
        if (!"finish".equals(result.getString("stage")) && cause != null) cause.describe(result);
        view.requireCurrent();
        return view.handle(result);
    }

    boolean complete() {
        for (Toy t : toys) if (!t.complete) return false;
        return !toys.isEmpty();
    }

    // Only a fully verified, non-mixed recovery may skip a new cost card. The real-time
    // permission gate and receipt validation at dispatch remain mandatory.
    boolean canResumeWithoutCard(String mode) {
        if (!asynchronous || !"full".equals(mode) || edits != 0 || models != 0 || failed.get() || complete()) return false;
        for (Toy t : toys) if (!t.complete && (t.task == null || t.receiptId == null || t.problem != null)) return false;
        return true;
    }

    public JSONObject submitOnce(BooleanSupplier cancelled) throws Exception {
        if (!consumed.compareAndSet(false,true))
            throw new TakuServices.Failure("STALE_CONFIRMATION","This generation was already handled");
        active(cancelled);
        requireCurrent();
        if (complete()) return handle(ClawJobs.inspect(workspace,generation,manifest));
        // Every new spend is checked once after the card and before either paid stage.
        // A failed check must not strand verified free downloads in a partially completed batch.
        if (models > 0) {
            try {
                services.requireClawCredits(owner,models,cancelled);
            } catch (TakuServices.Failure e) {
                if (!hasVerifiedDownload() || !Set.of("INSUFFICIENT_CREDITS","BALANCE_UNAVAILABLE").contains(e.code))
                    throw e;
                failed.set(true);
                for (Toy t : toys) if (t.task == null && t.problem == null) t.problem = e.code;
            }
            active(cancelled);
            requireCurrent();
        }
        progress = new Progress(toys.size(), Progress::post);
        if (ACTIVE.putIfAbsent(owner,this) != null) {
            progress.close();
            release();
            throw new TakuServices.Failure("BUSY","A claw job is already running");
        }
        STOPPED.remove(generation.jobId);
        for (Toy t : toys) progress.update(t.index, t.figure != null, t.problem == null && t.task != null, t.complete);
        progress.report();
        if (!asynchronous) return execute(cancelled);
        try {
            JSONObject handle = running();
            Thread worker = new Thread(() -> {
                try { execute(cancelled); }
                catch (Exception ignored) { /* Reopen from verified disk state as paused. */ }
            }, "claw-job-" + generation.jobId.substring(0,8));
            worker.setDaemon(true);
            ownsStages = true;
            worker.start();
            return handle;
        } catch (Exception | Error failure) {
            closeJob();
            throw failure;
        }
    }

    private void closeJob() {
        try {
            if (progress != null) progress.close();
            releaseStages();
        } finally {
            ACTIVE.remove(owner,this);
            stopped.countDown();
        }
    }

    private JSONObject execute(BooleanSupplier cancelled) throws Exception {
        ExecutorService vinyl=Executors.newFixedThreadPool(EDITORS);
        // Keep a worker for the complete provider lifetime, not just the POST. A free-only
        // recovery still polls all historical acceptances with the existing transfer cap.
        ExecutorService rodin=Executors.newFixedThreadPool(models>0 ? SUBMISSIONS : toys.size());
        AtomicBoolean stopped = new AtomicBoolean();
        BooleanSupplier halt = () -> stopped.get() || cancelled.getAsBoolean();
        try {
            active(halt);
            requireCurrent();
            List<CompletableFuture<Void>> work = new ArrayList<>();
            // Queue verified tasks FIRST. Even in a mixed recovery these consume
            // capacity before new submissions. No worker waits for another queued job.
            for (Toy t : toys) if (!t.complete && t.problem==null && t.task!=null)
                work.add(CompletableFuture.runAsync(()->step(t,this::download,halt,false),rodin));
            for (Toy t : toys) {
                if (t.task!=null || t.problem!=null) continue;
                work.add(CompletableFuture.runAsync(()->step(t,this::edit,halt,true),vinyl)
                        .thenRunAsync(()->{
                            step(t,this::submit,halt,true);
                            step(t,this::download,halt,false);
                        },rodin));
            }
            CompletableFuture.allOf(work.toArray(new CompletableFuture<?>[0])).get();
            active(halt);
            requireCurrent();
            JSONObject result = reconcile();
            if ("finish".equals(result.getString("stage"))) return result;
            JSONArray issues=new JSONArray();
            for (Toy t : toys) if (t.problem!=null) {
                JSONObject issue = new JSONObject().put("index",t.index).put("error",t.problem)
                        .put("accepted",t.task!=null && !"CHECK_PAID_RECEIPT".equals(t.problem));
                if (t.httpStatus>0) issue.put("httpStatus",t.httpStatus);
                if ("INVALID_FIGURE_DATA".equals(t.problem)) issue.put("phase","before_rodin");
                if (t.rodinReason!=null) issue.put("phase","rodin").put("reason",t.rodinReason.name());
                issues.put(issue);
            }
            boolean onlyDownloads = issues.length() > 0 && toys.stream().allMatch(t -> t.complete || t.exhausted);
            Stop cause = new Stop(issues.toString(), onlyDownloads);
            STOPPED.put(generation.jobId,cause);
            return cause.describe(handle(new JSONObject()).put("count",toys.size())
                    .put("models",result.getInt("models")));
        } finally {
            stopped.set(true);
            List<ExecutorService> pools = List.of(vinyl,rodin);
            for (ExecutorService pool : pools) pool.shutdownNow();
            boolean interrupted = false;
            for (ExecutorService pool : pools) {
                while (!pool.isTerminated()) {
                    try { pool.awaitTermination(1,TimeUnit.SECONDS); }
                    catch (InterruptedException e) { interrupted = true; }
                }
            }
            if (interrupted) Thread.currentThread().interrupt();
            closeJob();
        }
    }
}
