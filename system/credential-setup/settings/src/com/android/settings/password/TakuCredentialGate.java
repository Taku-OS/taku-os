// SPDX-License-Identifier: Apache-2.0
package com.android.settings.password;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.Bundle;
import android.os.Process;
import android.os.UserHandle;
import android.os.UserManager;
import android.os.storage.StorageManager;
import android.provider.Settings;

import com.android.settings.biometrics.fingerprint.TakuFingerprintGate;

import java.util.Set;

/** Selects the initial-setup presentation only. No credential or authorization crosses this gate. */
final class TakuCredentialGate {
    private static final String WIZARD = "org.agentos.setupwizard";
    private static final ComponentName ENTRY = new ComponentName(
            WIZARD, WIZARD + ".SetupWizardActivity");
    private static final String KEY = "com.android.settings.password.TAKU_SETUP_UI";
    private static final Binder PRESENTATION = new Binder();
    private static final Binder SECONDARY_PASSWORD = new Binder();
    private static final Binder SECONDARY_PATTERN = new Binder();
    private static final String CONFIRM_KEY = "com.android.settings.password.TAKU_SETUP_CONFIRM";
    private static final Binder CONFIRM = new Binder();
    private static final String PASSWORD_TYPE_KEY = "lockscreen.password_type";
    // Never the exported ConfirmLock* activities, which other apps can start.
    private static final Set<String> CONFIRM_TARGETS = Set.of(
            ConfirmLockPassword.InternalActivity.class.getName(),
            ConfirmLockPattern.InternalActivity.class.getName());

    private TakuCredentialGate() {}

    private static boolean firstRun(Activity host) {
        int user = UserHandle.myUserId();
        Intent launch = host.getIntent();
        if (!launch.getBooleanExtra("firstRun", false)
                || !launch.getBooleanExtra("isSetupFlow", false)
                || launch.getIntExtra(Intent.EXTRA_USER_ID, user) != user) return false;
        if (user == UserHandle.USER_SYSTEM) {
            return Settings.Secure.getInt(host.getContentResolver(),
                    Settings.Secure.USER_SETUP_COMPLETE, 1) == 0;
        }
        // A new secondary user can have no setup-complete row yet. Require the live
        // wizard's persisted lock step as well as the trusted caller and same-user target.
        String complete = Settings.Secure.getString(host.getContentResolver(),
                Settings.Secure.USER_SETUP_COMPLETE);
        return (complete == null || "0".equals(complete))
                && "09".equals(Settings.Secure.getString(host.getContentResolver(), "taku_setup_step"));
    }

    private static boolean secondaryTarget(Activity host, Intent intent) {
        UserManager users = host.getSystemService(UserManager.class);
        return intent.getIntExtra(Intent.EXTRA_USER_ID, UserHandle.USER_NULL) == UserHandle.myUserId()
                && users != null && users.isUserOfType(UserManager.USER_TYPE_FULL_SECONDARY);
    }

    // PIN and password share one native Activity. A pattern must start at the size picker.
    private static Binder secondaryMarker(Activity host, Intent destination) {
        if (!secondaryTarget(host, destination)) return null;
        ComponentName target = destination.getComponent();
        if (new ComponentName(host, SetupChooseLockPassword.class).equals(target)) {
            return SECONDARY_PASSWORD;
        }
        if (new ComponentName(host, ChooseLockPatternSize.class).equals(target)
                && SetupChooseLockPattern.class.getName().equals(
                        destination.getStringExtra("className"))) {
            return SECONDARY_PATTERN;
        }
        return null;
    }

    // The external setup picker, started for result by the verified platform-signed wizard
    // during first run, before any secure lock exists.
    private static boolean trustedPicker(Activity host) {
        if (host == null || host.getClass() != SetupChooseLockGeneric.class
                || !"com.android.settings.SETUP_LOCK_SCREEN".equals(host.getIntent().getAction())
                || !ENTRY.equals(host.getCallingActivity())
                || !WIZARD.equals(host.getLaunchedFromPackage())) return false;
        PackageManager pm = host.getPackageManager();
        try {
            return pm.getPackageUid(WIZARD, PackageManager.MATCH_SYSTEM_ONLY) == host.getLaunchedFromUid()
                    && pm.checkSignatures("android", WIZARD) == PackageManager.SIGNATURE_MATCH
                    && firstRun(host)
                    && !host.getSystemService(KeyguardManager.class).isDeviceSecure();
        } catch (PackageManager.NameNotFoundException | SecurityException unavailable) {
            // Stay on the standard picker if the caller cannot be verified.
            return false;
        }
    }

    // Called only by the external setup picker. Untrusted extras cannot opt into this layout.
    static void mark(Activity host, Intent destination) {
        try {
            if (!trustedPicker(host)) return;
            Binder marker = UserHandle.myUserId() == UserHandle.USER_SYSTEM
                    ? PRESENTATION : secondaryMarker(host, destination);
            if (marker == null) return;
            Bundle state = new Bundle();
            state.putBinder(KEY, marker);
            destination.putExtras(state);
        } catch (SecurityException unavailable) {
            // Stay on the standard picker if the caller cannot be verified.
        }
    }

    /**
     * The picker only forwards to the PIN, password or pattern screen it was asked for. Cover it
     * with the setup background instead of the stock frame, but only when Settings will forward:
     * a requested type on a file-encrypted device. Anything else keeps the visible picker.
     */
    static boolean trampoline(Activity host) {
        try {
            if (!trustedPicker(host)
                    || host.getIntent().getIntExtra(PASSWORD_TYPE_KEY, -1) == -1
                    || !StorageManager.isFileEncrypted()) return false;
            return UserHandle.myUserId() == UserHandle.USER_SYSTEM
                    || secondaryTarget(host, host.getIntent());
        } catch (SecurityException unavailable) {
            return false;
        }
    }

    /**
     * ChooseLockSettingsHelper: an internal confirm-lock request of the verified setup biometric
     * flow (BiometricEnrollActivity started by the wizard, or a screen carrying its marker).
     * Only the presentation follows; validation, throttling and the result stay native.
     */
    static void markConfirm(Activity source, Intent confirm, boolean external) {
        if (source == null || external || UserHandle.myUserId() != UserHandle.USER_SYSTEM
                || confirm.getIntExtra(Intent.EXTRA_USER_ID, UserHandle.USER_NULL)
                        != UserHandle.myUserId()
                || confirm.getComponent() == null
                || !CONFIRM_TARGETS.contains(confirm.getComponent().getClassName())) return;
        try {
            if (!TakuFingerprintGate.setupCaller(source)) return;
        } catch (SecurityException unavailable) {
            return;
        }
        Bundle state = new Bundle();
        state.putBinder(CONFIRM_KEY, CONFIRM);
        confirm.putExtras(state);
    }

    static boolean confirming(Activity host) {
        if (host == null || host.getLaunchedFromUid() != Process.myUid()
                || !CONFIRM_TARGETS.contains(host.getClass().getName())
                || UserHandle.myUserId() != UserHandle.USER_SYSTEM) return false;
        Intent intent = host.getIntent();
        Bundle state = intent.getExtras();
        try {
            return state != null && state.getBinder(CONFIRM_KEY) == CONFIRM
                    && intent.getIntExtra(Intent.EXTRA_USER_ID, UserHandle.USER_NULL)
                            == UserHandle.myUserId()
                    && firstRun(host)
                    && host.getSystemService(KeyguardManager.class).isDeviceSecure();
        } catch (SecurityException unavailable) {
            return false;
        }
    }

    static boolean enabled(Activity host) {
        // The Lineage size chooser copies the original extras into the pattern intent.
        if (host == null || host.getLaunchedFromUid() != Process.myUid()
                || !(host.getClass() == SetupChooseLockPassword.class
                || host.getClass() == SetupChooseLockPattern.class
                || host.getClass() == ChooseLockPatternSize.class)) return false;
        Bundle state = host.getIntent().getExtras();
        if (state == null) return false;
        try {
            if (UserHandle.myUserId() == UserHandle.USER_SYSTEM) {
                return state.getBinder(KEY) == PRESENTATION && firstRun(host);
            }
            Intent intent = host.getIntent();
            if (!firstRun(host) || !secondaryTarget(host, intent)
                    || !new ComponentName(host, host.getClass()).equals(intent.getComponent())
                    || host.getSystemService(KeyguardManager.class).isDeviceSecure()) return false;
            if (host.getClass() == SetupChooseLockPassword.class) {
                return state.getBinder(KEY) == SECONDARY_PASSWORD;
            }
            if (state.getBinder(KEY) != SECONDARY_PATTERN
                    || !SetupChooseLockPattern.class.getName().equals(
                            intent.getStringExtra("className"))) return false;
            if (host.getClass() == ChooseLockPatternSize.class) return true;
            // Lineage forwards the picker extras and adds the selected grid size as a byte.
            byte size = intent.getByteExtra("pattern_size", (byte) 0);
            return size >= 3 && size <= 6;
        } catch (SecurityException unavailable) {
            return false;
        }
    }
}
