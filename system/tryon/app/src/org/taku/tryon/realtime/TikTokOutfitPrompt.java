// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;

final class TikTokOutfitPrompt {
    static final String CUSTOM = "将参考图的服装穿戴到视频角色身上，跟随角色原有动作。";
    static final String LIVE_XMAX =
            "Change only the upper-body clothing on the person in the real-time front-camera video. "
            + "Use the still reference only for the garment's cut, color, fabric, and pattern. "
            + "In every frame, preserve the front-camera person's face, hair, skin, body shape, facial expression, "
            + "pose, hand gestures, and movement. Keep the front camera's framing and background. "
            + "Keep the camera person's accessories, other clothing, and any objects as they appear in the camera. "
            + "Fit the garment to the person's current pose and let it follow their movements.";

    static String garmentDescription(String admittedPrompt) {
        String prefix = "Substitute the current top with ";
        String suffix = ". Preserve the person's face, hair, body and background.";
        if (admittedPrompt.startsWith(prefix) && admittedPrompt.endsWith(suffix)) {
            String garment = admittedPrompt.substring(prefix.length(), admittedPrompt.length() - suffix.length()).trim();
            if (!garment.isEmpty() && garment.length() <= 160) return garment;
        }
        return "upper-body garment";
    }
    private TikTokOutfitPrompt() {}
}
