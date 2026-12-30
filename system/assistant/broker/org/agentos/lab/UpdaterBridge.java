package org.agentos.lab;

import java.util.Set;
import org.json.JSONObject;

final class UpdaterBridge {
    static boolean observation(JSONObject args) { return args != null && "status".equals(args.opt("action")); }
    static JSONObject control(JSONObject input) throws Exception {
        JSONObject args = P3CapabilityBridge.payload(input, "updater", Set.of("status"), Set.of());
        return P3CapabilityBridge.call("updater", "status", args);
    }
    static JSONObject definition() throws Exception {
        return P3CapabilityBridge.definition("updater",
                "Read-only authoritative OS/build/Lineage/Taku versions and org.lineageos.updater installation/version. Only action=status; available readOnly without approval. Unset properties are null. otaState.pendingUpdatesAvailable=false describes unavailable upstream status, NOT proof that no update exists. No private update database reads, network checks, downloads, installs or reboots. See taku-open-access references/p3-utilities.md.",
                new JSONObject().put("action", P3CapabilityBridge.enumeration("status")));
    }
    private UpdaterBridge() {}
}
