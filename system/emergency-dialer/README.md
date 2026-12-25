# Taku setup emergency dialer

Setup-only presentation of TeleService's own `EmergencyDialer`. Core applies
[the source patch](../../image/emergency-dialer/telephony.patch) to `packages/services/Telephony`
at the revision in [platform.xml](../../image/manifests/platform.xml) and copies
[the renderer and generated colors](telephony/) into the same project. The manifest pins input
and output bytes. Digits, emergency number checks, `placeCall`, carrier configuration, the Wi-Fi
calling hint and every dialog stay TeleService's.

The wizard opens `com.android.phone.EmergencyDialer.DIAL` with `startActivityForResult` from
Welcome, the plain fallback screen and the "This phone is protected" screen. The presentation
applies only when the calling activity is `org.agentos.setupwizard/.SetupWizardActivity`, the
wizard is platform-signed, the intent has no data and `user_setup_complete` is 0.

| Screen | Before | Setup presentation |
| --- | --- | --- |
| Dial pad | Taku at font scale up to 1.2 without TalkBack, otherwise stock | Taku header (Back, heading), digits field and keys at every font scale and with TalkBack. Key labels follow the font scale up to what a row holds; spoken digits and letters stay `DialpadView`'s. Landscape, split screen and windows under 300 dp or from 600 dp keep the stock layout |
| Emergency information card | Stock card, opens the Emergency Info app | Detached whenever setup is incomplete, from any caller. `onConfirmClick` also refuses it (TalkBack activates it directly) and fails closed |
| "Not an emergency number" | Stock dark alert | Taku card: centered title, body, full-width black pill |
| Call placed | - | After `TelecomManager.placeCall` returns, an explicit identity-sharing broadcast tells Dialer's [in-call layer](../emergency-incall/README.md) the dialed digits |

In the setup layout, digits appear centered directly over the wallpaper. The original
Delete button sits beside Call, aligned under the # key. To check without placing a call,
open Emergency call from Welcome, enter 456, tap Delete to leave 45, then hold Delete to
clear the number. Check that Delete is disabled again and Back returns to Welcome.

Every entry point catches `RuntimeException` and `Error` and keeps the stock screen; logs carry
the failure class only. Nothing here can delay or change the call.

Agents can read `settings get secure user_setup_complete`; the emergency dialer is a user
screen with no shell path. `logcat -s TakuEmergency` shows fallbacks.

## Source checks

```sh
python3 -B tests/emergency-dialer.test.py
python3 -B image/apply-emergency-dialer.py --check-inputs
python3 -B image/layer_colors.py --check
```

To change a hook, copy the pinned `src/com/android/phone/EmergencyDialer.java` into a clean and
an edited directory, edit the second, then run
`python3 -B system/emergency-dialer/update-patch.py <clean> <edited>`.
`tests/fixtures/emergency-dialer/` holds the pinned upstream file for the round-trip test.
