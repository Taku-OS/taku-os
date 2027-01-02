package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.json.JSONObject;

/** Read real APK entries through the broker, including every file nested in a skill bundle. */
public final class HarnessCatalogAssetTest {
    private static final int SKILL_LIMIT = 256 * 1024;

    /** Every prompt that asks for a card takes the rules from {@link GenUiGuide}; the skill's reader gets the same text. */
    private static void genUiGuide(Path skills) throws IOException {
        List<String> design = GenUiGuide.DESIGN.lines().toList();
        List<String> rules = Stream.of(GenUiGuide.SYNTAX, GenUiGuide.LAYOUT, GenUiGuide.DESIGN).flatMap(String::lines).toList();
        if (!GenUiGuide.RULES.equals("NSH TSX syntax:\n" + GenUiGuide.SYNTAX + "Layout:\n" + GenUiGuide.LAYOUT + "Design:\n" + GenUiGuide.DESIGN))
            throw new AssertionError("The prompt must send syntax, layout and design together");
        for (String example : List.of("The weather now", "TakuRoute", "TakuSegmentedBar", "Panel of two or three cards", "TakuButton"))
            if (!GenUiGuide.LAYOUT.contains(example)) throw new AssertionError("Missing layout guidance for " + example);
        if (rules.stream().distinct().count() != rules.size()) throw new AssertionError("Repeated card rule");
        if (design.isEmpty() || design.size() > 10) throw new AssertionError("The design rules are at most ten lines, not " + design.size());
        // The designer's essentials in a few lines; what a component takes is in taku-ui's README, which the model is given as well.
        if (GenUiGuide.DESIGN.length() > 4500) throw new AssertionError("The design rules are at most 4500 characters, not " + GenUiGuide.DESIGN.length());
        Path skill = skills.resolve("taku-open-access/references/genui.md");
        String text = Files.readString(skill);
        if (!text.endsWith("\n### Syntax\n\n" + GenUiGuide.SYNTAX + "\n### Layout\n\n" + GenUiGuide.LAYOUT
                + "\n### Design\n\n" + GenUiGuide.DESIGN))
            throw new AssertionError(skill + " differs from GenUiGuide: copy SYNTAX, LAYOUT and DESIGN into it");

        stateRule(GenUiGuide.SYNTAX);

        Path broker = Path.of("system/assistant/broker/org/agentos/lab");
        for (String prompt : List.of("HarnessContext.java", "PhoneGenUi.java", "FeedAgent.java", "SystemAi.kt"))
            if (!Files.readString(broker.resolve(prompt)).contains("GenUiGuide.RULES")) throw new AssertionError(prompt + " does not give the model GenUiGuide.RULES");
        List<Path> sources;
        try (var paths = Files.walk(broker)) {
            sources = Stream.concat(paths.filter(path -> path.toString().matches(".*\\.(java|kt)") && !path.endsWith("GenUiGuide.java")),
                    Stream.of(Path.of("system/agent-app/src/feed/feedGeneration.ts"))).toList();
        }
        Pattern hook = Pattern.compile("\\buseState\\b");
        for (Path source : sources) {
            String code = Files.readString(source);
            for (String rule : rules) if (code.contains(rule.substring(2))) throw new AssertionError(source + " copies a rule of GenUiGuide: " + rule);
            if (hook.matcher(code).find() || code.contains("nsh/base/plot")) throw new AssertionError(source + " writes NSH syntax rules of its own; use GenUiGuide");
        }
        System.out.println("PASS: one source for the " + rules.size() + " card rules, " + design.size() + " of them design");
    }

    /** A card may promise only what CardStates keeps: in Chat, on a Panel or an ordinary Feed card, and nowhere else. */
    private static void stateRule(String syntax) {
        List<String> rules = syntax.lines().filter(line -> line.contains("taku.state")).toList();
        if (rules.size() != 1) throw new AssertionError("One rule says what becomes of a card's state, not " + rules.size());
        String rule = rules.get(0);
        for (String said : List.of("back wherever the same presentationRef shows the same projectId again", "until you publish it with another params.state",
                "in Chat, on a Panel and on an ordinary Feed card",
                "On feed:rec.connector.*, feed:memory.* and feed:dining.calendar.* cards the state is temporary",
                "must be written to the authoritative store", "saved only once that store has confirmed it"))
            if (!rule.contains(said)) throw new AssertionError("The state rule does not say: " + said);
        for (String promise : List.of("must survive leaving the page", "The host gives the last state back."))
            if (syntax.contains(promise)) throw new AssertionError("Not every card's state is kept: " + promise);
    }

    public static void main(String[] args) throws Exception {
        Path skills = Path.of(args[0]);
        List<Path> files;
        try (var paths = Files.walk(skills)) {
            files = paths.filter(Files::isRegularFile).sorted().toList();
        }
        if (!files.contains(skills.resolve("taku-open-access/SKILL.md")))
            throw new AssertionError("Missing open-access skill in " + skills);

        genUiGuide(skills);

        Path apk = Files.createTempFile("harness-catalog-", ".apk");
        try {
            TaskBroker.apk = apk.toString();
            try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(apk))) {
                for (Path file : files) entry(out, assetPath(skills, file), Files.readAllBytes(file));
                entry(out, "assets/skills/boundary/SKILL.md", new byte[SKILL_LIMIT]);
                entry(out, "assets/skills/oversized/SKILL.md", new byte[SKILL_LIMIT + 1]);
                entry(out, "assets/skills/oversized/references/example.md", new byte[SKILL_LIMIT + 1]);
                entry(out, "res/raw/oversized.json", new byte[128 * 1024 + 1]);
            }
            for (Path file : files) {
                String path = assetPath(skills, file);
                if (!HarnessCatalog.asset(path).equals(new String(Files.readAllBytes(file), StandardCharsets.UTF_8)))
                    throw new AssertionError("Packaged skill file changed: " + path);
            }
            if (HarnessCatalog.asset("assets/skills/boundary/SKILL.md").length() != SKILL_LIMIT)
                throw new AssertionError("Skill limit regressed");
            reject("assets/skills/oversized/SKILL.md");
            reject("assets/skills/oversized/references/example.md");
            reject("res/raw/oversized.json");
            System.out.println("PASS: " + files.size() + " real skill files, 256 KiB skill boundary, ordinary asset cap");

            String cabinet = "assets/skills/taku-sticker-claw/scripts/game/shell.html";
            try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(apk))) {
                entry(out, cabinet, new byte[768 * 1024 + 1]);
                entry(out, "assets/skills/other/scripts/game/shell.html", new byte[SKILL_LIMIT + 1]);
            }
            reject(cabinet);
            reject("assets/skills/other/scripts/game/shell.html");
        } finally {
            Files.deleteIfExists(apk);
        }
    }

    private static String assetPath(Path skills, Path file) {
        return "assets/skills/" + skills.relativize(file).toString().replace(File.separatorChar, '/');
    }

    private static void entry(ZipOutputStream out, String name, byte[] bytes) throws IOException {
        out.putNextEntry(new ZipEntry(name));
        out.write(bytes);
        out.closeEntry();
    }

    private static void reject(String path) throws Exception {
        try {
            HarnessCatalog.asset(path);
            throw new AssertionError("Oversized asset accepted: " + path);
        } catch (IOException expected) {
            if (!expected.getMessage().equals("Harness asset too large: " + path)) throw expected;
        }
    }
}

final class TaskBroker {static String apk;static String command(String... args){return "package:"+apk;}}
final class HarnessStore {static String hash(String value){throw new UnsupportedOperationException();}static String canonical(JSONObject value){throw new UnsupportedOperationException();}}
