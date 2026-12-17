package org.agentos.lab;

import java.util.Iterator;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * What a connected app reported must not reach a model when it is a code, an account-security notice
 * or private (credentials, identity documents, card numbers, health, government and tax). Matching is
 * text only, in Chinese and English, with no model: an event with any such text in any field is
 * dropped whole before the event bus, and only its category is counted.
 *
 * <p>The rules name the thing itself ("verification code", "password reset", "lab results") rather
 * than single words, so ordinary mail that mentions a code, a password field or a test run still
 * passes. Bills, orders, deliveries and ordinary bank notices are not filtered; a card number in
 * them is: any Luhn-valid 13 to 19 digit number starting with 2 to 6.
 *
 * <p>Android's regular expressions read a character class that opens with a colon ({@code [:})
 * as a POSIX property and fail to compile, so no class here starts with one.
 */
final class ConnectorSafety {
    static final String ONE_TIME_CODE = "one_time_code", ACCOUNT_SECURITY = "account_security", CREDENTIALS = "credentials",
            IDENTITY = "identity_document", CARD_NUMBER = "card_number", MEDICAL = "medical", GOVERNMENT = "government_tax";
    /** Every category, in the order they are checked. */
    static final String[] CATEGORIES = {ONE_TIME_CODE, ACCOUNT_SECURITY, CREDENTIALS, IDENTITY, CARD_NUMBER, MEDICAL, GOVERNMENT};
    /** How much text of one event is read; an event longer than this is judged by its beginning. */
    static final int MAX_CHARS = 60_000;

    private static final int FLAGS = Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE;
    private static final Pattern CODE = Pattern.compile(
            "验证码|驗證碼|校验码|校驗碼|动态码|動態碼|动态密码|動態密碼|动态口令|動態口令|一次性密码|一次性密碼|登录码|登錄碼|登入码|确认码|確認碼|安全码|安全碼"
                    + "|認証コード|確認コード|ワンタイムパスワード"
                    + "|verification code|verify code|security code|authentication code|login code|log-in code|sign[- ]?in code|confirmation code"
                    + "|one[- ]time pass(?:word|code)|one[- ]time code|passcode|\\botp\\b|2fa code|two[- ]factor (?:authentication )?code|access code is"
                    + "|(?<!promo |discount |coupon |gift |referral |voucher |offer )code (?:is|:)\\s*(?=[A-Z0-9]*\\d)[A-Z0-9]{4,8}\\b", FLAGS);
    private static final Pattern SECURITY = Pattern.compile(
            "password reset|reset (?:your )?password|password (?:was |has been )?changed|change your password|new (?:sign[- ]?in|login|log-in)\\b|(?:from|on|to) a new device|new device (?:sign[- ]?in|login)"
                    + "|signed in (?:on|from|to|with)|sign[- ]?in attempt|login attempt|unusual (?:sign[- ]?in|activity|login)|suspicious (?:activity|sign[- ]?in|login)"
                    + "|security (?:alert|notification|notice|warning)|critical security|account recovery|recover your account|recovery (?:email|phone|code)"
                    + "|two[- ]factor|2[- ]step verification|two[- ]step verification|verify (?:your|it'?s) (?:identity|account|email)|verify it'?s you"
                    + "|account (?:was |has been )?(?:locked|suspended|compromised|disabled)|app password"
                    + "|密码重置|重置密码|修改密码|密码已修改|密码已更改|新设备登录|新設備登入|异地登录|異地登錄|登录提醒|登录通知|登入通知|安全提醒|安全警报|安全警報|安全中心"
                    + "|账号安全|账户安全|帐号安全|帳號安全|异常登录|可疑登录|两步验证|兩步驗證|二次验证|双重验证|账号找回|找回密码|身份验证|身份驗證|账号被冻结|账户被锁定", FLAGS);
    private static final Pattern CREDENTIAL = Pattern.compile(
            "your (?:temporary |new )?password is|password\\s*[：:]\\s*\\S|密码[是为：:]\\s*\\S|密碼[是為：:]\\s*\\S|初始密码|临时密码"
                    + "|api[ _-]?key\\s*[=：:]|secret[ _-]?key|access[ _-]?token\\s*[=：:]|private key|-----BEGIN"
                    + "|\\bAKIA[0-9A-Z]{16}\\b|\\bgh[pousr]_[A-Za-z0-9]{30,}|\\bxox[abposr]-[A-Za-z0-9-]{10,}|\\bsk-[A-Za-z0-9_-]{20,}|bearer [A-Za-z0-9._-]{20,}", FLAGS);
    private static final Pattern IDENTITY_WORDS = Pattern.compile(
            "passport (?:number|no\\.?)|social security (?:number|no\\.?|card)|\\bssn\\b|driver'?s licen[cs]e (?:number|no\\.?)|national id (?:number|no\\.?)"
                    + "|tax (?:id|identification) number|\\bitin\\b|身份证号|身份證號|身份证号码|护照号|護照號|社保号|社会保障号|驾驶证号|驾照号", FLAGS);
    /** A mainland identity number: 6-digit area, a birth date, 3 digits and a check character. */
    private static final Pattern CN_ID = Pattern.compile("(?<![0-9])[1-9]\\d{5}(?:19|20)\\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\\d|3[01])\\d{3}[0-9Xx](?![0-9A-Za-z])");
    private static final Pattern SSN = Pattern.compile("(?<![0-9-])(?!000|666|9\\d\\d)\\d{3}-(?!00)\\d{2}-(?!0000)\\d{4}(?![0-9-])");
    /**
     * 13 to 19 digits, possibly grouped by spaces or dashes, starting with 2 to 6 as card networks'
     * numbers do (so a millisecond timestamp, which starts with 1, is not one), and not part of a longer
     * token such as an ID.
     */
    private static final Pattern CARD_DIGITS = Pattern.compile("(?<![0-9A-Za-z_])[2-6](?:[ -]?\\d){12,18}(?![0-9A-Za-z_])");
    private static final Pattern HEALTH = Pattern.compile(
            "lab (?:test )?results?|blood (?:test|work|panel)|medical (?:record|report|test|result)|health (?:record|summary)|test results? (?:are|is) (?:ready|available) in your"
                    + "|prescription|patient portal|diagnos(?:is|ed|tic report)|biopsy|pathology|radiology report|imaging results?|after visit summary|mychart"
                    + "|诊断|診斷|化验|化驗|检验报告|檢驗報告|检查报告|檢查報告|检查结果|体检报告|體檢報告|处方|處方|病历|病歷|病理|医嘱|醫囑|就诊记录|核酸|影像报告", FLAGS);
    private static final Pattern TAX = Pattern.compile(
            "tax return|tax refund|tax notice|tax bill from|\\birs\\b|\\bhmrc\\b|\\bw-?2\\b form|form w-?2|form 1099|1099-(?:nec|misc|int|div|k|b|r)\\b|self assessment|notice of assessment"
                    + "|个人所得税|個人所得稅|个税|纳税申报|納稅申報|税务局|稅務局|电子税务局|退税|退稅|完税证明|社保缴费|税务通知", FLAGS);

    private ConnectorSafety() {}

    /** The category of the first sensitive text anywhere in {@code value} (an event payload), or null. */
    static String category(Object value) {
        StringBuilder text = new StringBuilder();
        collect(value, text, 0);
        return classify(text.toString());
    }

    /** The category of {@code text}, or null when nothing in it is sensitive. */
    static String classify(String text) {
        if (text == null || text.isEmpty()) return null;
        if (CODE.matcher(text).find()) return ONE_TIME_CODE;
        if (SECURITY.matcher(text).find()) return ACCOUNT_SECURITY;
        if (CREDENTIAL.matcher(text).find()) return CREDENTIALS;
        if (IDENTITY_WORDS.matcher(text).find() || CN_ID.matcher(text).find() || SSN.matcher(text).find()) return IDENTITY;
        if (cardNumber(text)) return CARD_NUMBER;
        if (HEALTH.matcher(text).find()) return MEDICAL;
        if (TAX.matcher(text).find()) return GOVERNMENT;
        return null;
    }

    /** Any Luhn-valid card-shaped number of 13 to 19 digits, grouped or not, with or without a card word nearby. */
    private static boolean cardNumber(String text) {
        Matcher digits = CARD_DIGITS.matcher(text);
        while (digits.find()) {
            String plain = digits.group().replaceAll("[ -]", "");
            if (plain.length() >= 13 && plain.length() <= 19 && luhn(plain)) return true;
        }
        return false;
    }

    static boolean luhn(String digits) {
        int sum = 0;
        boolean twice = false;
        for (int index = digits.length() - 1; index >= 0; index--) {
            int digit = digits.charAt(index) - '0';
            if (twice) {
                digit *= 2;
                if (digit > 9) digit -= 9;
            }
            sum += digit;
            twice = !twice;
        }
        return sum % 10 == 0 && !digits.matches("(\\d)\\1+");
    }

    /** Every string, key and number of {@code value}, one per line, up to {@link #MAX_CHARS}. */
    private static void collect(Object value, StringBuilder out, int depth) {
        if (out.length() >= MAX_CHARS || depth > 12 || value == null) return;
        if (value instanceof JSONObject object) {
            for (Iterator<String> keys = object.keys(); keys.hasNext(); ) {
                String key = keys.next();
                collect(object.opt(key), out, depth + 1);
            }
        } else if (value instanceof JSONArray array) {
            for (int index = 0; index < array.length(); index++) collect(array.opt(index), out, depth + 1);
        } else if (value instanceof String string) {
            // Markup is read as its text, so a tag cannot split a phrase.
            String plain = string.replaceAll("<[^>]{0,400}>", " ").replace("&nbsp;", " ");
            out.append(plain, 0, Math.min(plain.length(), MAX_CHARS - out.length())).append('\n');
        } else if (value instanceof Number) {
            out.append(value).append('\n');
        }
    }

    /** Lower-case category names for counting, with nothing else from the event. */
    static String label(String category) {
        return category == null ? "" : category.toLowerCase(Locale.ROOT);
    }
}
