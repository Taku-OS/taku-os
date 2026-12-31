package org.agentos.assistant;

import android.app.usage.StorageStats;
import android.app.usage.StorageStatsManager;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Process;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.agentos.lab.SensitiveActionConfirmation;
import org.agentos.lab.WorkspaceAccess;
import org.json.JSONArray;
import org.json.JSONObject;

/** PackageManager, StorageStatsManager and App Permission Center remain the only sources of truth. */
final class AppsStore {
    interface Source {
        List<AppsLogic.App> apps() throws Exception;
        JSONObject details(String pkg) throws Exception;
        JSONObject permissions(String pkg) throws Exception;
        JSONObject resolve(String action, JSONObject input) throws Exception;
        JSONObject launch(JSONObject input) throws Exception;
        JSONObject setTaku(AppsLogic.Change change, String identity) throws Exception;
        JSONObject androidPermission(JSONObject input) throws Exception;
    }
    static JSONObject call(Context context, String method, JSONObject input) throws Exception {
        return call(new Device(context), method, input);
    }
    static JSONObject call(Source source, String method, JSONObject input) throws Exception {
        Map<String, Object> fields = fields(input);
        AppsLogic.fields(method, fields);
        if (AppsLogic.MUTATIONS.contains(method) || "consume_permission_voucher".equals(method)) requireConfirmation(input);
        return switch (method) {
            case "list" -> {
                AppsLogic.Query query = AppsLogic.query(fields);
                AppsLogic.Page page = AppsLogic.list(source.apps(), query);
                JSONArray apps = new JSONArray(); for (AppsLogic.App app : page.apps()) apps.put(item(app));
                yield new JSONObject().put("total", page.total()).put("offset", query.offset()).put("limit", query.limit())
                        .put("nextOffset", page.nextOffset() == null ? JSONObject.NULL : page.nextOffset())
                        .put("scope", query.scope()).put("sort", query.sort()).put("apps", apps);
            }
            case "details" -> source.details(AppsLogic.packageName(input.opt("packageName")));
            case "permissions" -> source.permissions(AppsLogic.packageName(input.opt("packageName")));
            case "launch" -> source.launch(input);
            case "resolve_action" -> source.resolve(input.getString("action"), input);
            case "set_permission", "revoke_permission", "consume_permission_voucher" -> change(source, method, input);
            default -> throw new IllegalArgumentException("APPS_ACTION_UNSUPPORTED");
        };
    }
    private static JSONObject change(Source source, String method, JSONObject input) throws Exception {
        String action = method.equals("consume_permission_voucher") ? input.optString("action") : method;
        if (!AppsLogic.MUTATIONS.contains(action)) throw new IllegalArgumentException("APPS_ACTION_UNSUPPORTED");
        AppsLogic.Change change = AppsLogic.change(action, fields(input));
        JSONObject resolved = source.resolve(action, input);
        if (!(input.opt("appIdentity") instanceof String identity) || !identity.equals(resolved.getString("appIdentity")))
            throw new IllegalArgumentException("APP_CHANGED");
        if (method.equals("consume_permission_voucher")) {
            if (!change.target().equals("android")) throw new IllegalArgumentException("INVALID_TARGET");
            consumeConfirmation(action, change, identity, input);
            return resolved.put("authorized", true).put("action", action).put("state", change.state())
                    .put("permission", change.permission()).put("target", "android");
        }
        if (change.target().equals("android")) {
            // Broker re-enters consume_permission_voucher before pm. No side effect happens here.
            return source.androidPermission(new JSONObject(input.toString()).put("action", action));
        }
        consumeConfirmation(action, change, identity, input);
        return source.setTaku(change, identity);
    }
    private static void requireConfirmation(JSONObject input) {
        JSONObject confirmation = input.optJSONObject("confirmation");
        if (confirmation == null || confirmation.optString("voucher").isEmpty()) throw new IllegalArgumentException("APPS_CONFIRMATION_REQUIRED");
    }
    static void consumeConfirmation(String action, AppsLogic.Change change, String identity, JSONObject input) throws Exception {
        JSONObject confirmation = input.getJSONObject("confirmation");
        String decision = SensitiveActionConfirmation.appsPermissionDecision(action, change.packageName(), change.target(),
                change.target().equals("android") ? change.permission() : change.scope(), change.state(), identity);
        if (!UiConfirmationVouchers.consume(confirmation.optString("key"), confirmation.optString("threadId"),
                confirmation.optString("turnId"), decision, confirmation.optString("voucher")))
            throw new IllegalArgumentException("APPS_CONFIRMATION_REQUIRED");
    }
    static Map<String, Object> fields(JSONObject input) throws Exception {
        Map<String, Object> out = new LinkedHashMap<>();
        for (var keys = input.keys(); keys.hasNext();) { String key = keys.next(); out.put(key, input.get(key)); }
        return out;
    }
    static JSONObject item(AppsLogic.App app) throws Exception {
        return new JSONObject().put("packageName", app.packageName()).put("appName", app.appName())
                .put("versionName", app.versionName() == null ? JSONObject.NULL : app.versionName()).put("versionCode", app.versionCode())
                .put("isSystem", app.isSystem()).put("isUpdatedSystemApp", app.isUpdatedSystemApp()).put("enabled", app.enabled())
                .put("suspended", app.suspended()).put("launchable", app.launchable()).put("firstInstallTimeMs", app.firstInstallTimeMs())
                .put("lastUpdateTimeMs", app.lastUpdateTimeMs()).put("uid", app.uid());
    }
    static final class Device implements Source {
        final Context context;
        final PackageManager pm;
        Device(Context context) { this.context = context; pm = context.getPackageManager(); }
        PackageInfo installed(String pkg) throws Exception {
            AppsLogic.packageName(pkg);
            try {
                PackageInfo info = pm.getPackageInfo(pkg, PackageManager.GET_PERMISSIONS | PackageManager.GET_SIGNING_CERTIFICATES
                        | PackageManager.MATCH_DISABLED_COMPONENTS);
                if (info.applicationInfo == null || (info.applicationInfo.flags & ApplicationInfo.FLAG_INSTALLED) == 0)
                    throw new IOException("APP_NOT_FOUND");
                return info;
            } catch (PackageManager.NameNotFoundException missing) { throw new IOException("APP_NOT_FOUND"); }
        }
        AppsLogic.App app(PackageInfo info) {
            ApplicationInfo ai = info.applicationInfo;
            int setting = pm.getApplicationEnabledSetting(info.packageName);
            boolean enabled = setting == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT ? ai.enabled
                    : setting == PackageManager.COMPONENT_ENABLED_STATE_ENABLED;
            CharSequence label = pm.getApplicationLabel(ai);
            return new AppsLogic.App(info.packageName, label == null ? info.packageName : label.toString(), info.versionName,
                    info.getLongVersionCode(), (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0,
                    (ai.flags & ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0, enabled, (ai.flags & ApplicationInfo.FLAG_SUSPENDED) != 0,
                    launcher(info.packageName) != null, info.firstInstallTime, info.lastUpdateTime, ai.uid);
        }
        Intent launcher(String pkg) { return pm.getLaunchIntentForPackage(pkg); }
        @Override public List<AppsLogic.App> apps() {
            List<AppsLogic.App> rows = new ArrayList<>();
            for (PackageInfo info : pm.getInstalledPackages(PackageManager.MATCH_DISABLED_COMPONENTS)) {
                if (info.applicationInfo != null && (info.applicationInfo.flags & ApplicationInfo.FLAG_INSTALLED) != 0) {
                    try { rows.add(app(info)); } catch (IllegalArgumentException removed) { /* Package disappeared during enumeration. */ }
                }
            }
            return rows;
        }
        @Override public JSONObject details(String pkg) throws Exception {
            PackageInfo info = installed(pkg); ApplicationInfo ai = info.applicationInfo;
            JSONObject permissions = AppsPermissions.runtime(context, info);
            Intent launcher = launcher(pkg);
            return item(app(info)).put("targetSdkVersion", ai.targetSdkVersion).put("minSdkVersion", ai.minSdkVersion)
                    .put("launchActivity", launcher == null || launcher.getComponent() == null ? JSONObject.NULL : launcher.getComponent().flattenToString())
                    .put("sourceDir", nullable(ai.sourceDir)).put("dataDir", nullable(ai.dataDir)).put("storageStats", storage(info))
                    .put("runtimePermissionsSummary", permissions.getJSONObject("summary"))
                    .put("takuPermissions", AppsPermissions.taku(context, info)).put("appIdentity", AppsPermissions.identity(info));
        }
        private JSONObject storage(PackageInfo info) throws Exception {
            try {
                StorageStatsManager manager = context.getSystemService(StorageStatsManager.class);
                if (manager == null) return unavailable("StorageStatsManager unavailable");
                StorageStats stats = manager.queryStatsForPackage(info.applicationInfo.storageUuid == null ? android.os.storage.StorageManager.UUID_DEFAULT : info.applicationInfo.storageUuid, info.packageName, Process.myUserHandle());
                // dataBytes includes cacheBytes. Do not double-count cache in totalBytes.
                return new JSONObject().put("available", true).put("appBytes", stats.getAppBytes()).put("dataBytes", stats.getDataBytes())
                        .put("cacheBytes", stats.getCacheBytes()).put("totalBytes", Math.addExact(stats.getAppBytes(), stats.getDataBytes()));
            } catch (SecurityException | PackageManager.NameNotFoundException | IOException | IllegalStateException | UnsupportedOperationException | ArithmeticException unavailable) {
                return unavailable(unavailable.getClass().getSimpleName());
            }
        }
        @Override public JSONObject permissions(String pkg) throws Exception {
            PackageInfo info = installed(pkg);
            return new JSONObject().put("packageName", pkg).put("uid", info.applicationInfo.uid).put("appIdentity", AppsPermissions.identity(info))
                    .put("runtimePermissions", AppsPermissions.runtime(context, info)).put("takuPermissions", AppsPermissions.taku(context, info));
        }
        @Override public JSONObject resolve(String action, JSONObject input) throws Exception {
            if (!action.equals("launch") && !AppsLogic.MUTATIONS.contains(action)) throw new IllegalArgumentException("APPS_ACTION_UNSUPPORTED");
            PackageInfo info = installed(AppsLogic.packageName(input.opt("packageName"))); AppsLogic.App app = app(info);
            JSONObject resolved = new JSONObject().put("packageName", app.packageName()).put("appName", app.appName())
                    .put("uid", app.uid()).put("userId", app.uid() / 100000).put("appIdentity", AppsPermissions.identity(info));
            if (action.equals("launch")) {
                AppsLogic.launchable(app); allowed(app.packageName());
                Intent intent = launcher(app.packageName());
                if (intent == null || intent.getComponent() == null) throw new IOException("APP_NOT_LAUNCHABLE");
                return resolved.put("launchActivity", intent.getComponent().flattenToString());
            }
            AppsLogic.Change change = AppsLogic.change(action, fields(input));
            AppsPermissions.validateChange(context, info, app, change);
            return resolved;
        }
        @Override public JSONObject launch(JSONObject input) throws Exception {
            JSONObject resolved = resolve("launch", input);
            if (input.has("appIdentity") && !input.getString("appIdentity").equals(resolved.getString("appIdentity"))
                    || input.has("launchActivity") && !input.getString("launchActivity").equals(resolved.getString("launchActivity")))
                throw new IOException("APP_CHANGED");
            Intent intent = launcher(resolved.getString("packageName"));
            if (intent == null || intent.getComponent() == null || !intent.getComponent().flattenToString().equals(resolved.getString("launchActivity")))
                throw new IOException("APP_NOT_LAUNCHABLE");
            allowed(resolved.getString("packageName"));
            try { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); }
            catch (ActivityNotFoundException unavailable) { throw new IOException("APP_NOT_LAUNCHABLE"); }
            return new JSONObject().put("launched", true).put("packageName", resolved.getString("packageName"))
                    .put("appName", resolved.getString("appName")).put("launchActivity", resolved.getString("launchActivity"));
        }
        private void allowed(String pkg) throws Exception {
            JSONArray blocked = WorkspaceAccess.read(WorkspaceAccess.POLICY_FILE).getJSONArray("blockedPackages");
            for (int i = 0; i < blocked.length(); i++) if (pkg.equals(blocked.getString(i))) throw new IOException("APP_NOT_ALLOWED");
        }
        @Override public JSONObject setTaku(AppsLogic.Change change, String identity) throws Exception { return AppsPermissions.setTaku(context, change, identity); }
        @Override public JSONObject androidPermission(JSONObject input) throws Exception {
            return NativeClient.exchange(new JSONObject().put("op", "appsRuntimePermission").put("arguments", input));
        }
    }
    static Object nullable(Object value) { return value == null ? JSONObject.NULL : value; }
    private static JSONObject unavailable(String reason) throws Exception { return new JSONObject().put("available", false).put("reason", reason); }
    private AppsStore() {}
}
