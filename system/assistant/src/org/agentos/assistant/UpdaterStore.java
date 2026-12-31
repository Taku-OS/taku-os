package org.agentos.assistant;

import android.content.Context;
import android.os.Build;
import org.json.JSONObject;

final class UpdaterStore {
    static JSONObject call(Context context, String method, JSONObject input) throws Exception {
        UpdaterLogic.validate(method, P3AppStatus.fields(input));
        JSONObject os = new JSONObject();
        for (var field : UpdaterLogic.os(new Device()).entrySet()) os.put(field.getKey(), P3AppStatus.nullable(field.getValue()));
        return new JSONObject().put("os", os).put("updaterApp", P3AppStatus.read(context, "org.lineageos.updater"))
                .put("otaState", new JSONObject().put("updateCheckTriggered", false).put("pendingUpdatesAvailable", false)
                        .put("reason", UpdaterLogic.OTA_REASON));
    }
    private static final class Device implements UpdaterLogic.Source {
        @Override public String property(String name) {
            try { return (String) Class.forName("android.os.SystemProperties").getMethod("get", String.class).invoke(null, name); }
            catch (ReflectiveOperationException | RuntimeException unavailable) { return null; }
        }
        @Override public String androidRelease() { return Build.VERSION.RELEASE; }
        @Override public int sdkInt() { return Build.VERSION.SDK_INT; }
        @Override public String fingerprint() { return Build.FINGERPRINT; }
        @Override public String device() { return Build.DEVICE; }
    }
    private UpdaterStore() {}
}
