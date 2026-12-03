// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

import java.util.Arrays;
import org.json.JSONObject;

public final class MeetingLegacyXmaxVideoDiagnosticsTest {
    private static int checks;

    public static void main(String[] args) throws Exception {
        assertSize(480, 640, 0, 480, 640);
        assertSize(960, 1280, 0, 960, 1280);
        assertSize(1920, 1080, 0, 1280, 720);
        assertSize(1920, 1080, 90, 1280, 720);
        assertSize(1104, 1920, 270, 736, 1280);

        MeetingLegacyCallTryOnRtcDiagnostics diagnostics = new MeetingLegacyCallTryOnRtcDiagnostics();
        diagnostics.begin();
        diagnostics.inputFrame(720, 960, 1_000_000);
        diagnostics.agoraUplinkStats(2_000, 1053, 13, 14, 1, 480, 640);
        diagnostics.agoraDownlinkStats(2_005, 341, 12, 11, 2, 1920, 1080);
        diagnostics.remoteFrame(1920, 1080, 90);
        diagnostics.jpegFrame(720, 1280, MeetingLegacyFalSignalPolicy.MAX_JPEG, 88);

        JSONObject rtc = sanitize(diagnostics);
        check(rtc.getInt("inputWidth") == 720 && rtc.getInt("sentVideoWidth") == 480
                && rtc.getInt("sentVideoHeight") == 640, "actual encoder size survives independently of camera input");
        check(rtc.getInt("receivedVideoWidth") == 1920 && rtc.getInt("remoteDecodedWidth") == 1080
                && rtc.getInt("remoteDecodedHeight") == 1920, "received size and upright decoded size are distinct");
        check(rtc.getInt("outputWidth") == 720 && rtc.getInt("outputHeight") == 1280
                && rtc.getInt("outputJpegQuality") == 88 && rtc.getInt("outputJpegBytes") == 400 * 1024,
                "local encode outcome reaches the diagnostic store within the bridge limit");
        check(rtc.getInt("sentVideoBitrateBps") == 1_053_000 && rtc.getInt("receivedVideoBitrateBps") == 341_000
                && !rtc.has("videoBitrateIntervalMs"), "SDK bitrates are converted without inferring an interval");

        diagnostics.agoraUplinkStats(1_999, 100, 10, 10, 0, 240, 320);
        check(sanitize(diagnostics).getInt("sentVideoWidth") == 480, "a stale callback cannot replace the latest encoder size");
        diagnostics.agoraUplinkStats(4_000, -1, -1, -1, 0, 0, 640);
        rtc = sanitize(diagnostics);
        check(!rtc.has("sentVideoWidth") && !rtc.has("sentVideoHeight") && !rtc.has("sentVideoBitrateBps"),
                "incomplete SDK samples cannot expose earlier values as current");
        check(rtc.getInt("receivedVideoBitrateBps") == 341_000, "missing upload metrics do not clear download metrics");
        diagnostics.finish(null);
        diagnostics.agoraDownlinkStats(4_100, 500, 12, 12, 0, 640, 480);
        check(sanitize(diagnostics).getInt("receivedVideoBitrateBps") == 341_000,
                "callbacks after teardown cannot change the closed session diagnostics");
        System.out.println("MeetingLegacyXmaxVideoDiagnosticsTest: " + checks + " geometry and stats checks passed");
    }

    private static JSONObject sanitize(MeetingLegacyCallTryOnRtcDiagnostics diagnostics) throws Exception {
        return MeetingLegacyCallTryOnDiagnosticStore.sanitize(new JSONObject().put("rtc", diagnostics.snapshot()))
                .getJSONObject("rtc");
    }

    private static void assertSize(int width, int height, int rotation, int outputWidth, int outputHeight) {
        int[] actual = MeetingLegacyFalSignalPolicy.containRemote(width, height, rotation);
        check(Arrays.equals(actual, new int[]{outputWidth, outputHeight}), "bounded size for " + width + "x" + height);
    }

    private static void check(boolean result, String message) {
        checks++;
        if (!result) throw new AssertionError(message);
    }
}
