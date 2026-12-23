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

/** Selects presentation only. Never grants enrollment, supplies a token or skips consent. */
public final class TakuFingerprintGate {
    private static final String WIZARD = "org.agentos.setupwizard";
    private static final ComponentName ENTRY = new ComponentName(
            WIZARD, WIZARD + ".SetupWizardActivity");
    private static final String EXTRA_UI = "com.android.settings.fingerprint.TAKU_SETUP_UI";

    // A process-local identity survives activity recreation and FLAG_ACTIVITY_FORWARD_RESULT.
    // An external boolean cannot opt in. Process death falls back to the stock Settings views.
    private static final Binder UI = new Binder();

    private TakuFingerprintGate() {}

    /** Only the exported biometric dispatcher can begin this chain, after choosing fingerprint. */
    public static void begin(BiometricEnrollActivity source, Intent intro, int userId) {
        if (source instanceof BiometricEnrollActivity.InternalActivity
                || !Settings.ACTION_BIOMETRIC_ENROLL.equals(source.getIntent().getAction())
                || !ENTRY.equals(source.getCallingActivity())
                || !WIZARD.equals(source.getLaunchedFromPackage())
                || userId != UserHandle.myUserId()
                || !initialSetup(source)
                || source.getIntent().getBooleanExtra(
                        BiometricEnrollActivity.EXTRA_REQUIRE_PARENTAL_CONSENT, false)) {
            return;
        }
        PackageManager pm = source.getPackageManager();
        try {
            int wizardUid = pm.getPackageUid(WIZARD, PackageManager.MATCH_SYSTEM_ONLY);
            if (wizardUid == source.getLaunchedFromUid()
                    && pm.checkSignatures("android", WIZARD) == PackageManager.SIGNATURE_MATCH) {
                mark(intro);
            }
        } catch (PackageManager.NameNotFoundException | SecurityException ignored) {
            // A missing or unverifiable caller keeps the platform UI.
        }
    }

    public static boolean enabled(Activity activity) {
        Bundle extras = activity.getIntent().getExtras();
        return extras != null && extras.getBinder(EXTRA_UI) == UI
                && activity.getLaunchedFromUid() == Process.myUid()
                && initialSetup(activity);
    }

    static void forward(Activity source, Intent destination) {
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
