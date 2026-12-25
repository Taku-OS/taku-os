# Taku setup emergency in-call screen

Setup-only presentation of Dialer's in-call screen (`com.android.dialer`, the default and system
`InCallService`, which also handles emergency calls before setup completes). Core applies
[the source patch](../../image/emergency-incall/dialer.patch) to `packages/apps/Dialer` at the
revision in [platform.xml](../../image/manifests/platform.xml) and copies [the sources and
generated colors](dialer/) into the same project; fonts and the setup sky are copied into
`java/com/android/incallui/res`. There is no Figma frame for the in-call screen, so it follows
the setup emergency dialer and the design-system tokens.

## Gate

1. TeleService's [setup emergency dialer](../emergency-dialer/README.md) passes its own gate
   (wizard caller, platform signature, setup incomplete) and, after Telecom accepted the call,
   sends `org.agentos.setupwizard.action.EMERGENCY_CALL_PLACED` with the digits to
   `TakuSetupEmergencyReceiver`, sharing its identity.
2. The receiver requires `MODIFY_PHONE_STATE` from the sender in the manifest, and the shared
   sender must be the phone UID and `com.android.phone`.
3. `InCallActivity` binds the first call that is an emergency call to the announced digits within
   30 s, while `user_setup_complete` is 0 ([matcher](dialer/java/com/android/incallui/TakuSetupCallMatch.java)).
   The bound call keeps the presentation for its life; later calls don't match.

Without an announcement the per-frame check returns at once, so ordinary calls are untouched.

## Coverage

| State | Setup presentation |
| --- | --- |
| Dialing, active (timer), on hold, ended | Setup sky and mist behind the call screen, dark status and navigation bar icons, Space Grotesk name, Hanken status, timer and labels in the dialer ink colors |
| Mute, speaker, keypad, hold... | Light surface circles, black when checked, dark icons. Tints survive Dialer swapping the audio route background |
| End call | Destructive red token with its foreground |
| In-call keypad (DTMF) | Light surface, dark digits and letters |
| Failure dialogs ("Call not sent", no service) | Taku card: centered title, body, black primary and grey other pills |

Layout, sizes, controls, audio, focus order and spoken labels stay Dialer's, so large fonts and
TalkBack behave as in stock. Remaining stock: the answer, video and RTT screens (other fragments;
an incoming callback during the call), the Bluetooth audio route sheet, the "more" indicator dot
on the audio button (it takes the button fill color), the pager dots when more than six buttons
exist, toasts shown while the screen is in the background, and TeleService's emergency callback
mode dialog. Satellite SOS handover is outside both apps.

Every entry point and callback catches `RuntimeException` and `Error`. A failure removes the
listener and undoes each recorded change, so Dialer's dark gradient and white text come back.
`logcat -s TakuEmergencyInCall` shows the failure class only.

## Source checks

```sh
python3 -B tests/emergency-incall.test.py
python3 -B image/apply-emergency-incall.py --check-inputs
```

To change a hook, copy the pinned `AndroidManifest.xml` and `java/com/android/incallui/InCallActivity.java`
into a clean and an edited directory, edit the second, then run
`python3 -B system/emergency-incall/update-patch.py <clean> <edited>`.
`tests/fixtures/emergency-incall/` holds the pinned upstream files and the matcher harness.
