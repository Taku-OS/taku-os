package org.agentos.nshgenui;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.stream.Stream;

/** An asset meets the same limits whether it came in the request or as a file beside it. */
public final class ProjectAssetsTest {
    private static final int MIB = 1024 * 1024;

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static void refused(Runnable action, String code) {
        try {
            action.run();
        } catch (CompilerQuotaException expected) {
            check(expected.getCode().equals(code), code + " instead of " + expected.getCode());
            return;
        }
        throw new AssertionError("let through instead of " + code);
    }

    /** Says how much of it was read. */
    private static final class Endless extends InputStream {
        long read;
        @Override public int read() { read++; return 7; }
    }

    private static void run(Path root) throws IOException {
        byte[] cover = new byte[MIB + MIB / 2];
        Arrays.fill(cover, (byte) 9);
        ProjectAssets assets = new ProjectAssets(root.toFile(), 1);
        assets.write("assets/cover.jpg", new ByteArrayInputStream(cover));
        assets.write("assets/logo.png", new byte[] {1, 2, 3});
        check(Arrays.equals(Files.readAllBytes(root.resolve("assets/cover.jpg")), cover) && Files.size(root.resolve("assets/logo.png")) == 3, "both are written whole");
        refused(() -> assets.write("assets/cover.jpg", new byte[] {1}), "INVALID_PROJECT");
        for (String path : new String[] {"../cover.jpg", "/data/cover.jpg", ".taku-deps/taku-ui/media/plane.svg", "a//b.png", ""}) {
            refused(() -> assets.write(path, new ByteArrayInputStream(cover)), "INVALID_PROJECT");
            refused(() -> assets.write(path, cover), "INVALID_PROJECT");
        }
        refused(() -> assets.write("assets/run.sh", new ByteArrayInputStream(cover)), "INVALID_ASSET");
        refused(() -> assets.write("assets/empty.png", new ByteArrayInputStream(new byte[0])), "ASSET_TOO_LARGE");
        Endless endless = new Endless();
        refused(() -> assets.write("assets/endless.png", endless), "ASSET_TOO_LARGE");
        check(endless.read == 2 * MIB + 1, "no more is read than tells that it is too large");

        ProjectAssets full = new ProjectAssets(new File(root.toFile(), "full"), 0);
        for (int i = 0; i < 4; i++) full.write("a/" + i + ".png", new byte[2 * MIB]);
        refused(() -> full.write("a/4.png", new ByteArrayInputStream(new byte[] {1})), "ASSET_TOO_LARGE");
        ProjectAssets many = new ProjectAssets(new File(root.toFile(), "many"), 63);
        many.write("a.png", new byte[] {1});
        refused(() -> many.write("b.png", new byte[] {1}), "PROJECT_TOO_LARGE");
    }

    public static void main(String[] args) throws IOException {
        int[] photo = new int[50];
        Arrays.fill(photo, 0xff0088cc);
        Arrays.fill(photo, 30, 50, 0xff826442);
        photo[40] = 0x00ffffff;
        photo[41] = 0xff0000ff;
        check("#826442".equals(CoverColors.INSTANCE.representative(photo, 10, 5)), "use the dominant bottom hue");
        Arrays.fill(photo, 0xffffffff);
        check("#ffffff".equals(CoverColors.INSTANCE.representative(photo, 10, 5)), "white photo");
        check(CoverColors.INSTANCE.representative(new int[1], 1, 1) == null, "transparent photo");
        check("#000000".equals(CoverColors.INSTANCE.representative(new int[]{0xff000000}, 1, 1)), "black photo");

        Path root = Files.createTempDirectory("taku-project-assets");
        try {
            run(root);
        } finally {
            try (Stream<Path> files = Files.walk(root)) {
                for (Path file : files.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(file);
            }
        }
        System.out.println("ProjectAssetsTest passed");
    }
}
