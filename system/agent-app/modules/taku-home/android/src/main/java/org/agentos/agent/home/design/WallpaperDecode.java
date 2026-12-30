package org.agentos.agent.home.design;

/** Bound ARGB allocations even if only one axis of a panorama exceeds the screen. */
final class WallpaperDecode {
    static int sample(int width, int height, int screenWidth, int screenHeight) {
        if (width <= 0 || height <= 0 || width > 16_384 || height > 16_384
                || (long)width * height > 100_000_000L || screenWidth <= 0 || screenHeight <= 0) return 0;
        int sample = 1;
        while (true) {
            int w = (width + sample - 1) / sample, h = (height + sample - 1) / sample;
            if ((long)w * h <= 8_000_000L && w <= 2L * screenWidth && h <= 2L * screenHeight) return sample;
            sample *= 2;
        }
    }
    private WallpaperDecode() {}
}
