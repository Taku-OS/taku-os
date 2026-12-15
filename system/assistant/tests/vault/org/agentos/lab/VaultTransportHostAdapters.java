package org.agentos.lab;

import org.json.JSONArray;
import org.json.JSONObject;

/** Android transports only; PhoneVault and VaultSecretScrubber remain production sources. */
final class PhoneVaultProvider {
    interface Guard { void check() throws Exception; }
    static JSONObject call(int user, String method, JSONObject args, Guard guard) {
        throw new AssertionError("Vault provider requires Android");
    }
}
final class PhoneSurfProvider {
    interface Guard { void check() throws Exception; }
    static JSONObject call(int user, String authority, String method, JSONObject args, Guard guard) {
        throw new AssertionError("Surf provider requires Android");
    }
}
final class PhoneVaultNativeFill {
    static JSONObject fill(int displayId, String expectedPackage, JSONArray entries) {
        throw new AssertionError("Native credential fill requires Android");
    }
}
