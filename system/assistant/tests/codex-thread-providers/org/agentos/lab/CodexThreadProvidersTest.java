package org.agentos.lab;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.LinkedHashMap;
import java.util.Map;

/** Saved conversations stay on the provider the broker resumes them with. */
public final class CodexThreadProvidersTest {
    private static final String BASE = "http://127.0.0.1:3428/v1";
    private static final FileTime OLD = FileTime.fromMillis(1_700_000_000_000L);
    private static int checks;
    private static void check(boolean value, String reason) {
        checks++;
        if (!value) throw new AssertionError(reason);
    }

    private static final class Table implements CodexThreadProviders.Rows {
        final Map<String, String[]> threads = new LinkedHashMap<>();
        @Override public Map<String, String> on(String provider) {
            Map<String, String> found = new LinkedHashMap<>();
            threads.forEach((id, row) -> { if (row[1].equals(provider)) found.put(id, row[0]); });
            return found;
        }
        @Override public void move(String id, String provider) { threads.get(id)[1] = provider; }
        @Override public void close() { }
        String of(String id) { return threads.get(id)[1]; }
    }

    private static Path session(Path directory, Table table, String id, String row, String head) throws Exception {
        Path file = directory.resolve("rollout-" + id + ".jsonl");
        // A quoted copy of the same words in a message must never be taken for the label.
        Files.writeString(file, head + "\n{\"type\":\"response_item\",\"text\":\"\u4f60\u597d \\\"model_provider\\\":\\\"openai\\\"\",\"model_provider\":\"openai\"}\n");
        Files.setLastModifiedTime(file, OLD);
        table.threads.put(id, new String[]{file.toString(), row});
        return file;
    }

    private static String head(String provider) {
        return "{\"type\":\"session_meta\",\"payload\":{\"title\":\"\u4f60\u597d\",\"model_provider\":\"" + provider + "\",\"cwd\":\"/\"}}";
    }

    public static void main(String[] args) throws Exception {
        File home = Files.createTempDirectory("codex-thread-providers").toFile();
        Path sessions = Files.createDirectory(home.toPath().resolve("sessions"));
        Table table = new Table();
        Path moved = session(sessions, table, "moved", "openai", head("openai"));
        String before = Files.readString(moved);
        session(sessions, table, "interrupted", "openai", head("magpie"));
        Path foreign = session(sessions, table, "foreign", "openai", head("custom"));
        Path unlabelled = session(sessions, table, "unlabelled", "openai", "{\"type\":\"session_meta\"}");
        Path own = session(sessions, table, "own", "custom", head("custom"));
        table.threads.put("missing", new String[]{sessions.resolve("none.jsonl").toString(), "openai"});
        Path elsewhere = Files.createTempDirectory("codex-elsewhere");
        Path outside = session(elsewhere, table, "outside", "openai", head("openai"));
        Path link = sessions.resolve("link.jsonl");
        Files.createSymbolicLink(link, outside);
        table.threads.put("link", new String[]{link.toString(), "openai"});
        String[] kept = {Files.readString(foreign), Files.readString(unlabelled), Files.readString(own), Files.readString(outside)};

        check(CodexThreadProviders.relabel(home, table, "openai", "magpie") == 2, "Only sessions whose file agrees are moved");
        check(Files.readString(moved).equals(before.replace(head("openai"), head("magpie"))), "Six letters of the first line change, nothing else");
        check(Files.getLastModifiedTime(moved).equals(OLD), "The conversation keeps its time");
        check(table.of("moved").equals("magpie") && table.of("interrupted").equals("magpie"), "The row follows, also after an interrupted move");
        for (String id : new String[]{"foreign", "unlabelled", "missing", "outside", "link"})
            check(table.of(id).equals("openai"), id + " stays as it is");
        check(table.of("own").equals("custom"), "Another provider's conversation is not ours to move");
        check(kept[0].equals(Files.readString(foreign)) && kept[1].equals(Files.readString(unlabelled))
                && kept[2].equals(Files.readString(own)) && kept[3].equals(Files.readString(outside)), "Their files are not written");
        check(CodexThreadProviders.relabel(home, table, "openai", "magpie") == 0, "A second start finds nothing to do");
        check(CodexThreadProviders.relabel(home, table, "magpie", "openai") == 2 && Files.readString(moved).equals(before),
                "Connecting straight to OpenAI moves them the other way");

        Path config = home.toPath().resolve("config.toml");
        CodexThreadProviders.keepFromMagpie(home, BASE);
        String ours = CodexThreadProviders.PROFILE + "\n" + CodexThreadProviders.table(BASE);
        check(Files.readString(config).equals(ours), "A missing config is created");
        check(!ours.contains("bearer") && ours.contains("requires_openai_auth = false"), "The provider table holds no token");
        CodexThreadProviders.keepFromMagpie(home, BASE);
        check(Files.readString(config).equals(ours), "It is written once");
        String plugins = "[plugins.\"taku-arm-controller@taku-creator-local\"]\nenabled = true";
        Files.writeString(config, plugins);
        CodexThreadProviders.keepFromMagpie(home, BASE);
        check(Files.readString(config).equals(plugins + "\n\n" + ours), "What was there stays, first");
        Files.writeString(config, CodexThreadProviders.PROFILE);
        CodexThreadProviders.keepFromMagpie(home, BASE);
        check(Files.readString(config).equals(ours), "The table is added to a lone profile, before Magpie does it with its token");
        for (String own2 : new String[]{"model_providers.magpie.name = \"x\"\n", "profiles = { a = { model = \"x\" } }\n"}) {
            Files.writeString(config, own2);
            CodexThreadProviders.keepFromMagpie(home, BASE);
            check(Files.readString(config).equals(own2), "Dotted or inline keys are left alone rather than defined twice");
        }
        System.out.println("CodexThreadProvidersTest: " + checks + " assertions passed");
    }
}
