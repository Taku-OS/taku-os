package org.agentos.lab;

import java.lang.reflect.Method;
import java.time.ZoneId;
import java.util.TimeZone;

/**
 * The device's time zone as it is now. The broker is one long {@code app_process} run without an
 * activity thread, so nobody tells it that the zone changed: {@link ZoneId#systemDefault()} goes on
 * answering with the zone the process started in. A reminder woken after a flight then read 03:39Z
 * as 11:39 PM of the day before, in the zone the phone had left. The setting itself
 * ({@code persist.sys.timezone}) is read here every time, which costs a shared-memory lookup, and
 * the process default follows it, for whatever still asks for that.
 */
final class DeviceZone {
    private static final Method PROPERTY = property();
    private static volatile ZoneId last;

    private DeviceZone() {}

    static ZoneId current() {
        return follow(setting());
    }

    /** The zone named {@code id}, made the process default when it is another one; the default when {@code id} names none. */
    static ZoneId follow(String id) {
        if (id == null || id.isBlank()) return ZoneId.systemDefault();
        ZoneId known = last;
        if (known != null && known.getId().equals(id)) return known;
        ZoneId zone;
        try {
            zone = ZoneId.of(id.trim());
        } catch (Exception unknown) {
            return ZoneId.systemDefault();
        }
        if (!zone.equals(ZoneId.systemDefault())) TimeZone.setDefault(TimeZone.getTimeZone(zone));
        last = zone;
        return zone;
    }

    private static String setting() {
        if (PROPERTY == null) return null;
        try {
            return (String) PROPERTY.invoke(null, "persist.sys.timezone");
        } catch (Exception unreadable) {
            return null;
        }
    }

    /** {@code android.os.SystemProperties.get}, which the SDK does not list; null off the device. */
    private static Method property() {
        try {
            return Class.forName("android.os.SystemProperties").getMethod("get", String.class);
        } catch (Throwable absent) {
            return null;
        }
    }
}
