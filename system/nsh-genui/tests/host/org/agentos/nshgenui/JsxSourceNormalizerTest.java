package org.agentos.nshgenui;

import java.util.LinkedHashMap;
import java.util.Map;

/** React's {@code className} becomes NSH's {@code class} where it is an attribute of a tag, and nowhere else. */
public final class JsxSourceNormalizerTest {
    private static String normalized(String source) { return JsxSourceNormalizer.INSTANCE.normalize("App.tsx", source); }

    private static void becomes(String source, String expected) {
        String actual = normalized(source);
        if (!actual.equals(expected)) throw new AssertionError("\n  source   " + source + "\n  expected " + expected + "\n  actual   " + actual);
        if (!normalized(actual).equals(actual)) throw new AssertionError("a second pass changes " + actual);
    }

    private static void stays(String source) { becomes(source, source); }

    private static void attributesAreRenamed() {
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put("<View className=\"p-4\" />", "<View class=\"p-4\" />");
        tags.put("<View className='p-4'></View>", "<View class='p-4'></View>");
        tags.put("<View className={on() ? 'a' : 'b'}/>", "<View class={on() ? 'a' : 'b'}/>");
        tags.put("<View className={`gap-${n}`}/>", "<View class={`gap-${n}`}/>");
        tags.put("<View\n  style={{ gap: 4 }}\n  className = \"p-4\"\n/>", "<View\n  style={{ gap: 4 }}\n  class = \"p-4\"\n/>");
        tags.put("<View /* className=\"no\" */ className=\"p-4\" // className=\"no\"\n/>", "<View /* className=\"no\" */ class=\"p-4\" // className=\"no\"\n/>");
        tags.put("<ui.Card className=\"p-4\"/>", "<ui.Card class=\"p-4\"/>");
        tags.put("<List<Row> each={rows} className=\"p-4\"/>", "<List<Row> each={rows} class=\"p-4\"/>");
        tags.put("<View label=\"back\\\" className=\"p-4\"/>", "<View label=\"back\\\" class=\"p-4\"/>");
        tags.put("<View icon=<Dot className=\"a\"/> className=\"b\"/>", "<View icon=<Dot class=\"a\"/> class=\"b\"/>");
        tags.put("<><Text className=\"a\">x</Text></>", "<><Text class=\"a\">x</Text></>");
        tags.forEach((source, expected) -> {
            becomes("const a = " + source + ";", "const a = " + expected + ";");
            becomes("function App(){return " + source + "}mount(App);", "function App(){return " + expected + "}mount(App);");
            becomes("const App = () => " + source, "const App = () => " + expected);
            becomes("const a = on() && (" + source + ")", "const a = on() && (" + expected + ")");
            becomes("<Row>it's {rows.map((row) => " + source + ")} \"</Row>", "<Row>it's {rows.map((row) => " + expected + ")} \"</Row>");
        });
    }

    private static void everythingElseIsLeftAlone() {
        stays("node.className = \"a\"; const { className } = node; className = 'b';");
        stays("const props = { className: \"a\", \"className\": 1 }; const same = <View {...{ className: \"a\" }} />;");
        stays("const code = '<View className=\"a\"/>' + \"<View className='a'/>\" + `<View className=\"a\"/>`;");
        stays("// <View className=\"a\"/>\n/* <View className=\"a\"/> */ const a = 1;");
        stays("const a = <Text>className=\"a\"</Text>;");
        stays("const a = <View data-className=\"a\" className2=\"b\" classNames=\"c\" />;");
        stays("const tag = /<View className=\"[^/]*\"/.test(source);");
        stays("const quoted = 'it\\'s <View className=\"a\"/>';");
    }

    private static void aTagWithAClassKeepsBoth() {
        stays("const a = <View class=\"a\" className=\"b\" />;");
        stays("const a = <View className=\"b\" class={on() ? 'a' : ''} />;");
        becomes("const a = <View class=\"a\"><Text className=\"b\"/></View>;", "const a = <View class=\"a\"><Text class=\"b\"/></View>;");
        becomes("const a = <View icon={<Dot class=\"a\"/>} className=\"b\"/>;", "const a = <View icon={<Dot class=\"a\"/>} class=\"b\"/>;");
    }

    /** What looks like a tag, a quote or a regular expression and is not must not hide the tags after it. */
    private static void theRestOfTheSourceIsStillRead() {
        String tag = "const last = <View className=\"a\"/>;", expected = "const last = <View class=\"a\"/>;";
        for (String before : new String[] {
                "const less = a <b && c> d;", "for (let i = 0; i++<n;) step();", "const half = total() / 2, rest = total() / 3;",
                "const unit = signal<'C' | 'F'>('C'), rows = signal<Array<Row>>([]);", "const same = <T,>(value: T) => value;",
                "const keep = <T extends Row>(row: T) => row;", "const yen = (v: number) => '¥' + String(v).replace(/\\B(?=(\\d{3})+(?!\\d))/g, ',');",
                "const slashes = /[/\"']/g;", "const text = `a ${on() ? `b ${'`'}` : \"}\"} c`;", "const row = rows[0]! / 2;",
                "const App = () => <View>{/* it's */}{a < b ? <Text>1 / 2</Text> : null}</View>;", "const o = { a: { b: 1 } };"}) {
            becomes(before + "\n" + tag, before + "\n" + expected);
        }
    }

    private static void onlyJsxFilesAreRead() {
        String source = "const a = <View className=\"a\"/>;";
        for (String path : new String[] {"App.ts", "data.json", "jsx", "notes.tsx.json"})
            if (!JsxSourceNormalizer.INSTANCE.normalize(path, source).equals(source)) throw new AssertionError(path + " is not JSX");
        for (String path : new String[] {"App.tsx", "parts/Row.jsx", "App.TSX"})
            if (!JsxSourceNormalizer.INSTANCE.normalize(path, source).contains("<View class=")) throw new AssertionError(path + " is JSX");
    }

    /** A source that does not parse is the compiler's to refuse; it must neither fail nor hang here. */
    private static void anUnfinishedSourceIsSurvived() {
        for (String source : new String[] {"<View className", "<View className=", "<View className=\"a", "const a = `${<View className={", "</", "<", "const a = '\\", "}}}<View className=\"a\"/>", "/* className", "<List<"})
            normalized(source);
        normalized("const a = " + "<View className=\"a\">{".repeat(60_000));
    }

    /** The flight card a model wrote on 2026-12-28, whose every style was dropped. */
    private static void aRealCardKeepsItsStyles() {
        String card = "import {mount,View,Text} from 'nsh';function App(){return <View className=\"gap-4 p-4\"><Text className=\"text-3xl font-bold\">18:20</Text>"
            + "<Text className={left()<0?'text-3xl text-destructive':'text-3xl'}>{yen(Math.abs(left()))}</Text>{tab()==='sum'?<View className=\"gap-2\"/>:null}</View>}mount(App);";
        becomes(card, card.replace("className=", "class="));
    }

    public static void main(String[] args) {
        attributesAreRenamed();
        everythingElseIsLeftAlone();
        aTagWithAClassKeepsBoth();
        theRestOfTheSourceIsStillRead();
        onlyJsxFilesAreRead();
        anUnfinishedSourceIsSurvived();
        aRealCardKeepsItsStyles();
        System.out.println("JsxSourceNormalizerTest passed");
    }
}
