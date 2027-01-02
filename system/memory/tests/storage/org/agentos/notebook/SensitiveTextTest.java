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

    private static String layers(String text, int count) {
        for (int i = 0; i < count; i++) {
            var escaped = new StringBuilder();
            for (byte value : text.getBytes(java.nio.charset.StandardCharsets.UTF_8)) escaped.append(String.format("%%%02X", value));
            text = escaped.toString();
        }
        return text;
    }

    private static void refusedLink(String url) {
        assertNull(url, SensitiveText.acceptUrl(url));
        assertEquals(SensitiveText.REJECTED,
                assertThrows(url, IllegalArgumentException.class, () -> SensitiveText.acceptLink(url)).getMessage());
    }

    @Test public void aCredentialParameterIsRefusedHoweverItIsWritten() {
        for (String link : new String[]{"https://a.test/cb?token=x", "https://a.test/cb?%74oken=x", "https://a.test/#access_token=x",
                "https://a.test/cb?sig=/x", "https://a.test/go?next=https%3A%2F%2Fb.test%2Fcb%3Ftoken%3Dx",
                "https://a.test/go?next=" + layers("https://b.test/cb?token=x", 2), "https://a.test/go?next=token%3Dx",
                "https://a.test/cb?ＴＯＫＥＮ＝x", "www.a.test/cb?sid=1", "a.test/cb?pwd=1", "/cb?a=1&auth=2"}) {
            refusedLink(link);
            assertTrue(link, SensitiveText.secret("看这个 " + link + " 就行"));
        }
        for (String link : new String[]{"https://a.test/cb?token=", "https://a.test/cb?token=&page=2", "https://a.test/token/list",
                "https://www.xiaohongshu.com/explore/65a1?xsec_token=x", "https://a.test/%E4%BD%A0%E5%A5%BD?q=50%25%20off"}) {
            assertEquals(link, SensitiveText.acceptLink(link));
            kept("看这个 " + link + " 就行");
        }
    }

    @Test public void threeLayersAreReadAndAFourthIsRefused() {
        String start = "https://a.test/go?q=";
        assertEquals(start + layers("hi", 3), SensitiveText.acceptLink(start + layers("hi", 3)));
        refusedLink(start + layers("hi", 4));
        assertTrue(SensitiveText.secret("见 " + start + layers("hi", 4)));
        refusedLink(start + layers("token=x", 3));
    }

    @Test public void aRedirectThatEscapesOnlySomeOfItsDelimitersIsReadWhole() {
        for (String link : new String[]{"https://a.test/go?next=https%3A%2F%2Fb.test%2Fcb%3Ftoken=x",
                "https://a.test/go?next=https%3A%2F%2Fb.test%2Fcb%3Ftoken%3D/x",
                "https://a.test/go?next=https%3A%2F%2Fb.test%2Fcb%3Ftoken=%26x",
                "https://a.test/go?next=https%3A%2F%2Fb.test%2Fcb%3Fa%3D1%26%74oken=x&page=2",
                "https://a.test/go?next=https%3A%2F%2Fb.test%2Fcb%23access_token=x",
                "https://a.test/go?next=https://b.test/cb?token=%26x",
                "https://a.test/go?next=https://b.test/cb?to=https%3A%2F%2Fc.test%2F%3Ftoken=x",
                "https://a.test/go?next=" + layers("https://b.test/cb?to=", 1) + layers("https://c.test/?sid", 2) + "=x",
                "https://a.test/go?a=1&next=" + layers("https://b.test/cb?token", 3) + "=x",
                "https://a.test/go#next=https%3A%2F%2Fb.test%2Fcb%3Fpwd=x"}) {
            refusedLink(link);
            assertTrue(link, SensitiveText.secret("看这个 " + link + " 就行"));
        }
        for (String link : new String[]{"https://a.test/go?next=https%3A%2F%2Fb.test%2Fcb%3Fpage=2",
                "https://a.test/go?next=https%3A%2F%2Fb.test%2Fcb%3Ftoken=&page=2",
                "https://a.test/go?next=https%3A%2F%2Fb.test%2Ftoken%2Flist%3Fq=a=b", "https://a.test/go?q=YWJj%2FZGVm=="}) {
            assertEquals(link, SensitiveText.acceptLink(link));
            kept("看这个 " + link + " 就行");
        }
        assertEquals("见 https://a.test/go?next=" + SensitiveText.MASK + "&x=1",
                SensitiveText.mask("见 https://a.test/go?next=https%3A%2F%2Fb.test%2Fu%3Fto=%2B8613812345678&x=1"));
        // Many escaped values in one long text stay cheap to read.
        assertFalse(SensitiveText.secret("https://a.test/go?" + "a=%61/".repeat(20_000)));
    }

    @Test public void numbersInsideLinksAreHidden() {
        assertEquals("见 https://a.test/pay?card=" + SensitiveText.MASK + "&x=1",
                SensitiveText.mask("见 https://a.test/pay?card=4111111111111111&x=1"));
        for (String value : new String[]{"%2B8613812345678", layers("13812345678", 2), layers("11010519491231002X", 1),
                layers("4111 1111 1111 1111", 3)}) {
            assertEquals("见 https://a.test/u?to=" + SensitiveText.MASK + "&x=1 吧",
                    SensitiveText.mask("见 https://a.test/u?to=" + value + "&x=1 吧"));
            assertTrue(SensitiveText.hasNumber("a.test/u/" + value));
            refusedLink("https://a.test/u/" + value);
        }
        refusedLink("https://a.test/pay?card=4111111111111111");
        kept("https://a.test/pay?card=4111111111111112");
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
