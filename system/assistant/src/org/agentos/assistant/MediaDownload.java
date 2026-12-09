package org.agentos.assistant;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** Bounded HTTPS MP4 transfer. No Android dependencies; URLs and response bodies never appear in errors. */
final class MediaDownload {
    static final long MAX_BYTES = 256L * 1024 * 1024;
    private static final long TRANSFER_NANOS = TimeUnit.MINUTES.toNanos(15);
    private static final int IDLE_TIMEOUT_MS = 25_000;
    interface Resolver { InetAddress[] resolve(String host) throws UnknownHostException; }
    interface Connection { HttpURLConnection open(URL url, List<InetAddress> addresses) throws IOException; }
    interface Pause { void sleep(long millis) throws InterruptedException; }
    interface Target {
        OutputStream open() throws IOException;
        void verify(long bytes) throws IOException;
    }
    static final class Rejected extends IOException { Rejected(String code) { super(code); } }
    static URL url(String value) throws IOException {
        URI uri;
        try {
            uri = new URI(value);
            if (value.length() > 8192 || !"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                    || uri.getRawUserInfo() != null || uri.getRawFragment() != null) throw new Exception();
        } catch (Exception invalid) { throw new Rejected("MEDIA_HTTPS_URL_REQUIRED"); }
        if (!allowedHost(uri.getHost())) throw new Rejected("MEDIA_HOST_NOT_ALLOWED");
        try { return uri.toURL(); }
        catch (Exception invalid) { throw new Rejected("MEDIA_HTTPS_URL_REQUIRED"); }
    }
    private static boolean allowedHost(String rawHost) {
        String host = normalizedHost(rawHost);
        return !host.isEmpty() && !host.equals("localhost") && !host.endsWith(".localhost")
                && !host.endsWith(".local") && !host.endsWith(".internal");
    }
    static String normalizedHost(String host) {
        host = host.toLowerCase(java.util.Locale.ROOT);
        while (host.endsWith(".")) host = host.substring(0, host.length() - 1);
        if (host.startsWith("[") && host.endsWith("]")) return host.substring(1, host.length() - 1);
        return host;
    }
    private static boolean publicAddress(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()) return false;
        byte[] bytes = address.getAddress();
        int first = bytes[0] & 255, second = bytes[1] & 255, third = bytes[2] & 255;
        if (bytes.length == 4) {
            // Reject remaining special-use ranges alongside InetAddress's local-address checks.
            return first != 0 && first < 224
                    && !(first == 100 && (second & 0xc0) == 64)
                    && !(first == 192 && ((second == 0 && (third == 0 || third == 2))
                            || (second == 88 && third == 99)))
                    && !(first == 198 && (second == 18 || second == 19 || (second == 51 && third == 100)))
                    && !(first == 203 && second == 0 && third == 113);
        }
        // Global unicast, excluding dedicated protocol, tunnel and documentation prefixes.
        // This also excludes embedded IPv4, NAT64, and unique-local addresses.
        return bytes.length == 16 && (first & 0xe0) == 0x20
                && !(first == 0x20 && second == 1 && (third < 2 || (third == 0x0d && bytes[3] == (byte) 0xb8)))
                && !(first == 0x20 && second == 2)
                && !(first == 0x3f && second == 0xff && (third & 0xf0) == 0);
    }
    private static List<InetAddress> publicAddresses(URL url, Resolver resolver) throws IOException {
        InetAddress[] addresses = resolver.resolve(url.getHost());
        if (addresses.length == 0) throw new UnknownHostException();
        for (InetAddress address : addresses) {
            if (!publicAddress(address)) throw new Rejected("MEDIA_HOST_NOT_ALLOWED");
        }
        return List.of(addresses);
    }
    static String filename(String id) throws Exception {
        if (id == null || id.isBlank() || id.length() > 200) throw new Rejected("MEDIA_ID_INVALID");
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(id.getBytes(StandardCharsets.UTF_8));
        StringBuilder name = new StringBuilder("Taku-");
        for (byte b : hash) name.append(String.format("%02x", b & 255));
        return name + ".mp4";
    }
    static void limit(long max) throws IOException {
        if (max < 16 || max > MAX_BYTES) throw new Rejected("MEDIA_SIZE_LIMIT_INVALID");
    }
    static boolean header(InputStream in, long size) throws IOException {
        byte[] head = new byte[12]; int read = 0, count;
        while (read < head.length && (count = in.read(head, read, head.length - read)) != -1) read += count;
        if (read != 12 || head[4] != 'f' || head[5] != 't' || head[6] != 'y' || head[7] != 'p') return false;
        long box = ((head[0]&255L)<<24)|((head[1]&255L)<<16)|((head[2]&255L)<<8)|(head[3]&255L);
        // MP4 ftyp requires major brand, minor version and optional compatible brands.
        return box >= 16 && box <= size && box % 4 == 0;
    }
    static void fetch(URL address, long max, Target target, Resolver resolver, Connection connector,
                      Pause pause) throws IOException, InterruptedException {
        limit(max);
        long deadline = System.nanoTime() + TRANSFER_NANOS;
        for (int attempt = 1; attempt <= 3; attempt++) {
            checkProgress(deadline);
            long bytes;
            try {
                bytes = transfer(address, target, max, resolver, connector, deadline);
            } catch (Rejected permanent) { throw permanent; }
            catch (IOException transientFailure) {
                checkProgress(deadline);
                if (attempt == 3) throw new IOException("MEDIA_TRANSFER_FAILED");
                pause.sleep(attempt * 1000L);
                continue;
            }
            checkProgress(deadline);
            target.verify(bytes);
            return;
        }
    }
    private static void checkProgress(long deadline) throws InterruptedException, IOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        if (deadline - System.nanoTime() <= 0) throw new Rejected("MEDIA_TRANSFER_TIMEOUT");
    }

    private static long transfer(URL address, Target target, long max, Resolver resolver,
                                 Connection connector, long deadline) throws IOException, InterruptedException {
        for (int redirect = 0; redirect <= 5; redirect++) {
            checkProgress(deadline);
            HttpURLConnection connection = connector.open(address, publicAddresses(address, resolver));
            try {
                connection.setInstanceFollowRedirects(false);
                connection.setUseCaches(false);
                long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                checkProgress(deadline);
                connection.setConnectTimeout((int) Math.min(15_000, Math.max(1, remaining)));
                connection.setReadTimeout((int) Math.min(IDLE_TIMEOUT_MS, Math.max(1, remaining)));
                connection.setRequestProperty("Accept-Encoding", "identity");
                int status = connection.getResponseCode();
                checkProgress(deadline);
                if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                    String location = connection.getHeaderField("Location");
                    if (location == null) throw new Rejected("MEDIA_REDIRECT_INVALID");
                    address = url(new URL(address, location).toString()); continue;
                }
                if (status == 408 || status == 429 || status >= 500 && status <= 599) throw new IOException("MEDIA_HTTP_TRANSIENT");
                if (status != 200) throw new Rejected("MEDIA_HTTP_" + status);
                long expected = connection.getContentLengthLong();
                if (expected > max) throw new Rejected("MEDIA_TOO_LARGE");
                long bytes = 0;
                try (InputStream input = connection.getInputStream(); OutputStream output = target.open()) {
                    byte[] buffer = new byte[64 * 1024]; int count;
                    while (true) {
                        checkProgress(deadline);
                        count = input.read(buffer);
                        checkProgress(deadline);
                        if (count == -1) break;
                        bytes += count;
                        if (bytes > max) throw new Rejected("MEDIA_TOO_LARGE");
                        output.write(buffer, 0, count);
                    }
                }
                if (bytes < 16 || expected >= 0 && bytes != expected) throw new IOException("MEDIA_TRUNCATED");
                return bytes;
            } finally { connection.disconnect(); }
        }
        throw new Rejected("MEDIA_TOO_MANY_REDIRECTS");
    }
}
