package org.agentos.lab;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.UiAutomation;
import android.os.HandlerThread;
import android.os.Looper;
import java.io.IOException;

/** One connection for the broker lifetime, including all background-display clients. */
final class BrokerUiAutomation {
    private static UiAutomation automation;
    private static HandlerThread callbacks;

    private BrokerUiAutomation() {}

    static UiAutomation get() throws Exception {
        if (!PhoneTextInput.AUTOMATION_LOCK.isHeldByCurrentThread())
            throw new IllegalStateException("AUTOMATION_LOCK_REQUIRED");
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        if (automation == null) {
            HandlerThread thread = new HandlerThread("taku-broker-accessibility");
            thread.start();
            UiAutomation candidate = null;
            try {
                Class<?> binder = Class.forName("android.app.IUiAutomationConnection");
                Object connection = Class.forName("android.app.UiAutomationConnection").getConstructor().newInstance();
                var constructor = UiAutomation.class.getDeclaredConstructor(Looper.class, binder);
                constructor.setAccessible(true);
                candidate = constructor.newInstance(thread.getLooper(), connection);
                // Never suppress the user's accessibility services (including Taku Memory).
                UiAutomation.class.getMethod("connect", int.class).invoke(candidate,
                        UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES);
                AccessibilityServiceInfo info = candidate.getServiceInfo();
                if (info == null) throw new IOException("AUTOMATION_UNAVAILABLE");
                info.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                        | AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS;
                candidate.setServiceInfo(info);
                automation = candidate;
                callbacks = thread;
            } catch (Exception failure) {
                if (candidate != null) try { UiAutomation.class.getMethod("disconnect").invoke(candidate); }
                catch (Exception ignored) { }
                thread.quitSafely();
                throw failure;
            }
        }
        UiAutomation.class.getMethod("clearCache").invoke(automation);
        return automation;
    }
}
