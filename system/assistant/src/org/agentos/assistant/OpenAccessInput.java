package org.agentos.assistant;

import java.io.IOException;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import org.json.JSONObject;

/** Checks shared by the open-access methods that parse their own parameters. */
final class OpenAccessInput {
    private OpenAccessInput() {}

    /** Rejects any parameter outside [allowed] (`UNSUPPORTED_PARAMETER`), like the gateway's protocol check. */
    static void only(JSONObject input, String... allowed) throws IOException {
        List<String> fields = Arrays.asList(allowed);
        Iterator<String> keys = input.keys();
        while (keys.hasNext()) if (!fields.contains(keys.next())) throw new IOException("UNSUPPORTED_PARAMETER");
    }
}
