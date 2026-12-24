package org.agentos.assistant;

import android.content.Context;

/** The screenshot operations of the settings bridge, which this test never runs. */
final class AssistantInvocationCapture {
    static boolean grantPending(Context context) { throw new AssertionError("no screenshot in this test"); }
    static void clear() { throw new AssertionError("no screenshot in this test"); }
}
