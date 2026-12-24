# Initial screen lock in Settings

[The source patch](../../image/credential-setup/settings.patch) modifies the native
`packages/apps/Settings` credential picker, password fragment, pattern fragment and
Lineage pattern-size chooser at the revision in the platform manifest. Core applies
the [fingerprint layer](../fingerprint-enrollment/README.md) first for its fonts,
back label and sky background. The two patches have separate manifests, file allow-lists
and verification reports. An existing integrated checkout with changed or removed
credential hooks needs a clean source integration.

## Scope

The presentation requires a user without a secure lock, an explicit first-run
request from the preinstalled platform-signed Taku setup Activity, and an in-process
marker passed by Settings. Credential entry is themed during initial setup for
the owner and full secondary users. A lost marker, an unsupported window or touch exploration leaves
the standard system picker in control. The marker only selects the layout.

For a full secondary user the wizard must be on step `09`, `user_setup_complete`
must be absent or `0`, and every destination must explicitly target the current
user. PIN and password use the native setup password Activity. The pattern route
starts at the Lineage size picker and forwards its marker and selected size
(3–6) to the setup pattern Activity. The two routes use distinct markers.
Settings checks the user, component, setup state and absence of a secure lock
again before showing the layout. Guests and profiles keep the system UI.

| Screens | Native event and behavior |
| --- | --- |
| 10, 10.1–10.10 | Keys and deletion send events to the Settings input view. The indicator uses its length. The framework controls validity, minimum length, confirmation and save. A mismatch opens a protected dialog offering retry or a new PIN. |
| 09.4, 09.2, 09.5–09.7 | The four size tiles invoke the original Lineage preferences. The device must support their corresponding framework grids. AOSP implements only 3 × 3. |
| 09.8–09.12 | The original LockPatternView owns hit testing, the path and its error visibility. The fragment handles redraw, too-short input, confirmation and saving. Returning from a mismatch keeps the first pattern private. |
| 09.13, 09.14, 09.3, 09.15 | The same native password field moves between two rows. The inactive row displays a fixed mask. Tapping the first row during confirmation discards the previous choice before restarting. |

The setup app receives the system result only. When biometric enrollment can follow, it
asks for the native gatekeeper password handle (`request_gk_pw_handle`), as
`BiometricEnrollActivity` does, and passes it to enrollment unchanged. No plaintext, pattern
trace or authorization token is added to the wizard or its state. Secure windows, native policy
checks, explicit confirmation and the system save workers remain in effect. There is
no sample fill, fixed four-digit submission, new setting or credential API.

## Verification

Run from the Taku repository root with pristine and edited copies of the same pinned
Settings subset. Omit `--check` only to regenerate the patch and manifest after edits.

```sh
python3 -B system/credential-setup/update-patch.py "$CLEAN_SETTINGS" "$EDITED_SETTINGS" --check
python3 -B image/apply-credential-setup.py --check-inputs
python3 -B tests/credential-setup.test.py
python3 -B tests/fingerprint-enrollment.test.py
python3 -B tests/incremental-image.test.py
```

On Lineage, open PIN, Password and Pattern in the wizard for a fresh full secondary user.
Check `settings --user current get secure taku_setup_step` and
`settings --user current get secure user_setup_complete`. Verify the protected
PIN pad, two password rows and size picker on the display. Open each native grid.
Cancel before saving a credential on shared test devices.
Check that the regular Settings entry still uses the standard picker. Keep
`FLAG_SECURE` enabled throughout.

The API 36 standalone exercise used an isolated AOSP emulator and its own native
Settings classes. Only that test variant recognized the matching separately installed
wizard, loaded additional resources from the APK and adapted the AOSP mismatch retry.
It verified system acceptance of three disposable locks and their removal without
capturing the secure windows. Verify the preinstalled caller, size selection, each
larger grid and the protected UI visually on Lineage before shipping.
