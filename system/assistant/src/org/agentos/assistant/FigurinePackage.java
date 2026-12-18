package org.agentos.assistant;

import java.io.IOException;
import java.util.regex.Pattern;
import org.json.JSONObject;

/** The only name a figurine app has: the figurine app kit's prefix and 32 lowercase hex digits. */
final class FigurinePackage {
    private static final Pattern NAME = Pattern.compile("org\\.agentos\\.localapp\\.figurine\\.f[0-9a-f]{32}");

    static String require(String value) throws IOException {
        if (value == null || !NAME.matcher(value).matches()) throw new IOException("INVALID_FIGURINE_PACKAGE");
        return value;
    }

    /** A request whose only field is the figurine's package. */
    static String of(JSONObject request) throws IOException {
        for (var keys = request.keys(); keys.hasNext(); ) {
            if (!"package".equals(keys.next())) throw new IOException("UNSUPPORTED_PARAMETER");
        }
        return require(request.opt("package") instanceof String value ? value : null);
    }

    private FigurinePackage() {}
}
