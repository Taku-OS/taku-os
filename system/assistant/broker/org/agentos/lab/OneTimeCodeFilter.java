package org.agentos.lab;

import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Recognizes one-time codes (verification codes, dynamic passwords, login PINs, parcel pickup codes) and
 * credential-like tokens in short message text. A match is a hard stop for the `sms` proactive event
 * source: the message is dropped before it reaches the event bus, and nothing about it is stored.
 *
 * <p>The rule is deliberately broad. A missed bill reminder costs the user nothing they cannot see in
 * Messages; a code that reaches an agent turn could be replayed or leaked. Compiled into both the
 * Assistant app (the SMS receiver filters before any call leaves the process) and the task service
 * (which enforces it again for every producer).
 */
public final class OneTimeCodeFilter {
    /** Words that name a code outright, in Chinese, English and Japanese. */
    private static final Pattern CODE_WORDS = Pattern.compile(
            "验证码|驗證碼|校验码|校驗碼|动态码|動態碼|动态密码|動態密碼|动态口令|動態口令|确认码|確認碼|安全码|安全碼|激活码|激活碼"
                    + "|认证码|認證碼|授权码|授權碼|短信码|登录码|登錄碼|登入码|登入碼|口令|一次性密码|一次性密碼|取件码|取件碼|提货码|提貨碼|密码|密碼"
                    + "|認証コード|確認コード|ワンタイム"
                    + "|verification code|verify code|security code|authentication code|auth code|confirmation code|access code"
                    + "|login code|log-in code|sign-in code|signin code|passcode|pass code|one-time|one time password|otp\\b|\\b2fa\\b"
                    + "|two-factor|2-step|two-step|\\bpin\\b|\\bpin code|your code|code is|is your .{0,20}code");
    /** Phrases that accompany codes even when the word "code" is missing. */
    private static final Pattern SECRECY = Pattern.compile(
            "请勿泄露|請勿洩露|请勿告知|切勿告知|请勿转发|不要告诉|勿将.{0,8}告诉|泄露给他人|do not share|don't share|never share|do not disclose|do not give");
    /** A standalone 4-8 character code: digits, or letters and digits mixed (e.g. G-123456, 4F7K2Q). */
    private static final Pattern CODE_TOKEN = Pattern.compile(
            "(?<![A-Za-z0-9])(?:[A-Za-z]-)?(?:\\d{4,8}|(?=[A-Za-z0-9]{4,8}(?![A-Za-z0-9]))(?=[A-Za-z]*\\d)(?=\\d*[A-Za-z])[A-Za-z0-9]{4,8})(?![A-Za-z0-9])");
    /** A generic code word near a token ("code", "码", "pin"), which alone is not enough. */
    private static final Pattern WEAK_CODE_WORD = Pattern.compile("(?:码|碼|\\bcode|コード|\\bpin|\\bkey|密钥|密鑰) *[:#]? *$");
    /** API keys and bearer tokens pasted into messages. */
    private static final Pattern SECRET_TOKEN = Pattern.compile("sk-[A-Za-z0-9_-]{20,}|bearer [A-Za-z0-9._-]{20,}|\\bG-\\d{6}\\b");

    private static final Pattern INVISIBLE = Pattern.compile("[\\p{Cf}\\u034f\\ufe00-\\ufe0f\\x{E0100}-\\x{E01EF}]");
    private static final Pattern SPACE = Pattern.compile("[\\s\\p{Z}]+");
    // Match the entire numeric run: never extract six digits from a phone number or date.
    private static final Pattern GROUPED_CODE = Pattern.compile(
            "(?:\\bcode|\\bpin|码|碼|コード) *[:#]? *([0-9]+(?:[ -]+[0-9]+)+)(?![0-9])");
    private static final Pattern DATE = Pattern.compile("(?:[0-9]{4}-[0-9]{1,2}-[0-9]{1,2}|[0-9]{1,2}-[0-9]{1,2}-[0-9]{2,4})");

    private static boolean isDate(String token) {
        if (!DATE.matcher(token).matches()) return false;
        String[] parts = token.split("-");
        int first = Integer.parseInt(parts[0]), second = Integer.parseInt(parts[1]);
        return parts[0].length() == 4 ? second >= 1 && second <= 12 && Integer.parseInt(parts[2]) <= 31
                : first >= 1 && second >= 1 && (first <= 12 && second <= 31 || first <= 31 && second <= 12);
    }

    private OneTimeCodeFilter() {}

    /** True when {@code text} names, carries or guards a one-time code or a credential. */
    public static boolean matches(String text) {
        if (text == null || text.isEmpty()) return false;
        text = SPACE.matcher(INVISIBLE.matcher(Normalizer.normalize(text, Normalizer.Form.NFKC)).replaceAll("")).replaceAll(" ");
        String lower = text.toLowerCase(Locale.ROOT);
        if (SECRET_TOKEN.matcher(lower).find() || SECRET_TOKEN.matcher(text).find()) return true;
        if (CODE_WORDS.matcher(lower).find() || SECRECY.matcher(lower).find()) return true;
        // A bare 4-8 character token next to a generic code word ("取件 码 8821", "code 4471") is treated as a code too.
        Matcher tokens = CODE_TOKEN.matcher(lower);
        while (tokens.find()) {
            if (WEAK_CODE_WORD.matcher(lower.substring(0, tokens.start())).find()
                    && !lower.substring(tokens.end()).matches("^[ -]+[0-9].*")) return true;
        }
        Matcher grouped = GROUPED_CODE.matcher(lower);
        while (grouped.find()) {
            String token = grouped.group(1);
            int digits = token.replace(" ", "").replace("-", "").length();
            if (digits >= 4 && digits <= 8 && !isDate(token)) return true;
        }
        return false;
    }
}
