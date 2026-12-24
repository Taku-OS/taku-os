package org.agentos.assistant;

import java.io.File;
import org.json.JSONObject;

/** Reads the task a user cancels, which this test never does. */
final class SourceAdapters {
    static JSONObject readObject(File file) { throw new AssertionError("no cancelled task in this test"); }
}
