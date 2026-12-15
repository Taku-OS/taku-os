// SPDX-License-Identifier: Apache-2.0
package org.agentos.shopping;

import org.taku.tryon.contract.LiveTryOnContract;

public final class AdmissionPolicyTest {
    private static int assertions;
    private static final String TOKEN = "A".repeat(43), REQUEST = "10ac9921-21fa-4c94-9cab-84863e282a24";
    private static final LivePage ROOM = LivePage.of("com.zhiliaoapp.musically", 7, "Presenter A", "Top");
    private static final String SIGNER = "sha256-of-installed-target";
    private static void check(boolean value, String message) { assertions++; if (!value) throw new AssertionError(message); }
    private static AdmissionPolicy.Entry entry(String token, long now) {
        return new AdmissionPolicy.Entry(token, REQUEST, "immutable-reference", ROOM.packageName(), ROOM.windowId(),
            ROOM.hostKey(), 10422, SIGNER, "upper_body", "Substitute the current top with a blue top.",
            now, now + LiveTryOnContract.ADMISSION_TTL_MS);
    }
    public static void main(String[] args) throws Exception {
        AdmissionPolicy policy = new AdmissionPolicy(); policy.issue(entry(TOKEN, 1000), 1000);
        check(policy.redeem(TOKEN, REQUEST, 2000, SIGNER, ROOM, 1100) == null, "shell cannot redeem native-only handoff");
        check(policy.redeem(TOKEN, REQUEST, 10422, "replacement-signer", ROOM, 1100) == null, "a replacement target signer cannot redeem");
        check(policy.redeem(TOKEN, "another-request", 10422, SIGNER, ROOM, 1100) == null, "request binding is mandatory");
        check(policy.redeem("guess", REQUEST, 10422, SIGNER, ROOM, 1100) == null, "invalid token format fails closed");
        var result = policy.redeem(TOKEN, REQUEST, 10422, SIGNER, ROOM, 999 + LiveTryOnContract.ADMISSION_TTL_MS);
        check(result != null && result.sourceWindow() == 7 && result.roomKey().equals(ROOM.hostKey())
            && result.reference().equals("immutable-reference") && result.expiresAt() == 1000 + LiveTryOnContract.ADMISSION_TTL_MS, "one successful redeem retains exact immutable bindings and original deadline");
        check(policy.redeem(TOKEN, REQUEST, 10422, SIGNER, ROOM, 999 + LiveTryOnContract.ADMISSION_TTL_MS) == null, "successful redeem consumes once");
        policy.issue(entry(TOKEN, 40000), 40000);
        check(policy.redeem(TOKEN, REQUEST, 10422, SIGNER, ROOM, 40000 + LiveTryOnContract.ADMISSION_TTL_MS) == null, "exact TTL boundary expires");
        check(policy.redeem(TOKEN, REQUEST, 10422, SIGNER, ROOM, 41000) == null, "expired ticket never revives on clock rollback");
        policy.issue(entry(TOKEN, 80000), 80000); policy.discard(TOKEN);
        check(policy.redeem(TOKEN, REQUEST, 10422, SIGNER, ROOM, 80100) == null, "failed native launch revokes admission");
        policy.issue(entry(TOKEN, 90000), 90000);
        boolean[] winners = new boolean[2];
        Thread a = new Thread(() -> winners[0] = policy.redeem(TOKEN, REQUEST, 10422, SIGNER, ROOM, 90100) != null);
        Thread b = new Thread(() -> winners[1] = policy.redeem(TOKEN, REQUEST, 10422, SIGNER, ROOM, 90100) != null);
        a.start(); b.start(); a.join(); b.join();
        check(winners[0] != winners[1], "concurrent native redeems have exactly one winner");
        for (int i = 0; i < 5; i++) policy.issue(entry(String.valueOf((char)('A'+i)).repeat(43), 100000), 100000);
        check(policy.redeem(TOKEN, REQUEST, 10422, SIGNER, ROOM, 100100) == null, "admission cache is bounded");
        policy.clear(); check(policy.redeem("E".repeat(43), REQUEST, 10422, SIGNER, ROOM, 100100) == null, "clear revokes all remaining admissions");
        LivePage[] replaced = {null, LivePage.of(ROOM.packageName(), 7, "Presenter B", "Top"),
            LivePage.of(ROOM.packageName(), 8, ROOM.hostName(), "Top"),
            LivePage.of("com.ss.android.ugc.trill", 7, ROOM.hostName(), "Top")};
        for (LivePage current : replaced) {
            policy.issue(entry(TOKEN, 101000), 101000);
            check(policy.redeem(TOKEN, REQUEST, 10422, SIGNER, current, 101100) == null,
                "unverified, changed room, window, or package cannot redeem");
            check(policy.redeem(TOKEN, REQUEST, 10422, SIGNER, ROOM, 101200) == null,
                "a valid caller's stale admission cannot revive on return");
        }
        System.out.println(assertions + " immutable admission assertions passed");
    }
}
