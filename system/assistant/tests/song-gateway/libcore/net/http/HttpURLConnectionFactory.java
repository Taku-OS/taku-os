// SPDX-License-Identifier: Apache-2.0
package libcore.net.http;

import java.io.IOException;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.URL;
import java.net.URLConnection;
import java.net.UnknownHostException;
import java.util.List;
import java.util.concurrent.TimeUnit;
import javax.net.SocketFactory;

/** Exercises the Android factory wiring off-device without opening a socket. */
public final class HttpURLConnectionFactory {
    public static List<InetAddress> routedAddresses;
    private Dns dns;
    private boolean noIdleConnections;

    public static HttpURLConnectionFactory createInstance() {
        return new HttpURLConnectionFactory();
    }

    public void setDns(Dns dns) { this.dns = dns; }

    public void setNewConnectionPool(int maxIdle, long keepAlive, TimeUnit unit) {
        noIdleConnections = maxIdle == 0;
    }

    public URLConnection openConnection(URL url, SocketFactory sockets, Proxy proxy) throws IOException {
        assert noIdleConnections && proxy == Proxy.NO_PROXY && sockets == SocketFactory.getDefault();
        assert "https".equals(url.getProtocol());
        try {
            dns.lookup("different.invalid");
            throw new AssertionError("Pinned DNS accepted a different hostname");
        } catch (UnknownHostException expected) { }
        routedAddresses = dns.lookup(url.getHost());
        return url.openConnection(proxy);
    }
}
