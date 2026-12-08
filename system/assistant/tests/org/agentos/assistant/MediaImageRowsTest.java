package org.agentos.assistant;

import static org.agentos.assistant.MediaImageRows.Decision.*;

public final class MediaImageRowsTest {
    public static void main(String[] args) {
        check(MediaImageRows.screenshot("Pictures/ScreenShots/"), "Screenshot path is case insensitive");
        check(!MediaImageRows.screenshot("DCIM/Camera/"), "Camera image stays in album photos");
        check(!MediaImageRows.screenshot("Pictures/Imported/"), "Imported image stays in album photos");

        var initial = new MediaImageRows.Scan(40);
        check(initial.visit(41, true, 100, 699) == HOLD && initial.watermark == 40,
                "Pending image holds the watermark");
        check(initial.retryAt == 700_000, "A scan is due even without another MediaStore notification");

        // The same rows are still in MediaStore at the timer deadline. No second notification arrived.
        var retry = new MediaImageRows.Scan(initial.watermark);
        long now = initial.retryAt / 1000;
        check(retry.visit(41, true, 100, now) == SKIP, "Expired pending image advances without publication");
        check(retry.visit(42, false, 110, now) == PUBLISH && retry.watermark == 42,
                "Delayed scan publishes the already-complete image behind the pending one");
        check(retry.retryAt == MediaImageRows.NO_RETRY, "No further retries once caught up");

        var completed = new MediaImageRows.Scan(initial.watermark);
        check(completed.visit(41, false, 100, 699) == PUBLISH && completed.watermark == 41,
                "An image that finishes early publishes on the content change");
        check(completed.retryAt == MediaImageRows.NO_RETRY, "A complete image does not block a newer one");
        System.out.println("MediaImageRowsTest: pending image recovery passed");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
