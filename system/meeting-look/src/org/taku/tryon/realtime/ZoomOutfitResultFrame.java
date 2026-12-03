// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

/** A bounded process-local copy of one genuine accepted model result; never persisted. */
final class ZoomOutfitResultFrame {
    static final int MAX_JPEG = 400 * 1024;
    final byte[] jpeg;
    final long generation, sequence, receivedAt;
    final int width, height;

    ZoomOutfitResultFrame(byte[] jpeg, long generation, long sequence, int width, int height, long receivedAt) {
        if (jpeg == null || jpeg.length < 4 || jpeg.length > MAX_JPEG
                || (jpeg[0] & 255) != 255 || (jpeg[1] & 255) != 216
                || (jpeg[jpeg.length - 2] & 255) != 255 || (jpeg[jpeg.length - 1] & 255) != 217
                || generation < 1 || sequence < 1 || receivedAt < 0
                || width < 1 || height < 1 || width > 1920 || height > 1920)
            throw new IllegalArgumentException("invalid_result_frame");
        this.jpeg = jpeg.clone(); this.generation = generation; this.sequence = sequence;
        this.width = width; this.height = height; this.receivedAt = receivedAt;
    }

    boolean fresh(long now) { return ZoomOutfitPrejoinState.freshResult(receivedAt, now); }

    ZoomOutfitResultFrame copy() {
        return new ZoomOutfitResultFrame(jpeg, generation, sequence, width, height, receivedAt);
    }
}
