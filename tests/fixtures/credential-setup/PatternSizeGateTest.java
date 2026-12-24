// SPDX-License-Identifier: Apache-2.0
package com.android.settings.password;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;

/** Exercises native setup password/PIN and size -> forwarded pattern routes on the host. */
public class PatternSizeGateTest {
    final SetupChooseLockGeneric picker = new SetupChooseLockGeneric();
    final ChooseLockPatternSize sizes = new ChooseLockPatternSize();

    PatternSizeGateTest() {
        picker.uid = picker.pm.wizardUid;
        sizes.intent.component = new ComponentName(picker, ChooseLockPatternSize.class);
        sizes.intent.extras.put("className", SetupChooseLockPattern.class.getName());
        sizes.intent.extras.put(Intent.EXTRA_USER_ID, UserHandle.myUserId());
        sizes.secure = picker.secure;
    }

    boolean open() {
        TakuCredentialGate.mark(picker, sizes.intent);
        return TakuCredentialGate.enabled(sizes);
    }

    boolean forward(Activity next) {
        next.intent.component = new ComponentName(sizes, next.getClass());
        next.intent.putExtras(sizes.intent.getExtras());
        next.secure = sizes.secure;
        return TakuCredentialGate.enabled(next);
    }

    SetupChooseLockPassword password() {
        SetupChooseLockPassword password = new SetupChooseLockPassword();
        password.intent.component = new ComponentName(picker, SetupChooseLockPassword.class);
        password.intent.extras.put(Intent.EXTRA_USER_ID, UserHandle.myUserId());
        password.secure = picker.secure;
        return password;
    }

    static void checkPassword() {
        PatternSizeGateTest setup = new PatternSizeGateTest();
        SetupChooseLockPassword password = setup.password();
        assert !TakuCredentialGate.enabled(password);
        setup.picker.users.secondary = false;
        TakuCredentialGate.mark(setup.picker, password.intent);
        assert !TakuCredentialGate.enabled(password);
        setup.picker.users.secondary = true;
        password.intent.extras.put(Intent.EXTRA_USER_ID, 0);
        TakuCredentialGate.mark(setup.picker, password.intent);
        password.intent.extras.put(Intent.EXTRA_USER_ID, UserHandle.myUserId());
        assert !TakuCredentialGate.enabled(password);
        TakuCredentialGate.mark(setup.picker, password.intent);
        assert TakuCredentialGate.enabled(password);
        setup.sizes.intent.putExtras(password.intent.getExtras());
        assert !TakuCredentialGate.enabled(setup.sizes);
        password.users.secondary = false;
        assert !TakuCredentialGate.enabled(password);
        password.users.secondary = true;
        password.keyguard.secure = true;
        assert !TakuCredentialGate.enabled(password);
        password.keyguard.secure = false;
        password.secure.put("taku_setup_step", "11");
        assert !TakuCredentialGate.enabled(password);
        password.secure.put("taku_setup_step", "09");
        password.secure.put("user_setup_complete", "1");
        assert !TakuCredentialGate.enabled(password);
        password.secure.remove("user_setup_complete");
        assert TakuCredentialGate.enabled(password);
        password.intent.extras.remove(Intent.EXTRA_USER_ID);
        assert !TakuCredentialGate.enabled(password);
    }

    static void rejected(Consumer<PatternSizeGateTest> change) {
        PatternSizeGateTest test = new PatternSizeGateTest();
        change.accept(test);
        assert !test.open();
    }

    /** SetupChooseLockGeneric hides its stock frame only for the verified forwarding request. */
    static void checkTrampoline() {
        UserHandle.user = UserHandle.USER_SYSTEM;
        SetupChooseLockGeneric picker = new SetupChooseLockGeneric();
        picker.uid = picker.pm.wizardUid;
        picker.secure.remove("taku_setup_step");
        assert !TakuCredentialGate.trampoline(picker);
        picker.intent.extras.put("lockscreen.password_type", 131072);
        assert TakuCredentialGate.trampoline(picker);
        StorageManager.encrypted = false;
        assert !TakuCredentialGate.trampoline(picker);
        StorageManager.encrypted = true;
        picker.keyguard.secure = true;
        assert !TakuCredentialGate.trampoline(picker);
        picker.keyguard.secure = false;
        picker.uid++;
        assert !TakuCredentialGate.trampoline(picker);
        picker.uid--;
        picker.secure.put("user_setup_complete", "1");
        assert !TakuCredentialGate.trampoline(picker);
        picker.secure.put("user_setup_complete", "0");
        picker.intent.action = "android.app.action.SET_NEW_PASSWORD";
        assert !TakuCredentialGate.trampoline(picker);
        UserHandle.user = 10;
        SetupChooseLockGeneric secondary = new SetupChooseLockGeneric();
        secondary.uid = secondary.pm.wizardUid;
        secondary.intent.extras.put("lockscreen.password_type", 131072);
        assert !TakuCredentialGate.trampoline(secondary);
        secondary.intent.extras.put(Intent.EXTRA_USER_ID, UserHandle.myUserId());
        assert TakuCredentialGate.trampoline(secondary);
        secondary.users.secondary = false;
        assert !TakuCredentialGate.trampoline(secondary);
    }

    static Intent confirmIntent(Class<?> target) {
        Intent intent = new Intent();
        intent.component = new ComponentName("com.android.settings", target.getName());
        intent.extras.put(Intent.EXTRA_USER_ID, UserHandle.myUserId());
        return intent;
    }

    static boolean confirm(Activity source, Activity confirm, boolean external) {
        Intent intent = confirmIntent(confirm.getClass());
        TakuCredentialGate.markConfirm(source, intent, external);
        confirm.intent.putExtras(intent.getExtras());
        confirm.secure = source.secure;
        confirm.keyguard.secure = true;
        return TakuCredentialGate.confirming(confirm);
    }

    /** Confirm-lock styling follows only a verified setup biometric request, owner only. */
    static void checkConfirm() {
        UserHandle.user = UserHandle.USER_SYSTEM;
        BiometricEnrollActivity source = new BiometricEnrollActivity();
        source.secure.remove("taku_setup_step");
        assert !confirm(source, new ConfirmLockPassword.InternalActivity(), false);
        source.setup = true;
        assert confirm(source, new ConfirmLockPassword.InternalActivity(), false);
        assert confirm(source, new ConfirmLockPattern.InternalActivity(), false);
        // Exported confirmation activities and forwarded (external) results never qualify.
        assert !confirm(source, new ConfirmLockPassword(), false);
        assert !confirm(source, new ConfirmLockPattern(), false);
        assert !confirm(source, new ConfirmLockPassword.InternalActivity(), true);
        ConfirmLockPassword.InternalActivity other = new ConfirmLockPassword.InternalActivity();
        Intent marked = confirmIntent(other.getClass());
        TakuCredentialGate.markConfirm(source, marked, false);
        other.intent.putExtras(marked.getExtras());
        assert !TakuCredentialGate.confirming(other);
        other.keyguard.secure = true;
        assert TakuCredentialGate.confirming(other);
        other.uid++;
        assert !TakuCredentialGate.confirming(other);
        other.uid--;
        other.keyguard.secure = false;
        assert !TakuCredentialGate.confirming(other);
        other.keyguard.secure = true;
        other.secure.put("user_setup_complete", "1");
        assert !TakuCredentialGate.confirming(other);
        other.secure.put("user_setup_complete", "0");
        other.intent.extras.put(Intent.EXTRA_USER_ID, 10);
        assert !TakuCredentialGate.confirming(other);
        other.intent.extras.put(Intent.EXTRA_USER_ID, UserHandle.myUserId());
        other.intent.extras.remove("isSetupFlow");
        assert !TakuCredentialGate.confirming(other);
        // A plain extra cannot opt in: only the process-local marker counts.
        ConfirmLockPattern.InternalActivity forged = new ConfirmLockPattern.InternalActivity();
        forged.keyguard.secure = true;
        forged.intent.extras.put("com.android.settings.password.TAKU_SETUP_CONFIRM", new Binder());
        assert !TakuCredentialGate.confirming(forged);
        Intent wrongUser = confirmIntent(ConfirmLockPassword.InternalActivity.class);
        wrongUser.extras.put(Intent.EXTRA_USER_ID, 10);
        TakuCredentialGate.markConfirm(source, wrongUser, false);
        assert !wrongUser.extras.containsKey("com.android.settings.password.TAKU_SETUP_CONFIRM");
        UserHandle.user = 10;
        assert !confirm(source, new ConfirmLockPassword.InternalActivity(), false);
        UserHandle.user = UserHandle.USER_SYSTEM;
    }

    public static void main(String[] args) {
        checkTrampoline();
        checkConfirm();
        UserHandle.user = 10;
        checkPassword();
        PatternSizeGateTest secondary = new PatternSizeGateTest();
        assert !TakuCredentialGate.enabled(secondary.sizes);
        assert secondary.open();
        assert !secondary.forward(new SetupChooseLockPattern());
        assert !secondary.forward(new SetupChooseLockPassword());
        for (byte size = 2; size <= 7; size++) {
            SetupChooseLockPattern pattern = new SetupChooseLockPattern();
            pattern.intent.extras.put("pattern_size", size);
            assert secondary.forward(pattern) == (size >= 3 && size <= 6);
            pattern.intent.extras.put(Intent.EXTRA_USER_ID, 0);
            assert !TakuCredentialGate.enabled(pattern);
        }
        SetupChooseLockPattern direct = new SetupChooseLockPattern();
        direct.intent.component = new ComponentName(secondary.picker, SetupChooseLockPattern.class);
        direct.intent.putExtras(new PatternSizeGateTest().sizes.intent.getExtras());
        direct.intent.extras.put("pattern_size", (byte) 3);
        TakuCredentialGate.mark(secondary.picker, direct.intent);
        assert !TakuCredentialGate.enabled(direct);
        secondary.sizes.secure.put("user_setup_complete", "1");
        assert !TakuCredentialGate.enabled(secondary.sizes);
        secondary.sizes.secure.remove("user_setup_complete");
        assert TakuCredentialGate.enabled(secondary.sizes);
        secondary.sizes.keyguard.secure = true;
        assert !TakuCredentialGate.enabled(secondary.sizes);

        rejected(t -> t.picker.caller = null);
        rejected(t -> t.picker.origin = "third.party");
        rejected(t -> t.picker.uid++);
        rejected(t -> t.picker.pm.signature = -1);
        rejected(t -> t.picker.intent.action = "android.app.action.SET_NEW_PASSWORD");
        rejected(t -> t.picker.intent.extras.remove("firstRun"));
        rejected(t -> t.sizes.intent.extras.remove("isSetupFlow"));
        rejected(t -> t.picker.intent.extras.put(Intent.EXTRA_USER_ID, 0));
        rejected(t -> t.sizes.intent.extras.put(Intent.EXTRA_USER_ID, 0));
        rejected(t -> t.sizes.intent.extras.remove(Intent.EXTRA_USER_ID));
        rejected(t -> t.picker.users.secondary = false);
        rejected(t -> t.picker.keyguard.secure = true);
        rejected(t -> t.picker.secure.remove("taku_setup_step"));
        rejected(t -> t.picker.secure.put("user_setup_complete", "1"));
        rejected(t -> t.sizes.intent.component = new ComponentName(t.picker, SetupChooseLockPassword.class));
        rejected(t -> t.sizes.intent.extras.put("className", "different.Activity"));
        rejected(t -> t.sizes.uid++);

        UserHandle.user = UserHandle.USER_SYSTEM;
        PatternSizeGateTest owner = new PatternSizeGateTest();
        owner.picker.secure.remove("taku_setup_step");
        assert owner.open();
        assert owner.forward(new SetupChooseLockPattern());
        assert owner.forward(new SetupChooseLockPassword());
        rejected(t -> t.picker.secure.remove("user_setup_complete"));
        rejected(t -> t.picker.secure.put("user_setup_complete", "1"));
        rejected(t -> t.picker.keyguard.secure = true);
    }
}

class Activity {
    String origin = "org.agentos.setupwizard";
    ComponentName caller = new ComponentName(origin, origin + ".SetupWizardActivity");
    int uid = Process.myUid();
    boolean setup;
    Map<String, String> secure = new HashMap<>(Map.of("user_setup_complete", "0", "taku_setup_step", "09"));
    final Intent intent = new Intent();
    final PackageManager pm = new PackageManager();
    final KeyguardManager keyguard = new KeyguardManager();
    final UserManager users = new UserManager();
    ComponentName getCallingActivity() { return caller; }
    String getLaunchedFromPackage() { return origin; }
    int getLaunchedFromUid() { return uid; }
    Intent getIntent() { return intent; }
    PackageManager getPackageManager() { return pm; }
    Map<String, String> getContentResolver() { return secure; }
    <T> T getSystemService(Class<T> type) {
        return type.cast(type == KeyguardManager.class ? keyguard : users);
    }
}
class SetupChooseLockGeneric extends Activity {}
class BiometricEnrollActivity extends Activity {}
class ConfirmLockPassword extends Activity {
    static class InternalActivity extends ConfirmLockPassword {}
}
class ConfirmLockPattern extends Activity {
    static class InternalActivity extends ConfirmLockPattern {}
}
class TakuFingerprintGate {
    static boolean setupCaller(Activity source) { return source.setup; }
}
class StorageManager {
    static boolean encrypted = true;
    static boolean isFileEncrypted() { return encrypted; }
}
class SetupChooseLockPassword extends Activity {}
class SetupChooseLockPattern extends Activity {}
class ChooseLockPatternSize extends Activity {}
record ComponentName(String name, String target) {
    ComponentName(Activity host, Class<?> type) { this("com.android.settings", type.getName()); }
    String getClassName() { return target; }
}
class UserHandle {
    static final int USER_SYSTEM = 0, USER_NULL = -10000;
    static int user = 10;
    static int myUserId() { return user; }
}
class Process {
    static int myUid() { return 1000 + UserHandle.user * 100000; }
}
class UserManager {
    static final String USER_TYPE_FULL_SECONDARY = "android.os.usertype.full.SECONDARY";
    boolean secondary = true;
    boolean isUserOfType(String type) { return secondary && USER_TYPE_FULL_SECONDARY.equals(type); }
}
class KeyguardManager {
    boolean secure;
    boolean isDeviceSecure() { return secure; }
}
class PackageManager {
    static final int MATCH_SYSTEM_ONLY = 1, SIGNATURE_MATCH = 0;
    int wizardUid = Process.myUid() + 12345, signature = SIGNATURE_MATCH;
    static class NameNotFoundException extends Exception {}
    int getPackageUid(String name, int flags) throws NameNotFoundException {
        if (flags != MATCH_SYSTEM_ONLY || !"org.agentos.setupwizard".equals(name)) {
            throw new NameNotFoundException();
        }
        return wizardUid;
    }
    int checkSignatures(String first, String second) { return signature; }
}
class Settings {
    static class Secure {
        static final String USER_SETUP_COMPLETE = "user_setup_complete";
        static String getString(Map<String, String> state, String key) { return state.get(key); }
        static int getInt(Map<String, String> state, String key, int fallback) {
            return state.containsKey(key) ? Integer.parseInt(state.get(key)) : fallback;
        }
    }
}
class Binder {}
class Bundle extends HashMap<String, Object> {
    void putBinder(String key, Binder value) { put(key, value); }
    Binder getBinder(String key) { return (Binder) get(key); }
}
class Intent {
    static final String EXTRA_USER_ID = "android.intent.extra.USER_ID";
    String action = "com.android.settings.SETUP_LOCK_SCREEN";
    ComponentName component;
    final Bundle extras = new Bundle();
    Intent() { extras.put("firstRun", true); extras.put("isSetupFlow", true); }
    String getAction() { return action; }
    ComponentName getComponent() { return component; }
    String getStringExtra(String key) { return (String) extras.get(key); }
    int getIntExtra(String key, int fallback) { return (int) extras.getOrDefault(key, fallback); }
    byte getByteExtra(String key, byte fallback) { return (byte) extras.getOrDefault(key, fallback); }
    boolean getBooleanExtra(String key, boolean fallback) {
        return (boolean) extras.getOrDefault(key, fallback);
    }
    Bundle getExtras() { return extras; }
    void putExtras(Bundle state) { extras.putAll(state); }
}
