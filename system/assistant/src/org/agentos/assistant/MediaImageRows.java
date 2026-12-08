package org.agentos.assistant;

import java.util.Locale;

/** Shared image-row classification and pending watermark rule, with no Android dependencies. */
final class MediaImageRows {
    static final long NO_RETRY = Long.MAX_VALUE;
    private static final long PENDING_SECONDS = 10 * 60;
    static boolean screenshot(String path) { return path.toLowerCase(Locale.ROOT).contains("screenshots"); }

    enum Decision { PUBLISH, SKIP, HOLD }

    static final class Scan {
        long watermark;
        long retryAt = NO_RETRY;

        Scan(long watermark) { this.watermark = watermark; }

        Decision visit(long id, boolean pending, long addedSeconds, long nowSeconds) {
            // Stop at the first pending row. A timer releases newer rows even if MediaStore stays quiet.
            long expires = Math.min(addedSeconds, nowSeconds) + PENDING_SECONDS;
            if (pending && nowSeconds < expires) {
                retryAt = expires * 1000;
                return Decision.HOLD;
            }
            watermark = id;
            return pending ? Decision.SKIP : Decision.PUBLISH;
        }
    }
    private MediaImageRows() { }
}
