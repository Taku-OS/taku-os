// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

/** One bounded source/result lease. Shopping owns its camera; calls use the system frame bridge. */
interface MeetingLegacyTryOnFrameBridge {
    String start(long durationMs) throws MeetingLegacyCallTryOnBridge.Failure;
    MeetingLegacyCallTryOnBridge.Frame source(long afterSequence) throws MeetingLegacyCallTryOnBridge.Failure;
    boolean submit(byte[] jpeg, int width, int height, long sequence, MeetingLegacyCallTryOnBridge.Frame source)
            throws MeetingLegacyCallTryOnBridge.Failure;
    boolean stop();
}
