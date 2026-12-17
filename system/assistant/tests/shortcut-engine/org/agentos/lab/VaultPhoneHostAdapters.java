package org.agentos.lab;

import org.json.JSONObject;

/** Device endpoints outside the Shortcut Engine host tests; unexpected use fails immediately. */
final class PhoneNativeTools {
    static JSONObject string(int max) { return new JSONObject().put("type", "string").put("maxLength", max); }
    static JSONObject text(String text) { throw new AssertionError("Phone tool replies are outside this test"); }
    static JSONObject failure(String text) { throw new AssertionError("Phone tool replies are outside this test"); }
}
final class PhoneSurf {
    static final String AUTHORITY = "content://org.taku.surf.open-access";
    static int currentUser() { throw new AssertionError("Surf user lookup requires Android"); }
}
final class DedicatedScreensOnDevice {
    static DedicatedScreens shared() { throw new AssertionError("Device screen leases require Android"); }
}
