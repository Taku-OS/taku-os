package org.agentos.assistant;

import static org.agentos.assistant.MediaImageRows.Decision.*;

public final class MediaImageRowsTest {
    public static void main(String[] args) {
        check(MediaImageRows.screenshot("Pictures/ScreenShots/"), "Screenshot path is case insensitive");
        check(!MediaImageRows.screenshot("DCIM/Camera/"), "Camera image stays in album photos");
        check(!MediaImageRows.screenshot("Pictures/Imported/"), "Imported image stays in album photos");

        var initial = new MediaImageRows.Scan(40, MediaImageRows.PENDING_IMAGE_SECONDS);
        check(initial.visit(41, true, 100, 699) == HOLD && initial.watermark == 40,
                "Pending image holds the watermark");
        check(initial.retryAt == 700_000, "A scan is due even without another MediaStore notification");

        // The same rows are still in MediaStore at the timer deadline. No second notification arrived.
        var retry = new MediaImageRows.Scan(initial.watermark, MediaImageRows.PENDING_IMAGE_SECONDS);
        long now = initial.retryAt / 1000;
        check(retry.visit(41, true, 100, now) == SKIP, "Expired pending image advances without publication");
        check(retry.visit(42, false, 110, now) == PUBLISH && retry.watermark == 42,
                "Delayed scan publishes the already-complete image behind the pending one");
        check(retry.retryAt == MediaImageRows.NO_RETRY, "No further retries once caught up");

        var completed = new MediaImageRows.Scan(initial.watermark, MediaImageRows.PENDING_IMAGE_SECONDS);
        check(completed.visit(41, false, 100, 699) == PUBLISH && completed.watermark == 41,
                "An image that finishes early publishes on the content change");
        check(completed.retryAt == MediaImageRows.NO_RETRY, "A complete image does not block a newer one");

        var screenshots = new MediaImageRows.Scan(40, MediaImageRows.PENDING_IMAGE_SECONDS);
        check(screenshots.visitImage(41, true, 100, 200, "DCIM/Camera/", false) == SKIP, "Pending photo never blocks screenshots");
        check(screenshots.visitImage(42, false, 101, 200, "Pictures/Screenshots/", false) == PUBLISH,
                "Screenshot after a pending photo is delivered");
        var photos = new MediaImageRows.Scan(40, MediaImageRows.PENDING_IMAGE_SECONDS);
        check(photos.visitImage(41, true, 100, 200, "Pictures/Screenshots/", true) == SKIP, "Pending screenshot never blocks photos");
        check(photos.visitImage(42, false, 101, 200, "DCIM/Camera/", true) == PUBLISH, "Photo after a pending screenshot is delivered");

        var downloads = new MediaImageRows.Scan(40, MediaImageRows.PENDING_DOWNLOAD_SECONDS);
        check(downloads.visit(41, true, 100, 700) == HOLD && downloads.watermark == 40,
                "A download is still pending beyond the image grace period");
        long expiry = downloads.retryAt / 1000;
        check(expiry == 100 + MediaImageRows.PENDING_DOWNLOAD_SECONDS, "Schedule a retry at download expiry");
        check(downloads.visit(41, true, 100, expiry) == SKIP && downloads.visit(42, false, 110, expiry) == PUBLISH,
                "A newer complete download is delivered after the expired row");
        System.out.println("MediaImageRowsTest: pending image recovery passed");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
