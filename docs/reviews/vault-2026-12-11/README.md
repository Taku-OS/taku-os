# Vault device acceptance — 2026-12-11

## Scope and outcome

Reviewed source: `426f45af62f94e3bb9ff0c8fa3c78e485260adc3` on `vela/taku-vault`.
Production code is unchanged from `82493f2b8`; the later commit changes the emulator test script only.

The listed core flows passed on an isolated emulator after correcting two assertions in a local copy of the test script. The checked-in script did **not** pass unchanged. This is partial acceptance, not approval to merge or a full security certification.

## Environment

- AVD: `Taku_Vault_Review_82493f2b`, `emulator-5594`.
- Android 17 / API 37, ARM64, userdebug, SELinux Enforcing.
- Rebuilt Vault, Surf, Assistant and Broker from the branch.
- Existing development ROM; the rebuilt Assistant and Broker were temporarily mounted at their system paths. This is not a new ROM build and does not validate the new Vault SELinux domain in a complete image.
- The user's existing emulator was not modified. Only synthetic fixture credentials and local checkout data were used.

## Verification

| Layer | Result |
| --- | --- |
| Offline | `npm run verify`: all 62 commands passed. |
| Broker host checks | `test-shortcut-engine-host.sh`, `test-native-routing-host.sh`, and `test-agent-view-routing-host.sh` passed. |
| Android builds | Vault, Surf and Assistant module builds passed; Assistant also generated the Broker. |
| ADB identities | Actual `adb root` / `adb unroot` transitions confirmed UID 0 and UID 2000, without `su`. |
| Real Surf checkout | Four synthetic fields filled and submitted to a local test service; two redacted rectangles returned; subsequent script access was refused. |
| Vault provider flows | Origin/HTTPS/frame validation, stale targets, TOTP, Shortcut HTTP policy, always-allow choices, safe discovery, hidden items and shell refusal of internal methods passed the script's checks. |
| GUI and provider state | Relaxing a setting waited for Approve; denied binding expansion preserved the previous state; tightening applied immediately; deletion required on-screen approval. Provider reads checked the resulting state. This does not cover every editor setting. |
| Device credential | Without a screen lock, biometric-required fill returned `BIOMETRIC_UNAVAILABLE`. With a temporary PIN, the system credential screen appeared and successful entry approved the request. The PIN was removed afterward. |
| SMS OTP | Synthetic one-time code was consumed and no longer listed. |
| Screen capture protection | Vault window reported `FLAG_SECURE`; actual ADB captures below hide the protected content. |
| Ordinary app, no grant | Tested calls from a non-platform app were denied. |
| Ordinary app, explicit grant | Not completed: the fixture's permission-grant step was rejected by the permission center; the cause was not established. |
| Physical device / complete ROM | Not run. |

## Checked-in script failures

1. `system/vault/tests/verify-emulator.py:392` searches the entire response for `password`. A legitimate field descriptor named `password` causes failure even though no password value is returned. The local copy checks the result and public-value fields instead of rejecting field metadata.
2. The audit assertions at lines 336–338 and 431–433 search the entire serialized JSON for short secret substrings. A random event ID happened to contain the synthetic three-digit CVV. The local copy excludes generated identifiers and timestamps from this content check. The underlying audit record was inspected; this collision was not evidence of a credential disclosure.
3. Cleanup needs hardening: a generated item is added to `created` after the failing assertion, and SMS-setting restoration is outside the top-level `finally`. An early failure can leave fixtures or changed settings. The leftover item from this run was cleaned up separately.

No production behavior or checked-in test assertion was modified for this acceptance record. The corrected-copy result must not be presented as an unchanged official-script pass.

## Screenshots

These are original emulator captures, not mockups. Protected surfaces appear black because of screen-capture protection. No protection was disabled to obtain evidence. The captures show the capture behavior; they cannot independently demonstrate button labels or successful approval. Those outcomes were checked through device UI interaction and provider responses.

| Vault confirmation capture | System credential capture |
| --- | --- |
| <img src="01-secure-confirmation.png" width="240" alt="Actual Vault confirmation capture with protected content hidden"> | <img src="02-secure-device-credential.png" width="240" alt="Actual system credential capture with protected content hidden"> |

## Remaining work

- Resolve the outstanding security review before merge; detailed security findings are not published here, in accordance with the repository security-reporting policy.
- Fix the checked-in test assertions and failure cleanup, then rerun the official script unchanged.
- Validate explicitly granted third-party resource isolation, native-app filling, stopped-turn/pending-card races, and cross-turn or relocated-field screenshot redaction on a device.
- Exercise fingerprint enrollment and sensor authentication; this run covered the PIN credential path only.
- Build and validate a complete ROM with the new Vault policy and matching components. Published APK pins were not updated by this acceptance work.
- Reconcile current main and inherited Surf/BScreen work before merge; no fresh integration acceptance is claimed.

## Cleanup and evidence handling

The temporary PIN, extra failed-test item and test APK were removed. adbd was returned to UID 2000, temporary rooted debugging was disabled, and the isolated emulator was stopped. Raw logs, UI dumps, private local review notes and test credential data remain outside version control. This record contains no credentials, approval nonces or account state.
