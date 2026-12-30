package org.agentos.agent.home.design;

public final class WallpaperDecodeTest {
    public static void main(String[] args) {
        for (int[] bounds : new int[][]{{0, 1}, {1, -1}, {Integer.MAX_VALUE, 1}, {16_384, 16_384}}) {
            if (WallpaperDecode.sample(bounds[0], bounds[1], 1080, 2400) != 0) throw new AssertionError("Invalid dimensions");
        }
        for (int[] bounds : new int[][]{{16_384, 1}, {1, 16_384}, {10_000, 10_000}, {4001, 1999}, {1080, 2400}}) {
            int n = WallpaperDecode.sample(bounds[0], bounds[1], 1080, 2400);
            int w = (bounds[0] + n - 1) / n, h = (bounds[1] + n - 1) / n;
            if (n <= 0 || w > 2160 || h > 4800 || (long)w * h > 8_000_000L) throw new AssertionError("Unsafe sample");
        }
        if (WallpaperDecode.sample(1080, 2400, 1080, 2400) != 1) throw new AssertionError("Do not downscale screen-sized photos");
        System.out.println("WallpaperDecodeTest passed");
    }
}
