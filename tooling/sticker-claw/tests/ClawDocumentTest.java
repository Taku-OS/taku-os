package org.agentos.assistant;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Byte-for-byte comparisons against the real preinstalled shell and the on-device grammar. */
public final class ClawDocumentTest {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }
    private static String digest(byte[] bytes) {
        return HexFormat.of().formatHex(ClawDocument.sha256().digest(bytes));
    }
    private static long copy(byte[] template, byte[] bytes, String expected, ClawDocument.Deadline deadline)
            throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        long size = ClawDocument.copy(new ByteArrayInputStream(bytes), new ByteArrayInputStream(template),
                output, expected, deadline);
        check(Arrays.equals(output.toByteArray(), bytes));
        return size;
    }
    private static void reject(byte[] template, byte[] bytes, String hash) throws Exception {
        try {
            copy(template, bytes, hash, () -> {});
            throw new AssertionError("invalid export accepted");
        } catch (IOException expected) {
            check("INVALID_HTML".equals(expected.getMessage()));
        }
    }
    private static void mutate(byte[] template, String html, String from, String to) throws Exception {
        String changed = html.replace(from, to);
        check(!changed.equals(html));
        byte[] bytes = changed.getBytes(UTF_8);
        // Recalculate the outer digest: these inputs must fail even when the sender rewrites the receipt.
        reject(template, bytes, digest(bytes));
    }
    public static void main(String[] args) throws Exception {
        byte[] template = Files.readAllBytes(Path.of(args[0]));
        for (int i=1; i<args.length; i++) {
            Path file = Path.of(args[i]);
            byte[] data = Files.readAllBytes(file);
            String expected = Files.readString(file.resolveSibling("artifact.sha256")).trim();
            int[] checks = {0};
            check(copy(template, data, expected, () -> checks[0]++) == data.length && checks[0] > 1);
        }
        byte[] data = Files.readAllBytes(Path.of(args[args.length-1]));
        reject(template, data, "0".repeat(64));
        reject(new byte[1048577], data, digest(data));
        byte[] extra = Arrays.copyOf(data, data.length+1);
        reject(template, extra, digest(extra));
        byte[] shortFile = Arrays.copyOf(data, data.length-1);
        reject(template, shortFile, digest(shortFile));
        String html = new String(data, UTF_8);
        mutate(template, html, "</head>", "<script>alert(1)</script></head>");
        mutate(template, html, "\"lineup\":\"12345678\"", "\"lineup\":\"12345677\"");
        mutate(template, html, "玩偶 1", "</script>");
        mutate(template, html, "玩偶 1", "x".repeat(49));
        mutate(template, html, "base64,iVBOR", "base64,ABCDE");
        mutate(template, html, "base64,iVBOR", "base64,!VBOR");
        String marker = "\"embedded\":\"";
        int start = html.indexOf(marker) + marker.length();
        String encoded = html.substring(start, html.indexOf('"', start));
        byte[] glb = Base64.getDecoder().decode(encoded);
        byte[] external = "\"uri\"".getBytes(UTF_8);
        System.arraycopy(external, 0, glb, 21, external.length);
        mutate(template, html, encoded, Base64.getEncoder().encodeToString(glb));
        glb = Base64.getDecoder().decode(encoded);
        ByteBuffer.wrap(glb).order(ByteOrder.LITTLE_ENDIAN).putInt(8, glb.length+1);
        mutate(template, html, encoded, Base64.getEncoder().encodeToString(glb));
        try {
            copy(template, data, digest(data), () -> { throw new IOException("DEADLINE"); });
            throw new AssertionError("deadline ignored");
        } catch (IOException expected) {
            check("DEADLINE".equals(expected.getMessage()));
        }
        System.out.println("OK: 1/7/8 real shell exports, digest, payload, count, labels, external URI, framing and deadline");
    }
}
