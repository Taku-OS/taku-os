// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Arrays;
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
    /** The only hosts that may be asked in plain HTTP: the phone itself. */
    private static final List<String> ON_THIS_PHONE = List.of("localhost", "127.0.0.1");
    private static final List<String> NEAR = List.of(".local", ".lan", ".home", ".home.arpa", ".internal", ".ts.net");

    /**
     * Inside the unique local range, but served by a cloud to its own machines: AWS (instances and pods), Google
     * Cloud, Oracle Cloud and Scaleway. LocalEndpoint in the engine holds the same list.
     */
    private static final List<String> CLOUD_METADATA = List.of("fd00:ec2::254", "fd00:ec2::23", "fd20:ce::254", "fd00:c1::a9fe:a9fe", "fd00:42::42");

    private LocalLiveEndpoint() { }

    static JSONObject checked(String endpoint, String model) throws AudioConfigFailure {
        String address = endpoint.trim(), name = model.trim();
        try {
            URI uri = new URI(address);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
            if (address.length() <= 256 && (List.of("https", "wss").contains(scheme) || scheme.equals("http") && ON_THIS_PHONE.contains(host))
                    && !host.isEmpty() && uri.getRawUserInfo() == null
                    && uri.getRawQuery() == null && uri.getRawFragment() == null && near(host)
                    && name.matches("[A-Za-z0-9][A-Za-z0-9._:/@-]{0,127}") && !name.startsWith("sk-") && !address.contains("sk-"))
                return new JSONObject().put("endpoint", address).put("model", name);
        } catch (java.net.URISyntaxException | JSONException invalid) { /* Refused below. */ }
        throw new AudioConfigFailure("INVALID_ARGUMENT", "Enter the https or wss address of a model server in your own network and its model name");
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
            return address.equals("::1") || address.matches("f[cd][0-9a-f]{2}:.*") && !metadata(address);
        }
        if (host.matches("[0-9.]+")) {
            if (!host.matches("([0-9]{1,3}\\.){3}[0-9]{1,3}")) return false;
            String[] parts = host.split("\\.");
            int first = Integer.parseInt(parts[0]), second = Integer.parseInt(parts[1]);
            for (String part : parts) if (Integer.parseInt(part) > 255) return false;
            // Not 100.64/10: carriers share it, and Alibaba Cloud serves its metadata there.
            return first == 10 || first == 127 || first == 172 && second >= 16 && second <= 31 || first == 192 && second == 168;
        }
        return !host.contains(".") || NEAR.stream().anyMatch(host::endsWith);
    }

    /** Compared as bytes: one IPv6 address can be written in many ways. Nothing with a colon is ever looked up. */
    private static boolean metadata(String address) {
        try {
            byte[] bytes = InetAddress.getByName(address).getAddress();
            for (String known : CLOUD_METADATA) if (Arrays.equals(bytes, InetAddress.getByName(known).getAddress())) return true;
            return false;
        } catch (UnknownHostException unreadable) { return true; }
    }
}
