// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.domain;

/** The paid POST and safe status GET are deliberately separate operations. */
public interface TryOnGateway {
    String id();

    /** Local validation only: must not submit a job or perform a billable request. */
    void validateConfiguration() throws GatewayException;

    /** Submits exactly one output using the fixed MVP model parameters; never retries a POST. */
    Submission submit(Asset person, Asset garment) throws GatewayException;

    /** Queries only the existing request ID; must never create another generation. */
    Progress getStatus(String requestId) throws GatewayException;

    final class Submission {
        public final String requestId;

        public Submission(String requestId) {
            this.requestId = Asset.required(requestId, "requestId");
        }
    }

    final class Progress {
        public final JobState state;
        public final String resultUrl;
        public final String errorCode;
        public final String errorMessage;

        public Progress(JobState state, String resultUrl, String errorCode, String errorMessage) {
            if (state == null || state == JobState.SUBMITTING || state == JobState.SUBMISSION_UNKNOWN) {
                throw new IllegalArgumentException("Invalid provider progress state");
            }
            if (state == JobState.SUCCEEDED) Asset.required(resultUrl, "resultUrl");
            this.state = state;
            this.resultUrl = resultUrl;
            this.errorCode = errorCode;
            this.errorMessage = errorMessage;
        }
    }
}
