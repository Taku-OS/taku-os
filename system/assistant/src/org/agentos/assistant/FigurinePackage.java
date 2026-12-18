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

    /** figurine/island: the figurine's package and whether Home claims the island. */
    record IslandRequest(String packageName, boolean claim) {}

    /** A request whose fields are the figurine's package and an optional boolean `claim`. */
    static IslandRequest island(JSONObject request) throws IOException {
        for (var keys = request.keys(); keys.hasNext(); ) {
            String key = keys.next();
            if (!"package".equals(key) && !"claim".equals(key)) throw new IOException("UNSUPPORTED_PARAMETER");
        }
        Object claim = request.opt("claim");
        if (claim != null && !(claim instanceof Boolean)) throw new IOException("INVALID_ARGUMENT");
        return new IslandRequest(require(request.opt("package") instanceof String value ? value : null), Boolean.TRUE.equals(claim));
    }

    private FigurinePackage() {}
}
