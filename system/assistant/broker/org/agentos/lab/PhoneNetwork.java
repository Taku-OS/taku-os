package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Locale;
import java.util.Map;

final class PhoneNetwork {
    static final PhoneNetwork SYSTEM = new PhoneNetwork(new File("/data/local/agentos/network-proxy"));
    // The proxy runs on this phone, and taku-netguard guards only loopback proxy ports. Fixed
    // addresses also keep reading the setting free of DNS lookups that no request deadline bounds.
    private static final byte[] IPV4_LOOPBACK = {127, 0, 0, 1};
    private static final Map<String, byte[]> LOOPBACK_HOSTS = Map.of(
            "127.0.0.1", IPV4_LOOPBACK,
            "localhost", IPV4_LOOPBACK,
            "[::1]", new byte[] {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1});
    private final File setting;

    PhoneNetwork(File setting) {
        this.setting = setting;
    }

    static HttpURLConnection openConnection(URL url) throws IOException {
        return openConnection(url, SYSTEM.proxy());
    }

    static HttpURLConnection openConnection(URL url, Proxy proxy) throws IOException {
        return (HttpURLConnection) (proxy == null ? url.openConnection() : url.openConnection(proxy));
    }

    /** Read once per connection so the route checked by the caller is the route used. */
    Proxy proxy() throws IOException {
        // The root Broker does not use Android VpnService's per-app routing.
        if (!setting.isFile()) return null;
        URI endpoint;
        try {
            endpoint = new URI(new String(Files.readAllBytes(setting.toPath()), StandardCharsets.UTF_8).trim());
        } catch (URISyntaxException invalid) {
            throw new IOException("Invalid phone network proxy configuration");
        }
        byte[] loopback = endpoint.getHost() == null
                ? null : LOOPBACK_HOSTS.get(endpoint.getHost().toLowerCase(Locale.ROOT));
        if (!"http".equals(endpoint.getScheme()) || endpoint.getUserInfo() != null
                || endpoint.getPort() < 1 || endpoint.getPort() > 65535) {
            throw new IOException("Invalid phone network proxy configuration");
        }
        if (loopback == null) {
            throw new IOException("Phone network proxy must be http://127.0.0.1, http://[::1] or http://localhost");
        }
        InetAddress address = InetAddress.getByAddress(endpoint.getHost(), loopback);
        return new Proxy(Proxy.Type.HTTP, new InetSocketAddress(address, endpoint.getPort()));
    }
}
