// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

/** Logical coordinates from Figma 58:5408, before conversion to device pixels. */
final class MeetingLookVoiceGeometry {
    static final float WIDTH = 412f, HEIGHT = 917f;
    static final float CARD_LEFT = 8f, CARD_TOP = 8f, CARD_WIDTH = 396f, CARD_HEIGHT = 151.9f;
    static final float CARD_RADIUS = 40f, TITLE_LEFT = 16f, TITLE_TOP = 52f, TITLE_HEIGHT = 27.9f;
    static final float SUGGESTIONS_TOP = 95.9f, SUGGESTIONS_HEIGHT = 40f;
    static final float WAVE_HEIGHT = 28f, TRANSCRIPT_GAP = 24f, TRANSCRIPT_LINE = 27.9f;
    static final float BOTTOM_HEIGHT = 269f;
    static final float[] WAVE_BARS = {4f, 6f, 10f, 15f, 28f, 15f, 20f, 10f, 6f, 4f};
    final float scale, logicalHeight;

    MeetingLookVoiceGeometry(int width, int height) {
        if (width <= 0 || height <= 0) throw new IllegalArgumentException("positive viewport required");
        scale = width / WIDTH; logicalHeight = height / scale;
    }
    int px(float logical) { return Math.round(logical * scale); }
    float bottomTop() { return logicalHeight - BOTTOM_HEIGHT; }
    float waveformTop(float transcriptHeight) {
        return logicalHeight / 2f + .5f - (WAVE_HEIGHT + TRANSCRIPT_GAP + transcriptHeight) / 2f;
    }
    float transcriptTop(float transcriptHeight) { return waveformTop(transcriptHeight) + WAVE_HEIGHT + TRANSCRIPT_GAP; }
    float actionTop() { return logicalHeight - 239.68f; }
    float actionLabelY() { return logicalHeight - 195f; }
}
