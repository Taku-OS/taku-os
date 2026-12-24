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
| 11.6 | FindSensor shows the sensor location. Continue starts the native on-screen flow. For rear and side sensors, the detection session must actually detect a finger before switching to enrollment. |
| 11.1 | Enrolling waits for the sensor. The 87-dot glyph scans in and breathes. The artwork accepts no samples from taps. |
| 11.2 | A decrease in the remaining count advances the ring and prompts the user to lift and touch again. Duplicate reports leave the animation alone. |
| 11.3 | The on-screen sensor uses the native fingertip and edge stages and guided offsets. Other sensors use the final third of reported progress for the text cue. |
| 11.5 | The final sample shows the actual completed count. Only a completed, still-current sidecar can launch Finish. The 590 ms transition is canceled on exit and omitted with motion disabled. |
| 11.4 | Continue follows Settings completion. Add another is limited by the native enrollment cap. The wizard rechecks device state and enrolled fingerprints on return. |
| 11.7 | A recoverable sensor help message opens an in-window prompt. Retry dismisses it without resetting the session. A valid sample also dismisses it. |
| 11.8 | Hardware unavailable ends detection or enrollment. Retry returns to the native entry flow. Do it later returns the native skip result. Other error codes, including timeout and bad calibration, keep their original handling. |

The first reported remaining count plus one is the total, following
`FingerprintEnrollEnrolling.getProgress`. The title, ring, ripple and dot scan run for
350, 550, 540 and 520 ms respectively. No view generates biometric events. The native
fingerprint manager, SystemUI sensor overlay, credential checks, consent, challenge
and cancellation remain in the platform. SystemUI controls illumination. The layout
uses the scaled sensor bounds and moves text and actions away from low sensors.

The visual opt-in requires an initial launch for result from the system-installed,
platform-signed Taku setup activity for the owner. An in-process identity follows the
unexported setup activities. Normal Settings, unsupported configurations, large font
sizes and touch exploration retain platform layouts. The marker conveys no enrollment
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

The host test checks the renderer against the public SDK, the resource table, the
localized keys and the counter model. The private caller gate requires platform APIs.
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
