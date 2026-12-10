package org.agentos.lab;

import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Lossless JSON splice: only old, positively identified background tool images change.
 * No request state, payload logging, credentials, user images or server-side history access.
 */
final class ScreenScreenshotWindow {
    static final int KEEP = 3;
    static final int MAX_BYTES = 16 * 1024 * 1024;
    private static final Set<String> ACTIONS = Set.of("observe_background", "tap", "swipe", "type_text", "press_key");

    static byte[] trim(byte[] body) { return trim(body, KEEP); }
    static byte[] trim(byte[] body, int keep) {
        if (body.length > MAX_BYTES || keep < 1 || keep > 100) return body;
        try {
            String text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(body)).toString();
            Node root = new Parser(text).parse();
            // Incremental server history cannot be safely shortened by a stateless HTTP relay.
            if (root.object == null || (root.get("previous_response_id") != null
                    && !"null".equals(root.get("previous_response_id").literal))) return body;
            Node input = root.get("input");
            if (input == null || input.array == null) return body;
            Map<String, String> calls = new HashMap<>();
            List<Node> images = new ArrayList<>();
            for (Node item : input.array) {
                String type = item.string("type"), id = item.string("call_id");
                if ("function_call".equals(type) || "custom_tool_call".equals(type)) {
                    String name = item.string("name"), namespace = item.string("namespace");
                    if (name != null && id != null) calls.put(id, normalize(name, namespace));
                }
                if (!("function_call_output".equals(type) || "custom_tool_call_output".equals(type))
                        || item.get("role") != null) continue;
                Node output = item.get("output");
                if (output == null || output.array == null) continue;
                boolean screen = false;
                for (Node part : output.array) {
                    if (!"input_text".equals(part.string("type"))) continue;
                    String metadata = part.string("text");
                    if (metadata == null || metadata.length() > 64 * 1024) continue;
                    Node meta;
                    try { meta = new Parser(metadata).parse(); } catch (IllegalArgumentException invalid) { continue; }
                    Node frame = meta.get("frame");
                    boolean identity = meta.number("displayId") && frame != null && frame.number("frameSequence");
                    boolean marked = "background-v1".equals(meta.string("takuScreenshot"));
                    boolean legacy = ACTIONS.contains(calls.getOrDefault(id, ""))
                            && meta.string("screenKey") != null && meta.string("generation") != null;
                    screen |= identity && (marked || legacy);
                }
                if (!screen) continue;
                // An explicit non-screen tool wins over copied/accidental screen metadata.
                if (calls.containsKey(id) && !ACTIONS.contains(calls.get(id))) continue;
                for (Node part : output.array) {
                    String url = part.string("image_url");
                    if ("input_image".equals(part.string("type")) && url != null
                            && (url.startsWith("data:image/png;base64,") || url.startsWith("data:image/jpeg;base64,")))
                        images.add(part);
                }
            }
            if (images.size() <= keep) return body;
            String placeholder = "{\"type\":\"input_text\",\"text\":\"[Earlier background screenshot omitted; latest " + keep + " frames retained.]\"}";
            StringBuilder result = new StringBuilder(text.length());
            int pos = 0;
            for (int i = 0; i < images.size() - keep; i++) {
                Node image = images.get(i);
                result.append(text, pos, image.start).append(placeholder);
                pos = image.end;
            }
            result.append(text, pos, text.length());
            return result.toString().getBytes(StandardCharsets.UTF_8);
        } catch (Exception invalid) {
            return body; // Unknown/malformed/oversized JSON is forwarded byte-for-byte.
        }
    }

    private static String normalize(String name, String namespace) {
        if ("taku_phone".equals(namespace) && ACTIONS.contains(name)) return name;
        for (String prefix : new String[]{"taku_phone.", "taku_phone/", "taku_phone__"})
            if (name.startsWith(prefix)) return name.substring(prefix.length());
        // Older dynamic-tool transport flattened the namespace. Metadata is still required.
        return namespace == null && ACTIONS.contains(name) ? name : "";
    }

    private static final class Node {
        int start, end;
        String literal, value;
        Map<String, Node> object;
        List<Node> array;
        Node get(String key) { return object == null ? null : object.get(key); }
        String string(String key) { Node n = get(key); return n == null ? null : n.value; }
        boolean number(String key) {
            Node n = get(key);
            return n != null && n.literal != null && n.literal.matches("[0-9]+");
        }
    }

    /** Strict bounded parser; retains source spans to preserve every unrelated byte and number. */
    private static final class Parser {
        final String text;
        int pos, nodes;
        Parser(String text) { this.text = text; }
        Node parse() {
            Node n = value(0); space();
            if (pos != text.length()) throw invalid();
            return n;
        }
        Node value(int depth) {
            if (depth > 64 || ++nodes > 100000) throw invalid();
            space(); Node n = new Node(); n.start = pos;
            char c = peek();
            if (c == '{') {
                pos++; n.object = new HashMap<>(); space();
                if (peek() != '}') while (true) {
                    space(); String key = string(); space(); take(':');
                    if (n.object.put(key, value(depth + 1)) != null) throw invalid();
                    space(); if (peek() != ',') break; pos++;
                }
                take('}');
            } else if (c == '[') {
                pos++; n.array = new ArrayList<>(); space();
                if (peek() != ']') while (true) {
                    n.array.add(value(depth + 1)); space(); if (peek() != ',') break; pos++;
                }
                take(']');
            } else if (c == '"') n.value = string();
            else {
                int start = pos;
                if (text.startsWith("true", pos)) pos += 4;
                else if (text.startsWith("false", pos)) pos += 5;
                else if (text.startsWith("null", pos)) pos += 4;
                else {
                    if (peek() == '-') pos++;
                    if (peek() == '0') pos++;
                    else { if (peek() < '1' || peek() > '9') throw invalid(); digits(); }
                    if (peek() == '.') { pos++; requireDigit(); digits(); }
                    if (peek() == 'e' || peek() == 'E') {
                        pos++; if (peek() == '+' || peek() == '-') pos++;
                        requireDigit(); digits();
                    }
                }
                n.literal = text.substring(start, pos);
            }
            n.end = pos; return n;
        }
        String string() {
            take('"'); StringBuilder out = new StringBuilder();
            while (true) {
                char c = peek(); pos++;
                if (c == '"') return out.toString();
                if (c < 32) throw invalid();
                if (c == '\\') {
                    c = peek(); pos++;
                    switch (c) {
                        case '"': case '\\': case '/': break;
                        case 'b': c = '\b'; break;
                        case 'f': c = '\f'; break;
                        case 'n': c = '\n'; break;
                        case 'r': c = '\r'; break;
                        case 't': c = '\t'; break;
                        case 'u':
                            int code = 0;
                            for (int i = 0; i < 4; i++) {
                                int digit = Character.digit(peek(), 16); pos++;
                                if (digit < 0) throw invalid(); code = code * 16 + digit;
                            }
                            c = (char) code; break;
                        default: throw invalid();
                    }
                }
                out.append(c);
            }
        }
        void digits() { while (peek() >= '0' && peek() <= '9') pos++; }
        void requireDigit() { if (peek() < '0' || peek() > '9') throw invalid(); }
        void space() { while (peek() == ' ' || peek() == '\n' || peek() == '\r' || peek() == '\t') pos++; }
        char peek() { return pos < text.length() ? text.charAt(pos) : 0; }
        void take(char c) { if (peek() != c) throw invalid(); pos++; }
        IllegalArgumentException invalid() { return new IllegalArgumentException("Unsupported JSON"); }
    }
}
