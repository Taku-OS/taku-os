import com.android.systemui.taku.island.IslandLockScreenPolicy;
import com.android.systemui.taku.island.IslandStore;

public final class IslandLockScreenPolicyTest {
    private static int checks;

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
        checks++;
    }

    private static int exposure(boolean enabled, int tier, boolean assistant, boolean authenticated,
            boolean secret, boolean allowed, boolean redacted) {
        return exposure(enabled, tier, assistant, authenticated, secret, allowed, redacted, false);
    }

    private static int exposure(boolean enabled, int tier, boolean assistant, boolean authenticated,
            boolean secret, boolean allowed, boolean redacted, boolean profileLocked) {
        return IslandLockScreenPolicy.exposure(enabled, tier, assistant, authenticated, secret, allowed, redacted, profileLocked);
    }

    public static void main(String[] args) {
        int activity = IslandStore.TIER_ACTIVITY;
        int full = IslandLockScreenPolicy.FULL, glyph = IslandLockScreenPolicy.GLYPH, hidden = IslandLockScreenPolicy.HIDDEN;

        // An ordinary activity is shown in full, locked or not.
        check(exposure(true, activity, false, false, false, true, false) == full, "locked activity is full");
        check(exposure(true, activity, false, true, false, true, false) == full, "authenticated activity is full");

        // The setting removes every activity, system tier included.
        for (int tier : new int[] {IslandStore.TIER_CALL, IslandStore.TIER_ALARM, IslandStore.TIER_RECORDING, activity}) {
            check(exposure(false, tier, false, true, false, true, false) == hidden, "setting off hides tier " + tier);
        }

        // Calls, alarms, recording and casting ignore notification privacy: stock shows them too.
        for (int tier : new int[] {IslandStore.TIER_CALL, IslandStore.TIER_ALARM, IslandStore.TIER_RECORDING}) {
            check(exposure(true, tier, false, false, true, false, true) == full, "system tier " + tier + " is full");
        }

        // Android's own lock-screen privacy applies to everything else, in both states.
        for (boolean authenticated : new boolean[] {false, true}) {
            check(exposure(true, activity, false, authenticated, true, true, false) == hidden, "secret is hidden");
            check(exposure(true, activity, false, authenticated, false, false, false) == hidden, "user hides lock-screen notifications");
            check(exposure(true, activity, false, authenticated, true, true, true) == hidden, "secret wins over redacted");
        }

        // Hidden sensitive content: glyph only until the user authenticates, then full.
        check(exposure(true, activity, false, false, false, true, true) == glyph, "redacted is glyph only while locked");
        check(exposure(true, activity, false, true, false, true, true) == full, "authenticating reveals redacted content");
        check(exposure(true, activity, false, true, false, true, true, true) == glyph, "a locked profile stays glyph only");
        check(exposure(true, activity, false, true, false, true, false, true) == full, "a locked profile without redaction is full");

        // Taku's assistant needs authentication.
        check(exposure(true, activity, true, false, false, true, false) == hidden, "assistant hidden while locked");
        check(exposure(true, activity, true, true, false, true, false) == full, "assistant full once authenticated");
        check(exposure(true, activity, true, true, false, true, true, true) == glyph, "assistant in a locked profile is glyph only");

        // Opening a screen while locked: only calls and alarms.
        check(IslandLockScreenPolicy.openWhileLocked(IslandStore.TIER_CALL), "call screen opens while locked");
        check(IslandLockScreenPolicy.openWhileLocked(IslandStore.TIER_ALARM), "alarm screen opens while locked");
        check(!IslandLockScreenPolicy.openWhileLocked(IslandStore.TIER_RECORDING), "recording does not open while locked");
        check(!IslandLockScreenPolicy.openWhileLocked(activity), "an activity does not open while locked");

        // Actions while locked.
        check(IslandLockScreenPolicy.actionWhileLocked(activity, true, null), "controller action runs");
        check(IslandLockScreenPolicy.actionWhileLocked(IslandStore.TIER_CALL, false, null), "call action runs");
        check(IslandLockScreenPolicy.actionWhileLocked(IslandStore.TIER_ALARM, false, null), "alarm action runs");
        check(IslandLockScreenPolicy.actionWhileLocked(IslandStore.TIER_RECORDING, false, null), "recording action runs");
        check(IslandLockScreenPolicy.actionWhileLocked(activity, false, IslandLockScreenPolicy.MEDIA), "media control runs");
        check(!IslandLockScreenPolicy.actionWhileLocked(activity, false, null), "publisher action needs authentication");
        check(!IslandLockScreenPolicy.actionWhileLocked(activity, false, "delivery"), "unknown category needs authentication");
        // A button that asks for authentication itself waits for it on every card.
        check(!IslandLockScreenPolicy.actionWhileLocked(activity, false, IslandLockScreenPolicy.MEDIA, true), "media button requiring authentication waits");
        check(!IslandLockScreenPolicy.actionWhileLocked(IslandStore.TIER_CALL, false, null, true), "call button requiring authentication waits");
        check(!IslandLockScreenPolicy.actionWhileLocked(IslandStore.TIER_ALARM, false, null, true), "alarm button requiring authentication waits");
        check(IslandLockScreenPolicy.actionWhileLocked(IslandStore.TIER_CALL, false, null, false), "an ordinary call button still runs");

        // Spec B 2.5: platform-signed Taku Agent Live Talk Mic & Hangup run while locked without unlocking;
        // screen share, open chat, untrusted packages, activity intents, and auth-required intents still wait.
        for (String callAction : new String[] {IslandLockScreenPolicy.LIVE_STOP_ACTION, IslandLockScreenPolicy.LIVE_MUTE_ACTION}) {
            check(IslandLockScreenPolicy.trustedLiveCallActionWhileLocked(true, "custom", IslandLockScreenPolicy.LIVE_TAG,
                    callAction, false, false), "trusted Live " + callAction + " qualifies");
            check(!IslandLockScreenPolicy.trustedLiveCallActionWhileLocked(false, "custom", IslandLockScreenPolicy.LIVE_TAG,
                    callAction, false, false), "untrusted package cannot bypass lock for " + callAction);
            check(!IslandLockScreenPolicy.trustedLiveCallActionWhileLocked(true, "custom", IslandLockScreenPolicy.LIVE_TAG,
                    callAction, true, false), "activity intent cannot bypass lock for " + callAction);
            check(!IslandLockScreenPolicy.trustedLiveCallActionWhileLocked(true, "custom", IslandLockScreenPolicy.LIVE_TAG,
                    callAction, false, true), "auth-required cannot bypass lock for " + callAction);
        }
        for (String blocked : new String[] {"live_open", "live_share", "open", "confirm", "stop", ""}) {
            check(!IslandLockScreenPolicy.trustedLiveCallActionWhileLocked(true, "custom", IslandLockScreenPolicy.LIVE_TAG,
                    blocked, false, false), "non-call action " + blocked + " still requires authentication");
        }
        check(IslandLockScreenPolicy.trustedLiveStopWhileLocked(true, "custom", IslandLockScreenPolicy.LIVE_TAG,
                IslandLockScreenPolicy.LIVE_STOP_ACTION, false, false), "trusted Live End qualifies");
        check(IslandLockScreenPolicy.actionWhileLocked(activity, false, null, false, true),
                "trusted Live call action runs while locked without bouncer");
        check(!IslandLockScreenPolicy.actionWhileLocked(activity, false, null, true, true),
                "auth-required button still waits even if trustedLiveCall passed");
        check(!IslandLockScreenPolicy.trustedLiveStopWhileLocked(false, "custom", IslandLockScreenPolicy.LIVE_TAG,
                IslandLockScreenPolicy.LIVE_STOP_ACTION, false, false), "untrusted package cannot bypass lock with live tag");
        check(!IslandLockScreenPolicy.trustedLiveStopWhileLocked(true, "live-update", IslandLockScreenPolicy.LIVE_TAG,
                IslandLockScreenPolicy.LIVE_STOP_ACTION, false, false), "non-custom source cannot bypass lock");
        check(!IslandLockScreenPolicy.trustedLiveStopWhileLocked(true, "custom", "taku-island:thread-1",
                IslandLockScreenPolicy.LIVE_STOP_ACTION, false, false), "other Taku card tag cannot bypass lock");
        check(!IslandLockScreenPolicy.trustedLiveStopWhileLocked(true, "custom", "",
                IslandLockScreenPolicy.LIVE_STOP_ACTION, false, false), "untagged Taku notification cannot bypass lock");
        check(!IslandLockScreenPolicy.trustedLiveStopWhileLocked(true, "custom", null,
                IslandLockScreenPolicy.LIVE_STOP_ACTION, false, false), "null tag cannot bypass lock");
        for (String otherAction : new String[] {"live_open", "live_mute", "open", "confirm", "stop", ""}) {
            check(!IslandLockScreenPolicy.trustedLiveStopWhileLocked(true, "custom", IslandLockScreenPolicy.LIVE_TAG,
                    otherAction, false, false), "non-stop action " + otherAction + " still requires authentication");
        }
        check(!IslandLockScreenPolicy.trustedLiveStopWhileLocked(true, "custom", IslandLockScreenPolicy.LIVE_TAG,
                IslandLockScreenPolicy.LIVE_STOP_ACTION, true, false), "activity-launching intent never bypasses lock");
        check(!IslandLockScreenPolicy.trustedLiveStopWhileLocked(true, "custom", IslandLockScreenPolicy.LIVE_TAG,
                IslandLockScreenPolicy.LIVE_STOP_ACTION, false, true), "auth-required live_stop still waits");

        // Taku AI work carries no notification content: full while locked, whatever the privacy inputs.
        int ai = IslandStore.TIER_TAKU_AI;
        for (boolean authenticated : new boolean[] {false, true}) {
            check(exposure(true, ai, false, authenticated, false, true, false) == full, "Taku AI work is full");
            check(exposure(true, ai, false, authenticated, true, false, true, true) == full,
                    "Taku AI work ignores notification privacy");
        }
        check(exposure(false, ai, false, false, false, true, false) == hidden, "setting off hides Taku AI work");
        check(!IslandLockScreenPolicy.openWhileLocked(ai), "Taku AI work opens nothing while locked");
        // It has no actions: the lock gate lets the request through to `action_unavailable`.
        check(IslandLockScreenPolicy.actionWhileLocked(ai, false, null), "Taku AI work is not refused as locked");

        // The pinned card: the shown activity's own; while Taku AI work is shown, the first other card.
        java.util.List<String> order = java.util.List.of("ai", "music", "delivery");
        java.util.Set<String> capsuleOnly = java.util.Set.of("ai");
        java.util.Set<String> allFull = java.util.Set.of("ai", "music", "delivery");
        check("music".equals(IslandLockScreenPolicy.cardKey(order, "music", capsuleOnly, allFull)), "shown activity's card");
        check("delivery".equals(IslandLockScreenPolicy.cardKey(order, "delivery", capsuleOnly, allFull)), "selected activity's card");
        check(IslandLockScreenPolicy.cardKey(order, "music", capsuleOnly, java.util.Set.of("ai")) == null,
                "glyph-only activity has no card");
        check("music".equals(IslandLockScreenPolicy.cardKey(order, "ai", capsuleOnly, allFull)),
                "Taku AI work keeps the first card pinned");
        check("delivery".equals(IslandLockScreenPolicy.cardKey(order, "ai", capsuleOnly, java.util.Set.of("ai", "delivery"))),
                "Taku AI work skips activities that may not show a card");
        check(IslandLockScreenPolicy.cardKey(java.util.List.of("ai"), "ai", capsuleOnly, allFull) == null,
                "Taku AI work alone pins no card");
        check(IslandLockScreenPolicy.cardKey(order, null, capsuleOnly, allFull) == null, "nothing shown, no card");

        System.out.println("PASS: " + checks + " island lock screen policy checks");
    }
}
