// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

import java.util.Objects;

/** Main-thread notification presentation cache; failed delivery never advances it. */
final class CallTryOnNotificationState {
    private String text;
    private boolean delivered, widgetHost, stopAction;

    boolean publish(String nextText, boolean nextWidgetHost, boolean activeOrStopping, Runnable delivery) {
        boolean nextStopAction = !nextWidgetHost || activeOrStopping;
        if (delivered && Objects.equals(text, nextText) && widgetHost == nextWidgetHost && stopAction == nextStopAction)
            return false;
        delivery.run();
        text = nextText; widgetHost = nextWidgetHost; stopAction = nextStopAction; delivered = true;
        return true;
    }

    void reset() { text = null; delivered = false; }
}
