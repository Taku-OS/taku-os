# Taku setup fingerprint enrollment

The implementation runs inside Lineage Settings. Core applies
[the source patch](../../image/fingerprint-enrollment/settings.patch) to
`packages/apps/Settings` at the revision in [platform.xml](../../image/manifests/platform.xml).
It copies [the renderer and localized resources](settings/) into that same project,
along with the existing setup sky and Space Grotesk and Hanken Grotesk fonts.
The manifest pins the input and output bytes. Other Settings files, including
product branding, are outside this patch.

## Flow

| Design | Native event and behavior |
| --- | --- |
| 11 | The wizard shows the consent and starts `ACTION_BIOMETRIC_ENROLL` with the setup extras, Android's gatekeeper password handle (`gk_pw_handle`) from its lock step and a consent request. `BiometricEnrollActivity` keeps the handle, so it skips confirm-lock, and removes it when it finishes. `SetupFingerprintEnrollIntroduction` covers its stock page and takes its own Next path straight to FindSensor only if the verified marker carries the wizard consent, the handle is present, no confirm-lock started, and no parental consent, admin policy, enrollment cap or split screen needs the stock page. |
| 11.6 | FindSensor shows the sensor location. Continue starts the native on-screen flow. For rear and side sensors, the detection session must actually detect a finger before switching to enrollment. |
| 11.1 | Enrolling waits for the sensor. The 87-dot glyph scans in and breathes. The artwork accepts no samples from taps. |
| 11.2 | A decrease in the remaining count advances the ring and prompts the user to lift and touch again. Duplicate reports leave the animation alone. |
| 11.3 | The on-screen sensor uses the native fingertip and edge stages and guided offsets. Other sensors use the final third of reported progress for the text cue. |
| 11.5 | The final sample shows the actual completed count. Only a completed, still-current sidecar can launch Finish. The 590 ms transition is canceled on exit and omitted with motion disabled. |
| 11.4 | Continue follows Settings completion. Add another is limited by the native enrollment cap. The wizard rechecks device state and enrolled fingerprints on return. |
| 11.7 | A recoverable sensor help message opens an in-window prompt. Retry dismisses it without resetting the session. A valid sample also dismisses it. |
| 11.8 | Hardware unavailable ends detection or enrollment. Retry returns to the native entry flow. Do it later returns the native skip result. Other error codes, including timeout and bad calibration, keep their original title, message, buttons and results in the same setup dialog style. |

FindSensor generates the challenge and requests the token from the handle itself, as it does for
any setup caller. In the Taku flow an expired handle returns to the wizard instead of crashing;
the next attempt confirms the lock. Backing out of FindSensor ends the covered introduction and
returns to step 11. Hardware Retry starts a new FindSensor session.

The first reported remaining count plus one is the total, following
`FingerprintEnrollEnrolling.getProgress`. The title, ring, ripple and dot scan run for
350, 550, 540 and 520 ms respectively. No view generates biometric events. The native
fingerprint manager, SystemUI sensor overlay, credential checks, consent, challenge
and cancellation remain in the platform. SystemUI controls illumination. The layout
uses the scaled sensor bounds and moves text and actions away from low sensors.

The visual opt-in requires an initial launch for result from the system-installed,
platform-signed Taku setup activity for the owner. An in-process identity follows the
unexported setup activities. For the same verified request `BiometricEnrollActivity`, which has
no layout, draws the setup sky behind its hand-overs instead of its stock window background. A second in-process identity, created only by the same caller
check, records the wizard's consent for one modality. Only the introduction reads it and it is
never forwarded. A plain extra from any other caller is ignored. Normal Settings, split screen
(where Settings asks to leave split screen before enrolling) and landscape (sensor guidance and
the on-screen sensor position depend on the rotation) retain platform layouts. Every font scale,
display size, layout direction and TalkBack use the Taku layout, by the rule described in the
[credential layer](../credential-setup/README.md#scope): without an on-screen sensor the page
scrolls once the art would shrink below half size; with one, the art stays on the sensor and the
title and body scroll above it. The title is a heading and a polite live region, the
back control and actions are buttons, and the sample count is a live region on rear sensors.
Settings announces UDFPS and side-sensor progress itself, so the count stays silent there. The
help and hardware dialogs scroll and stack their buttons when needed. The marker conveys no enrollment
authority. No new provider, shell enrollment API, persistent progress or credential
store is introduced. Agents can read the wizard step with
`settings get secure taku_setup_step`. Physical samples and credential confirmation
remain user actions. No shell interaction can complete a sample through this UI.

## Source checks

Run from the repository root.

```sh
bash system/fingerprint-enrollment/test.sh
python3 -B tests/fingerprint-enrollment.test.py
python3 -B image/apply-fingerprint-enrollment.py --check-inputs
bash system/setup-wizard/test.sh
```

The host test checks the renderer and the face renderer against the public SDK, the resource
table, the localized keys and the counter model.

Colors come from the design system. `image/layer_colors.py` generates `TakuLayerColors.java` for
this layer (also used by the credential and face layers) and for the emergency dialer from
`system/design-system/tokens`, and keeps the values without a token, with their reason, in one
place. `tests/fingerprint-enrollment.test.py` fails when a generated class is stale or a layer
source repeats a token value as a literal. Run `python3 -B image/layer_colors.py` after a token
change, then regenerate the patches. The private caller gate requires platform APIs.
To refresh the patch, use matching clean and modified Settings source trees containing
the same paths. Keep added files under this module's `settings/` directory.

```sh
python3 -B system/fingerprint-enrollment/update-patch.py "$CLEAN_SETTINGS" "$EDITED_SETTINGS"
python3 -B system/fingerprint-enrollment/update-patch.py "$CLEAN_SETTINGS" "$EDITED_SETTINGS" --check
```

A device run must still verify caller propagation through the real Settings task,
consent and lock confirmation, optical or ultrasonic target placement, help and
hardware-error delivery, cancellation, the enrollment cap and the return to setup.
Host checks do not establish these outcomes.
