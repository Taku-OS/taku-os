// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.domain;

import java.io.IOException;
import java.util.List;

/** Thread-safe durable storage. save methods must complete the write before returning. */
public interface JobStore {
    Draft getDraft(String id) throws IOException;
    void saveDraft(Draft draft) throws IOException;
    Job getJob(String id) throws IOException;
    void saveJob(Job job) throws IOException;
    List<Job> listJobs() throws IOException;
}
