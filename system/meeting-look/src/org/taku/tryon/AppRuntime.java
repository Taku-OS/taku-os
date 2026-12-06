// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon;

import android.content.*;
import android.net.Uri;
import android.os.*;
import android.widget.Toast;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.*;
import org.taku.tryon.data.*;
import org.taku.tryon.domain.*;
import org.taku.tryon.importing.ImportMetadata;

/** Single composition root for the UI and application API. Contains no Agent task queue. */
public final class AppRuntime {
    private static AppRuntime instance;
    public static synchronized AppRuntime get(Context context) {
        if (instance == null) instance = new AppRuntime(context.getApplicationContext());
        return instance;
    }
    private final Context context;
    private final SharedPreferences prefs;
    private final SqliteStore store;
    private final AssetRepository assets;
    private final FalKeyStore credentials;
    private final HttpTransport transport = new HttpTransport();
    private final TryOnService service;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final CopyOnWriteArraySet<Runnable> listeners = new CopyOnWriteArraySet<>();
    private final AtomicBoolean busy = new AtomicBoolean();
    private final Map<String, TryOnService.Confirmation> confirmations = new ConcurrentHashMap<>();
    private volatile String confirmationId = "", error = "";
    private volatile boolean polling;

    private AppRuntime(Context context) {
        this.context = context; prefs = context.getSharedPreferences("tryon-state", Context.MODE_PRIVATE);
        store = new SqliteStore(context); assets = new AssetRepository(context, store); credentials = new FalKeyStore(context);
        TryOnGateway gateway = BuildConfig.MOCK ? new MockTryOnGateway() : new FalTryOnGateway(credentials, transport);
        service = new TryOnService(gateway, store, store);
        try { restoreSelection(); } catch (IOException e) { error = "无法恢复本地任务记录"; }
    }
    public boolean hasKey() { return credentials.hasKey(); }
    public void addListener(Runnable listener) {
        listeners.add(listener);
        if (!prefs.getString("job", "").isEmpty()) refresh();
    }
    public void removeListener(Runnable listener) { listeners.remove(listener); }
    private void changed() {
        main.post(() -> {
            context.getContentResolver().notifyChange(Uri.parse("content://" + BuildConfig.APPLICATION_ID + ".api/state"), null);
            for (Runnable listener : listeners) listener.run();
        });
    }
    private interface Action { void run() throws Exception; }
    private void run(Action action) {
        if (!busy.compareAndSet(false, true)) return;
        error = ""; changed();
        executor.execute(() -> {
            try { action.run(); }
            catch (TryOnException e) { error = e.getMessage(); }
            catch (IOException e) { error = "图片、记录或网络暂不可用，请检查输入并查询原任务"; }
            catch (Exception e) { error = "操作未完成，请检查配置或查询原任务"; }
            finally {
                try { restoreSelection(); }
                catch (IOException e) { if (error.isEmpty()) error = "无法恢复当前任务，请查看历史记录"; }
                busy.set(false); changed(); schedulePoll();
            }
        });
    }
    private void clearConfirmation() { confirmations.clear(); confirmationId = ""; }
    private void updatePrefs(String key, String value) throws IOException {
        if (!prefs.edit().putString(key, value == null ? "" : value).commit()) throw new IOException("无法保存当前操作");
    }
    private void select(Job job) throws IOException {
        if (!prefs.edit().putString("job", job.id).putString("draft", job.draftId)
                .putString("person", job.personAssetId).putString("garment", job.garmentAssetId).commit())
            throw new IOException("无法保存当前任务");
    }
    // Jobs are the durable source of truth. Selection is only a UI preference and may lag a POST
    // if Android kills the process between the job write and the preference write.
    private void restoreSelection() throws IOException {
        List<Job> jobs = service.listJobs();
        if (!prefs.getString("job", "").isEmpty()) return;
        Draft draft = store.getDraft(prefs.getString("draft", ""));
        if (draft == null) return;
        for (Job job : jobs) {
            if (job.draftId.equals(draft.id) && job.draftRevision == draft.revision
                    && job.personAssetId.equals(prefs.getString("person", ""))
                    && job.garmentAssetId.equals(prefs.getString("garment", ""))) {
                select(job); return;
            }
        }
    }
    public void setKey(String value) { run(() -> { if (BuildConfig.MOCK) return; credentials.set(value); clearConfirmation(); toast("fal 连接已保存"); }); }
    public void clearKey() { run(() -> { credentials.clear(); clearConfirmation(); toast("fal 凭据已移除"); }); }
    public void newDraft() { run(() -> { resetDraft(); }); }
    private void resetDraft() throws IOException {
        if (!prefs.edit().remove("person").remove("garment").remove("garmentSource").remove("draft").remove("job").commit()) throw new IOException("无法新建草稿");
        clearConfirmation();
    }
    public void importImage(String role, Uri uri) {
        if (!role.equals("person") && !role.equals("garment")) return;
        run(() -> { Asset asset = assets.importUri(uri); updatePrefs(role, asset.id); updatePrefs("job", "");
            if ("garment".equals(role)) prefs.edit().remove("garmentSource").apply(); clearConfirmation(); });
    }
    public interface ImportCallback { void completed(boolean success, String message); }
    /** UI-confirmed external garment import only. This cannot prepare or submit a model task. */
    public void importGarment(BoundedImage image, double[] region, ImportMetadata metadata, ImportCallback callback) {
        if (!busy.compareAndSet(false, true)) {
            main.post(() -> callback.completed(false, "已有操作正在执行，请稍后重试")); return;
        }
        error = ""; changed();
        executor.execute(() -> {
            boolean succeeded = false;
            String failure = "图片导入未完成，请重试";
            try {
                double[] crop = ImportMetadata.validateRegion(region);
                metadata.requireFresh(System.currentTimeMillis());
                restoreSelection();
                Job selected = currentJob();
                if (selected != null && !selected.isTerminal())
                    throw new TryOnException("JOB_ACTIVE", "当前试穿仍在处理中，请先查看原任务");
                Asset asset = assets.importStaged(image, crop);
                metadata.requireFresh(System.currentTimeMillis());
                JSONObject source = new JSONObject().put("versioned", metadata.versioned)
                        .put("snapshotId", metadata.snapshotId).put("sourcePackage", metadata.sourcePackage)
                        .put("capturedAt", metadata.capturedAt).put("expiresAt", metadata.expiresAt)
                        .put("region", new JSONArray(crop));
                if (!prefs.edit().putString("garment", asset.id).putString("garmentSource", source.toString())
                        .remove("draft").remove("job").commit()) throw new IOException("无法保存导入图片");
                clearConfirmation(); succeeded = true;
            } catch (TryOnException | IllegalArgumentException e) { failure = e.getMessage(); }
            catch (Exception e) { failure = "无法保存这张图片，请检查本机存储后重试"; }
            finally {
                if (!succeeded) error = failure;
                busy.set(false); changed(); schedulePoll();
                final boolean result = succeeded;
                final String message = succeeded ? "衣服图片已导入" : failure;
                main.post(() -> callback.completed(result, message));
            }
        });
    }
    public void loadDemo() { if (BuildConfig.MOCK) run(this::demoNow); }
    private void demoNow() throws Exception {
        if (!BuildConfig.MOCK) throw new IOException("模拟入口不可用");
        resetDraft(); updatePrefs("person", assets.sample("person").id); updatePrefs("garment", assets.sample("garment").id);
    }
    public void prepare() {
        run(this::prepareNow);
    }
    private void prepareNow() throws Exception {
            restoreSelection();
            if (!BuildConfig.MOCK && !hasKey()) throw new TryOnException("KEY_REQUIRED", "请先设置你自己的 fal Key");
            String currentJob = prefs.getString("job", "");
            if (!currentJob.isEmpty()) throw new TryOnException("JOB_EXISTS", "这次试穿已有任务，请查询原任务；再次生成请新建试穿");
            String draftId = prefs.getString("draft", "");
            Draft draft = service.prepare(draftId.isEmpty() ? null : draftId, prefs.getString("person", ""), prefs.getString("garment", ""));
            updatePrefs("draft", draft.id); clearConfirmation();
            String id = UUID.randomUUID().toString(); confirmations.put(id, service.reviewForUi(draft.id, draft.revision)); confirmationId = id;
        }
    public void submitConfirmed(String id) {
        run(() -> {
            TryOnService.Confirmation confirmation = id == null ? null : confirmations.get(id);
            if (id == null || !id.equals(confirmationId) || confirmation == null) throw new TryOnException("CONFIRMATION_REQUIRED", "确认已失效，请重新点击「开始试穿」");
            Job job = service.submitConfirmed(confirmation); select(job); clearConfirmation(); changed();
            if (job.hasKnownRequest()) recoverCurrent();
        });
    }
    public void refresh() { run(this::recoverCurrent); }
    public void selectJob(String id) {
        run(() -> {
            Job job = service.getJob(id); select(job); clearConfirmation(); recoverCurrent();
        });
    }
    private void recoverCurrent() throws Exception {
        restoreSelection();
        String id = prefs.getString("job", ""); if (id.isEmpty()) return;
        Job job = service.resume(id);
        if (job.state == JobState.SUCCEEDED && job.resultLocalPath == null) {
            Asset result;
            if (BuildConfig.MOCK && job.resultUrl.startsWith("mock:")) result = assets.mockResult(job.resultUrl.substring(5));
            else result = assets.download(job.resultUrl, transport);
            service.recordResultFile(job.id, result.localPath);
        }
    }
    private synchronized void schedulePoll() {
        if (polling || listeners.isEmpty()) return;
        try {
            Job job = currentJob();
            if (job == null || !job.hasKnownRequest() || job.isTerminal()) return;
        } catch (Exception e) { return; }
        polling = true;
        main.postDelayed(() -> { synchronized (AppRuntime.this) { polling = false; } if (!listeners.isEmpty()) refresh(); }, 2500);
    }
    private Uri uri(Asset asset) { return Uri.parse("content://" + BuildConfig.APPLICATION_ID + ".api/assets/" + asset.id); }
    private Job currentJob() throws IOException, TryOnException {
        String id = prefs.getString("job", "");
        return id.isEmpty() ? null : service.getJob(id);
    }
    private JSONObject assetJson(Asset asset) throws JSONException {
        if (asset == null) return null;
        return new JSONObject().put("id", asset.id).put("uri", uri(asset).toString()).put("mimeType", asset.mimeType)
            .put("width", asset.width).put("height", asset.height).put("byteCount", asset.byteCount).put("sha256", asset.sha256).put("createdAt", asset.createdAt);
    }
    private JSONObject jobJson(Job job) throws Exception {
        if (job == null) return null;
        Asset result = store.findByPath(job.resultLocalPath);
        return new JSONObject().put("id", job.id).put("draftId", job.draftId).put("draftRevision", job.draftRevision)
            .put("status", job.state.name()).put("message", message(job)).put("createdAt", job.createdAt).put("updatedAt", job.updatedAt)
            .put("resultUri", result == null ? "" : uri(result).toString());
    }
    private String message(Job job) {
        if (job.errorMessage != null) return job.errorMessage;
        switch (job.state) {
            case SUBMITTING: return "正在提交，请勿重复生成";
            case SUBMISSION_UNKNOWN: return "可能已被 fal 接受，请核对供应商记录；不会自动重新生成";
            case QUEUED: return "服务已接收，正在排队；离开页面不会停止远端任务";
            case RUNNING: return "正在生成，可以稍后回来查询同一个任务";
            case SUCCEEDED: return job.resultLocalPath == null ? "图片已生成，正在保存到本机；失败时可查询原任务重新下载" : BuildConfig.MOCK ? "模拟结果：展示人物样例，不代表真实试穿效果" : "图片已保存到本机";
            default: return "本次任务失败，可在 fal 记录中核对详情";
        }
    }
    public JSONObject state() {
        JSONObject state = new JSONObject();
        try {
            state.put("schemaVersion", "taku.tryon.state.v1").put("mock", BuildConfig.MOCK).put("busy", busy.get())
                .put("keyConfigured", hasKey()).put("error", error);
            Draft draft = store.getDraft(prefs.getString("draft", ""));
            JSONObject current = new JSONObject().put("revision", draft == null ? 0 : draft.revision)
                .put("person", assetJson(store.get(prefs.getString("person", "")))).put("garment", assetJson(store.get(prefs.getString("garment", ""))));
            if (draft != null) current.put("id", draft.id);
            state.put("draft", current);
            TryOnService.Confirmation confirmation = confirmations.get(confirmationId);
            if (confirmation != null) state.put("confirmation", new JSONObject().put("id", confirmationId).put("revision", confirmation.draft.revision)
                .put("estimatedUsd", BuildConfig.MOCK ? "0.000" : "0.075").put("model", "FASHN v1.6").put("mode", "balanced"));
            state.put("job", jobJson(currentJob()));
            JSONArray history = new JSONArray(); for (Job job : service.listJobs()) { if (history.length() == 20) break; history.put(jobJson(job)); }
            state.put("history", history);
        } catch (Exception e) { try { state.put("error", "本地记录暂不可用，请重新打开应用"); } catch (JSONException ignored) {} }
        return state;
    }
    public JSONObject getJob(String id) throws Exception { return jobJson(service.getJob(id)); }
    public Uri resultUri() {
        try { Job job = currentJob(); Asset result = job == null ? null : store.findByPath(job.resultLocalPath); return result == null ? null : uri(result); }
        catch (Exception e) { return null; }
    }
    public ParcelFileDescriptor openAsset(String id) throws IOException { return ParcelFileDescriptor.open(assets.file(id), ParcelFileDescriptor.MODE_READ_ONLY); }
    public ParcelFileDescriptor openResult(String id) throws IOException { return openAsset(id); }
    public String assetMime(String id) throws IOException { Asset asset = store.get(id); return asset == null ? null : asset.mimeType; }
    public void exportResult() {
        run(() -> {
            Job job = currentJob(); Asset result = job == null ? null : store.findByPath(job.resultLocalPath);
            if (result == null) throw new IOException("结果尚不可用"); assets.export(result.id); toast("已保存到相册");
        });
    }
    private void toast(String message) { main.post(() -> Toast.makeText(context, message, Toast.LENGTH_SHORT).show()); }
    public void openApp(Context from) { from.startActivity(new Intent(from, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); }
    public JSONObject api(String method, JSONObject params) throws Exception {
        switch (method) {
            case "state": return state();
            case "createDraft": return localApi(this::resetDraft);
            case "prepare": return localApi(this::prepareNow);
            case "refresh": refresh(); return state();
            case "getJob": return getJob(params.getString("id"));
            case "getResult":
                Job job = currentJob();
                JSONObject result = new JSONObject().put("asset", job == null ? null : assetJson(store.findByPath(job.resultLocalPath)))
                    .put("resultUri", resultUri() == null ? "" : resultUri().toString());
                if (job != null) result.put("jobId", job.id);
                return result;
            case "openUi": openApp(context); return state();
            case "debugSeed": if (BuildConfig.MOCK) return localApi(this::demoNow); break;
            default: break;
        } throw new IllegalArgumentException("Unsupported business operation");
    }
    private JSONObject localApi(Action action) throws Exception {
        if (!busy.compareAndSet(false, true)) throw new IOException("已有操作正在执行");
        try { error = ""; action.run(); }
        finally { busy.set(false); changed(); }
        return state();
    }
}
