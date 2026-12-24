package org.agentos.lab;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Lossless JSON splice of old, positively identified background tool images. */
final class ScreenScreenshotWindow {
    static final int KEEP = 3;
    static final int MAX_BYTES = 64 * 1024 * 1024;
    private static final int IO_BUFFER_BYTES = 16 * 1024;
    private static final int MAX_METADATA_BYTES = 64 * 1024;
    private static final int MAX_CALL_ID_CHARS = 1024 * 1024;
    private static final Set<String> ACTIONS = Set.of("observe_background", "tap", "swipe", "type_text", "press_key");
    private static final List<String> PHONE_PREFIXES = List.of("taku_phone.", "taku_phone/", "taku_phone__");

    static byte[] trim(byte[] body) { return trim(body, KEEP); }

    static byte[] trim(byte[] body, int keep) {
        return plan(body, keep).toByteArray();
    }

    /** Reuse the bounded parser and splice writer without changing tool payloads or nested model fields. */
    static Rewrite withModel(byte[] body, String model) {
        Node field = new Parser(body).parse().get("model");
        if (field == null || body[field.start] != '"') throw invalid();
        String quoted = "\"" + model.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
        return new Rewrite(body, List.of(new Span(field.start, field.end)), quoted.getBytes(StandardCharsets.UTF_8));
    }

    static Rewrite plan(byte[] body, int keep) {
        Rewrite unchanged = new Rewrite(body, List.of(), new byte[0]);
        if (body.length > MAX_BYTES || keep < 1 || keep > 100) return unchanged;
        try {
            Node root = new Parser(body).parse();
            // Incremental server history cannot be safely shortened by a stateless HTTP relay.
            Node previous = root.get("previous_response_id");
            if (root.object == null || (previous != null && !previous.isNull())) return unchanged;
            Node input = root.get("input");
            if (input == null || input.array == null) return unchanged;

            Map<String, String> calls = new HashMap<>();
            int callIdChars = 0;
            for (Node item : input.array) {
                String type = item.string("type");
                if ("function_call".equals(type) || "custom_tool_call".equals(type)) {
                    String name = item.string("name"), id = item.string("call_id");
                    if (name != null && id != null) {
                        callIdChars += id.length();
                        if (callIdChars > MAX_CALL_ID_CHARS) return unchanged;
                        calls.merge(id, normalize(name, item.string("namespace")),
                                (previousAction, newAction) -> previousAction.equals(newAction) ? previousAction : "");
                    }
                }
            }
            List<Span> images = new ArrayList<>();
            for (Node item : input.array) {
                String type = item.string("type");
                if (!("function_call_output".equals(type) || "custom_tool_call_output".equals(type))
                        || item.get("role") != null) continue;
                String id = item.string("call_id");
                // An explicit non-screen tool wins over copied or accidental screen metadata.
                String action = calls.getOrDefault(id, "");
                if (calls.containsKey(id) && !ACTIONS.contains(action)) continue;
                Node output = item.get("output");
                if (output == null || output.array == null || !isScreenOutput(output, ACTIONS.contains(action))) continue;
                for (Node part : output.array) {
                    Node url = part.get("image_url");
                    if ("input_image".equals(part.string("type")) && url != null
                            && (url.startsWith("data:image/png;base64,") || url.startsWith("data:image/jpeg;base64,"))) {
                        images.add(new Span(part.start, part.end));
                    }
                }
            }
            if (images.size() <= keep) return unchanged;
            byte[] placeholder = ("{\"type\":\"input_text\",\"text\":\"[Earlier background screenshot omitted; latest "
                    + keep + " frames retained.]\"}").getBytes(StandardCharsets.US_ASCII);
            Rewrite rewritten = new Rewrite(body, images.subList(0, images.size() - keep), placeholder);
            return rewritten.length() <= MAX_BYTES ? rewritten : unchanged;
        } catch (IllegalArgumentException invalid) {
            return unchanged;
        }
    }

    private static boolean isScreenOutput(Node output, boolean knownAction) {
        for (Node part : output.array) {
            if (!"input_text".equals(part.string("type"))) continue;
            Node text = part.get("text");
            if (text == null) continue;
            String metadata = text.stringValue(MAX_METADATA_BYTES * 6);
            if (metadata == null || metadata.length() > MAX_METADATA_BYTES) continue;
            Node meta;
            try {
                meta = new Parser(metadata.getBytes(StandardCharsets.UTF_8)).parse();
            } catch (IllegalArgumentException invalid) {
                continue;
            }
            Node frame = meta.get("frame");
            boolean identity = meta.number("displayId") && frame != null && frame.number("frameSequence");
            boolean marked = "background-v1".equals(meta.string("takuScreenshot"));
            boolean legacy = knownAction && meta.string("screenKey") != null && meta.string("generation") != null;
            if (identity && (marked || legacy)) return true;
        }
        return false;
    }

    private static String normalize(String name, String namespace) {
        if ("taku_phone".equals(namespace) && ACTIONS.contains(name)) return name;
        for (String prefix : PHONE_PREFIXES) {
            if (name.startsWith(prefix)) {
                String action = name.substring(prefix.length());
                return ACTIONS.contains(action) ? action : "";
            }
        }
        // Older dynamic-tool transport flattened the namespace. Metadata is still required.
        return namespace == null && ACTIONS.contains(name) ? name : "";
    }

    private record Span(int start, int end) {}

    static final class Rewrite {
        private final byte[] body;
        private final List<Span> images;
        private final byte[] placeholder;
        private final int length;

        private Rewrite(byte[] body, List<Span> images, byte[] placeholder) {
            this.body = body;
            this.images = images;
            this.placeholder = placeholder;
            int size = body.length;
            for (Span image : images) size += placeholder.length - (image.end - image.start);
            length = size;
        }

        int length() { return length; }

        void writeTo(OutputStream out) throws IOException {
            byte[] scratch = new byte[Math.min(body.length, IO_BUFFER_BYTES)];
            int pos = 0;
            for (Span image : images) {
                writeSlice(out, scratch, pos, image.start);
                out.write(placeholder);
                pos = image.end;
            }
            writeSlice(out, scratch, pos, body.length);
        }

        private void writeSlice(OutputStream out, byte[] scratch, int start, int end) throws IOException {
            for (int pos = start; pos < end; ) {
                int size = Math.min(scratch.length, end - pos);
                System.arraycopy(body, pos, scratch, 0, size);
                out.write(scratch, 0, size);
                pos += size;
            }
        }

        private byte[] toByteArray() {
            if (images.isEmpty()) return body;
            ByteArrayOutputStream out = new ByteArrayOutputStream(length);
            try {
                writeTo(out);
            } catch (IOException impossible) {
                throw new AssertionError(impossible);
            }
            return out.toByteArray();
        }
    }

    private static final class Node {
        final byte[] body;
        final int start;
        int end;
        Map<String, Node> object;
        List<Node> array;

        Node(byte[] body, int start) {
            this.body = body;
            this.start = start;
        }

        Node get(String key) { return object == null ? null : object.get(key); }

        String string(String key) {
            Node node = get(key);
            if (node == null || node.body[node.start] != '"') return null;
            String value = node.stringValue(4096);
            if (value == null) throw invalid();
            return value;
        }

        String stringValue(int maxBytes) {
            if (body[start] != '"' || end - start - 2 > maxBytes) return null;
            return decodeString(body, start + 1, end - 1);
        }

        boolean startsWith(String prefix) {
            if (body[start] != '"') return false;
            int pos = start + 1;
            for (int i = 0; i < prefix.length(); i++) {
                if (pos >= end - 1) return false;
                int next = body[pos++] & 0xff;
                if (next == '\\') {
                    next = body[pos++];
                    if (next == 'u') {
                        next = hexQuad(body, pos);
                        pos += 4;
                    } else {
                        next = unescape(next);
                    }
                }
                if (next != prefix.charAt(i)) return false;
            }
            return true;
        }

        boolean number(String key) {
            Node node = get(key);
            if (node == null) return false;
            for (int i = node.start; i < node.end; i++) {
                if (body[i] < '0' || body[i] > '9') return false;
            }
            return true;
        }

        boolean isNull() {
            return end - start == 4 && body[start] == 'n';
        }
    }

    private static String decodeString(byte[] body, int start, int end) {
        String raw = new String(body, start, end - start, StandardCharsets.UTF_8);
        int escape = raw.indexOf('\\');
        if (escape < 0) return raw;
        StringBuilder result = new StringBuilder(raw.length()).append(raw, 0, escape);
        for (int i = escape; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\\') {
                c = raw.charAt(++i);
                if (c == 'u') {
                    int value = 0;
                    for (int j = 0; j < 4; j++) value = value * 16 + hexDigit(raw.charAt(++i));
                    c = (char) value;
                } else {
                    c = (char) unescape(c);
                }
            }
            result.append(c);
        }
        return result.toString();
    }

    private static int hexDigit(int c) {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        if (c >= 'A' && c <= 'F') return c - 'A' + 10;
        throw invalid();
    }

    private static int hexQuad(byte[] body, int pos) {
        if (pos > body.length - 4) throw invalid();
        int value = 0;
        for (int i = 0; i < 4; i++) value = value * 16 + hexDigit(body[pos + i]);
        return value;
    }

    private static int unescape(int c) {
        return switch (c) {
            case '"', '\\', '/' -> c;
            case 'b' -> '\b';
            case 'f' -> '\f';
            case 'n' -> '\n';
            case 'r' -> '\r';
            case 't' -> '\t';
            default -> throw invalid();
        };
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Unsupported JSON");
    }

    /** Validates UTF-8 and JSON while avoiding decoding large string values such as image data. */
    private static final class Parser {
        private static final int MAX_KEY_BYTES = 1024 * 1024;
        final byte[] body;
        int pos, nodes, keyBytes;

        Parser(byte[] body) { this.body = body; }

        Node parse() {
            Node root = value(0);
            space();
            if (pos != body.length) throw invalid();
            return root;
        }

        private Node value(int depth) {
            if (depth > 64 || ++nodes > 100000) throw invalid();
            space();
            Node node = new Node(body, pos);
            int c = peek();
            if (c == '{') {
                pos++;
                node.object = new HashMap<>();
                space();
                if (peek() != '}') while (true) {
                    space();
                    int start = pos + 1;
                    scanString();
                    keyBytes += pos - 1 - start;
                    if (keyBytes > MAX_KEY_BYTES) throw invalid();
                    String key = decodeString(body, start, pos - 1);
                    space();
                    take(':');
                    if (node.object.put(key, value(depth + 1)) != null) throw invalid();
                    space();
                    if (peek() != ',') break;
                    pos++;
                }
                take('}');
            } else if (c == '[') {
                pos++;
                node.array = new ArrayList<>();
                space();
                if (peek() != ']') while (true) {
                    node.array.add(value(depth + 1));
                    space();
                    if (peek() != ',') break;
                    pos++;
                }
                take(']');
            } else if (c == '"') {
                scanString();
            } else if (c == 't' || c == 'f' || c == 'n') {
                String literal = c == 't' ? "true" : c == 'f' ? "false" : "null";
                for (int i = 0; i < literal.length(); i++) take(literal.charAt(i));
            } else {
                if (c == '-') pos++;
                if (peek() == '0') pos++;
                else {
                    if (peek() < '1' || peek() > '9') throw invalid();
                    digits();
                }
                if (peek() == '.') {
                    pos++;
                    digits();
                }
                if (peek() == 'e' || peek() == 'E') {
                    pos++;
                    if (peek() == '+' || peek() == '-') pos++;
                    digits();
                }
            }
            node.end = pos;
            return node;
        }

        private void scanString() {
            take('"');
            while (pos < body.length) {
                int c = body[pos++] & 0xff;
                if (c == '"') return;
                if (c < 32) throw invalid();
                if (c == '\\') {
                    int next = peek();
                    pos++;
                    if (next == 'u') {
                        hexQuad(body, pos);
                        pos += 4;
                    } else {
                        unescape(next);
                    }
                } else if (c >= 128) {
                    scanUtf8(c);
                }
            }
            throw invalid();
        }

        private void scanUtf8(int first) {
            if (first >= 0xc2 && first <= 0xdf) {
                continuation(0x80, 0xbf);
            } else if (first >= 0xe0 && first <= 0xef) {
                continuation(first == 0xe0 ? 0xa0 : 0x80, first == 0xed ? 0x9f : 0xbf);
                continuation(0x80, 0xbf);
            } else if (first >= 0xf0 && first <= 0xf4) {
                continuation(first == 0xf0 ? 0x90 : 0x80, first == 0xf4 ? 0x8f : 0xbf);
                continuation(0x80, 0xbf);
                continuation(0x80, 0xbf);
            } else {
                throw invalid();
            }
        }

        private void continuation(int min, int max) {
            int c = peek();
            if (c < min || c > max) throw invalid();
            pos++;
        }

        private void digits() {
            int start = pos;
            while (peek() >= '0' && peek() <= '9') pos++;
            if (pos == start) throw invalid();
        }

        private void space() {
            while (peek() == ' ' || peek() == '\n' || peek() == '\r' || peek() == '\t') pos++;
        }

        private int peek() { return pos < body.length ? body[pos] & 0xff : -1; }

        private void take(int c) {
            if (peek() != c) throw invalid();
            pos++;
        }
    }
}
