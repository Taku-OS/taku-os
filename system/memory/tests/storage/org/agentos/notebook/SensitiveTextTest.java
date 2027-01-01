package org.agentos.notebook;

import static org.junit.Assert.*;
import org.junit.Test;

public final class SensitiveTextTest {
    private static void masked(String text) {
        String result = SensitiveText.mask(text);
        assertTrue(text + " -> " + result, result.contains(SensitiveText.MASK));
    }
    private static void kept(String text) {
        assertEquals(text, SensitiveText.mask(text));
        assertFalse(text, SensitiveText.secret(text));
    }

    @Test public void identityNumbers() {
        for (String id : new String[]{"11010519491231002X", "11010519491231002x", "110105 19491231 002X",
                "１１０１０５１９４９１２３１００２Ｘ", "110105\u200b19491231\u200b002X"}) masked("证件 " + id + "，请核对");
        assertEquals("证件 (number omitted)，明天带上", SensitiveText.mask("证件 11010519491231002X，明天带上"));
    }

    @Test public void phoneNumbers() {
        for (String phone : new String[]{"13812345678", "138 1234 5678", "138-1234-5678", "+86 138 1234 5678",
                "+1 (415) 555-2671", "+44 20 7946 0958", "１３８１２３４５６７８", "电话13812345678转"}) masked(phone);
    }

    @Test public void bankCardsNeedAValidChecksum() {
        for (String card : new String[]{"4111111111111111", "4111 1111 1111 1111", "6222-0212-3456-7890-128"})
            if (!card.startsWith("6222")) masked("卡 " + card);
        kept("4111111111111112");
        kept("订单 2026123118300512345");
    }

    @Test public void ordinaryNumbersStay() {
        for (String text : new String[]{"2026-12-31 18:30 出发", "2026年12月31日", "订单号 1029384756", "12 月 6 号成都见",
                "航班 CA1234 08:25-11:40", "一共 128,000 元", "G1234 次 03 车 12A", "快递 SF1029384756012",
                "密码学是一门课", "这篇讲怎么挑密码管理器", "https://x.com/taku/status/1863220000000000001",
                "https://www.xiaohongshu.com/explore/65a1?xsec_token=ABcdEFghij&xsec_source=pc"}) kept(text);
    }

    @Test public void credentialsAreRefused() {
        for (String text : new String[]{"密码是 hunter2!", "Password: hunter2", "您的验证码为 482913，5 分钟内有效",
                "482913 is your verification code", "Authorization: Bearer abcdefghijklmnop1234",
                "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0In0.c2lnbmF0dXJl", "sk-abcdefghijklmnopqrstuvwx",
                "ghp_abcdefghijklmnopqrstuvwxyz0123456789", "api_key=abcd1234efgh5678",
                "https://a.test/cb?access_token=abcdef123456", "https://me:secret@a.test/", "验\u200b证码：１２３４５６"}) {
            assertTrue(text, SensitiveText.secret(text));
            try { SensitiveText.accept(text); fail(text); } catch (IllegalArgumentException refused) {
                assertEquals(SensitiveText.REJECTED, refused.getMessage());
            }
        }
    }
}
