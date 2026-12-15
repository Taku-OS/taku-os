// SPDX-License-Identifier: Apache-2.0
package android.provider;

import android.content.ContentResolver;

public final class Settings {
    public static final class Global {
        public static final String BOOT_COUNT = "boot_count";
        public static int bootCount = 1;
        public static int getInt(ContentResolver resolver, String key, int fallback) { return bootCount; }
    }
}
