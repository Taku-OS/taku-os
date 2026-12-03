# Android 17 microphone admission probe

This disposable-device probe checks one platform prerequisite for detached Live:
a selected `VoiceInteractionService` starts a microphone foreground service in
another ordinary application UID, without starting an Activity. The session first calls
`hide()`, waits 3 seconds to cover asynchronous settings/thread/release admission, then
starts the FGS; logs include `afterHideMs`. It uses the same
explicit `startForegroundService` entry as `AudioClient.promoteForeground`.
The service reads real `AudioRecord` data and reports whether Android silenced it.
It never changes appops, uses a privileged UID, or bypasses while-in-use rules.

This is **not** full Taku acceptance: it has no provider, AEC assertion, Taku
broker, screen capture, capsule, or Live session. A silent emulator audio source
can produce zero PCM even when permission admission succeeds; report that limit.

Build from the repository root (JDK 17+ and SDK 36/build-tools 36.0.0):

```sh
bash system/agent-app/modules/taku-home/tests/system-live-device/build.sh
```

Use an isolated Android 17/API 37 AVD with hardware GPU and an explicit serial.
Create API 37.0 AVDs with command-line tools 22.0 or later; verify both AVD metadata
files say `target=android-37.0`. Older tools can silently write `android-0`.
The following commands change **only that disposable AVD**:

```sh
adb -s emulator-5598 install out/system-live-device/engine.apk
adb -s emulator-5598 install out/system-live-device/assistant.apk
adb -s emulator-5598 shell pm grant org.taku.wiu.engine android.permission.RECORD_AUDIO
adb -s emulator-5598 shell cmd role add-role-holder android.app.role.ASSISTANT org.taku.wiu.assistant
adb -s emulator-5598 shell settings put global power_button_long_press 5
adb -s emulator-5598 shell am start -a android.settings.SETTINGS
adb -s emulator-5598 shell input keyevent --duration 1500 KEYCODE_POWER
adb -s emulator-5598 logcat -d -s TakuWiuProbe
```

Repeat with a test PIN/keyguard enabled. Record the selected assistant, build
fingerprint/API, invocation type, foreground app, lock state, ordinary engine UID,
`samples`, `peak`, `config`, and `silenced`. A successful permission probe requires
`state=3`, positive samples, `config=true`, `silenced=false`, and no start/security
exception in both locked and unlocked cases. Also preserve any refusal verbatim.

Full acceptance on a Taku image must separately cover real power-key start/stop,
no foreground Activity change, pending-start cancellation, capsule/Open/Stop,
WorkingGlow, provider-dependent screen sharing, locked D3 and unlock, and policy
or provider rejection. Run the production `assistant/live-*` APIs as well. Never
describe this small platform probe as that end-to-end test.

### Real SystemAssistantSession rejection integration

On a fresh **unlocked** Taku ARM64 AVD (not the stock SDK probe), install the
candidate Agent/broker/Audio and an independent fixture Activity. Leave AI and
Audio enabled but the selected Live provider unconfigured. Select Taku as
assistant and configure the power action through the normal device setup.
The following drives the actual system power invocation, then separately tests
the production detached start/get/stop interface; it asserts a fresh missing
provider error and no foreground Activity switch:

```sh
python3 system/agent-app/modules/taku-home/tests/system-live-device/power_rejection.py \
  --adb "$ANDROID_SDK_ROOT/platform-tools/adb" --serial emulator-N \
  --foreground FIXTURE_PACKAGE/FIXTURE_ACTIVITY
```

This case does not establish active capture, lock-screen behavior or provider
support. Those require the full candidate device matrix above.
