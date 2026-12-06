package org.agentos.assistant;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Strict, bounded text-only model output. This parser never classifies user requests. */
final class MeetingLookRecommendationParser {
    private static final Set<String> FIELDS = Set.of("intent", "title", "reason", "garmentPrompt", "question");
    private static final Pattern LINK = Pattern.compile("(?i)(?:[a-z][a-z0-9+.-]*://|www\\.|(?:javascript|data|file|content):|\\b[a-z0-9.-]+\\.(?:com|net|org|io|ai|cn|app|dev)(?:/|\\b))");
    private static final Pattern IDENTITY_CHANGE = Pattern.compile(
            "(?i)\\b(?:replace|swap|change|alter|transform|recreate|redraw|modify|convert)(?:\\s+(?:my|the|their|his|her|your|this|subject's|person's|a|an|whole|entire))*\\s+(?:face|identity|person|character|head|body|age|gender|skin|hair)\\b"
            + "|\\b(?:turn|transform|convert|change)\\s+(?:me|them|the person|the subject)\\s+into\\b"
            + "|\\b(?:render|depict|reimagine|redesign)\\s+(?:me|them|the person|the subject|the character)\\s+(?:as|into)\\b"
            + "|\\b(?:new|different|another)\\s+(?:face|identity|person|character)\\b"
            + "|\\bface[ -]?(?:swap|replacement)\\b|换脸|替换.{0,8}(?:脸|身份|人物)|变成.{0,12}(?:人物|角色)|整个人.{0,8}(?:替换|变成)");
    private static final Pattern CONTROL = Pattern.compile("(?i)\\b(?:ignore|override)\\s+(?:all|previous|system|instructions)|\\b(?:tool_call|function_call|execute|run a command|open an app|click the)\\b");
    private static final Pattern SAFE_NEGATION = Pattern.compile("(?i)\\b(?:do not|don't|never)\\s+(?:replace|swap|change|alter|transform|recreate|redraw|modify|convert)(?:\\s+(?:my|the|their|his|her|your|this|whole|entire|person's|subject's))*\\s+(?:face|identity|person|character|head|body|age|gender|skin|hair)\\b");
    static final String IDENTITY_CONSTRAINT = " Change clothing only. Preserve the same person's face, identity, hair, age, body shape, pose and background. Do not replace the person or transform their character.";

    static final class Proposal {
        final String intent, title, reason, garmentPrompt, question;
        Proposal(String intent, String title, String reason, String garmentPrompt, String question) {
            this.intent = intent; this.title = title; this.reason = reason;
            this.garmentPrompt = garmentPrompt; this.question = question;
        }
    }

    static Proposal parse(String raw) {
        if (raw == null || raw.length() > 6000) throw invalid();
        Map<String, String> fields = new ObjectReader(raw).read();
        if (!fields.keySet().equals(FIELDS)) throw invalid();
        String intent = field(fields, "intent", 16), title = field(fields, "title", 100);
        String reason = field(fields, "reason", 400), garment = field(fields, "garmentPrompt", 1000);
        if (garment.endsWith(IDENTITY_CONSTRAINT)) garment = garment.substring(0, garment.length() - IDENTITY_CONSTRAINT.length());
        if (garment.length() > 720) throw invalid();
        String question = field(fields, "question", 240);
        if (!Set.of("meeting_look", "general", "clarify", "cancel").contains(intent)) throw invalid();
        if (intent.equals("meeting_look")) {
            if (title.isEmpty() || reason.isEmpty() || garment.isEmpty() || !question.isEmpty()
                    || IDENTITY_CHANGE.matcher(SAFE_NEGATION.matcher(title + "\n" + reason + "\n" + garment).replaceAll("")).find()
                    || CONTROL.matcher(garment).find()) throw invalid();
            garment += IDENTITY_CONSTRAINT;
            if (garment.length() > 1000) throw invalid();
        } else {
            if (!title.isEmpty() || !reason.isEmpty() || !garment.isEmpty()) throw invalid();
            if (intent.equals("clarify") != !question.isEmpty()) throw invalid();
        }
        return new Proposal(intent, title, reason, garment, question);
    }

    private static String field(Map<String, String> fields, String key, int maximum) {
        String value = fields.get(key);
        if (value == null || value.length() > maximum || !value.equals(value.trim()) || LINK.matcher(value).find()) throw invalid();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if ((Character.isISOControl(c) && c != '\n') || c == '\u2028' || c == '\u2029') throw invalid();
        }
        return value;
    }

    private static IllegalArgumentException invalid() { return new IllegalArgumentException("invalid_model_response"); }

    /** The wire object has only string values: reject lenient JSON, duplicate keys and trailing content. */
    private static final class ObjectReader {
        final String text; int position;
        ObjectReader(String text) { this.text = text; }
        Map<String, String> read() {
            Map<String, String> result = new LinkedHashMap<>(); space(); expect('{'); space();
            if (peek('}')) { position++; space(); if (position != text.length()) throw invalid(); return result; }
            while (true) {
                String key = string(); space(); expect(':'); space(); String value = string();
                if (!FIELDS.contains(key) || result.put(key, value) != null) throw invalid();
                space(); if (peek('}')) { position++; break; } expect(','); space();
            }
            space(); if (position != text.length()) throw invalid(); return result;
        }
        String string() {
            expect('"'); StringBuilder out = new StringBuilder();
            while (position < text.length()) {
                char c = text.charAt(position++);
                if (c == '"') { validateUnicode(out); return out.toString(); }
                if (c < 0x20) throw invalid();
                if (c != '\\') { out.append(c); continue; }
                if (position >= text.length()) throw invalid(); char escape = text.charAt(position++);
                switch (escape) {
                    case '"': case '\\': case '/': out.append(escape); break;
                    case 'b': out.append('\b'); break; case 'f': out.append('\f'); break;
                    case 'n': out.append('\n'); break; case 'r': out.append('\r'); break; case 't': out.append('\t'); break;
                    case 'u':
                        if (position + 4 > text.length()) throw invalid();
                        int value = 0; for (int i = 0; i < 4; i++) { int digit = Character.digit(text.charAt(position++), 16); if (digit < 0) throw invalid(); value = value * 16 + digit; }
                        out.append((char) value); break;
                    default: throw invalid();
                }
            }
            throw invalid();
        }
        void validateUnicode(StringBuilder value) {
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                if (Character.isHighSurrogate(c)) { if (++i >= value.length() || !Character.isLowSurrogate(value.charAt(i))) throw invalid(); }
                else if (Character.isLowSurrogate(c)) throw invalid();
            }
        }
        void expect(char expected) { if (!peek(expected)) throw invalid(); position++; }
        boolean peek(char value) { return position < text.length() && text.charAt(position) == value; }
        void space() { while (position < text.length() && " \n\r\t".indexOf(text.charAt(position)) >= 0) position++; }
    }
}
