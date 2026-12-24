package org.agentos.assistant;

import android.content.Context;

/** The pages the settings bridge and a sign-in can open, which this test never does. */
final class AgentFrontendLauncher {
    static boolean openSystemAi(Context context, String section) { throw new AssertionError("no page in this test"); }
    static boolean openRoute(Context context, String route) { throw new AssertionError("no page in this test"); }
}
