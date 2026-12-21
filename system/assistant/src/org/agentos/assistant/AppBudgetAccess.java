package org.agentos.assistant;

import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import java.util.HashSet;
import java.util.Set;
import org.agentos.lab.WorkspaceAccess;
import org.json.JSONObject;

/** A validated snapshot of the device-wide workspace policy. No app usage crosses users. */
record AppBudgetAccess(long revision, Set<String> blocked) {
    static final String OWNER_QUERY = "internal/appBudgetAccess";
    static final AppBudgetAccess UNAVAILABLE = new AppBudgetAccess(-1, Set.of());

    static AppBudgetAccess parse(JSONObject policy) throws Exception {
        var packages = policy.getJSONArray("blockedPackages");
        Set<String> blocked = new HashSet<>();
        for (int i = 0; i < packages.length(); i++) blocked.add(packages.getString(i));
        long revision = policy.getLong("revision");
        if (revision < 0) throw new IllegalArgumentException("INVALID_WORKSPACE_POLICY");
        return new AppBudgetAccess(revision, Set.copyOf(blocked));
    }

    static AppBudgetAccess read(Context context) {
        try {
            if (context.getApplicationInfo().uid == android.os.Process.SYSTEM_UID)
                return parse(WorkspaceAccess.read(WorkspaceAccess.POLICY_FILE));
            // Secondary Android users have their own UID and cannot read the broker's private file.
            Bundle result = context.getContentResolver().call(
                    Uri.parse("content://0@org.agentos.assistant.open-access"), OWNER_QUERY, null, null);
            if (result != null) return parse(new JSONObject(result.getString("policy")));
        } catch (Exception unavailable) {
            // Do not fall back to defaults on access errors or corrupt records.
        }
        return UNAVAILABLE;
    }

    static Bundle ownerPolicy(int uid, String callingPackage) {
        Bundle result = new Bundle();
        if (android.os.Process.myUid() != android.os.Process.SYSTEM_UID
                || uid < 100000 || uid % 100000 != android.os.Process.SYSTEM_UID
                || !"org.agentos.assistant".equals(callingPackage)) return result;
        try {
            var policy = WorkspaceAccess.read(WorkspaceAccess.POLICY_FILE);
            result.putString("policy", new JSONObject().put("revision", policy.getLong("revision"))
                    .put("blockedPackages", policy.getJSONArray("blockedPackages")).toString());
        } catch (Exception unavailable) { /* empty response denies access */ }
        return result;
    }

    boolean allows(String pkg) { return revision >= 0 && !blocked.contains(pkg); }
    void require(String pkg) {
        if (!allows(pkg)) throw new SecurityException("APP_NOT_ALLOWED");
    }

    /** A revoked or unverified interval cannot be recovered, even if permission has since returned. */
    void reconcile(JSONObject saved) throws Exception {
        long last = saved.optLong("policyRevision", 0);
        String previous = saved.optString("active");
        // Two unseen changes could include a block followed by an unblock. Discard only the
        // uncommitted tail rather than importing time from inside a denied interval.
        if (!allows(previous) || last < 0 || revision < last || revision - last > 1)
            saved.remove("active");
        saved.put("policyRevision", revision);
    }
}
