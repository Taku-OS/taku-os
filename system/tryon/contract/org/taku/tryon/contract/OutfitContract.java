// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.contract;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Confirmed, invocation-bound screen garment handoff from Home to the Outfit runtime. */
public final class OutfitContract {
    public static final String SCHEMA = "taku.tryon.screen.v2";
    public static final long CONFIRMATION_TTL_MS = 120_000L;
    public static final String STATUS = "outfitStatus";
    public static final String PREPARE = "prepareOutfit";
    public static final String PREPARE_LOOK = "prepareMeetingSuggestion";
    public static final String EXTRA_LOOK = "org.taku.tryon.SUGGESTION_TICKET";
    public static final String CANCEL = "cancelOutfit";
    public static final String COMMAND = "outfit_current_screen_v1";
    public static final String CHARACTER_COMMAND = "character_current_screen_v1";
    public static final String MEETING_COMMAND = "meeting_current_screen_v1";
    public static String command(String mode) {
        return switch (mode) {
            case "outfit" -> COMMAND;
            case "character" -> CHARACTER_COMMAND;
            case "meeting" -> MEETING_COMMAND;
            default -> throw new IllegalArgumentException("Unknown review mode");
        };
    }
    public static final String ACTIVITY = "org.taku.tryon.realtime.DirectOutfitTryOnActivity";
    public static final String EXTRA_TICKET = "org.taku.tryon.OUTFIT_TICKET";

    // Bound only during a confirmed screen preview's first-frame wait. SHOW and HIDE
    // carry the same replyTo Messenger, unique per attempt. No image or ticket crosses here.
    public static final String PREPARING_SERVICE = "org.agentos.agent.home.island.OutfitPreparingService";
    public static final int PREPARING_SHOW = 1;
    public static final int PREPARING_HIDE = 2;
    public static final int PREPARING_READY = 3;
    public static final int PREPARING_UNAVAILABLE = 4;
    public static final int PREPARING_STOP = 5;

    private static final Pattern PACKAGE = Pattern.compile("[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+");
    private static final Set<String> EXCLUDED = Set.of(
            "org.agentos.agent", "org.agentos.assistant", "org.taku.tryon", "com.android.systemui",
            "com.android.settings", "com.android.launcher3", "com.google.android.apps.nexuslauncher",
            "com.android.packageinstaller", "com.google.android.packageinstaller", "com.android.permissioncontroller",
            "com.google.android.permissioncontroller", "com.android.vending");
    private static final Set<String> SENSITIVE = Set.of(
            "keyguard", "wallet", "bank", "banking", "paypal", "venmo", "cashapp", "alipay", "1password",
            "bitwarden", "lastpass", "keepass", "authenticator", "authy", "passkey", "credential",
            "credentials", "password", "passwords", "pay", "payments", "payment", "gpay", "walletnfcrel",
            "finance", "authenticator2", "dashlane", "agilebits", "protonpass", "bankapp", "bankofamerica");

    /** Additional package filter. Home must also respect the system's capture permission and secure windows. */
    public static boolean allowedSource(String packageName) {
        if (packageName == null || packageName.length() > 256 || !PACKAGE.matcher(packageName).matches()) return false;
        String lower = packageName.toLowerCase(Locale.ROOT);
        if (EXCLUDED.contains(lower)) return false;
        for (String part : lower.split("\\.")) if (SENSITIVE.contains(part)) return false;
        return true;
    }

    private OutfitContract() {}
}
