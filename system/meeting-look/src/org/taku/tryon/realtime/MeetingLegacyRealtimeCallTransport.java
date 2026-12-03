// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

import java.util.Map;

/** One media segment. The service owns camera leases, handoff, and the overall deadline. */
interface MeetingLegacyRealtimeCallTransport {
    void start(String credential, String prompt, String referenceDataUriOrNull);
    boolean update(String prompt, String referenceDataUriOrNull, MeetingLegacyCallTryOnRtc.UpdateListener completion);
    String updateAvailability();
    void sendFrame(byte[] jpeg, int width, int height, long copiedNs);
    void stop();
    Map<String, Object> diagnosticSnapshot();
}
