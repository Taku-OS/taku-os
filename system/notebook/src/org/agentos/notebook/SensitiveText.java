package org.agentos.notebook;

import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The one pipeline for text entering either library: identity, phone and bank card numbers are masked, credentials are
 * refused. Matching runs on a normalized copy, so full-width digits, separators and zero-width characters do not hide a
 * number, and the rest of the user's text is returned exactly as written. Links are taken apart and decoded first, so that
 * neither a parameter name nor a percent escape hides what they carry.
 */
public final class SensitiveText {
    public static final String MASK = "(number omitted)";
    public static final String REJECTED = "SENSITIVE_CONTENT_REJECTED";
    private static final String GAP = "[ \\t\\-.·_]{0,3}";
    private static final Pattern IDENTITY = Pattern.compile("(?<![0-9A-Za-z])[1-9](?:" + GAP + "[0-9]){16}" + GAP + "[0-9Xx](?![0-9A-Za-z])");
    private static final Pattern CARD = Pattern.compile("(?<![0-9A-Za-z])[2-6](?:" + GAP + "[0-9]){12,18}(?![0-9A-Za-z])");
    private static final Pattern PHONE = Pattern.compile("(?<![0-9A-Za-z+])(?:(?:\\+|00)?86" + GAP + ")?1" + GAP + "[3-9](?:" + GAP
            + "[0-9]){9}(?![0-9A-Za-z])|(?<![0-9A-Za-z])\\+[1-9](?:[ ()\\-.]{0,3}[0-9]){7,14}(?![0-9A-Za-z])");
    private static final String CREDENTIAL_NAME = "(?:access_token|refresh_token|id_token|auth_token|token|jwt|auth|auth_?key|access_?key|api_?key"
            + "|signature|sig|session(?:_?id)?|sid|password|passwd|pwd|secret|client_secret|ticket|x-amz-signature|x-amz-security-token|x-goog-signature)";
    /** A parameter name alone is enough, however short the value. */
    private static final Pattern CREDENTIAL = Pattern.compile("(?i)" + CREDENTIAL_NAME);
    private static final Pattern WORD = Pattern.compile("[^\\s<>\"。、「」『』【】《》]+");
    /** A scheme, www, a bare domain with a path, or the parameters of a relative link. */
    private static final Pattern LINK = Pattern.compile(
            "(?i)://|www\\.|[a-z0-9-]\\.[a-z]{2,24}(?::[0-9]{1,5})?[/?#]|[?&#;][^=\\s?&#;]{1,64}=");
    private static final Pattern ENCODED = Pattern.compile("%[0-9A-Fa-f]{2}");
    private static final int MAX_LAYERS = 3;
    private static final Pattern SECRET = Pattern.compile(
            "\\beyJ[A-Za-z0-9_-]{5,}\\.[A-Za-z0-9_-]{5,}\\.[A-Za-z0-9_-]{5,}"
            + "|(?i:\\bbearer\\s+[a-z0-9._~+/=-]{16,})"
            + "|\\b(?:sk|pk|rk)[-_][A-Za-z0-9_-]{20,}|\\bAKIA[0-9A-Z]{16}\\b|\\bAIza[0-9A-Za-z_-]{30,}"
            + "|\\bgh[pousr]_[A-Za-z0-9]{30,}|\\bgithub_pat_[A-Za-z0-9_]{30,}|\\bxox[abprs]-[A-Za-z0-9-]{10,}|\\bG-[0-9]{6}\\b"
            + "|-----BEGIN [A-Z ]*PRIVATE KEY-----"
            + "|(?i:\\b(?:api[_ -]?key|(?:access|refresh|auth|secret)[_ -]?(?:token|key)|client[_ -]?secret)\\b[\"']?\\s*(?:[:=]|is)\\s*[\"']?[a-z0-9._~+/=-]{12,})"
            + "|(?i:[?&#;]" + CREDENTIAL_NAME + "=[^&\\s#])"
            + "|(?i:\\b[a-z][a-z0-9+.-]*://[^/\\s:@]+:[^/\\s@]+@)"
            + "|(?i:(?:\\b(?:password|passcode|passphrase|passwd|pwd|pin code)\\b|密码|密碼|口令)\\s*(?:是|为|為|[:=]|\\bis\\b)\\s*[^\\s,。,;]{3,})"
            + "|(?i:(?:验证码|驗證碼|校验码|校驗碼|动态码|動態碼|动态密码|認証コード|確認コード|verification code|security code|authentication code|login code|one-time (?:code|password)|\\botp\\b)[^0-9\\n]{0,16}[0-9][0-9 -]{2,8}[0-9])"
            + "|(?i:(?<![0-9])[0-9]{4,8}(?![0-9])[^0-9\\n]{0,24}(?:验证码|校验码|动态码|(?:verification|security|authentication|login) code|one-time (?:code|password)))");

    private SensitiveText() {}

    private record Plain(String text, int[] from, int[] to) {}

    private static Plain normalize(String raw) {
        StringBuilder text = new StringBuilder(raw.length());
        int[] from = new int[raw.length() + 1], to = new int[raw.length() + 1];
        for (int i = 0; i < raw.length();) {
            int point = raw.codePointAt(i), next = i + Character.charCount(point);
            int type = Character.getType(point);
            if (type != Character.FORMAT && !(point >= 0xFE00 && point <= 0xFE0F) && point != 0x034F) {
                String same = point < 0x80 ? null : Normalizer.normalize(raw.substring(i, next), Normalizer.Form.NFKC);
                // Only one-to-one forms matter here: digits, letters, punctuation and spaces.
                char value = same == null ? (char) point : same.length() == 1 ? same.charAt(0) : '\uFFFC';
                if (type == Character.DASH_PUNCTUATION || value == '\u2212') value = '-';
                else if (type == Character.SPACE_SEPARATOR) value = ' ';
                else if (Character.isDigit(value)) value = (char) ('0' + Character.digit(value, 10));
                from[text.length()] = i;
                to[text.length()] = next;
                text.append(value);
            }
            i = next;
        }
        return new Plain(text.toString(), from, to);
    }

    private static String digits(String match) { return match.replaceAll("[^0-9Xx]", ""); }

    private static boolean identity(String match) {
        String id = digits(match);
        int year = Integer.parseInt(id.substring(6, 10)), month = Integer.parseInt(id.substring(10, 12)),
                day = Integer.parseInt(id.substring(12, 14));
        return year >= 1900 && year <= 2100 && month >= 1 && month <= 12 && day >= 1 && day <= 31;
    }

    private static boolean card(String match) {
        String number = digits(match);
        // A date-based order number also starts with 2; the only cards that do are 2221-2720.
        if (number.charAt(0) == '2') {
            int issuer = Integer.parseInt(number.substring(0, 4));
            if (number.length() != 16 || issuer < 2221 || issuer > 2720) return false;
        }
        int sum = 0;
        for (int i = number.length() - 1, place = 0; i >= 0; i--, place++) {
            int digit = number.charAt(i) - '0';
            if (place % 2 == 1 && (digit *= 2) > 9) digit -= 9;
            sum += digit;
        }
        return sum % 10 == 0;
    }

    /** @param masked the text with every number hidden; only worth keeping when there is no credential */
    public record Inspection(String masked, boolean credential, boolean number) {}

    private record Found(boolean credential, boolean number) {
        Found and(Found other) { return new Found(credential || other.credential, number || other.number); }
    }

    /** The only check. Everything below is a choice of what to do with its answer. */
    public static Inspection inspect(String raw) { return inspect(raw, false); }

    /** @param link the whole text is one link, whatever it looks like */
    private static Inspection inspect(String raw, boolean link) {
        if (raw == null || raw.isEmpty()) return new Inspection("", false, false);
        Plain plain = normalize(raw);
        boolean[] hidden = new boolean[plain.text.length()];
        boolean credential = SECRET.matcher(plain.text).find();
        hideNumbers(plain.text, hidden);
        if (link) credential |= link(plain.text, 0, plain.text.length(), 0, hidden).credential;
        else for (Matcher word = WORD.matcher(plain.text); word.find();)
            if (LINK.matcher(word.group()).find()) credential |= link(plain.text, word.start(), word.end(), 0, hidden).credential;
        StringBuilder result = new StringBuilder(raw.length());
        int copied = 0;
        for (int i = 0; i < hidden.length; i++) {
            if (!hidden[i]) continue;
            int end = i;
            while (end + 1 < hidden.length && hidden[end + 1]) end++;
            result.append(raw, copied, plain.from[i]).append(MASK);
            copied = plain.to[end];
            i = end;
        }
        return new Inspection(copied == 0 ? raw : result.append(raw, copied, raw.length()).toString(), credential, copied > 0);
    }

    /**
     * Path segments, parameter names, values and fragments, each on its own, so an escaped delimiter cannot join or split
     * them. A parameter ends its name at the first "=". All the rest is its value and is decoded in one piece, because a
     * redirect may escape only some of its own delimiters. What is decoded is checked like a link again.
     * @param layer how often this text has been decoded already
     * @param hidden receives the pieces that hold a number once decoded; null inside a decoded piece
     */
    private static Found link(String text, int start, int end, int layer, boolean[] hidden) {
        Found found = new Found(false, false);
        int valueEnd = start;
        for (int from = start, to; from < end; from = to + 1) {
            to = endOf("/?&;#=", text, from, end);
            boolean named = to < end && text.charAt(to) == '=';
            // A value may itself begin with a slash or hold another "=".
            if (named && to + 1 < end && "&;#".indexOf(text.charAt(to + 1)) < 0 && credentialName(text.substring(from, to)))
                found = new Found(true, found.number);
            if (from < valueEnd) continue;   // Already decoded with the value it belongs to. Only its plain names are left.
            found = found.and(decoded(text, from, to, layer, hidden));
            if (!named) continue;
            valueEnd = endOf("&;#", text, to + 1, end);
            found = found.and(decoded(text, to + 1, valueEnd, layer, hidden));
        }
        return found;
    }

    private static int endOf(String delimiters, String text, int from, int end) {
        while (from < end && delimiters.indexOf(text.charAt(from)) < 0) from++;
        return from;
    }

    private static Found decoded(String text, int from, int to, int layer, boolean[] hidden) {
        String piece = text.substring(from, to);
        if (!ENCODED.matcher(piece).find()) return new Found(false, false);
        // Nobody escapes an honest link this often. What cannot be read to the end is not accepted.
        if (layer == MAX_LAYERS) return new Found(true, false);
        String decoded = normalize(decode(piece)).text;
        boolean[] inside = new boolean[decoded.length()];
        hideNumbers(decoded, inside);
        Found found = link(decoded, 0, decoded.length(), layer + 1, null)
                .and(new Found(SECRET.matcher(decoded).find(), anyOf(inside)));
        if (found.number && hidden != null) java.util.Arrays.fill(hidden, from, to, true);
        return found;
    }

    private static boolean anyOf(boolean[] flags) {
        for (boolean flag : flags) if (flag) return true;
        return false;
    }

    /** Once decoded, what stands before the "=" may turn out to be a whole link that only ends in the name. */
    private static boolean credentialName(String name) {
        for (int layer = 0; layer < MAX_LAYERS && ENCODED.matcher(name).find(); layer++) name = normalize(decode(name)).text;
        return CREDENTIAL.matcher(name.replaceFirst("(?s)^.*[/?&;#=]", "")).matches();
    }

    /** Percent escapes as UTF-8. A plus stays a plus: it may begin a phone number. A stray percent sign stays as it is. */
    private static String decode(String text) {
        var bytes = new java.io.ByteArrayOutputStream();
        for (int i = 0; i < text.length();) {
            if (ENCODED.matcher(text).region(i, text.length()).lookingAt()) {
                bytes.write(Integer.parseInt(text, i + 1, i + 3, 16));
                i += 3;
            } else {
                int next = text.offsetByCodePoints(i, 1);
                bytes.writeBytes(text.substring(i, next).getBytes(StandardCharsets.UTF_8));
                i = next;
            }
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }

    private static void hideNumbers(String text, boolean[] hidden) {
        hide(IDENTITY, text, hidden, SensitiveText::identity);
        hide(CARD, text, hidden, SensitiveText::card);
        hide(PHONE, text, hidden, match -> true);
    }

    private static void hide(Pattern pattern, String text, boolean[] hidden, java.util.function.Predicate<String> valid) {
        for (Matcher match = pattern.matcher(text); match.find();)
            if (valid.test(match.group())) java.util.Arrays.fill(hidden, match.start(), match.end(), true);
    }

    public static String mask(String raw) { return inspect(raw).masked; }

    public static boolean hasNumber(String raw) { return inspect(raw).number; }

    /** A password, one-time code, token or key is present. Nothing around it is worth keeping. */
    public static boolean secret(String raw) { return inspect(raw).credential; }

    /** For text someone asked to save: masked, or refused as a whole. */
    public static String accept(String raw) {
        Inspection found = inspect(raw);
        if (found.credential) throw new IllegalArgumentException(REJECTED);
        return found.masked;
    }

    /** For text found automatically: masked, or replaced as a whole when it holds a credential. */
    public static String acceptFound(String raw, String instead) {
        Inspection found = inspect(raw);
        return found.credential ? instead : found.masked;
    }

    /** A link with a hole in it leads nowhere, so a number is treated like a credential here. */
    private static boolean personal(String url) {
        Inspection found = inspect(url, true);
        return found.credential || found.number;
    }

    /** For a link someone asked to save: refused when it carries a credential or a personal number. */
    public static String acceptLink(String url) {
        if (personal(url)) throw new IllegalArgumentException(REJECTED);
        return url;
    }

    /** For a link found automatically: one that carries either is left out, the item itself stays. */
    public static String acceptUrl(String url) { return url == null || personal(url) ? null : url; }
}
