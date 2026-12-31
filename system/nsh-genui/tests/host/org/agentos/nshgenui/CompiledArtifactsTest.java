package org.agentos.nshgenui;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import org.agentos.genui.GenUiToolchain;
import org.json.JSONObject;

/** Which bundles on the device may be shown, and what a project is compiled with. */
public final class CompiledArtifactsTest {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    /** An artifact as the compiler commits it, by a release with these versions. */
    private static void commit(File files, String key, String nsh, String takuUi) throws IOException {
        Path directory = Files.createDirectories(CompiledArtifacts.INSTANCE.root(files).toPath().resolve(key));
        Files.writeString(directory.resolve("bundle.js"), "// " + takuUi);
        Files.writeString(directory.resolve("manifest.json"), new JSONObject().put("nshVersion", nsh).put("takuUiVersion", takuUi).toString());
    }

    private static void onlyCurrentBundlesCount(File files) throws IOException {
        String nsh = GenUiToolchain.NSH_VERSION, takuUi = GenUiToolchain.TAKU_UI_VERSION;
        commit(files, "art-another-library", nsh, "0.9.0");
        commit(files, "art-another-nsh", "0.8.0", takuUi);
        commit(files, "art-current", nsh, takuUi);
        commit(files, "art-half-written", nsh, takuUi);
        Files.delete(CompiledArtifacts.INSTANCE.root(files).toPath().resolve("art-half-written/bundle.js"));
        for (String key : new String[] {"art-another-library", "art-another-nsh", "art-half-written", "art-never-compiled"})
            check(CompiledArtifacts.INSTANCE.directory(files, key) == null && CompiledArtifacts.INSTANCE.manifest(files, key) == null, key + " must be compiled again");
        check(CompiledArtifacts.INSTANCE.outdated(files, "art-another-library") && CompiledArtifacts.INSTANCE.outdated(files, "art-another-nsh"), "an earlier bundle is known to be coming back");
        for (String key : new String[] {"art-current", "art-half-written", "art-never-compiled"}) check(!CompiledArtifacts.INSTANCE.outdated(files, key), key + " is not outdated");
        check("art-current".equals(CompiledArtifacts.INSTANCE.directory(files, "art-current").getName()), "a current bundle is reused");
        // Compiling a project again puts the new bundle under the same key.
        commit(files, "art-another-library", nsh, takuUi);
        check(CompiledArtifacts.INSTANCE.directory(files, "art-another-library") != null, "the project's own key has the new bundle");
    }

    /** The source of a removed template is nowhere, so a card that still names one settles on its summary. */
    private static void noViewWaitsForARemovedTemplate(File files) throws IOException {
        commit(files, "taku-memory-message-v2", GenUiToolchain.NSH_VERSION, "0.9.0");
        for (String key : new String[] {"taku-memory-message-v2", "taku-dining-calendar-v1"})
            check(CompiledArtifacts.INSTANCE.directory(files, key) == null && !CompiledArtifacts.INSTANCE.outdated(files, key), key + " is gone, not late");
        commit(files, "taku-memory-message-v2", GenUiToolchain.NSH_VERSION, GenUiToolchain.TAKU_UI_VERSION);
        check(CompiledArtifacts.INSTANCE.directory(files, "taku-memory-message-v2") != null, "a card whose bundle is there and current keeps it");
        try (Stream<Path> all = Files.walk(CompiledArtifacts.INSTANCE.root(files).toPath().resolve("taku-memory-message-v2"))) {
            for (Path file : all.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(file);
        }
    }

    private static JSONObject failure(String code) { return new JSONObject().put("ok", false).put("code", code); }

    /** A view waits for an outdated bundle to be replaced, so one that never will be has to go. */
    private static void aRefusedSourceKeepsNobodyWaiting(File files) throws IOException {
        commit(files, "art-refused", GenUiToolchain.NSH_VERSION, "0.9.0");
        for (String code : new String[] {"COMPILER_BUSY", "COMPILER_TIMEOUT", "CANCELLED", "STORAGE_UNAVAILABLE", "INTERNAL_ERROR"}) {
            JSONObject answer = CompiledArtifacts.INSTANCE.answered(files, "art-refused", failure(code));
            check(CompiledArtifacts.INSTANCE.outdated(files, "art-refused"), code + " may pass, so the card is only late");
            check(answer.getString("code").equals(code) && GenUiToolchain.INSTANCE.compiled(answer), "the answer says who gave it: " + answer);
        }
        commit(files, "art-kept", GenUiToolchain.NSH_VERSION, GenUiToolchain.TAKU_UI_VERSION);
        for (String code : new String[] {"COMPILE_FAILED", "INVALID_PROJECT", "OUTPUT_TOO_LARGE", "COMPILER_PANIC"}) {
            commit(files, "art-refused", GenUiToolchain.NSH_VERSION, "0.9.0");
            CompiledArtifacts.INSTANCE.answered(files, "art-refused", failure(code));
            check(!CompiledArtifacts.INSTANCE.outdated(files, "art-refused"), code + " is final: the card shows its summary at once");
            CompiledArtifacts.INSTANCE.answered(files, "art-kept", failure(code));
            check(CompiledArtifacts.INSTANCE.directory(files, "art-kept") != null, "a current bundle is never taken away");
        }
    }

    /** Pruning runs from a list made a moment earlier: what was built or claimed since is not in it. */
    private static void pruningKeepsWhatIsNamedNewOrClaimed(File files) throws IOException {
        long now = System.currentTimeMillis(), old = now - 10 * 86_400_000L;
        Path root = CompiledArtifacts.INSTANCE.root(files).toPath();
        for (String key : new String[] {"art-shown", "art-stable", "art-claimed", "art-left", "art-fresh"}) commit(files, key, GenUiToolchain.NSH_VERSION, GenUiToolchain.TAKU_UI_VERSION);
        commit(files, "art-left-outdated", GenUiToolchain.NSH_VERSION, "0.9.0");
        Files.createDirectories(root.resolve(".staging-art-stopped-1"));
        try (Stream<Path> all = Files.list(root)) {
            for (Path directory : all.toList()) if (!directory.endsWith("art-fresh")) check(directory.toFile().setLastModified(old), "aged " + directory);
        }
        check(CompiledArtifacts.INSTANCE.claim(files, "art-claimed") != null, "a build names it again");
        CompiledArtifacts.INSTANCE.prune(files, java.util.Set.of("art-shown", "art-stable"), now - 86_400_000L);
        try (Stream<Path> all = Files.list(root)) {
            check(all.map(path -> path.getFileName().toString()).sorted().toList().equals(java.util.List.of("art-claimed", "art-fresh", "art-shown", "art-stable")), "only what nothing names went");
        }
        check(CompiledArtifacts.INSTANCE.prune(files.toPath().resolve("empty").toFile(), java.util.Set.of(), now) == 0, "nothing compiled yet");
    }

    private static void projectsGetTheLibraryAndItsTheme() {
        JSONObject plain = CompilerQuotas.INSTANCE.buildControlledNshConfig(null, "proj-1", "App.tsx", "./.taku-deps/taku-ui");
        check(plain.getString("theme").equals("./.taku-deps/taku-ui/tokens.json"), "classes are checked against Taku's theme: " + plain);
        check(plain.getJSONObject("resolve").getJSONObject("alias").toString().equals("{\"taku-ui\":\"./.taku-deps/taku-ui/index.tsx\"}"), "the alias: " + plain);
        JSONObject themed = CompilerQuotas.INSTANCE.buildControlledNshConfig("{\"theme\":\"./theme.json\",\"capabilities\":{\"network\":true}}", "proj-1", "App.tsx", "./.taku-deps/taku-ui");
        check(themed.getString("theme").equals("./theme.json") && !themed.getJSONObject("capabilities").has("network"), "a project's own theme stays, its capabilities do not: " + themed);
    }

    public static void main(String[] args) throws Exception {
        Path files = Files.createTempDirectory("taku-genui-artifacts");
        try {
            onlyCurrentBundlesCount(files.toFile());
            noViewWaitsForARemovedTemplate(files.toFile());
            aRefusedSourceKeepsNobodyWaiting(files.toFile());
            pruningKeepsWhatIsNamedNewOrClaimed(files.toFile());
            projectsGetTheLibraryAndItsTheme();
        } finally {
            try (Stream<Path> all = Files.walk(files)) {
                for (Path file : all.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(file);
            }
        }
        System.out.println("CompiledArtifactsTest passed");
    }
}
