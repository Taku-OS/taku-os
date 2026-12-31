package org.agentos.assistant;

import android.content.Context;

/** The host has no package manager; model only the two explicit trust predicates. */
final class AppPermissionCatalog {
    static boolean isSystemOrShellUid(int uid) { return uid == 0 || uid == 1000 || uid == 2000; }
    static boolean isPlatformSignedUid(Context context, int uid) { return uid == 10042; }
}

final class DeviceEventSources {
    static boolean allowContacts;
    static String currentName="Alice";
    static String contactName(Context context, String number) { if (allowContacts) return currentName; throw new AssertionError("Unexpected Android contact lookup"); }
}
