package org.agentos.assistant;

import java.util.Locale;

/** Shared image-row classification and pending watermark rule, with no Android dependencies. */
final class MediaImageRows {
    static final long NO_RETRY = Long.MAX_VALUE;
    static final long PENDING_IMAGE_SECONDS = 10 * 60;
    static final long PENDING_DOWNLOAD_SECONDS = 6 * 3600;
    static boolean screenshot(String path) { return path.toLowerCase(Locale.ROOT).contains("screenshots"); }

    enum Decision { PUBLISH, SKIP, HOLD }

    static final class Scan {
        long watermark;
        long retryAt = NO_RETRY;
        private final long pendingSeconds;

        Scan(long watermark, long pendingSeconds) {
            this.watermark = watermark;
            this.pendingSeconds = pendingSeconds;
        }

        Decision visitImage(long id, boolean pending, long addedSeconds, long nowSeconds, String path, boolean photos) {
            if (screenshot(path) == photos) {
                watermark = id;
                return Decision.SKIP;
            }
            return visit(id, pending, addedSeconds, nowSeconds);
        }

        Decision visit(long id, boolean pending, long addedSeconds, long nowSeconds) {
            // Stop at the first pending row. A timer releases newer rows even if MediaStore stays quiet.
            long expires = Math.min(addedSeconds, nowSeconds) + pendingSeconds;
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
