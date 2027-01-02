// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;

/** Host contract test for DevKit/BYOK routing rules and Vidu/Taku error messages. */
public final class TryOnDevkitConfigTest {
    private static void check(boolean ok, String msg) { if (!ok) throw new AssertionError(msg); }

    public static void main(String[] args) {
        // 1. All 3 modes default to XMax + Global + TAKU when storage is empty/invalid.
        RealtimeCallConfiguration def = RealtimeCallConfiguration.fromStored(null, null, null);
        check(def.provider == RealtimeCallConfiguration.Provider.XMAX, "default provider must be XMAX");
        check(RealtimeCallConfiguration.GLOBAL.equals(def.environment), "default region must be global");
        check(def.source == RealtimeCallConfiguration.Source.TAKU, "default source must be TAKU");

        // 2. Vidu always forces BYOK.
        RealtimeCallConfiguration vidu = new RealtimeCallConfiguration(
                RealtimeCallConfiguration.Provider.VIDU, RealtimeCallConfiguration.GLOBAL,
                RealtimeCallConfiguration.Source.TAKU);
        check(!vidu.supportsTakuAccount(), "Vidu must not claim Taku DevKit support");
        check(vidu.source == RealtimeCallConfiguration.Source.BYOK, "Vidu source must normalize to BYOK");

        // 3. Source resolution matrix (no silent cross-billing).
        check(RealtimeCallConfiguration.resolveEffectiveSource(true, RealtimeCallConfiguration.Source.TAKU, true, false)
                == RealtimeCallConfiguration.Source.TAKU, "signed-in TAKU uses TAKU");
        check(RealtimeCallConfiguration.resolveEffectiveSource(true, RealtimeCallConfiguration.Source.TAKU, true, true)
                == RealtimeCallConfiguration.Source.TAKU, "signed-in TAKU stays TAKU even with own key");
        check(RealtimeCallConfiguration.resolveEffectiveSource(true, RealtimeCallConfiguration.Source.TAKU, false, true)
                == RealtimeCallConfiguration.Source.BYOK, "signed-out user with own key seamlessly uses BYOK");
        check(RealtimeCallConfiguration.resolveEffectiveSource(true, RealtimeCallConfiguration.Source.TAKU, false, false)
                == RealtimeCallConfiguration.Source.TAKU, "signed-out user without own key prompts Taku or key");
        check(RealtimeCallConfiguration.resolveEffectiveSource(true, RealtimeCallConfiguration.Source.BYOK, true, false)
                == RealtimeCallConfiguration.Source.BYOK, "explicit BYOK never bills Taku account");
        check(RealtimeCallConfiguration.resolveEffectiveSource(false, RealtimeCallConfiguration.Source.TAKU, true, true)
                == RealtimeCallConfiguration.Source.BYOK, "unsupported provider (Vidu) always uses BYOK");

        TryOnDevkitClient.status = true;
        RealtimeCallConfiguration own = new RealtimeCallConfiguration(RealtimeCallConfiguration.Provider.XMAX,
                RealtimeCallConfiguration.GLOBAL, RealtimeCallConfiguration.Source.BYOK);
        check(def.canPrepareReference(null, false) && def.canPrepareReference(null, true), "signed-in Taku reference");
        for (RealtimeCallConfiguration byok : new RealtimeCallConfiguration[]{own, vidu}) {
            check(!byok.canPrepareReference(null, false), "signed-in BYOK generation needs own fal key");
            check(!byok.canPrepareReference(null, true), "signed-in BYOK matting needs own matting key");
        }
        org.taku.tryon.data.FalKeyStore.key = true;
        check(own.canPrepareReference(null, false) && !own.canPrepareReference(null, true), "separate generation key");
        org.taku.tryon.data.FalKeyStore.matte = true;
        check(vidu.canPrepareReference(null, true), "BYOK matting key");
        TryOnDevkitClient.status = null;
        check(!def.canPrepareReference(null, false), "unavailable status must not silently bill fal");
        check(RealtimeCallConfiguration.resolveEffectiveSource(true, RealtimeCallConfiguration.Source.TAKU, null, true)
                == RealtimeCallConfiguration.Source.TAKU, "status failure is not a sign-out");

        // 3b. Effective region pins Taku-account XMax to Global even if leftover BYOK China preference was stored.
        RealtimeCallConfiguration xmaxChinaTaku = new RealtimeCallConfiguration(
                RealtimeCallConfiguration.Provider.XMAX, RealtimeCallConfiguration.CHINA,
                RealtimeCallConfiguration.Source.TAKU);
        check(RealtimeCallConfiguration.GLOBAL.equals(xmaxChinaTaku.effectiveEnvironment(RealtimeCallConfiguration.Source.TAKU)),
                "Taku-account XMax must pin effective region to global");
        check(RealtimeCallConfiguration.CHINA.equals(xmaxChinaTaku.effectiveEnvironment(RealtimeCallConfiguration.Source.BYOK)),
                "BYOK XMax must keep selected china region");
        RealtimeCallConfiguration viduChina = new RealtimeCallConfiguration(
                RealtimeCallConfiguration.Provider.VIDU, RealtimeCallConfiguration.CHINA,
                RealtimeCallConfiguration.Source.BYOK);
        check(RealtimeCallConfiguration.CHINA.equals(viduChina.effectiveEnvironment(RealtimeCallConfiguration.Source.BYOK)),
                "Vidu must keep selected china region");

        // 4. Vidu & DevKit error codes are preserved in safeCode() and produce dedicated messages.
        String generic = CallTryOnFailures.cloud("unknown_failure");
        String[] codes = {
            "vidu_credits_insufficient", "vidu_session_busy", "vidu_agora_unavailable", "vidu_render_timeout",
            "taku_not_signed_in", "taku_insufficient_credits", "taku_daily_cap_exceeded",
            "taku_session_busy", "taku_service_unavailable"
        };
        for (String code : codes) {
            check(code.equals(CallTryOnFailures.safeCode(code)), "safeCode dropped " + code);
            String msg = CallTryOnFailures.cloud(code);
            check(!generic.equals(msg) && !msg.contains(code), "missing dedicated message for " + code);
        }

        System.out.println("TryOnDevkitConfigTest: XMax defaults, BYOK fallback, and error codes passed");
    }
}
