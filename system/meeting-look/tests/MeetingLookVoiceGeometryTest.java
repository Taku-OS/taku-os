// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

public final class MeetingLookVoiceGeometryTest {
    private static int checks;
    public static void main(String[] args) {
        MeetingLookVoiceGeometry design = new MeetingLookVoiceGeometry(412, 917);
        close(design.scale, 1f, "design pixel scale");
        close(design.bottomTop(), 648f, "original decorative group starts at y648");
        close(design.waveformTop(27.9f), 419.05f, "single-line capture group is centered at y459");
        close(design.transcriptTop(27.9f), 471.05f, "wave to transcript gap is exactly 24");
        close(design.actionTop(), 677.32f, "original curved button asset extents");
        close(design.actionLabelY(), 722f, "original label center follows arc");
        close(MeetingLookVoiceGeometry.CARD_TOP + MeetingLookVoiceGeometry.CARD_HEIGHT, 159.9f,
                "top card follows Figma Hug content, not the old 44dp marker row");
        check(MeetingLookVoiceGeometry.WAVE_BARS.length == 10, "ten authored waveform bars");
        close(MeetingLookVoiceGeometry.WAVE_BARS[4], 28f, "authored maximum bar");

        MeetingLookVoiceGeometry device = new MeetingLookVoiceGeometry(1080, 2404);
        close(device.scale, 1080f / 412f, "uniform width scale");
        check(device.px(412f) == 1080, "logical width spans native content");
        check(device.px(device.logicalHeight) == 2404, "all height is available without invented phone frame");
        close(device.logicalHeight - device.bottomTop(), 269f, "decorative artwork stays bottom anchored");

        MeetingLookVoiceGeometry tall = new MeetingLookVoiceGeometry(412, 1000);
        close(tall.bottomTop(), 731f, "tall viewport does not stretch artwork");
        close(tall.waveformTop(55.8f) + (28f + 24f + 55.8f) / 2f, 500.5f,
                "multiline real transcript remains centered");
        check(tall.actionTop() > 159.9f, "bottom controls remain separate from top expansion control");
        boolean rejected = false;
        try { new MeetingLookVoiceGeometry(0, 917); } catch (IllegalArgumentException expected) { rejected = true; }
        check(rejected, "zero-sized unlaid-out viewport cannot create invalid scale");
        System.out.println("Meeting look voice geometry: " + checks + " checks passed");
    }
    private static void close(float actual, float expected, String message) {
        check(Math.abs(actual - expected) < .001f, message + ": " + actual + " vs " + expected);
    }
    private static void check(boolean value, String message) {
        checks++;
        if (!value) throw new AssertionError(message);
    }
}
