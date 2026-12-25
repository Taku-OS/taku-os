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
the owner and full secondary users. Only a lost marker (for example after Settings' process
died) leaves the standard system picker in control. The marker only selects the layout.

One layout rule covers every setup layer (this one, fingerprint and face): the Figma positions
apply when the measured header, the smallest usable controls and the action fit the window.
Otherwise the page grows and scrolls. Text wraps at every font scale up to the system maximum,
PIN keys stay between 56 dp (or the digit height plus 16 dp) and the 72 dp reference, the pattern
grid stays between 240 dp and 312 dp, and two-button dialogs stack their buttons once a label
needs more than half the row. `TakuCredentialLayout` holds this arithmetic; a host test runs it
for font scales 0.85 to 2.0, windows from 480 dp, widths from 300 dp and an open keyboard.
Short screens, landscape and split screen therefore keep this layout. Right-to-left languages
mirror the back button, the step dots, the password rows and the size tiles; the PIN pad, its dots
and the pattern grid keep their order, as the keyguard does.

With TalkBack the controls are a heading, polite live regions for the stage, policy and errors,
and buttons with their role. The native PIN editor itself lies, transparent, over the PIN dots
and stays the accessible field: it announces its length and changes and applies the
"speak passwords" setting exactly like the platform's PIN entry. The keys send key events to it
and announce their digit. `LockPatternView` keeps its own explore-by-touch helper.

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

## Before and after the lock screens

`SetupChooseLockGeneric` only forwards to the requested PIN, password or pattern screen. For the
verified wizard request, with a requested type on a file-encrypted device (when Settings always
forwards), it shows the setup sky instead of its stock picker frame during that hand-over and
when the user backs out. Any other route keeps the visible picker.

Enrollment needs a gatekeeper handle. Without one (a handle older than 8 minutes, a wizard
restart, or a second visit to 11 after backing out of enrollment) `BiometricEnrollActivity`
or an introduction asks `ChooseLockSettingsHelper` to confirm the lock. When the requester is
the verified setup dispatcher or carries the setup marker, the helper adds a second in-process
marker for `ConfirmLockPassword$InternalActivity` and `ConfirmLockPattern$InternalActivity` only
(never the exported activities or a forwarded result). The owner then sees "Confirm your PIN",
"Confirm your password" or "Confirm your pattern" in the 10.x style: the PIN pad, one password
row or the setup pattern card, with Settings' error text mirrored in a live region. The fragment
keeps the editor or pattern view, verification, the handle request, attempt counting, the
lockout countdown, the "last attempt before wipe" warning and the result. Remote validation,
FRP, repair mode, managed and private profiles, a visible forgot or cancel button, the managed
emergency button and tap-to-draw pattern input keep the stock confirmation.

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

On Lineage, open PIN, Password and Pattern in the wizard, also at the largest font and display
size, in Arabic or Hebrew, with TalkBack and in landscape. Let the handle expire (or back out of
fingerprint enrollment and return to 11) to see the confirmation, enter a wrong credential until
the lockout countdown starts, and check the announcements. Then repeat for a fresh full
secondary user.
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
