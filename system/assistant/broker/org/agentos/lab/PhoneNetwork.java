package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

final class PhoneNetwork {
    static final PhoneNetwork SYSTEM = new PhoneNetwork(new File("/data/local/agentos/network-proxy"));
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
        if (!"http".equals(endpoint.getScheme()) || endpoint.getHost() == null
                || endpoint.getPort() < 1 || endpoint.getPort() > 65535 || endpoint.getUserInfo() != null) {
            throw new IOException("Invalid phone network proxy configuration");
        }
        return new Proxy(Proxy.Type.HTTP, new InetSocketAddress(endpoint.getHost(), endpoint.getPort()));
    }
}
