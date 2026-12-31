package org.agentos.assistant;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import java.util.LinkedHashMap;
import java.util.Map;
import org.json.JSONObject;

/** Live package facts shared by the three system utilities. No cached installation assumptions. */
final class P3AppStatus {
    static JSONObject read(Context context, String pkg) throws Exception {
        JSONObject result = new JSONObject().put("packageName", pkg);
        try {
            PackageManager pm = context.getPackageManager();
            PackageInfo info = pm.getPackageInfo(pkg, 0);
            int enabled = pm.getApplicationEnabledSetting(pkg);
            return result.put("installed", true).put("enabled", enabled == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                    || enabled == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT && pm.getApplicationInfo(pkg, 0).enabled)
                    .put("versionName", nullable(info.versionName)).put("versionCode", info.getLongVersionCode());
        } catch (PackageManager.NameNotFoundException absent) {
            return result.put("installed", false).put("enabled", false).put("versionName", JSONObject.NULL).put("versionCode", JSONObject.NULL);
        }
    }
    static Map<String, Object> fields(JSONObject input) throws Exception {
        Map<String, Object> fields = new LinkedHashMap<>();
        for (var keys = input.keys(); keys.hasNext();) { String key = keys.next(); fields.put(key, input.get(key)); }
        return fields;
    }
    static Object nullable(Object value) { return value == null ? JSONObject.NULL : value; }
    private P3AppStatus() {}
}
