// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

/** Private Camera2 frames; meeting results still use the service's displayed-frame confirmation path. */
final class MeetingLookCameraSource implements MeetingLegacyLocalShoppingFrameBridge.Source {
    private final LocalPreviewFrameSource.Reader reader;

    MeetingLookCameraSource(LocalPreviewFrameSource.Reader reader) { this.reader = reader; }

    @Override public MeetingLegacyCallTryOnBridge.Frame latest(long afterSequence) {
        return reader.latest(afterSequence);
    }

    @Override public void begin(long generation) { }
    @Override public void end(long generation) { }

    @Override public boolean offer(byte[] jpeg, int width, int height, long generation) {
        // The bridge has already validated the current source and returned JPEG. The service
        // tracks and offers the frame to Meeting Look, which must display it before Zoom is enabled.
        return true;
    }
}
