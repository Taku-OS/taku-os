package org.agentos.assistant;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;

/** Bounded HTTPS MP4 transfer. No Android dependencies; URLs and response bodies never appear in errors. */
final class MediaDownload {
    static final long MAX_BYTES = 256L * 1024 * 1024;
    interface Connection { HttpURLConnection open(URL url) throws IOException; }
    interface Pause { void sleep(long millis) throws InterruptedException; }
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
        String host = rawHost.toLowerCase(java.util.Locale.ROOT);
        while (host.endsWith(".")) host = host.substring(0, host.length() - 1);
        if (host.isEmpty() || host.equals("localhost") || host.endsWith(".localhost")
                || host.endsWith(".local") || host.endsWith(".internal")) return false;
        if (host.startsWith("[") && host.endsWith("]")) host = host.substring(1, host.length() - 1);
        if (!isIpLiteral(host)) return true;
        try {
            InetAddress addr = InetAddress.getByName(host);
            if (addr.isAnyLocalAddress() || addr.isLoopbackAddress() || addr.isLinkLocalAddress()
                    || addr.isSiteLocalAddress() || addr.isMulticastAddress()) return false;
            byte[] b = addr.getAddress();
            if (b.length == 4) {
                int b0 = b[0] & 255, b1 = b[1] & 255;
                if (b0 == 0 || (b0 == 100 && b1 >= 64 && b1 <= 127)) return false;
            } else if (b.length == 16 && (b[0] & 0xfe) == 0xfc) {
                return false;
            }
            return true;
        } catch (Exception invalid) { return false; }
    }
    private static boolean isIpLiteral(String host) {
        if (host.indexOf(':') >= 0) return true;
        boolean hasDigit = false;
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            if (c >= '0' && c <= '9') hasDigit = true;
            else if (c != '.') return false;
        }
        return hasDigit;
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
    static boolean valid(File file, long max) throws IOException {
        if (!file.isFile() || file.length() < 16 || file.length() > max) return false;
        try (InputStream in = new FileInputStream(file)) { return header(in, file.length()); }
    }
    static boolean header(InputStream in, long size) throws IOException {
        byte[] head = new byte[12]; int read = 0, count;
        while (read < head.length && (count = in.read(head, read, head.length - read)) != -1) read += count;
        if (read != 12 || head[4] != 'f' || head[5] != 't' || head[6] != 'y' || head[7] != 'p') return false;
        long box = ((head[0]&255L)<<24)|((head[1]&255L)<<16)|((head[2]&255L)<<8)|(head[3]&255L);
        // MP4 ftyp requires major brand, minor version and optional compatible brands.
        return box >= 16 && box <= size && box % 4 == 0;
    }
    static synchronized File fetch(String address, String id, long max, File directory,
                                    Connection connector, Pause pause) throws Exception {
        URL initial = url(address); limit(max);
        if (!directory.isDirectory() && !directory.mkdirs()) throw new Rejected("MEDIA_STORAGE_UNAVAILABLE");
        File destination = new File(directory, filename(id));
        if (valid(destination, max)) return destination;
        File partial = new File(directory, destination.getName() + ".part");
        try {
            for (int attempt = 1; attempt <= 3; attempt++) {
                try {
                    transfer(initial, partial, max, connector);
                    if (!valid(partial, max)) throw new Rejected("MEDIA_INVALID_MP4");
                    Files.move(partial.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                    return destination;
                } catch (Rejected permanent) { throw permanent; }
                catch (IOException transientFailure) {
                    if (attempt == 3) throw new IOException("MEDIA_TRANSFER_FAILED");
                    pause.sleep(attempt * 1000L);
                }
            }
            throw new IOException("MEDIA_TRANSFER_FAILED");
        } finally { Files.deleteIfExists(partial.toPath()); }
    }
    private static void transfer(URL address, File target, long max, Connection connector) throws IOException {
        long deadline = System.nanoTime() + 120_000_000_000L;
        for (int redirect = 0; redirect <= 5; redirect++) {
            HttpURLConnection connection = connector.open(address);
            try {
                connection.setInstanceFollowRedirects(false);
                connection.setConnectTimeout(15_000); connection.setReadTimeout(30_000);
                connection.setRequestProperty("Accept-Encoding", "identity");
                int status = connection.getResponseCode();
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
                try (InputStream input = connection.getInputStream(); FileOutputStream output = new FileOutputStream(target)) {
                    byte[] buffer = new byte[64 * 1024]; int count;
                    while ((count = input.read(buffer)) != -1) {
                        if (Thread.currentThread().isInterrupted()) throw new Rejected("MEDIA_CANCELLED");
                        if (System.nanoTime() > deadline) throw new IOException("MEDIA_TRANSFER_TIMEOUT");
                        bytes += count;
                        if (bytes > max) throw new Rejected("MEDIA_TOO_LARGE");
                        output.write(buffer, 0, count);
                    }
                    output.getFD().sync();
                }
                if (bytes < 16 || expected >= 0 && bytes != expected) throw new IOException("MEDIA_TRUNCATED");
                return;
            } finally { connection.disconnect(); }
        }
        throw new Rejected("MEDIA_TOO_MANY_REDIRECTS");
    }
}
