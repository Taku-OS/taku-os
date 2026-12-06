package org.agentos.assistant;

import java.util.Locale;

/** Shared image-row classification and pending watermark rule, with no Android dependencies. */
final class MediaImageRows {
    static boolean screenshot(String path) { return path.toLowerCase(Locale.ROOT).contains("screenshots"); }
    // A pending row holds the watermark for ten minutes, then is skipped without publication.
    static boolean hold(boolean pending, long addedSeconds, long nowSeconds) {
        return pending && nowSeconds - addedSeconds < 10 * 60;
    }
    private MediaImageRows() { }
}
