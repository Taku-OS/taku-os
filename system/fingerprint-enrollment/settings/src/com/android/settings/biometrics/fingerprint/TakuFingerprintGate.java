// SPDX-License-Identifier: Apache-2.0
package com.android.settings.biometrics.fingerprint;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.Bundle;
import android.os.Process;
import android.os.UserHandle;
import android.provider.Settings;

import com.android.settings.biometrics.BiometricEnrollActivity;

import com.google.android.setupcompat.util.WizardManagerHelper;

/**
 * Selects presentation only. Never grants enrollment or supplies a token. The verified setup
 * wizard may report that it already showed the Taku consent screen for one modality; only then
 * can that modality's introduction defer to it, and only with the native credential handle.
 */
public final class TakuFingerprintGate {
    private static final String WIZARD = "org.agentos.setupwizard";
    private static final ComponentName ENTRY = new ComponentName(
            WIZARD, WIZARD + ".SetupWizardActivity");
    private static final String EXTRA_UI = "com.android.settings.fingerprint.TAKU_SETUP_UI";
    private static final String EXTRA_CONSENT = "com.android.settings.fingerprint.TAKU_SETUP_CONSENT";
    // Requests from the wizard. They are ignored unless the caller checks below pass.
    static final String WIZARD_FINGERPRINT_CONSENT = WIZARD + ".extra.FINGERPRINT_CONSENT";
    static final String WIZARD_FACE_CONSENT = WIZARD + ".extra.FACE_CONSENT";

    // A process-local identity survives activity recreation and FLAG_ACTIVITY_FORWARD_RESULT.
    // An external boolean cannot opt in. Process death falls back to the stock Settings views.
    private static final Binder UI = new Binder();
    private static final Binder FINGERPRINT_CONSENT = new Binder();
    private static final Binder FACE_CONSENT = new Binder();

    private TakuFingerprintGate() {}

    /** Only the exported biometric dispatcher can begin this chain, after choosing fingerprint. */
    public static void begin(BiometricEnrollActivity source, Intent intro, int userId) {
        begin(source, intro, userId, false);
    }

    /** The same verified start for the face introduction of the same dispatcher. */
    public static void begin(BiometricEnrollActivity source, Intent intro, int userId, boolean face) {
        if (!verified(source, userId)) return;
        mark(intro);
        if (source.getIntent().getBooleanExtra(
                face ? WIZARD_FACE_CONSENT : WIZARD_FINGERPRINT_CONSENT, false)) {
            Bundle consent = new Bundle();
            consent.putBinder(EXTRA_CONSENT, face ? FACE_CONSENT : FINGERPRINT_CONSENT);
            intro.putExtras(consent);
        }
    }

    /**
     * Whether a confirm-lock request comes from this verified setup flow: the exported dispatcher
     * started by the wizard, or a screen that carries the marker. Presentation only.
     */
    public static boolean setupCaller(Activity source) {
        if (enabled(source)) return true;
        return source instanceof BiometricEnrollActivity
                && verified((BiometricEnrollActivity) source, UserHandle.myUserId());
    }

    private static boolean verified(BiometricEnrollActivity source, int userId) {
        if (source instanceof BiometricEnrollActivity.InternalActivity
                || !Settings.ACTION_BIOMETRIC_ENROLL.equals(source.getIntent().getAction())
                || !ENTRY.equals(source.getCallingActivity())
                || !WIZARD.equals(source.getLaunchedFromPackage())
                || userId != UserHandle.myUserId()
                || !initialSetup(source)
                || source.getIntent().getBooleanExtra(
                        BiometricEnrollActivity.EXTRA_REQUIRE_PARENTAL_CONSENT, false)) {
            return false;
        }
        PackageManager pm = source.getPackageManager();
        try {
            return pm.getPackageUid(WIZARD, PackageManager.MATCH_SYSTEM_ONLY)
                    == source.getLaunchedFromUid()
                    && pm.checkSignatures("android", WIZARD) == PackageManager.SIGNATURE_MATCH;
        } catch (PackageManager.NameNotFoundException | SecurityException ignored) {
            // A missing or unverifiable caller keeps the platform UI.
            return false;
        }
    }

    public static boolean enabled(Activity activity) {
        Bundle extras = activity.getIntent().getExtras();
        return extras != null && extras.getBinder(EXTRA_UI) == UI
                && activity.getLaunchedFromUid() == Process.myUid()
                && initialSetup(activity);
    }

    /**
     * The wizard displayed this modality's Taku consent screen and the user agreed. Only the
     * introduction reads this. It is never forwarded and conveys no enrollment authority.
     */
    public static boolean consented(Activity activity, boolean face) {
        Bundle extras = activity.getIntent().getExtras();
        return enabled(activity) && extras.getBinder(EXTRA_CONSENT)
                == (face ? FACE_CONSENT : FINGERPRINT_CONSENT);
    }

    public static void forward(Activity source, Intent destination) {
        if (enabled(source)) {
            mark(destination);
        }
    }

    private static boolean initialSetup(Activity activity) {
        Intent intent = activity.getIntent();
        int userId = UserHandle.myUserId();
        return userId == UserHandle.USER_SYSTEM
                && intent.getIntExtra(Intent.EXTRA_USER_ID, userId) == userId
                && WizardManagerHelper.isInitialSetupWizard(intent)
                && WizardManagerHelper.isAnySetupWizard(intent)
                && !WizardManagerHelper.isUserSetupComplete(activity);
    }

    private static void mark(Intent intent) {
        Bundle marker = new Bundle();
        marker.putBinder(EXTRA_UI, UI);
        intent.putExtras(marker);
    }
}
