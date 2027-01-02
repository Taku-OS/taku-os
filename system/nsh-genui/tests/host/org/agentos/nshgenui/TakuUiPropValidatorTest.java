package org.agentos.nshgenui;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** A project that gives a {@code taku-ui} component what it does not take is told so before it is compiled. */
public final class TakuUiPropValidatorTest {
    private static final Path MODULE = Path.of("system/nsh-genui");
    private static final String IMPORTS = "import { TakuRoute, TakuButton, TakuPlane, TakuSlider, TakuSurface } from \"taku-ui\";\n";
    private static TakuUiPropValidator validator;

    private static String problems(String source) { return validator.problems("App.tsx", source); }

    private static void passes(String source) {
        String problems = problems(source);
        if (problems != null) throw new AssertionError(source + "\n  is refused: " + problems);
    }

    private static void isRefused(String source, String... said) {
        String problems = problems(source);
        if (problems == null) throw new AssertionError("passes: " + source);
        for (String part : said) if (!problems.contains(part)) throw new AssertionError("\"" + part + "\" is not in: " + problems);
    }

    /** As a model wrote it on 2026-12-28: `mode` was dropped and the card came out without what it was to say. */
    private static void aFlightWithAnInventedProp() {
        String flight = """
            import {mount} from 'nsh';
            import {TakuSurface,TakuRoute,TakuMotion} from 'taku-ui';
            function App(){return <TakuSurface class="p-0"><TakuMotion><TakuRoute variant="card" mode="flight" carrier="航线示意" number="12月30日 周三" from={{code:'HND',city:'东京羽田',name:'东京羽田',time:''}} to={{code:'KIX',city:'大阪关西',name:'大阪关西',time:''}} fact={{value:'约 430 km',label:'直线距离'}} /></TakuMotion></TakuSurface>}
            mount(App);""";
        isRefused(flight, "App.tsx:3: <TakuRoute> has no \"mode\"", "variant", "carrier", "times");
        passes(flight.replace(" mode=\"flight\"", ""));
    }

    private static void namesTheRightProp() {
        isRefused(IMPORTS + "<TakuButton lable=\"Pay\" />", "has no \"lable\" (did you mean \"label\"?) and needs \"label\"");
        isRefused(IMPORTS + "<TakuButton label=\"Pay\" onpress={pay} />", "did you mean \"onPress\"?");
        isRefused(IMPORTS + "<TakuRoute from={a} />", "needs \"to\"");
        isRefused(IMPORTS + "<TakuPlane size={3} />", "It takes no props.");
        isRefused("import { TakuButton as Pay } from 'taku-ui';\n<Pay />", "<Pay> needs \"label\"");
        isRefused("import {\n  TakuPlane, // or TakuButton as Pay,\n  /* pays */ TakuButton as Pay,\n} from 'taku-ui';\n<Pay />", "<Pay> needs \"label\"");
        isRefused("import * as ui from 'taku-ui';\n<ui.TakuButton />", "<ui.TakuButton> needs \"label\"");
    }

    /** The rows and small parts of a card: one attribute that is not theirs, and all that a card gives them. */
    private static void rowsAndSmallParts() {
        String imports = "import { TakuAvatars, TakuButton, TakuCheckRow, TakuListRow, TakuMetric, TakuSteps, TakuWeekStrip } from \"taku-ui\";\n";
        isRefused(imports + "<TakuListRow title=\"Mary\" subtitle=\"10:42\" />", "<TakuListRow> has no \"subtitle\"", "body", "leading");
        isRefused(imports + "<TakuListRow body={text} />", "needs \"title\"");
        passes(imports + "<TakuListRow title=\"Mary\" meta=\"10:42\" detail={a} body={b} leading={c} tag=\"Day 1\" flag=\"Relevant\" trailing=\"#Product\" step={1} steps={3} onPress={open} />");
        isRefused(imports + "<TakuAvatars people={people} />", "has no \"people\"", "needs \"items\"");
        passes(imports + "<TakuAvatars items={people} size={32} shape=\"square\" />");
        isRefused(imports + "<TakuSteps items={stages} step={2} />", "has no \"step\"", "needs \"current\"");
        passes(imports + "<TakuSteps items={stages} current={2} />");
        isRefused(imports + "<TakuCheckRow label=\"Pack\" checked onPress={toggle} />", "has no \"onPress\"");
        passes(imports + "<TakuCheckRow label=\"Pack\" checked={packed()} disabled onChange={({ checked }) => packed.set(checked)} />");
        isRefused(imports + "<TakuWeekStrip days={days} today={0} />", "has no \"today\"");
        passes(imports + "<TakuWeekStrip title=\"Nov 2026\" days={days} selected={0} onChange={choose} />");
        passes(imports + "<TakuButton icon=\"sparkles\" iconOnly label=\"Ask\" />");
        passes(imports + "<TakuMetric value={72} size=\"xs\" align=\"center\" />");
    }

    /** The charts and what music and posts are shown as, in the same way. */
    private static void chartsAndMedia() {
        String imports = "import { TakuCover, TakuCoverText, TakuDotGlyph, TakuDotTrend, TakuPhotoStack, TakuProgress, TakuRangeScale, TakuRings } from \"taku-ui\";\n";
        isRefused(imports + "<TakuDotTrend data={rates} accessibilityLabel=\"Heart rate\" />", "<TakuDotTrend> has no \"data\"", "needs \"values\"");
        isRefused(imports + "<TakuDotTrend values={rates} />", "needs \"accessibilityLabel\"");
        passes(imports + "<TakuDotTrend values={rates} min={50} max={110} accessibilityLabel=\"Heart rate\" />");
        isRefused(imports + "<TakuRings items={goals} />", "has no \"items\"", "needs \"rings\"");
        passes(imports + "<TakuRings rings={[{ value: 67, label: \"Move\", icon: \"flame\" }]} size={96} />");
        isRefused(imports + "<TakuProgress value={1} total={3} />", "<TakuProgress> has no \"total\"", "value", "max");
        passes(imports + "<TakuProgress value={1} max={3} height={8} tone=\"positive\" accessibilityLabel=\"Done\" />");
        isRefused(imports + "<TakuRangeScale value={80} segments={parts} />", "has no \"segments\"");
        passes(imports + "<TakuRangeScale value={80} min={0} max={100} good=\"low\" labels={[\"Calm\", \"Loud\"]} accessibilityLabel=\"Noise\" />");
        isRefused(imports + "<TakuPhotoStack photos={posts} />", "has no \"photos\"", "needs \"items\"");
        passes(imports + "<TakuPhotoStack items={[{ image: beach, name: \"Ada\", footer: <Text>12</Text> }]} index={0} onChange={({ index }) => front.set(index)} />");
        isRefused(imports + "<TakuCover title=\"Blue Train\" />", "has no \"title\"", "needs \"name\"");
        passes(imports + "<TakuCover name=\"Blue Train\" image={cover} record playing={playing()} size={96} />");
        isRefused(imports + "<TakuCoverText picture={street} headline=\"Gion at dusk\" />", "has no \"picture\", \"headline\"", "needs \"image\", \"title\"");
        passes(imports + "<TakuCoverText image={street} shade=\"#7A5C3E\" meta=\"Kyoto\" title=\"Gion at dusk\" detail=\"Tea at 15:00\" class=\"aspect-square\" onPress={open} accessibilityLabel=\"A street\" />");
        // A sign is one of the design's by its name, or a card's own by its rows.
        isRefused(imports + "<TakuDotGlyph grid={[\"#\"]} />", "<TakuDotGlyph> has no \"grid\"");
        passes(imports + "<TakuDotGlyph rows={[\"....#....\", \"...###...\"]} size={64} tone=\"brand\" />");
        passes(imports + "<TakuDotGlyph name=\"rain\" />");
    }

    private static void whatIsNotTheLibrarysPasses() {
        passes(IMPORTS + "<TakuButton {...pay} />");
        passes(IMPORTS + "<TakuButton key={id} data-id=\"3\" label=\"Pay\" />");
        passes(IMPORTS + "<TakuSlider value={3} min={0} max={9} step={0.5} disabled accessibilityLabel=\"Days\" />");
        passes(IMPORTS + "const text = \"<TakuButton lable='x' />\"; // <TakuButton lable='x' />");
        passes("function TakuButton(props) { return <View {...props} />; }\n<TakuButton anything={1} />");
        String own = "const Button = (props) => <Text>{props.text}</Text>;\n<Button text=\"Play\"/>";
        for (String said : List.of("// import { TakuButton as Button } from \"taku-ui\"\n", "/* import { TakuButton as Button } from 'taku-ui'; */\n",
                "const text = \"import { TakuButton as Button } from 'taku-ui'\";\n", "const text = `\nimport { TakuButton as Button } from \"taku-ui\";\n`;\n")) {
            passes(said + own);
            passes("import { TakuPlane } from 'taku-ui';\n" + said + own);
        }
        passes("import { View, Canvas } from 'nsh';\n<View spin={1}><Canvas draw={record} /></View>");
        if (validator.problems("rates.ts", IMPORTS + "<TakuButton />") != null) throw new AssertionError("a file without elements is read");
    }

    /** Every card the repository holds compiles with the declarations it is shipped with. */
    private static void theCardsOfTheRepositoryPass() throws Exception {
        List<Path> sources;
        try (Stream<Path> files = Stream.concat(Files.walk(MODULE), Files.walk(Path.of("system/assistant/assets")))) {
            sources = files.filter(file -> file.toString().endsWith(".tsx") && !file.endsWith("taku-ui/index.tsx")).collect(Collectors.toList());
        }
        if (sources.size() < 3) throw new AssertionError("the cards are elsewhere: " + sources);
        for (Path source : sources) {
            String problems = validator.problems(source.toString(), Files.readString(source));
            if (problems != null) throw new AssertionError(problems);
        }
    }

    public static void main(String[] args) throws Exception {
        validator = new TakuUiPropValidator(Files.readString(MODULE.resolve("assets/taku-ui/index.d.ts")));
        aFlightWithAnInventedProp();
        namesTheRightProp();
        rowsAndSmallParts();
        chartsAndMedia();
        whatIsNotTheLibrarysPasses();
        theCardsOfTheRepositoryPass();
        System.out.println("TakuUiPropValidatorTest passed");
    }
}
