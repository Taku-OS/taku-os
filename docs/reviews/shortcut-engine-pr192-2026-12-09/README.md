# PR #192 merged-main verification — 2026-12-09

Reviewed branch head: `f79c83bb6da653069e25c56e34fcba5a54a81a6d`, merged with main `ee4495339b96c3fd0d7f1a3458496eb1b9bb01c3`, plus the gateway validation fix recorded below. This is a targeted merge, security and component regression, not full ROM acceptance.

## Merge and CI fixes

- Retained Action Recorder in the relocated `image/core/taku-core.mk`; the old path remains a compatibility include.
- Preserved both Shortcut inspection and main's card-media/layout observation tools in NativeBridge.
- The previous agent-app CI failure reported three dependency vulnerabilities. Main's css-what 8.1.0 override fixes them; the merged tree's audit reports zero vulnerabilities and zero waivers.
- The previous proactive-events CI job failed downloading its JSON dependency with HTTP 429, before running tests. A new CI run is required on the pushed merge.
- Device testing found that workspace `scope=home` validation was incorrectly applied to `setAppPermissionScope`, rejecting valid permission grants. Restricting it to `getWorkspaces` fixes the issue; gateway regression tests cover four permission scopes and retain invalid workspace rejection.

## Access-boundary review

Traced changed Provider, Gateway, Broker and Recorder entry points. No additional exploitable UID boundary gap was found after the branch's existing f79c83bb6 security fix. Shortcuts and recording resources are owner-wide, so untrusted applications must be denied rather than admitted by a resource-existence or lease check.

- Provider rejects all untrusted `shortcuts/*`, `recordings/*` and workspace inspection before parsing parameters or clearing Binder identity, including unknown future family members.
- Broker authenticates actual socket peers; a third-party root grant does not admit shortcut/recording/workspace operations.
- Recorder's overlay service is unexported; its review entry requires a signature permission, and the launcher does not accept review/preview actions as a substitute.
- Surf's changed agent revoke operation remains root-only.
- Conversation runs with outbound effects require confirmation, including nested flows; host tests cover the new policy. No live external operation was performed.

## Isolated device checks

Assistant, Action Recorder and Surf APKs were compiled locally and installed on independent ARM64 AVD `Taku_PR185_Verify`, serial `emulator-5594`, using hardware GPU. The rebuilt Broker JAR was bind-mounted for this disposable boot. The user's Connector AVD was not modified. Agent/Home uses the unchanged published 0.5.27/code39 APK.

| Check | Result |
| --- | --- |
| Unsigned probe UID 10204 with explicit manual taku.control and taku.root grants | Both effective grants verified |
| Shortcut/recording/workspace denials and protected Recorder entry | 46 checks pass |
| Platform-signed Agent UID 10171 shortcut access | 44 checks pass |
| Shared card boundary regression, unsigned / signed | 30 / 29 checks pass |
| ADB shell UID 2000 in deny mode | Trusted shortcut read passes; [receipt](device-shell-read.json) |
| SC-01 original goal with Assistant AI disabled | AI_UNAVAILABLE, reason assistant_off; no draft created |
| Synthetic typed flow: amount=21, multiply by 2, return | Succeeded; API and GUI show 42 |
| Duplicate request ID | Returns the original run |
| Invalid numeric input / stale revision | Rejected |
| GUI conversation permission enable and disable | API modelAllowed changes false → true → false; revisions advance |

[Boundary receipts](device-boundary-results.json), [flow receipts](device-acceptance.json), [GUI/API state receipts](device-gui-write.json).

![Recorder library](recorder-library.png)
![Explicit conversation-use consent](recorder-toggle-current.png)
![GUI enabled state verified through the API](recorder-gui-model-allowed.png)
![Actual run result and trace](recorder-run-detail.png)

Permission mode was restored to deny. All data is synthetic. Successful AI compilation, live app recordings and external outbound actions were not newly exercised on this device; the disabled-AI failure path was. No full ROM was built.

## Build and host verification

- Assistant full Android/Broker build and API check; Action Recorder and Surf APK builds pass.
- Shortcut Engine: 23 tests pass.
- Gateway, native routing, dedicated screens, session removals and main-reply host suites pass; main-reply includes 1,630 assertions and UI card requests 40.
- `npm run verify` and dependency audit pass on the merged tree.

## APK pin

`python3 image/agent_ui.py check` passes against the actual local published APK: SHA-256 `49dc0efada51f2619dc4b9d9aa63f92591ef8527ddfa270ecfc24de4c12a8110`, 66,356,610 bytes, code39. This merge does not change Agent/Home's pinned inputs, so another Agent APK release or pin change is unnecessary. The rebuilt Assistant, Recorder and Surf components are separate from that Agent APK lock.
