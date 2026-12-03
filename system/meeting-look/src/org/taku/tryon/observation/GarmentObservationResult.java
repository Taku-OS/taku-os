// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.observation;

import java.util.HashSet;
import java.util.Set;

/** Pure Java, schema-specific JSON parsing. A model response never contains executable actions. */
public final class GarmentObservationResult {
    public static final int MAX_JSON_CHARS = 4096;
    public static final double MIN_REGION_SIDE = .03;
    public static final double MIN_REGION_AREA = .005;
    public static final double MAX_REGION_AREA = .90;

    public final boolean isLiveUi, garmentDisplay, clearGarment;
    public final String category;
    public final int selectedFrame;
    /** Read-only by contract; normalized [left, top, right, bottom] in the selected original frame. */
    public final double[] region;

    private GarmentObservationResult(boolean live, boolean display, boolean clear,
            String category, int selectedFrame, double[] region) {
        isLiveUi = live;
        garmentDisplay = display;
        clearGarment = clear;
        this.category = category;
        this.selectedFrame = selectedFrame;
        this.region = region == null ? null : region.clone();
    }

    public boolean shouldOffer() {
        return isLiveUi && garmentDisplay && clearGarment && selectedFrame == 2
                && (category.equals("outfit") || category.equals("hat")) && validRegion(region);
    }

    public static GarmentObservationResult parse(String raw) {
        if (raw == null || raw.length() > MAX_JSON_CHARS) throw invalid();
        Reader reader = new Reader(raw);
        Set<String> keys = new HashSet<>();
        boolean live = false, display = false, clear = false;
        String category = null;
        int selected = -1;
        double[] region = null;
        reader.expect('{');
        if (reader.consume('}')) throw invalid();
        do {
            String key = reader.string();
            if (!keys.add(key)) throw invalid();
            reader.expect(':');
            switch (key) {
                case "is_live_ui": live = reader.bool(); break;
                case "garment_display": display = reader.bool(); break;
                case "clear_garment": clear = reader.bool(); break;
                case "category": category = reader.string(); break;
                case "selected_frame": selected = reader.integer(); break;
                case "region": region = reader.region(); break;
                default: throw invalid();
            }
            if (reader.consume('}')) break;
            reader.expect(',');
            // A following string is mandatory; trailing commas cannot be accepted.
        } while (true);
        if (!reader.finished() || keys.size() != 6 || category == null
                || !(category.equals("outfit") || category.equals("hat") || category.equals("none"))
                || selected < -1 || selected > 2) throw invalid();
        if (category.equals("none")) {
            if (selected != -1 || region != null) throw invalid();
        } else if (selected < 0 || !validRegion(region)) {
            throw invalid();
        }
        return new GarmentObservationResult(live, display, clear, category, selected, region);
    }

    private static boolean validRegion(double[] r) {
        if (r == null || r.length != 4) return false;
        for (double value : r) if (!Double.isFinite(value) || value < 0 || value > 1) return false;
        double width = r[2] - r[0], height = r[3] - r[1], area = width * height;
        return width >= MIN_REGION_SIDE && height >= MIN_REGION_SIDE
                && area >= MIN_REGION_AREA && area <= MAX_REGION_AREA;
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("invalid_garment_observation");
    }

    /** Intentionally small: standard JSON tokens for this fixed schema, without org.json coercions. */
    private static final class Reader {
        final String input;
        int at;
        Reader(String input) { this.input = input; }
        void whitespace() {
            while (at < input.length()) {
                char c = input.charAt(at);
                if (c != ' ' && c != '\t' && c != '\r' && c != '\n') break;
                at++;
            }
        }
        boolean consume(char c) {
            whitespace();
            if (at < input.length() && input.charAt(at) == c) { at++; return true; }
            return false;
        }
        void expect(char c) { if (!consume(c)) throw invalid(); }
        boolean finished() { whitespace(); return at == input.length(); }
        boolean word(String word) {
            whitespace();
            if (!input.startsWith(word, at)) return false;
            at += word.length();
            return true;
        }
        boolean bool() {
            if (word("true")) return true;
            if (word("false")) return false;
            throw invalid();
        }
        String string() {
            expect('"');
            StringBuilder out = new StringBuilder();
            while (at < input.length()) {
                char c = input.charAt(at++);
                if (c == '"') return out.toString();
                if (c < 0x20) throw invalid();
                if (c != '\\') { out.append(c); continue; }
                if (at == input.length()) throw invalid();
                char escape = input.charAt(at++);
                switch (escape) {
                    case '"': case '\\': case '/': out.append(escape); break;
                    case 'b': out.append('\b'); break;
                    case 'f': out.append('\f'); break;
                    case 'n': out.append('\n'); break;
                    case 'r': out.append('\r'); break;
                    case 't': out.append('\t'); break;
                    case 'u':
                        if (input.length() - at < 4) throw invalid();
                        int value = 0;
                        for (int n = 0; n < 4; n++) {
                            char digit = input.charAt(at++);
                            int part = digit >= '0' && digit <= '9' ? digit - '0'
                                    : digit >= 'a' && digit <= 'f' ? digit - 'a' + 10
                                    : digit >= 'A' && digit <= 'F' ? digit - 'A' + 10 : -1;
                            if (part < 0) throw invalid();
                            value = value * 16 + part;
                        }
                        out.append((char) value);
                        break;
                    default: throw invalid();
                }
            }
            throw invalid();
        }
        boolean digit() { return at < input.length() && input.charAt(at) >= '0' && input.charAt(at) <= '9'; }
        String number() {
            whitespace();
            int start = at;
            if (at < input.length() && input.charAt(at) == '-') at++;
            if (!digit()) throw invalid();
            if (input.charAt(at) == '0') at++;
            else while (digit()) at++;
            if (at < input.length() && input.charAt(at) == '.') {
                at++;
                if (!digit()) throw invalid();
                while (digit()) at++;
            }
            if (at < input.length() && (input.charAt(at) == 'e' || input.charAt(at) == 'E')) {
                at++;
                if (at < input.length() && (input.charAt(at) == '+' || input.charAt(at) == '-')) at++;
                if (!digit()) throw invalid();
                while (digit()) at++;
            }
            return input.substring(start, at);
        }
        int integer() {
            String token = number();
            if (token.indexOf('.') >= 0 || token.indexOf('e') >= 0 || token.indexOf('E') >= 0) throw invalid();
            try { return Integer.parseInt(token); }
            catch (NumberFormatException failure) { throw invalid(); }
        }
        double[] region() {
            if (word("null")) return null;
            expect('[');
            double[] values = new double[4];
            for (int index = 0; index < 4; index++) {
                if (index > 0) expect(',');
                try { values[index] = Double.parseDouble(number()); }
                catch (NumberFormatException failure) { throw invalid(); }
                if (!Double.isFinite(values[index])) throw invalid();
            }
            expect(']');
            return values;
        }
    }
}
