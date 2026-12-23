// SPDX-License-Identifier: Apache-2.0
package org.agentos.assistant;

import android.content.Context;
import java.io.IOException;

interface TakuAccountClient {
    String DEFAULT_WORKER_URL = "https://offline.invalid";
}

final class TakuAuthManager {
    private static final TakuAuthManager INSTANCE = new TakuAuthManager();
    String owner = "fixture-owner";
    String token = "fixture-session";
    boolean changeOwnerOnRead;
    IOException tokenFailure;
    int reads;

    static TakuAuthManager get(Context context) { return INSTANCE; }

    String getLocalAccountSubject() throws IOException {
        if (owner == null) throw new IOException("private session details");
        return owner;
    }

    String getValidAccessToken(boolean forceRefresh) throws Exception {
        assert !forceRefresh;
        reads++;
        if (changeOwnerOnRead) owner = "another-owner";
        if (tokenFailure != null) throw tokenFailure;
        return token;
    }
}
