package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.json.JSONObject;

/** Read real APK entries through the broker, including every file nested in a skill bundle. */
public final class HarnessCatalogAssetTest {
    private static final String CONTRACT = "assets/native/reply-contract.json";
    private static final int SKILL_LIMIT = 256 * 1024;

    public static void main(String[] args) throws Exception {
        Path skills = Path.of(args[0]);
        List<Path> files;
        try (var paths = Files.walk(skills)) {
            files = paths.filter(Files::isRegularFile).sorted().toList();
        }
        if (!files.contains(skills.resolve("taku-open-access/SKILL.md")))
            throw new AssertionError("Missing open-access skill in " + skills);

        Path apk = Files.createTempFile("harness-catalog-", ".apk");
        try {
            TaskBroker.apk = apk.toString();
            try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(apk))) {
                for (Path file : files) entry(out, assetPath(skills, file), Files.readAllBytes(file));
                entry(out, "assets/skills/boundary/SKILL.md", new byte[SKILL_LIMIT]);
                entry(out, "assets/skills/oversized/SKILL.md", new byte[SKILL_LIMIT + 1]);
                entry(out, "assets/skills/oversized/references/example.md", new byte[SKILL_LIMIT + 1]);
                entry(out, "res/raw/oversized.json", new byte[128 * 1024 + 1]);
                entry(out, CONTRACT, new byte[SKILL_LIMIT + 1]);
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
            reject(CONTRACT);
            System.out.println("PASS: " + files.size() + " real skill files, 256 KiB skill boundary, ordinary asset and contract caps");

            String cabinet = "assets/skills/taku-sticker-claw/scripts/game/shell.html";
            try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(apk))) {
                entry(out, cabinet, new byte[768 * 1024 + 1]);
                entry(out, "assets/skills/other/scripts/game/shell.html", new byte[SKILL_LIMIT + 1]);
            }
            reject(cabinet);
            reject("assets/skills/other/scripts/game/shell.html");

            // The main reply suite also supplies its generated contract. The skill gate needs only a JDK.
            if (args.length == 2) {
                byte[] contract = Files.readAllBytes(Path.of(args[1]));
                try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(apk))) {
                    entry(out, CONTRACT, contract);
                }
                if (!HarnessCatalog.asset(CONTRACT).equals(new String(contract, StandardCharsets.UTF_8)))
                    throw new AssertionError("Packaged contract was truncated");
                System.out.println("PASS: actual reply contract (" + contract.length + " bytes)");
            }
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
final class MainReplyStream {static String manifestHash(JSONObject value){throw new UnsupportedOperationException();}}
final class HarnessStore {static String hash(String value){throw new UnsupportedOperationException();}static String canonical(JSONObject value){throw new UnsupportedOperationException();}}
