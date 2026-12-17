package org.agentos.assistant;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.URL;
import java.net.UnknownHostException;
import java.util.List;
import java.util.concurrent.TimeUnit;
import javax.net.SocketFactory;

/** Android's HTTP client keeps the URL authority for TLS and uses only the addresses checked by the downloader. */
final class PinnedMediaConnection {
    static HttpURLConnection open(URL url, List<InetAddress> addresses) throws IOException {
        try {
            // This libcore module API is available to the platform Assistant. Resolve it here
            // so the standalone APK build can still compile against the public Android SDK.
            Class<?> factoryClass = Class.forName("libcore.net.http.HttpURLConnectionFactory");
            Class<?> dnsClass = Class.forName("libcore.net.http.Dns");
            Object factory = factoryClass.getMethod("createInstance").invoke(null);
            String host = MediaDownload.normalizedHost(url.getHost());
            Object dns = java.lang.reflect.Proxy.newProxyInstance(dnsClass.getClassLoader(),
                    new Class<?>[]{dnsClass}, (proxy, method, args) -> switch (method.getName()) {
                        case "lookup" -> {
                            if (!(args[0] instanceof String target)
                                    || !host.equals(MediaDownload.normalizedHost(target))) {
                                throw new UnknownHostException();
                            }
                            yield addresses;
                        }
                        case "equals" -> proxy == args[0];
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "toString" -> "PinnedMediaDns";
                        default -> throw new UnsupportedOperationException();
                    });
            factoryClass.getMethod("setDns", dnsClass).invoke(factory, dns);
            // Do not reuse a connection made under previous DNS results or permit a proxy to
            // resolve the unchecked URL independently.
            factoryClass.getMethod("setNewConnectionPool", int.class, long.class, TimeUnit.class)
                    .invoke(factory, 0, 1L, TimeUnit.SECONDS);
            return (HttpURLConnection) factoryClass.getMethod("openConnection",
                            URL.class, SocketFactory.class, Proxy.class)
                    .invoke(factory, url, SocketFactory.getDefault(), Proxy.NO_PROXY);
        } catch (ReflectiveOperationException | LinkageError | RuntimeException unavailable) {
            throw new MediaDownload.Rejected("MEDIA_PINNED_HTTPS_UNAVAILABLE");
        }
    }
}
