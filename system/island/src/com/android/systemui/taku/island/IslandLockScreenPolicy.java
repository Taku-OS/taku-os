/* Copyright 2026 Taku OS. SPDX-License-Identifier: Apache-2.0 */
package com.android.systemui.taku.island;

import java.util.List;
import java.util.Set;

/**
 * What the lock screen may show and run for one island activity. Pure rules; the inputs come from
 * Android (notification visibility, the user's lock-screen notification settings, the keyguard),
 * never from the publisher's JSON.
 *
 * Activities stay on the lock screen in full while the phone is locked, like Live Activities on
 * iOS; ordinary notifications keep the lock screen's own hide-until-authenticated rule.
 */
public final class IslandLockScreenPolicy {
    /** Not on the lock screen. */
    public static final int HIDDEN = 0;
    /** Present, but only as its glyph: no text, timer, number or card. */
    public static final int GLYPH = 1;
    /** Capsule and card with their content. */
    public static final int FULL = 2;

    /** Field [IslandActivity#category] of a Now Playing activity. */
    public static final String MEDIA = "media";
    /** Notification tag of Taku Agent's Live Talk capsule (`LiveIslandCard.TAG`). */
    public static final String LIVE_TAG = "taku-island:live";
    /** Action ID that mutes/unmutes an active Live Talk session (`LiveIslandCard.MUTE`). */
    public static final String LIVE_MUTE_ACTION = "live_mute";
    /** Action ID that ends an active Live Talk session (`LiveIslandCard.STOP`). */
    public static final String LIVE_STOP_ACTION = "live_stop";

    private IslandLockScreenPolicy() {}

    /**
     * @param enabled the "show activities on the lock screen" setting
     * @param tier {@link IslandStore} tier; calls, alarms, recording and casting, and Taku AI work
     *     ({@link IslandStore#TIER_TAKU_AI}) are below {@link IslandStore#TIER_ACTIVITY}
     * @param assistant Taku Agent's assistant activity, available only after authentication
     * @param authenticated the keyguard can be dismissed without a credential
     * @param secret the notification is {@code VISIBILITY_SECRET}
     * @param allowedOnLockScreen the user shows this user's notifications on the lock screen
     * @param needsRedaction Android would show this notification's public version on a locked
     *     screen (sensitive content hidden by the user's setting, a one-time code). Android keeps
     *     reporting it while the keyguard shows, also after the user has authenticated.
     * @param profileLocked the notification's profile has its own challenge and is still locked
     */
    public static int exposure(boolean enabled, int tier, boolean assistant, boolean authenticated,
            boolean secret, boolean allowedOnLockScreen, boolean needsRedaction, boolean profileLocked) {
        if (!enabled) return HIDDEN;
        // Stock Android already shows and operates calls, alarms and recording over the lock screen.
        // Taku AI work is SystemUI's own text about the user's own request on this lock screen: no
        // notification content, so there is nothing to hide while locked.
        if (tier < IslandStore.TIER_ACTIVITY) return FULL;
        if (secret || !allowedOnLockScreen) return HIDDEN;
        if (assistant && !authenticated) return HIDDEN;
        // Authenticating reveals the content, except for a profile that is still locked.
        return needsRedaction && (!authenticated || profileLocked) ? GLYPH : FULL;
    }

    /**
     * Whether a tap may open the activity's screen while the phone is locked: calls and alarms,
     * whose screens show over the keyguard as in stock Android. Anything else needs the user first.
     */
    public static boolean openWhileLocked(int tier) {
        return tier <= IslandStore.TIER_ALARM;
    }

    /**
     * Whether an action button runs while the phone is locked: SystemUI's own controller actions
     * (stop recording, stop casting), call and alarm actions, and Now Playing transport controls.
     * Everything else, and opening the app, needs the user to authenticate first. Taku AI work has no
     * actions, so an Agent's `action` on it answers `action_unavailable`, not `locked`.
     */
    public static boolean actionWhileLocked(int tier, boolean nativeAction, String category) {
        return actionWhileLocked(tier, nativeAction, category, false);
    }

    /**
     * As above, for one button: an app button that asks for the user itself
     * ({@code Notification.Action#isAuthenticationRequired}) waits for authentication even on a
     * call, alarm or Now Playing card, as the stock shade's buttons do.
     */
    public static boolean actionWhileLocked(int tier, boolean nativeAction, String category, boolean authenticationRequired) {
        return actionWhileLocked(tier, nativeAction, category, authenticationRequired, false);
    }

    /**
     * As above, also permitting Taku Agent's trusted Live Talk End action ({@link #trustedLiveStopWhileLocked})
     * to stop Live Talk immediately while the keyguard is locked (matching voice stop while locked).
     * Every other custom action and every activity-launching or auth-required action still waits for
     * authentication.
     */
    public static boolean actionWhileLocked(int tier, boolean nativeAction, String category,
            boolean authenticationRequired, boolean trustedLiveStop) {
        if (authenticationRequired) return false;
        return nativeAction || tier < IslandStore.TIER_ACTIVITY || MEDIA.equals(category) || trustedLiveStop;
    }

    /**
     * Narrow contract for Taku Agent's Live Talk call controls while locked (Spec B 2.5):
     * Mic mute/unmute (`live_mute`) and Hangup (`live_stop`) act directly without unlocking,
     * while screen share and opening chat never bypass lock. All identity inputs come from
     * Android (`takuPublisher`, `notificationTag`, `activityIntent`), never from payload JSON.
     */
    public static boolean trustedLiveCallActionWhileLocked(boolean takuPublisher, String source,
            String notificationTag, String actionId, boolean activityIntent, boolean authenticationRequired) {
        boolean allowedAction = LIVE_STOP_ACTION.equals(actionId) || LIVE_MUTE_ACTION.equals(actionId);
        return takuPublisher
                && "custom".equals(source)
                && LIVE_TAG.equals(notificationTag)
                && allowedAction
                && !activityIntent
                && !authenticationRequired;
    }

    /** Backwards-compatible alias for tests targeting `live_stop` while locked. */
    public static boolean trustedLiveStopWhileLocked(boolean takuPublisher, String source,
            String notificationTag, String actionId, boolean activityIntent, boolean authenticationRequired) {
        return LIVE_STOP_ACTION.equals(actionId) && trustedLiveCallActionWhileLocked(
                takuPublisher, source, notificationTag, actionId, activityIntent, authenticationRequired);
    }

    /**
     * The key of the activity whose card the lock screen pins, or null.
     *
     * @param order the activities the lock screen may show, in island order
     * @param shown the one the lock screen shows (the island's selection)
     * @param capsuleOnly activities without a card (Taku AI work)
     * @param full activities the lock screen may show in full ({@link #FULL})
     * @return the shown activity when it has a card and may show in full. While the shown one has a
     *     capsule only, the first activity in order that has a card and may show in full: the card
     *     already pinned stays in the list while Taku works, instead of the column jumping.
     */
    public static String cardKey(List<String> order, String shown, Set<String> capsuleOnly, Set<String> full) {
        if (shown == null) return null;
        if (!capsuleOnly.contains(shown)) return full.contains(shown) ? shown : null;
        for (String key : order) {
            if (!capsuleOnly.contains(key) && full.contains(key)) return key;
        }
        return null;
    }
}
