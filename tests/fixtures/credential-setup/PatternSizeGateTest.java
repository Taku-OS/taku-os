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

    public static void main(String[] args) {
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
class SetupChooseLockPassword extends Activity {}
class SetupChooseLockPattern extends Activity {}
class ChooseLockPatternSize extends Activity {}
record ComponentName(String name, String target) {
    ComponentName(Activity host, Class<?> type) { this("com.android.settings", type.getName()); }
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
