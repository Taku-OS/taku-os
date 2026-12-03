// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

/** A visible Activity's camera and returned-image lease; hiding never transfers it to another app. */
final class LocalPreviewFrameSource<B> implements MeetingLegacyLocalShoppingFrameBridge.Source, AutoCloseable {
    interface Reader { MeetingLegacyCallTryOnBridge.Frame latest(long afterSequence); }

    private final Reader reader;
    private final MeetingLegacyDirectPreviewRenderer<B> renderer;
    private boolean visible, active, closed;
    private long generation;

    LocalPreviewFrameSource(Reader reader, MeetingLegacyDirectPreviewRenderer<B> renderer) {
        if (reader == null || renderer == null) throw new IllegalArgumentException("missing_preview_source");
        this.reader = reader; this.renderer = renderer;
    }

    synchronized void visible() { if (!closed) visible = true; }

    synchronized void hidden() {
        visible = false; active = false;
        renderer.end(generation);
        renderer.invalidatePresentation();
    }

    @Override public synchronized MeetingLegacyCallTryOnBridge.Frame latest(long afterSequence) {
        return visible && active && !closed ? reader.latest(afterSequence) : null;
    }

    @Override public synchronized void begin(long value) {
        if (closed || !visible || !renderer.begin(value)) throw new IllegalStateException("preview_not_visible");
        generation = value; active = true;
    }

    @Override public synchronized boolean offer(byte[] jpeg, int width, int height, long value) {
        return !closed && visible && active && value == generation && renderer.offer(jpeg, width, height, value);
    }

    @Override public synchronized void end(long value) {
        if (value != generation) return;
        active = false; renderer.end(value);
    }

    synchronized void invalidatePresentation() { renderer.invalidatePresentation(); }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true; visible = active = false; renderer.close();
    }
}
