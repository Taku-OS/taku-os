package org.agentos.lab;

/** The owner and any App, without asking Android. */
final class PhoneAppCatalog {
    static int currentUser() { return 0; }
    static org.json.JSONObject requireLaunchable(String pkg) throws Exception { return new org.json.JSONObject().put("label", pkg); }
}
