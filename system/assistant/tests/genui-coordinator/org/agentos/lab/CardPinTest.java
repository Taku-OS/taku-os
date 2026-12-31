package org.agentos.lab;

import android.content.ContentResolver;
import android.content.Context;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import kotlin.Unit;
import org.agentos.assistant.GenUiCoordinator;
import org.agentos.genui.GenUiPin;
import org.agentos.genui.GenUiToolchain;
import org.json.JSONObject;

/** A card pinned to the top is a pill with a short name and the glyph of what it is about, whether or not the model named them. */
public final class CardPinTest {
    private static final GenUiCoordinator.Caller OWNER = GenUiCoordinator.Caller.owner(0);
    private static final Path HOME_GLYPHS = Path.of("system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/design/PixelGlyphs.kt");

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static final class Providers extends ContentResolver {
        JSONObject card;

        @Override public String answer(String authority, String method, String argument) {
            JSONObject request = new JSONObject(argument), result = new JSONObject();
            if (method.equals("bundle")) GenUiToolchain.INSTANCE.stamp(result.put("artifactKey", request.getString("artifactKey")));
            if (method.equals("feed/publish")) {
                card = request.getJSONObject("card");
                result.put("publication", "home:1");
            }
            return new JSONObject().put("ok", true).put("result", result).toString();
        }
    }

    private final Providers providers = new Providers();
    private final GenUiCoordinator coordinator;
    private int submissions;

    private CardPinTest(Path root) { coordinator = new GenUiCoordinator(new Context(root.toFile(), providers), (delay, work) -> Unit.INSTANCE); }

    /** The pin Home is given for a card that is for {@code purpose}: its glyph, its name and its value. */
    private String pinned(String slug, String purpose, JSONObject pin) throws Exception {
        String ref = "feed:" + slug;
        long revision = coordinator.call("genui/views/get", new JSONObject().put("presentationRef", ref), OWNER).optLong("projectRevision");
        JSONObject submit = new JSONObject().put("requestId", "r" + ++submissions).put("presentationRef", ref).put("expectedProjectRevision", revision)
            .put("project", new JSONObject().put("projectId", slug).put("purpose", purpose).put("files", new JSONObject().put("App.tsx", "mount(App);//" + submissions)));
        if (pin != null) submit.put("pin", pin);
        coordinator.call("genui/builds/submit", submit, OWNER);
        JSONObject given = providers.card.getJSONObject("pin"), icon = given.getJSONObject("icon");
        check(icon.getString("kind").equals("pixel") && given.getString("label").length() <= 24, "Home takes it: " + given);
        return (icon.getString("glyph") + " " + given.getString("label") + " " + given.optString("value")).trim();
    }

    private void is(String expected, String actual) { check(expected.equals(actual), "expected " + expected + ", not " + actual); }

    private void aLongNameIsNeverCutWithinAPhraseOrAWord() throws Exception {
        String[][] names = {
            {"plane HND → KIX", "羽田至关西（HND 至 KIX）航线动画示意"},
            {"plane HND → KIX", "从 HND 到 KIX 的航班动态与登机口提醒卡片"},
            {"train 东京 → 新大阪", "从东京到新大阪的新干线时刻与座位选择"},
            {"plane 羽田 → 关西", "羽田到关西的全日空航班"},
            {"plane 羽田 → 关西", "从羽田到关西日本航空早班航班动态"},
            {"plane 羽田 → 大阪", "羽田到大阪的日航航班"},
            {"plane 羽田 → 大阪", "羽田到大阪航班"},
            {"train 东京 → 京都", "东京到京都的新干线"},
            {"plane 天津 → 大阪", "天津飞大阪航班"},
            {"plane 北京 → 上海", "北京飞到上海的航班"},
            {"plane 明天到大阪的航班", "明天到大阪的航班"},
            {"plane 明年到北京的机票", "明年到北京的机票"},
            {"plane 星期一到北京的机票", "星期一到北京的机票"},
            {"plane 今天直飞大阪的航班", "今天直飞大阪的航班"},
            {"plane 起飞到降落的航班", "起飞到降落的航班"},
            {"wallet 北京到上海机票预算", "北京到上海机票预算"},
            {"plane 北京 → 上海浦东", "从北京到上海浦东航班及机票价格"},
            {"plane 北京 → 上海浦东", "从北京到上海浦东东航航班及机票价格"},
            {"plane 北京 → 中国海南", "从北京到中国海南航班及机票价格"},
            {"check 每周习惯", "帮我做一个每周习惯"},
            {"timer 复古番茄钟", "帮我做一张复古番茄钟"},
            {"wallet 东京周末两日游预算", "东京周末两日游预算卡片，可拖动调整"},
            {"wallet 东京预算", "东京预算 含每天的餐饮交通住宿和购物花费"},
            {"wallet 预算", "十二月底东京周末两日游每人每天的预算分配与调整"},
            {"wallet 汇率", "日元对人民币最近三十天的汇率走势与换算"},
            {"calendar 提醒", "明天早上出门之前需要带上的东西提醒"},
            {"moon 睡眠", "最近七天每天晚上的睡眠时长与质量对比"},
            {"spark 卡片", "写给远方朋友的一封很长很长的新年祝福信"},
            {"spark 做一个人的晚安故事", "做一个人的晚安故事"},
            {"plane HND → KIX", "Flight from HND to KIX with boarding time and gate"},
            {"wallet tokyo-weekend-two", "tokyo-weekend-two-day-budget"},
            {"spark 새해 인사", "새해 인사 멀리있는친구에게보내는편지"},
            {"spark Taku", "Donaudampfschifffahrtsgesellschaft"},
        };
        for (String[] name : names) is(name[0], pinned("name-" + ++submissions, name[1], null));
    }

    private void run() throws Exception {
        is("timer 复古黑胶番茄钟", pinned("vinyl", "复古黑胶番茄钟 · 25 分钟", null));
        is("wallet 东京周末两日游预算", pinned("budget", "东京周末两日游预算：分段比例、滑块和保存", null));
        is("plane 羽田 → 关西", pinned("way", "羽田至关西航线动画示意，非实时航班追踪", null));
        is("check 七天习惯打卡", pinned("habits", "七天习惯打卡", null));
        is("trophy Live basketball", pinned("game", "Live basketball scoreboard with every quarter", null));
        is("spark 给妈妈的话", pinned("note", "给妈妈的话", null));
        aLongNameIsNeverCutWithinAPhraseOrAWord();

        is("plane HND → KIX 18:20", pinned("route", "羽田至关西航线动画示意", new JSONObject().put("label", "HND → KIX").put("value", "18:20").put("glyph", "plane")));
        is("plane HND → KIX 18:20", pinned("route", "羽田至关西", null));
        is("moon 晚安", pinned("sleep", "晚安", new JSONObject().put("label", "a name far longer than a pill has room for").put("value", "more than 12 characters").put("glyph", "moon")));
        is("spark 晚安", pinned("night", "晚安", new JSONObject().put("glyph", "rocket")));

        String home = Files.readString(HOME_GLYPHS);
        for (String glyph : GenUiPin.INSTANCE.getGLYPHS()) {
            check(pinned("any", "x", new JSONObject().put("glyph", glyph)).startsWith(glyph + " "), glyph + " is taken");
            check(glyph.equals("sun") || home.contains('"' + glyph + "\" to listOf("), "Home draws " + glyph);
        }
    }

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("taku-card-pin");
        try {
            new CardPinTest(root).run();
        } finally {
            try (Stream<Path> files = Files.walk(root)) {
                for (Path file : files.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(file);
            }
        }
        System.out.println("CardPinTest passed");
    }
}
