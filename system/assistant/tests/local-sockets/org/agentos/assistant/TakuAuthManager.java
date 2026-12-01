package org.agentos.assistant;

import android.content.Context;

final class TakuAuthManager {
    static int lookups, tokenCalls;
    static boolean forced;
    static TakuAuthManager get(Context context) { lookups++; return new TakuAuthManager(); }
    String getValidAccessToken(boolean forceRefresh) {
        tokenCalls++;
        forced = forceRefresh;
        return "fixture-access-token";
    }
}
