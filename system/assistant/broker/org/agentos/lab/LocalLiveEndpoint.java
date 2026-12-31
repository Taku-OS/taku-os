// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.net.URI;
import java.util.List;
import java.util.Locale;
import org.json.*;

/**
 * The user's own model server for Live Talk: an address and a model name, neither of them secret. The
 * engine checks the address again when it resolves it; this keeps anything that is not a plain
 * address in the user's own network, a credential above all, from being saved as one.
 */
final class LocalLiveEndpoint {
    static final String KEY = "liveLocal";
    private static final List<String> NEAR = List.of(".local", ".lan", ".home", ".home.arpa", ".internal", ".ts.net");

    private LocalLiveEndpoint() { }

    static JSONObject checked(String endpoint, String model) throws AudioConfigFailure {
        String address = endpoint.trim(), name = model.trim();
        try {
            URI uri = new URI(address);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (address.length() <= 256 && List.of("http", "https", "wss").contains(scheme) && uri.getHost() != null && uri.getRawUserInfo() == null
                    && uri.getRawQuery() == null && uri.getRawFragment() == null && near(uri.getHost().toLowerCase(Locale.ROOT))
                    && name.matches("[A-Za-z0-9][A-Za-z0-9._:/@-]{0,127}") && !name.startsWith("sk-") && !address.contains("sk-"))
                return new JSONObject().put("endpoint", address).put("model", name);
        } catch (java.net.URISyntaxException | JSONException invalid) { /* Refused below. */ }
        throw new AudioConfigFailure("INVALID_ARGUMENT", "Enter the address of a model server in your own network and its model name");
    }

    /** What a snapshot shows; a damaged entry reads as not configured. */
    static JSONObject settings(JSONObject audio) throws JSONException {
        JSONObject saved = audio.optJSONObject(KEY);
        try {
            if (saved != null) return checked(saved.getString("endpoint"), saved.getString("model")).put("configured", true);
        } catch (AudioConfigFailure | JSONException damaged) { /* Not configured. */ }
        return new JSONObject().put("configured", false).put("endpoint", JSONObject.NULL).put("model", JSONObject.NULL);
    }

    private static boolean near(String host) {
        if (host.startsWith("[")) {
            String address = host.substring(1, host.length() - 1);
            return address.equals("::1") || address.matches("f[cd][0-9a-f]{2}:.*") || address.matches("fe[89ab][0-9a-f]:.*");
        }
        if (host.matches("[0-9.]+")) {
            if (!host.matches("([0-9]{1,3}\\.){3}[0-9]{1,3}")) return false;
            String[] parts = host.split("\\.");
            int first = Integer.parseInt(parts[0]), second = Integer.parseInt(parts[1]);
            for (String part : parts) if (Integer.parseInt(part) > 255) return false;
            return first == 10 || first == 127 || first == 172 && second >= 16 && second <= 31 || first == 192 && second == 168
                    || first == 169 && second == 254 || first == 100 && second >= 64 && second <= 127;
        }
        return !host.contains(".") || NEAR.stream().anyMatch(host::endsWith);
    }
}
