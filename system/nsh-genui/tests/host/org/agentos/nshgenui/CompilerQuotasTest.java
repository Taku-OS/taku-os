package org.agentos.nshgenui;

import java.util.function.UnaryOperator;

/** Which paths a project may give the compiler, and which assets of its bundle are copied beside it. */
public final class CompilerQuotasTest {
    private static final UnaryOperator<String> SUBMITTED = CompilerQuotas.INSTANCE::sanitizeRelativePath;
    private static final UnaryOperator<String> BUNDLED = CompilerQuotas.INSTANCE::sanitizeBundledAssetPath;

    private static void kept(UnaryOperator<String> sanitize, String path) {
        String kept = sanitize.apply(path);
        if (!kept.equals(path)) throw new AssertionError(path + " became " + kept);
    }

    private static void refused(UnaryOperator<String> sanitize, String path) {
        String kept;
        try {
            kept = sanitize.apply(path);
        } catch (CompilerQuotaException expected) {
            return;
        }
        throw new AssertionError(path + " was let through as " + kept);
    }

    private static void aProjectCannotNameTheLibrarysDirectory() {
        for (String path : new String[] {"App.tsx", "components/Header.tsx", "fonts/face.ttf"}) kept(SUBMITTED, path);
        for (String path : new String[] {".taku-deps/taku-ui/media/flight-sky.jpg", ".taku-deps/taku-ui/index.tsx", "a/.taku/x.png", "/etc/x.png", "../x.png", "a//x.png", ""})
            refused(SUBMITTED, path);
    }

    /** The bundle asks for `asset:/<path>`, so what is let through keeps its path to the letter. */
    private static void aBundleShipsItsOwnAssetsAndTheLibrarys() {
        for (String path : new String[] {".taku-deps/taku-ui/media/flight-sky.jpg", ".taku-deps/taku-ui/media/plane.svg", "fonts/face.ttf", "logo@2x.PNG"}) kept(BUNDLED, path);
        for (String path : new String[] {
            ".taku-deps/evil/x.jpg", ".taku-deps/x.jpg", ".taku-deps/taku-ui-evil/x.jpg", ".taku/x.jpg", "a/.taku-deps/taku-ui/x.jpg", "./.taku-deps/taku-ui/x.jpg",
            ".taku-deps/taku-ui/../secret.jpg", ".taku-deps/taku-ui/media/../../../secret.jpg", ".taku-deps/taku-ui/..\\secret.jpg", ".taku-deps/taku-ui//x.jpg",
            ".taku-deps/taku-ui/", ".taku-deps/taku-ui/.taku-deps/taku-ui/x.jpg", "/.taku-deps/taku-ui/x.jpg", "../x.jpg", "/etc/x.jpg",
            ".taku-deps/taku-ui/index.tsx", ".taku-deps/taku-ui/media/run.sh", ".taku-deps/taku-ui/media.jpg/none", "nsh.json",
        }) refused(BUNDLED, path);
    }

    /** A picture is a file of the project; the source never fetches one. */
    private static void aSourceImportsNothingFromAfar() {
        CompilerQuotas.INSTANCE.validateSourceFile("App.tsx", "import cover from \"./assets/cover.jpg\";");
        for (String source : new String[] {"import cover from \"https://example.com/cover.jpg\";", "import 'http://example.com/a.js';", "const a = await import(\"https://example.com/a.js\");"}) {
            try {
                CompilerQuotas.INSTANCE.validateSourceFile("App.tsx", source);
            } catch (CompilerQuotaException expected) {
                if (expected.getCode().equals("REMOTE_IMPORT_FORBIDDEN")) continue;
            }
            throw new AssertionError(source + " was let through");
        }
    }

    public static void main(String[] args) {
        aSourceImportsNothingFromAfar();
        aProjectCannotNameTheLibrarysDirectory();
        aBundleShipsItsOwnAssetsAndTheLibrarys();
        System.out.println("CompilerQuotasTest passed");
    }
}
