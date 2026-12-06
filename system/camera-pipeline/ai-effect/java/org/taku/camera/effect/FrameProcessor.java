// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.camera.effect;

import android.graphics.Bitmap;

/** One owned input and its fresh result; never substitutes a previous frame's mask. */
public interface FrameProcessor extends AutoCloseable {
    interface Callback {
        /** Engine-owned output is valid during this callback only; copy it synchronously. */
        void onResult(Bitmap output, int maskWidth, int maskHeight, long inferenceNs,
                long compositeNs, float min, float max, float mean,
                float foregroundRatio, float backgroundRatio);
        void onError(Throwable error);
    }
    void process(Bitmap input, long timestampMs, Callback callback);
    void setBackground(int argb, Bitmap backgroundOrNull);
    void setDebugMaskPath(String path);
    /** Change the key on camera/stream/config/session changes, frame rollback, or discontinuity.
     * Rotation is the clockwise raw-input-to-upright rotation, as used by ML Kit InputImage.
     * Repeating an unchanged key/rotation retains this stream's SDK smoothing history.
     */
    void reset(long streamKey, int rotationDegrees);
    @Override void close();
}
