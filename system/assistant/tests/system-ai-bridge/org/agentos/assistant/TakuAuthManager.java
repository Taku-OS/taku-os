package org.agentos.assistant;

import android.content.Context;
import org.json.JSONObject;

/** A phone that never signed in to a Taku account. */
final class TakuAuthManager {
    static TakuAuthManager get(Context context) { return new TakuAuthManager(); }
    JSONObject status() throws Exception { return new JSONObject().put("authState", "signed_out"); }
}
