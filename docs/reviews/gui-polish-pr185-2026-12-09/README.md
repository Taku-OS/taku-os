# PR #185 merged-main component verification — 2026-12-09

Source: `06b7ef8505307dd305c3ecc5a29e7143accede32` on `vela/gui-polish`, including main `21e634ca9b0cfd5aaa45d127e7d0474af10bf4e7`. This is a targeted merge/security regression, not a repeat of every historical preset acceptance case.

## Access-boundary gaps found and fixed

1. **Shared Panel, Matter and card-view data:** `system/assistant/src/org/agentos/assistant/AgentOpenAccessProvider.java:84`, enforced by `AgentOpenAccessPolicy.java:42`. Previously, an unsigned app granted the relevant scopes could call `panels/list`, learn another thread's `matterId`, read its card and modify checklist selection through `card-view/apply`. Existence/revision checks did not establish caller ownership. These owner-wide resources have no per-app ownership model, so the Provider now denies untrusted callers for all `panels/*`, `matter/*`, `card-view/*` and `reply/read` operations before parsing or clearing Binder identity. Trusted system, Agent, ADB and platform-signed paths remain available.
2. **Global Feed and navigation:** `system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/feed/HomeFeedProvider.kt:28` and `:91`, and `home/panels/PanelNavigationProvider.kt:24`. Scope-granted unsigned apps could inspect global cards/navigation identifiers or replace/retract cards through global Feed operations; the Feed event stream was also scope-gated rather than owner-gated. Calls and event streams now require a trusted caller. Merely granting `taku.root` cannot cross this boundary.

These were gaps in the shared interfaces inherited from main, relevant to the preset/checklist/Feed surfaces reviewed here. This review does not claim that every unrelated main interface has been audited.

## Device verification

Only the independent `Taku_PR185_Verify` AVD (`emulator-5594`, ARM64, hardware GPU) was changed. The user's Connector emulator was left untouched. Matching Assistant and Agent/Home APKs were installed. The freshly compiled Broker was bind-mounted over the old image's Broker JAR for this disposable boot; the underlying image was not rewritten. The test therefore verifies the components together, not a newly built ROM.

| Check | Observed result |
| --- | --- |
| Signed setup verifies both `taku.control` and `taku.root` grants for unsigned UID 10204 | Pass; yolo mode with root grants enabled |
| Unsigned UID 10204, ordinary control read plus shared-card/Feed/event/navigation denial | 30 checks pass |
| Platform-signed probe running as the actual Agent UID 10171 | 29 checks pass |
| ADB shell UID 2000 after restoring deny mode | Card-view and Feed reads pass |
| Panel API-to-GUI | `card-view/apply` clears the selection; GUI shows 0/2 |
| Panel GUI-to-API | Tapping the JR-pass checkbox shows 1/2; `card-view/read` returns `['jr']` |
| Feed publish/read/render | Synthetic checklist published through `feed/publish`, returned by `feed/get`, and rendered on the actual Home Feed |

[Boundary probe output](device-boundary-results.json), [shell output](device-shell-trusted.json), [Panel API write/read](device-card-shared-state.json), [Panel GUI write/read](device-card-gui-write.json), [Feed publish/read](device-feed-shared-state.json).

The two cards use explicitly synthetic repository fixtures. No user connection, external write, live model request or user conversation was used. The test AVD has no Jev model configured; the visible “Set up Jev” action is expected for this fixture environment. Live generation and Panel continuation are not newly verified by this run. Permission mode was restored to `deny`, and only this test emulator was stopped afterwards.

### Panel after the API clears selection

![Panel showing 0 of 2 selected](panel-checklist.png)

### Panel after the GUI selects an item

![Panel showing 1 of 2 selected; read back through the Agent API](panel-checklist-gui-ticked.png)

### Feed fixture rendered by Home

![Synthetic checklist rendered in the actual Feed](feed-checklist.png)

## Builds and local checks

- Agent/Home: local `npm run build:android`, version **0.5.27 / 39**, installed successfully.
- Assistant: full build including Android-only sources and API check; no missing API members. Matching Broker compiled and ran on the test device.
- App: **833 tests**, lint and typecheck pass.
- Main reply: **1630 assertions**; UI card request: **40 assertions**.
- Matter concurrency/retention/receipt: **413 assertions**.
- System AI host tests, including the new shared-card permission policy regression, pass.
- Card media host tests and `npm run verify` pass.
- `image/agent_ui.py check` and **8** Agent-UI ROM input tests pass. These do not constitute a full ROM build.
- The pinned css-what 8.1.0 dependency override and selector regressions remove the vulnerable nested-parser dependency without replacing native react-native-svg.

The first GitHub runs encountered HTTP 429 while downloading dependencies in proactive-events/TryOn. Reruns passed; all 19 checks on source commit `06b7ef850` were green before the evidence/pin commit. Final-head CI must still be checked before merge.

## Published APK source lock

- [Component release](https://github.com/Taku-OS/taku-os/releases/tag/agent-ui-0.5.27-code39-06b7ef850)
- Asset: `TakuAgent-0.5.27-code39-arm64.apk`
- Source commit: `06b7ef8505307dd305c3ecc5a29e7143accede32`
- SHA-256: `49dc0efada51f2619dc4b9d9aa63f92591ef8527ddfa270ecfc24de4c12a8110`
- Size: **66,356,610 bytes**

The pin/evidence follow-up modifies no Agent APK source inputs. Installing only this APK does not replace Assistant/Broker; ROM consumers must build those components from the matching source tree.

The published release asset was downloaded again and its size and SHA-256 exactly matched the installed local APK ([receipt](published-apk.json)).
