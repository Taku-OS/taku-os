package org.agentos.assistant;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;

/** Byte-for-byte check against the APK's own shell. Only the packager's grammar is allowed. */
final class ClawDocument {
    static final int MAX = 130 * 1024 * 1024;
    static final String TEMPLATE = "skills/taku-sticker-claw/scripts/game/shell.html";
    private static final int MIB = 1 << 20;
    private static final int[] ALPHABET = new int[256];
    static {
        Arrays.fill(ALPHABET, -1);
        String letters = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
        for (int i = 0; i < letters.length(); i++) ALPHABET[letters.charAt(i)] = i;
    }

    interface Deadline { void check() throws IOException; }
    private final InputStream in;
    private final OutputStream out;
    private final Deadline deadline;
    private final MessageDigest digest = sha256();
    private final byte[] block = new byte[65536];
    private int pos, size, total, assets;

    private ClawDocument(InputStream in, OutputStream out, Deadline deadline) {
        this.in = in;
        this.out = out;
        this.deadline = deadline;
    }

    static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    static long copy(InputStream in, InputStream template, OutputStream out, String expected,
                     Deadline deadline) throws IOException {
        byte[] bytes = template.readNBytes(MIB + 1);
        valid(bytes.length > 0 && bytes.length <= MIB);
        ClawDocument doc = new ClawDocument(in, out, deadline);
        doc.parse(new String(bytes, StandardCharsets.UTF_8));
        valid(doc.next() == -1);
        valid(HexFormat.of().formatHex(doc.digest.digest()).equals(expected));
        return doc.total;
    }

    private int next() throws IOException {
        if (pos == size) {
            deadline.check();
            int count = in.read(block);
            if (count < 0) return -1;
            if (count == 0 || count > MAX - total) throw new IOException("SIZE_LIMIT");
            total += count;
            digest.update(block, 0, count);
            out.write(block, 0, count);
            size = count;
            pos = 0;
        }
        return block[pos++] & 255;
    }

    private static void valid(boolean ok) throws IOException {
        if (!ok) throw new IOException("INVALID_HTML");
    }
    private void expect(String text) throws IOException {
        for (byte b : text.getBytes(StandardCharsets.UTF_8)) valid(next() == (b & 255));
    }
    private String field(int delimiter, int limit) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        for (;;) {
            int c = next();
            if (c == delimiter) break;
            valid(c >= 32 && c != 127 && "<>&\"\\@|".indexOf(c) < 0 && bytes.size() < limit);
            bytes.write(c);
        }
        byte[] raw = bytes.toByteArray();
        String text = new String(raw, StandardCharsets.UTF_8);
        valid(Arrays.equals(raw, text.getBytes(StandardCharsets.UTF_8)));
        return text;
    }

    private void parse(String shell) throws IOException {
        String titleTag = "@@TITLE@@", countTag = "@@COUNT@@", dataTag = "@@DATA@@";
        int titlePos = shell.indexOf(titleTag), countPos = shell.indexOf(countTag);
        int dataPos = shell.indexOf(dataTag);
        valid(titlePos > 0 && countPos > titlePos && dataPos > countPos);
        int afterTitle = shell.indexOf('<', titlePos);
        valid(afterTitle > titlePos && afterTitle < countPos);
        expect(shell.substring(0, titlePos));
        String suffix = shell.substring(titlePos + titleTag.length(), afterTitle);
        String heading = field('<', 128);
        valid(heading.endsWith(suffix) && heading.length() > suffix.length());
        String title = heading.substring(0, heading.length() - suffix.length());
        valid(title.getBytes(StandardCharsets.UTF_8).length <= 48);
        expect(shell.substring(afterTitle + 1, countPos).replace(titleTag, title));
        int n = next() - '0';
        valid(n >= 1 && n <= 8);
        expect(shell.substring(countPos + countTag.length(), dataPos)
            .replace("@@ICON@@", "data:,").replace(titleTag, title).replace(countTag, String.valueOf(n)));
        expect("{\"title\":\"" + title + "\",\"marquee\":\"");
        valid(field('"', 18).matches("[A-Za-z0-9 ._-]{1,18}"));
        expect(",\"lineup\":\"");
        String order = field('"', 8);
        valid(order.length() == n);
        for (int i = 1; i <= n; i++) valid(order.indexOf('0' + i) >= 0);
        expect(",\"id\":\"");
        valid(field('"', 64).matches("[0-9a-f]{64}"));
        expect(",\"toys\":[");
        for (int i = 0; i < n; i++) {
            if (i != 0) expect(",");
            expect("{\"name\":\"");
            valid(!field('"', 48).isEmpty());
            expect(",\"mood\":\"");
            field('"', 48);
            expect(",\"yaw\":0,\"image\":\"data:image/png;base64,");
            binary(true);
            expect(",\"embedded\":\"");
            binary(false);
            expect("}");
        }
        expect("]}");
        expect(shell.substring(dataPos + dataTag.length()));
    }

    // Decode in bounded space. Only headers, glTF JSON and the BIN header need retention.
    private void binary(boolean png) throws IOException {
        int limit = Math.min((png ? 4 : 48) * MIB, 96 * MIB - assets);
        byte[] head = new byte[png ? 24 : 4 * MIB + 28];
        int count = 0, bits = 0, carry = 0, padding = 0;
        for (;;) {
            int c = next();
            if (c == '"') break;
            if (c == '=') { valid(++padding <= 2); continue; }
            valid(c >= 0 && ALPHABET[c] >= 0 && padding == 0);
            carry = (carry << 6) | ALPHABET[c];
            bits += 6;
            if (bits >= 8) {
                bits -= 8;
                if (count == limit) throw new IOException("SIZE_LIMIT");
                if (count < head.length) head[count] = (byte) (carry >> bits);
                count++;
                carry &= (1 << bits) - 1;
            }
        }
        valid(carry == 0 && count >= 32 && bits == padding * 2);
        assets += count;
        ByteBuffer h = ByteBuffer.wrap(head);
        if (png) {
            valid(h.getLong() == 0x89504e470d0a1a0aL && h.getInt() == 13 && h.getInt() == 0x49484452);
            int width = h.getInt(), height = h.getInt();
            valid(width > 0 && height > 0 && width <= 4096 && height <= 4096);
        } else {
            h.order(ByteOrder.LITTLE_ENDIAN);
            valid(h.getInt() == 0x46546c67 && h.getInt() == 2 && h.getInt() == count);
            int json = h.getInt();
            valid(json >= 4 && json <= 4 * MIB && json % 4 == 0 && json + 28 < count
                    && h.getInt() == 0x4e4f534a && h.getInt(json + 20) == count - json - 28
                    && h.getInt(json + 24) == 0x004e4942);
            String metadata = new String(head, 20, json, StandardCharsets.UTF_8);
            valid(!metadata.contains("\"uri\"") && !metadata.contains("\\u"));
        }
    }
}
