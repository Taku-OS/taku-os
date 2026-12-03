// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.domain;

/** Image-provider job state, independent of an assistant execution or its cancellation. */
public enum JobState {
    SUBMITTING, SUBMISSION_UNKNOWN, QUEUED, RUNNING, SUCCEEDED, FAILED;

    public boolean isTerminal() {
        return this == SUCCEEDED || this == FAILED;
    }
}
