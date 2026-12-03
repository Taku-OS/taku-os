// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.data;

import java.util.concurrent.ConcurrentHashMap;
import org.taku.tryon.domain.*;

/** Only selected by the separately identified mock build. Does not perform HTTP. */
public final class MockTryOnGateway implements TryOnGateway {
    private final ConcurrentHashMap<String, Integer> polls = new ConcurrentHashMap<>();
    public String id() { return "mock-fashn-v1.6"; }
    public void validateConfiguration() {}
    public Submission submit(Asset person, Asset garment) { return new Submission("mock-" + person.id); }
    public Progress getStatus(String id) {
        int count = polls.merge(id, 1, Integer::sum);
        if (count == 1) return new Progress(JobState.RUNNING, null, null, null);
        return new Progress(JobState.SUCCEEDED, "mock:" + id.substring(5), null, null);
    }
}
