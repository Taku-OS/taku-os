// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.domain;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Shared UI/tool business logic. One instance owns the app's submissions. Network waits do not
 * hold the state lock. This is an image-job coordinator, not another assistant task queue.
 */
public final class TryOnService {
    private final TryOnGateway gateway;
    private final JobStore jobs;
    private final AssetStore assets;
    private final LongSupplier clock;
    private final Supplier<String> ids;
    private final Object lock = new Object();
    private final Set<String> submissionsInFlight = new HashSet<>();
    // Retain an accepted ID in this process if the immediate durable write fails. A restart still
    // sees SUBMITTING and must conservatively report UNKNOWN, never issue another paid POST.
    private final Map<String, Job> pendingWrites = new HashMap<>();

    public TryOnService(TryOnGateway gateway, JobStore jobs, AssetStore assets) {
        this(gateway, jobs, assets, System::currentTimeMillis, () -> UUID.randomUUID().toString());
    }

    public TryOnService(TryOnGateway gateway, JobStore jobs, AssetStore assets,
                        LongSupplier clock, Supplier<String> ids) {
        if (gateway == null || jobs == null || assets == null || clock == null || ids == null) {
            throw new IllegalArgumentException("All dependencies are required");
        }
        this.gateway = gateway;
        this.jobs = jobs;
        this.assets = assets;
        this.clock = clock;
        this.ids = ids;
    }

    /** Safe for tools: prepares inputs only and does not return any submission authority. */
    public Draft prepare(String draftId, String personAssetId, String garmentAssetId)
            throws IOException, TryOnException {
        synchronized (lock) {
            requireAsset(personAssetId);
            requireAsset(garmentAssetId);
            Draft previous = draftId == null ? null : requireDraft(draftId);
            Draft draft = new Draft(previous == null ? ids.get() : previous.id,
                    previous == null ? 1 : previous.revision + 1,
                    personAssetId, garmentAssetId,
                    previous == null ? clock.getAsLong() : previous.createdAt);
            jobs.saveDraft(draft);
            return draft;
        }
    }

    public Draft getDraft(String draftId) throws IOException, TryOnException {
        synchronized (lock) { return requireDraft(draftId); }
    }

    public Job getJob(String jobId) throws IOException, TryOnException {
        synchronized (lock) { return requireJob(jobId); }
    }

    public List<Job> listJobs() throws IOException {
        synchronized (lock) {
            List<Job> result = allJobs();
            for (int i = 0; i < result.size(); i++) result.set(i, recoverInterrupted(result.get(i)));
            result.sort(Comparator.comparingLong((Job job) -> job.createdAt).reversed());
            return result;
        }
    }

    /**
     * UI-only entry point. Do not publish this method or Confirmation through the tool API.
     * The host must show the reviewed images, fixed one-output request and price estimate before
     * a human action passes this object to submitConfirmed. This method itself is not consent.
     */
    public Confirmation reviewForUi(String draftId, long expectedRevision)
            throws IOException, TryOnException {
        synchronized (lock) {
            Draft draft = requireDraft(draftId);
            checkRevision(draft, expectedRevision);
            Asset person = requireAsset(draft.personAssetId);
            Asset garment = requireAsset(draft.garmentAssetId);
            return new Confirmation(this, draft, person, garment);
        }
    }

    /** Only the UI host may call this after the human confirms the reviewed draft. */
    public Job submitConfirmed(Confirmation confirmation) throws IOException, TryOnException {
        Asset person;
        Asset garment;
        synchronized (lock) {
            Job existing = existingFor(confirmation);
            if (existing != null) return existing;
            person = requireAsset(confirmation.draft.personAssetId);
            garment = requireAsset(confirmation.draft.garmentAssetId);
        }
        try {
            gateway.validateConfiguration();
        } catch (GatewayException exception) {
            throw new TryOnException(exception.code, exception.getMessage());
        }

        Job submitting;
        synchronized (lock) {
            // Configuration validation happens outside the lock; another caller may have submitted.
            Job existing = existingFor(confirmation);
            if (existing != null) return existing;
            submitting = Job.submitting(ids.get(), confirmation.draft, gateway.id(), clock.getAsLong());
            persist(submitting); // No POST is permitted until this has completed successfully.
            confirmation.jobId = submitting.id;
            submissionsInFlight.add(submitting.id);
        }

        try {
            Job next;
            try {
                TryOnGateway.Submission accepted = gateway.submit(person, garment);
                if (accepted == null) throw new IllegalStateException("Missing submission response");
                next = submitting.accepted(accepted.requestId, clock.getAsLong());
            } catch (GatewayException exception) {
                next = exception.definitiveRejection
                        ? submitting.failed(exception.code, exception.getMessage(), clock.getAsLong())
                        : submitting.unknown(exception.code, exception.getMessage(), clock.getAsLong());
            } catch (RuntimeException exception) {
                // Do not expose arbitrary provider messages; they may contain URLs or credentials.
                next = submitting.unknown("SUBMISSION_UNKNOWN",
                        "提交结果未知，请核对原任务；不会自动重新生成。", clock.getAsLong());
            }
            synchronized (lock) {
                persist(next); // Persist the request ID immediately, before any status request.
                return next;
            }
        } finally {
            synchronized (lock) { submissionsInFlight.remove(submitting.id); }
        }
    }

    /** Restores/query only: this method never calls submit, even for UNKNOWN or FAILED jobs. */
    public Job resume(String jobId) throws IOException, TryOnException {
        Job current;
        synchronized (lock) {
            current = requireJob(jobId);
            // A previous durable write can fail after receiving a terminal response or before
            // receiving any request ID. Retry that write before returning the in-memory snapshot.
            // This recovery never submits or queries a provider.
            if (pendingWrites.containsKey(current.id)) persist(current);
            if (current.isTerminal() || !current.hasKnownRequest()) return current;
            if (!current.gatewayId.equals(gateway.id())) {
                throw new TryOnException("GATEWAY_CHANGED", "请恢复原服务配置后查询此任务。");
            }
        }
        TryOnGateway.Progress progress;
        try {
            progress = gateway.getStatus(current.providerRequestId);
            if (progress == null) throw new IllegalStateException("Missing progress response");
        } catch (GatewayException exception) {
            synchronized (lock) {
                Job latest = requireJob(jobId);
                if (!latest.isTerminal()) persist(latest.withError(exception.code, exception.getMessage(), clock.getAsLong()));
                return latest.isTerminal() ? latest : requireJob(jobId);
            }
        } catch (RuntimeException exception) {
            synchronized (lock) {
                Job latest = requireJob(jobId);
                if (!latest.isTerminal()) persist(latest.withError("STATUS_UNAVAILABLE",
                        "暂时无法查询，稍后继续查询原任务即可。", clock.getAsLong()));
                return latest.isTerminal() ? latest : requireJob(jobId);
            }
        }
        synchronized (lock) {
            Job next = requireJob(jobId).withProgress(progress, clock.getAsLong());
            persist(next);
            return next;
        }
    }

    /** The caller must finish a verified private-file download before recording its path. */
    public Job recordResultFile(String jobId, String path) throws IOException, TryOnException {
        synchronized (lock) {
            Job current = requireJob(jobId);
            if (current.state != JobState.SUCCEEDED) {
                throw new TryOnException("RESULT_NOT_READY", "试穿结果尚未生成。");
            }
            Job next = current.withResultFile(path, clock.getAsLong());
            persist(next);
            return next;
        }
    }

    private Job existingFor(Confirmation confirmation) throws IOException, TryOnException {
        if (confirmation == null || confirmation.issuer != this) {
            throw new TryOnException("CONFIRMATION_REQUIRED", "请在试穿页面确认本次生成。");
        }
        // Reusing the same confirmation is safe, including after edits to the current draft.
        if (confirmation.jobId != null) return requireJob(confirmation.jobId);
        Draft current = requireDraft(confirmation.draft.id);
        checkRevision(current, confirmation.draft.revision);
        if (!current.personAssetId.equals(confirmation.draft.personAssetId)
                || !current.garmentAssetId.equals(confirmation.draft.garmentAssetId)) {
            throw new TryOnException("DRAFT_CHANGED", "图片已变化，请重新查看并确认。");
        }
        checkReviewedAsset(confirmation.person, requireAsset(current.personAssetId));
        checkReviewedAsset(confirmation.garment, requireAsset(current.garmentAssetId));
        // Survives another UI review and process restarts. A new paid attempt requires a new draft
        // revision plus human confirmation; there is deliberately no implicit retry operation.
        for (Job job : allJobs()) {
            if (job.draftId.equals(current.id) && job.draftRevision == current.revision) {
                confirmation.jobId = job.id;
                return recoverInterrupted(job);
            }
        }
        return null;
    }

    private Draft requireDraft(String id) throws IOException, TryOnException {
        Draft draft = id == null ? null : jobs.getDraft(id);
        if (draft == null) throw new TryOnException("DRAFT_NOT_FOUND", "未找到试穿草稿。");
        return draft;
    }

    private Asset requireAsset(String id) throws IOException, TryOnException {
        Asset asset = id == null ? null : assets.get(id);
        if (asset == null) throw new TryOnException("ASSET_NOT_FOUND", "请先导入人物图和服装图。");
        if (!asset.mimeType.equals("image/jpeg") && !asset.mimeType.equals("image/png")
                && !asset.mimeType.equals("image/webp")) {
            throw new TryOnException("UNSUPPORTED_IMAGE", "请选择 JPG、PNG 或 WebP 图片。");
        }
        return asset;
    }

    private Job requireJob(String id) throws IOException, TryOnException {
        Job job = id == null ? null : pendingWrites.containsKey(id) ? pendingWrites.get(id) : jobs.getJob(id);
        if (job == null) throw new TryOnException("JOB_NOT_FOUND", "未找到试穿任务。");
        return recoverInterrupted(job);
    }

    private Job recoverInterrupted(Job job) throws IOException {
        if (job.state == JobState.SUBMITTING && !submissionsInFlight.contains(job.id)) {
            Job recovered = job.unknown("SUBMISSION_INTERRUPTED",
                    "上次提交结果未知，请核对供应商记录；不会自动重新生成。", clock.getAsLong());
            persist(recovered);
            return recovered;
        }
        return job;
    }

    private List<Job> allJobs() throws IOException {
        Map<String, Job> all = new LinkedHashMap<>();
        for (Job job : jobs.listJobs()) all.put(job.id, job);
        all.putAll(pendingWrites);
        return new ArrayList<>(all.values());
    }

    private void persist(Job job) throws IOException {
        try {
            jobs.saveJob(job);
            pendingWrites.remove(job.id);
        } catch (IOException exception) {
            pendingWrites.put(job.id, job);
            throw exception;
        }
    }

    private static void checkRevision(Draft draft, long revision) throws TryOnException {
        if (draft.revision != revision) {
            throw new TryOnException("DRAFT_CHANGED", "草稿已变化，请重新查看并确认。");
        }
    }

    private static void checkReviewedAsset(Asset reviewed, Asset current) throws TryOnException {
        if (!reviewed.sha256.equals(current.sha256) || !reviewed.mimeType.equals(current.mimeType)
                || !reviewed.localPath.equals(current.localPath) || reviewed.byteCount != current.byteCount
                || reviewed.width != current.width || reviewed.height != current.height) {
            throw new TryOnException("ASSET_CHANGED", "图片内容已变化，请重新导入并确认。");
        }
    }

    /** A UI capability: deliberately has no public constructor or string/token deserializer. */
    public static final class Confirmation {
        public final Draft draft;
        private final TryOnService issuer;
        private final Asset person;
        private final Asset garment;
        private String jobId;

        private Confirmation(TryOnService issuer, Draft draft, Asset person, Asset garment) {
            this.issuer = issuer;
            this.draft = draft;
            this.person = person;
            this.garment = garment;
        }
    }
}
