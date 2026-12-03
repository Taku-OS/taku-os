// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.domain;

/** Immutable, persistable snapshot. Contains no credentials or assistant task state. */
public final class Job {
    public final String id;
    public final String draftId;
    public final long draftRevision;
    public final String personAssetId;
    public final String garmentAssetId;
    public final String gatewayId;
    public final JobState state;
    public final String providerRequestId;
    public final String resultUrl;
    public final String resultLocalPath;
    public final String errorCode;
    public final String errorMessage;
    public final long createdAt;
    public final long updatedAt;

    public Job(String id, String draftId, long draftRevision, String personAssetId,
               String garmentAssetId, String gatewayId, JobState state,
               String providerRequestId, String resultUrl, String resultLocalPath,
               String errorCode, String errorMessage, long createdAt, long updatedAt) {
        this.id = Asset.required(id, "id");
        this.draftId = Asset.required(draftId, "draftId");
        if (draftRevision < 1) throw new IllegalArgumentException("draftRevision must be positive");
        this.draftRevision = draftRevision;
        this.personAssetId = Asset.required(personAssetId, "personAssetId");
        this.garmentAssetId = Asset.required(garmentAssetId, "garmentAssetId");
        this.gatewayId = Asset.required(gatewayId, "gatewayId");
        if (state == null) throw new IllegalArgumentException("state is required");
        if (providerRequestId != null && providerRequestId.trim().isEmpty()) {
            throw new IllegalArgumentException("Empty providerRequestId");
        }
        if ((state == JobState.QUEUED || state == JobState.RUNNING || state == JobState.SUCCEEDED)
                && providerRequestId == null) {
            throw new IllegalArgumentException("Accepted jobs require a providerRequestId");
        }
        if (state == JobState.SUCCEEDED) Asset.required(resultUrl, "resultUrl");
        this.state = state;
        this.providerRequestId = providerRequestId;
        this.resultUrl = resultUrl;
        this.resultLocalPath = resultLocalPath;
        this.errorCode = errorCode;
        this.errorMessage = errorMessage;
        this.createdAt = createdAt;
        this.updatedAt = updatedAt;
    }

    public static Job submitting(String id, Draft draft, String gatewayId, long now) {
        return new Job(id, draft.id, draft.revision, draft.personAssetId, draft.garmentAssetId,
                gatewayId, JobState.SUBMITTING, null, null, null, null, null, now, now);
    }

    public boolean hasKnownRequest() { return providerRequestId != null; }
    public boolean isTerminal() { return state.isTerminal(); }

    public Job accepted(String requestId, long now) {
        return copy(JobState.QUEUED, Asset.required(requestId, "requestId"), null, null, null, null, now);
    }

    public Job unknown(String code, String message, long now) {
        if (hasKnownRequest()) throw new IllegalStateException("Known requests must be resumed by ID");
        return copy(JobState.SUBMISSION_UNKNOWN, null, null, null, code, message, now);
    }

    public Job failed(String code, String message, long now) {
        return copy(JobState.FAILED, providerRequestId, null, null, code, message, now);
    }

    public Job withProgress(TryOnGateway.Progress progress, long now) {
        if (!hasKnownRequest()) throw new IllegalStateException("Cannot poll a job without a request ID");
        if (isTerminal()) return this;
        // Concurrent GETs can arrive out of order. Never turn RUNNING back into QUEUED.
        if (state == JobState.RUNNING && progress.state == JobState.QUEUED) return this;
        return copy(progress.state, providerRequestId, progress.resultUrl, null,
                progress.errorCode, progress.errorMessage, now);
    }

    public Job withError(String code, String message, long now) {
        return copy(state, providerRequestId, resultUrl, resultLocalPath, code, message, now);
    }

    public Job withResultFile(String path, long now) {
        if (state != JobState.SUCCEEDED) throw new IllegalStateException("Job has not succeeded");
        return copy(state, providerRequestId, resultUrl, Asset.required(path, "path"), null, null, now);
    }

    private Job copy(JobState next, String requestId, String url, String localPath,
                     String code, String message, long now) {
        return new Job(id, draftId, draftRevision, personAssetId, garmentAssetId, gatewayId,
                next, requestId, url, localPath, code, message, createdAt, now);
    }
}
