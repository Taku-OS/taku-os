package org.agentos.assistant;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.PermissionInfo;
import android.content.pm.Signature;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/** Read-only permission peeks and exact, confirmed changes to the existing permission policy. */
final class AppsPermissions {
    private static final List<String> SCOPES = List.of("memory.read", "memory.write", "taku.control", "taku.root", "taku.agent.invoke");
    static String identity(PackageInfo info) throws Exception {
        List<String> signers = new ArrayList<>();
        if (info.signingInfo != null) {
            Signature[] signatures = info.signingInfo.getApkContentsSigners();
            if (signatures != null) for (Signature signature : signatures) signers.add(signature.toCharsString());
        }
        signers.sort(Comparator.naturalOrder());
        String value = info.packageName + "\0" + info.applicationInfo.uid + "\0" + info.firstInstallTime + "\0"
                + info.lastUpdateTime + "\0" + info.getLongVersionCode() + "\0" + String.join("\0", signers);
        byte[] bytes = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        StringBuilder hex = new StringBuilder();
        for (byte b : bytes) hex.append(Character.forDigit((b >>> 4) & 15, 16)).append(Character.forDigit(b & 15, 16));
        return hex.toString();
    }
    static JSONObject runtime(Context context, PackageInfo info) throws Exception {
        PackageManager pm = context.getPackageManager();
        JSONArray permissions = new JSONArray(), unknown = new JSONArray(); int granted = 0, denied = 0;
        if (info.requestedPermissions != null) for (int i = 0; i < info.requestedPermissions.length; i++) {
            String name = info.requestedPermissions[i]; PermissionInfo permission;
            try { permission = pm.getPermissionInfo(name, 0); }
            catch (PackageManager.NameNotFoundException unavailable) { unknown.put(name); continue; }
            if ((permission.protectionLevel & PermissionInfo.PROTECTION_MASK_BASE) != PermissionInfo.PROTECTION_DANGEROUS) continue;
            boolean allowed = pm.checkPermission(name, info.packageName) == PackageManager.PERMISSION_GRANTED;
            if (allowed) granted++; else denied++;
            Object requestedFlags = info.requestedPermissionsFlags != null && i < info.requestedPermissionsFlags.length
                    ? info.requestedPermissionsFlags[i] : JSONObject.NULL;
            // Public SDK cannot inspect system-fixed/policy-fixed permission flags. Unknown is not true.
            permissions.put(new JSONObject().put("name", name).put("granted", allowed).put("protectionLevel", permission.protectionLevel)
                    .put("group", AppsStore.nullable(permission.group)).put("revocable", JSONObject.NULL).put("requestedFlags", requestedFlags));
        }
        return new JSONObject().put("permissions", permissions).put("summary", new JSONObject().put("granted", granted).put("denied", denied)
                .put("total", granted + denied).put("complete", unknown.length() == 0))
                .put("unresolvedPermissions", unknown).put("permissionFlagsAvailable", false)
                .put("reason", "Public SDK does not expose system-fixed/policy-fixed flags; revocable is unknown. requestedFlags are PackageInfo flags, not policy flags.");
    }
    static JSONObject taku(Context context, PackageInfo info) throws Exception {
        int uid = info.applicationInfo.uid;
        JSONObject verdicts = new JSONObject(); boolean available = true;
        for (String scope : SCOPES) {
            JSONObject verdict = AppPermissionProvider.checkLocal(context, uid, scope, false);
            if (verdict.optString("by").equals("error:fail_closed")) available = false;
            verdicts.put(scope, verdict);
        }
        boolean trusted = AppPermissionCatalog.isTrustedSubject(context, uid, "taku.control");
        JSONObject result = new JSONObject().put("available", available).put("trusted", trusted)
                .put("platformSigned", AppPermissionCatalog.isPlatformSigned(context.getPackageManager(), info.packageName))
                .put("scopes", verdicts).put("mode", trusted ? "trusted" : JSONObject.NULL)
                .put("override", JSONObject.NULL);
        if (!trusted) {
            try {
                JSONObject snapshot = NativeClient.exchange(new JSONObject().put("op", "appPermissions").put("action", "snapshot")
                        .put("installedApps", AppPermissionCatalog.collectExternalApps(context)).put("query", info.packageName));
                result.put("mode", snapshot.getString("mode"));
                JSONArray apps = snapshot.getJSONArray("apps");
                for (int i = 0; i < apps.length(); i++) {
                    JSONObject entry = apps.getJSONObject(i);
                    if (info.packageName.equals(entry.optString("packageName"))) result.put("override", entry);
                }
            } catch (Exception unavailable) { result.put("available", false).put("reason", "TAKU_PERMISSIONS_UNAVAILABLE"); }
        }
        return result;
    }
    static void validateChange(Context context, PackageInfo info, AppsLogic.App app, AppsLogic.Change change) throws Exception {
        PackageManager pm = context.getPackageManager(); String[] packages = pm.getPackagesForUid(app.uid());
        AppsLogic.mutable(app, AppPermissionCatalog.isPlatformSigned(pm, app.packageName()), packages == null || packages.length != 1);
        if (change.target().equals("taku")) {
            if (!AppPermissionCatalog.isManagedApp(context, app.uid(), app.packageName())) throw new IOException("PERMISSION_MODIFICATION_DENIED");
            return;
        }
        AppsLogic.declared(info.requestedPermissions, change.permission());
        PermissionInfo permission;
        try { permission = pm.getPermissionInfo(change.permission(), 0); }
        catch (PackageManager.NameNotFoundException missing) { throw new IOException("PERMISSION_NOT_RUNTIME"); }
        AppsLogic.runtime((permission.protectionLevel & PermissionInfo.PROTECTION_MASK_BASE) == PermissionInfo.PROTECTION_DANGEROUS,
                info.applicationInfo.targetSdkVersion);
    }
    static JSONObject setTaku(Context context, AppsLogic.Change change, String expectedIdentity) throws Exception {
        PackageInfo pinned;
        try { pinned = context.getPackageManager().getPackageInfo(change.packageName(), PackageManager.GET_SIGNING_CERTIFICATES
                | PackageManager.GET_PERMISSIONS | PackageManager.MATCH_DISABLED_COMPONENTS); }
        catch (PackageManager.NameNotFoundException removed) { throw new IOException("APP_NOT_FOUND"); }
        if (pinned.applicationInfo == null || (pinned.applicationInfo.flags & android.content.pm.ApplicationInfo.FLAG_INSTALLED) == 0)
            throw new IOException("APP_NOT_FOUND");
        if (!identity(pinned).equals(expectedIdentity)) throw new IOException("APP_CHANGED");
        JSONObject descriptor = AppPermissionCatalog.toAppDescriptor(context.getPackageManager(), pinned);
        if (descriptor == null) throw new IOException("PERMISSION_MODIFICATION_DENIED");
        // origin=ui is justified only by AppsStore's successfully consumed provider-side voucher.
        JSONObject request = new JSONObject().put("op", "appPermissions").put("action", "setScope").put("origin", "ui")
                .put("packageName", change.packageName()).put("scope", change.scope())
                .put("installedApps", new JSONArray().put(descriptor));
        if (change.state().equals("default")) request.put("state", "default");
        else request.put("allowed", change.state().equals("allow"));
        JSONObject snapshot = NativeClient.exchange(request);
        JSONArray apps = snapshot.getJSONArray("apps"); JSONObject actual = null;
        for (int i = 0; i < apps.length(); i++) if (change.packageName().equals(apps.getJSONObject(i).optString("packageName"))) actual = apps.getJSONObject(i);
        if (actual == null) throw new IOException("PERMISSION_UPDATE_NOT_VERIFIED");
        JSONObject overrides = actual.getJSONObject("scopeOverrides");
        if (!change.state().equals(overrides.getString(change.scope()))) throw new IOException("PERMISSION_UPDATE_NOT_VERIFIED");
        return new JSONObject().put("packageName", change.packageName()).put("target", "taku").put("scope", change.scope())
                .put("state", change.state()).put("verified", true).put("mode", snapshot.getString("mode"))
                .put("allowed", actual.getJSONObject("effectiveScopes").getBoolean(change.scope())).put("override", actual);
    }
    private AppsPermissions() {}
}
