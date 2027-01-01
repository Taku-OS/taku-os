package org.agentos.notebook;

import java.text.Normalizer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The one pipeline for text entering either library: identity, phone and bank card numbers are masked, credentials are
 * refused. Matching runs on a normalized copy, so full-width digits, separators and zero-width characters do not hide a
 * number, and the rest of the user's text is returned exactly as written.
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
    /** In a link the parameter name alone is enough, however short the value. */
    private static final Pattern LINK_CREDENTIAL = Pattern.compile("(?i)[?&#;]" + CREDENTIAL_NAME + "=[^&\\s#]");
    private static final Pattern SECRET = Pattern.compile(
            "\\beyJ[A-Za-z0-9_-]{5,}\\.[A-Za-z0-9_-]{5,}\\.[A-Za-z0-9_-]{5,}"
            + "|(?i:\\bbearer\\s+[a-z0-9._~+/=-]{16,})"
            + "|\\b(?:sk|pk|rk)[-_][A-Za-z0-9_-]{20,}|\\bAKIA[0-9A-Z]{16}\\b|\\bAIza[0-9A-Za-z_-]{30,}"
            + "|\\bgh[pousr]_[A-Za-z0-9]{30,}|\\bgithub_pat_[A-Za-z0-9_]{30,}|\\bxox[abprs]-[A-Za-z0-9-]{10,}|\\bG-[0-9]{6}\\b"
            + "|-----BEGIN [A-Z ]*PRIVATE KEY-----"
            + "|(?i:\\b(?:api[_ -]?key|(?:access|refresh|auth|secret)[_ -]?(?:token|key)|client[_ -]?secret)\\b[\"']?\\s*(?:[:=]|is)\\s*[\"']?[a-z0-9._~+/=-]{12,})"
            + "|(?i:[?&#;]" + CREDENTIAL_NAME + "=[^&\\s#]{6,})"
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

    public static String mask(String raw) {
        if (raw == null || raw.chars().noneMatch(Character::isDigit)) return raw == null ? "" : raw;
        Plain plain = normalize(raw);
        boolean[] hidden = new boolean[plain.text.length()];
        hide(IDENTITY, plain.text, hidden, SensitiveText::identity);
        hide(CARD, plain.text, hidden, SensitiveText::card);
        hide(PHONE, plain.text, hidden, match -> true);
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
        return copied == 0 ? raw : result.append(raw, copied, raw.length()).toString();
    }

    private static void hide(Pattern pattern, String text, boolean[] hidden, java.util.function.Predicate<String> valid) {
        for (Matcher match = pattern.matcher(text); match.find();)
            if (valid.test(match.group())) java.util.Arrays.fill(hidden, match.start(), match.end(), true);
    }

    public static boolean hasNumber(String raw) { return raw != null && !mask(raw).equals(raw); }

    /** A password, one-time code, token or key is present. Nothing around it is worth keeping. */
    public static boolean secret(String raw) {
        return raw != null && !raw.isEmpty() && SECRET.matcher(normalize(raw).text).find();
    }

    /** For text someone asked to save: masked, or refused as a whole. */
    public static String accept(String raw) {
        if (secret(raw)) throw new IllegalArgumentException(REJECTED);
        return mask(raw);
    }

    /** For text found automatically: masked, or replaced as a whole when it holds a credential. */
    public static String acceptFound(String raw, String instead) { return secret(raw) ? instead : mask(raw); }

    private static boolean credentialLink(String url) {
        // A percent sign that starts no valid escape stays as it is.
        String decoded = android.net.Uri.decode(url);
        return secret(url) || secret(decoded) || LINK_CREDENTIAL.matcher(normalize(url).text).find()
                || LINK_CREDENTIAL.matcher(normalize(decoded).text).find();
    }

    /** For a link someone asked to save: refused when it carries a credential. */
    public static String acceptLink(String url) {
        if (url != null && credentialLink(url)) throw new IllegalArgumentException(REJECTED);
        return url;
    }

    /** For a link found automatically: one that carries a credential is left out, the item itself stays. */
    public static String acceptUrl(String url) { return url == null || credentialLink(url) ? null : url; }
}
