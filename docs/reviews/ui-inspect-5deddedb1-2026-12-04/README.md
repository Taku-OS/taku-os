# UI Inspect: cloud build and emulator acceptance

Tested on December 4, 2026. The final ARM64 image passes the checks below, including one real model call. This is emulator acceptance, not Pixel hardware or production OTA certification.

## Build and installation

- Branch: `vela/ui-inspect`; tested source: `5deddedb1c1021d5caf43adb12fe6601704022d5`.
- Merged main: `03b4cf0821b5774f4a13b47d622089aa58ac41cb`. The merges conflicted in the permission policy and its test, `system/agent-app/app.json`, and `CHANGELOG.md`. The policy resolution keeps both the UI Inspect scope and main's sensitive-operation restrictions, and `app.json` took main's pinned `0.5.21` / code `33`. The CHANGELOG resolution misplaced entries in the released 1.4.4 notes and was corrected after this acceptance; it does not affect the image.
- Main advanced to `bd43480c8b10f443d3adf14bf0fa90e3e2a89684` during the build. Those later event-source/proactivity changes are **not included in this acceptance**; integration with a newer main needs its own checks.
- Cloud target: `lineage_taku_emu_arm64-cp2a-userdebug`, build `20261204190000`. Native x86 build host, ARM64 output, existing AOSP source/cache, 56 build jobs.
- Installed on the existing Android 17 AVD `Taku_PR27_Fresh`, serial `emulator-5596`, after backing up its data. No additional emulator or control window was created.
- Image hashes and the paired Assistant APK were checked locally. See [build receipt](cloud-artifacts.json).
- TakuAgent remains the source-matching pinned `0.5.21` / code `33` APK, SHA-256 `ab03624250df8359a919de4dd47523c58f496470e3d62676d6e8e043c349f380`. `python3 image/agent_ui.py check` passed at the tested source. After main's later Taku Agent Proactivity change (#151) was merged, that pin no longer matched the Agent sources, and the branch moved to a newly published `0.5.22` pin, which this acceptance did not test. At the tested source, this branch does not change compiled TakuAgent sources relative to the merged main; the changed Assistant backend and system policy were built in the cloud.
- Local artifacts: `out/ui-inspect-enforcing-20261204/release/` (Git-ignored). Cloud source/cache remains under `/mnt/taku-build`. After checking that no containers/builds were running and the worker lock was free, the Mac control script stopped the builder; state `TERMINATED` was confirmed at `2026-12-04T14:29:51Z`.

## Device results

| Check | Result |
| --- | --- |
| Normal native controls | Pass: 8 nodes, correct switch state and bounds |
| Change switch through the displayed app and read it again | Pass: updated GUI state is reflected in inspection |
| Editable text/description | Pass: omitted from the returned tree |
| Password and accessibility-sensitive subtrees | Pass: excluded |
| Missing allocation / extra argument | Pass: `INVALID_ARGUMENT` |
| Stale/released allocation | Pass: `SCREEN_CHANGED` |
| Secure window, then ordinary window | Pass: `UI_INSPECT_PROTECTED`, followed by a successful normal read |
| Large tree | Pass: bounded, with `truncated:true` |
| Ordinary third-party caller with no grant | Pass: `PERMISSION_DENIED` |
| Stored control scope while central mode remains deny | Pass: still denied; this does **not** prove the effective allow-mode grant matrix |
| Background app badges | Pass: background app retained, focused app first, closed app removed, reopened app restored |
| Android chooser without an app task | Pass: no application badges |
| Unheld foreground app | Pass: `UNHELD_APP_ON_TOP` |
| User takes control | Pass: owner becomes user; inspection returns `SCREEN_AGENT_PAUSED` |
| Release | Pass: workspace removed and old lease refused |
| System Clock | Pass: 20 native controls; preview and release work; no timer/alarm was started |
| Isolated helper | Pass: system UID in `taku_ui_inspect`, with SELinux **Enforcing** |
| Real model | Pass: exactly one `taku_phone.inspect_ui` call, successful result, correct final answer |

The scripted basic/permission/badge groups contain **23 passing checks**. Clock, helper identity and real-model checks are additional. Machine-readable evidence: [results](results.json), [model result](model-result.json), [helper identity](isolated-helper.json).

The model answered: “Notifications enabled 已开启。屏幕上有 1 个可编辑控件。” Its inspection returned 8 nodes and omitted editable contents. No screenshot, tap, navigation, or additional model tool call was used for that answer. The preview shown in the chat is the normal workspace preview.

## Fixes found during cloud/device verification

1. Seal and stage the locked emulator runtime executables instead of relying on developer-local files.
2. Supply the required read-only installed-APK resources, thermal/activity-task lookups, and display SurfaceFlinger socket access for the enforcing image.
3. Run native control inspection in a dedicated short-lived SELinux domain. App accessibility callbacks reach the helper, not the broker. The helper cannot read runtime data/credentials or use the broker/system-app sockets.
4. Give the helper the Android graphics allocator/SurfaceFlinger buffer access needed to detect protected windows. Launch named background displays through the fixed display-domain executable rather than inheriting the broker domain.
5. Allow the broker to **read** SELinux status. Before this fix, environment collection failed at `getenforce` before a model could run. No permission to change enforcement or load policy was added; the final real-model test passes with enforcing enabled.

Host checks also pass: dedicated-screen lifecycle/ownership/retention tests, app-permission policy tests, native routing regressions, 27 emulator packaging tests, 8 SELinux contract tests, 106 display-wrapper checks, 40 Node checks, image checks and repository structure checks. Host tests are supplementary to the device results above.

## Screenshots

The two “UI Inspect” apps are offline **synthetic fixtures**, not production apps. Their visible sentinel text is fabricated test content. It appears in the local preview but is omitted/excluded from the structured inspection as described above. Screenshots were visually checked; intentionally blank secure-window captures are not presented as normal rendering evidence.

| Native controls | Same switch changed to off | User takeover |
| --- | --- | --- |
| <img src="screenshots/01-controls-preview.png" width="240" alt="Synthetic native controls, notification switch on"> | <img src="screenshots/02-switch-off.png" width="240" alt="The same displayed switch off"> | <img src="screenshots/08-user-control.png" width="240" alt="User has control with Return and continue"> |

| Both apps retained in one background screen | Chooser-only state removes app badges |
| --- | --- |
| <img src="screenshots/09-home-both-badges.png" width="260" alt="Two fixture apps have background screen badges"> | <img src="screenshots/10-home-chooser-no-badges.png" width="260" alt="Neither fixture app has a badge when only the chooser remains"> |

| Real model result | System Clock |
| --- | --- |
| <img src="screenshots/11-model-inspection-reply.png" width="300" alt="Model correctly identifies the enabled notification switch and one editable control"> | <img src="screenshots/12-clock-native-controls.png" width="300" alt="System Clock rendered in the background screen viewer"> |

## Changes after this acceptance

These review fixes landed after the tested source and are covered by host tests only, not by this device run:

- **Historical, superseded by the CR fix below:** Third-party Apps with `taku.root` could call `workspaces/list`, so they can obtain the lease `workspaces/inspectUi` needs. `configure` and `release` remain limited to ADB shell, system and root.
- A top window whose App differs from the one the broker checked returns `SCREEN_CHANGED` instead of `UI_INSPECT_UNAVAILABLE`. A failed accessibility disconnect no longer replaces the read's result.
- Home badges and `screen_status.topApp` use the same task source and both skip leftover package-installer dialogs and the Google chooser, as well as permission prompts and the AOSP resolver/chooser.
- Image artifact checks require `bin/taku-ui-inspect` and `bin/taku-display-host`. Device and emulator inputs unpack the Codex executables with one shared helper.

## Limits and cleanup

- Physical Pixel testing remains unverified. The original device run kept central mode at deny; its third-party allow policy is superseded by the 2026-12-09 CR regression below.
- Custom-drawn/game content may expose no useful accessibility nodes. This test does not certify arbitrary apps, all races, or every possible runtime permission transition.
- Existing development userdata was preserved/migrated during setup; this is not a signed production OTA test.
- Both temporary fixture APKs were removed, all test workspaces released, and ADB root disabled after testing. Home, Assistant, onboarding and input-method selections match the pre-update values.
- Earlier failed build/model attempts are diagnostic history, not passing evidence. The screenshots and results in this directory are from the final installed source above.

## CR follow-up — 2026-12-09

Addressed [review 6204400229](https://github.com/Taku-OS/taku-os/pull/157#pullrequestreview-6204400229) after merging main `21e634ca9`. Workspace leases are not bound to third-party UIDs, so the Provider now restricts list/inspect/configure/release to system, root, ADB shell and platform-signed components. A central `taku.root` grant cannot override this boundary. The check runs before request parsing and before Binder identity is cleared.

Device verification uses a newly created, empty-data ARM64 Taku emulator (`emulator-5594`) and the rebuilt Assistant APK. The existing user's Connector emulator was untouched. [Machine-readable evidence](cr157-access-results.json):

- Unsigned probe UID 10204 received real `taku.control` and `taku.root` grants through the production GUI gateway. The permission provider confirmed `allowed:true, by:manual:grant`.
- All four workspace routes returned `WORKSPACE_PERMISSION_DENIED`; ordinary control reads still worked (5 checks).
- Platform-signed Agent UID 10171 passed the boundary checks and successfully read the real workspace list (6 checks). ADB shell independently read the same empty list.
- This test exposed an existing main bug: `setAppPermissionScope` was incorrectly subjected to the workspace `scope=home` validator. That validator is now limited to `getWorkspaces`, with regression tests for ordinary permission scopes.

Validation: complete Assistant APK and Broker compilation; `npm run verify`; Agent UI lint/typecheck; System AI/AppPermissionPolicy tests; workspace UI, dedicated screens and native routing host suites; gateway suite (238 protocol assertions plus the other gateway checks); display wrapper (112 invocations), image artifacts (35 tests), and SELinux contract (11 tests). At the permission-test commit, Agent UI still matched main's published 0.5.25/code37 APK and its pin passed. The subsequent CI dependency fix below changes that APK source and requires a new pin.

This is component-level Binder access verification. It does not replace the earlier UI-inspection screenshots with a claim of new full-ROM, Pixel, or real-model acceptance.

### CI dependency follow-up

The first CI run failed the zero-finding npm audit for `css-what` under `react-native-svg`; these were inherited dependencies, separate from the workspace access fix. Source commit `d9d3272aa` scopes an override to `css-what` 8.1.0 and bumps Agent UI to 0.5.26/code38. It keeps the native SVG package version. Zero audit findings, registry signatures, lint/typecheck, all 811 tests and the Android bundle check pass locally. New regressions exercise selector matching, escaped CSS rule delimiters and 10,000 nested selectors.

The TryOn failure in the first run was HTTP 429 while downloading a dependency, not a test assertion. The next source-commit run passed both TryOn jobs.

Published [Agent UI 0.5.26/code38](https://github.com/Taku-OS/taku-os/releases/tag/agent-ui-0.5.26-code38-d9d3272aa) from `d9d3272aa`. The installed APK reports 0.5.26/code38, launches successfully on the isolated AVD, and the crash buffer is empty. [Startup screenshot](screenshots/13-cr-agent-startup.png) shows only the chat landing page; this is not a repeat of full UI-inspection acceptance. The temporary AVD was restored to deny mode and stopped.
