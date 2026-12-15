# PR #193 merged-main verification — 2026-12-09

Build source: `1e47e33090929434b8ef1a743972e994e07e6cad`, including main `cc8e382ebb06e4ff6d617c899ad8142326630045` (PR #192). Subsequent changes restore security tests, record acceptance and update the APK lock; they do not alter the APK source inputs.

## Review gaps addressed

- **Over-broad secret-scan exception** (`.gitleaks.toml:21`): the original rule accepted a dotted key such as `api.key` with a 64-character hexadecimal value in any `*.lock.json`/`*-lock.json`. It now requires a `system/` source path and one of two reviewed source locks, with whole-line matching. Regression tests retain detection of dotted credential keys, unrelated lock files, non-digest values and extra keys on a line. This is a false-positive filter, not proof that a matching digest is a genuine source hash; the source-lock validators remain necessary.
- **Security regression coverage removed by test pruning:** restored main's negative cases for unsigned AVB roots, certificate changes, missing Notebook/default-permission files, branding mismatch, missing weather, stale audio bridge, OTA input boundaries and the screen-owner capability declaration. Kept the modified native dependency downloader's checksum/offline tests and main's System AI observer and exported-component checks.

No new Android Provider/Gateway/Broker access entry point is introduced by the remaining runtime diff. Feed schema reuse keeps the same strict schema and binding checks. The event-store budget constructor is package-private; production callers retain the default budget and no remote input controls it. Existing UID gates are unchanged and were rechecked on the rebuilt components.

## CI and test scope

The latest implementation uses one agent-app job with parallel commands, Bun 1.4.5, fixed-version npm installation with scripts disabled, read-only workflow permissions, SHA-pinned actions and checksum-verified download caches. Branch runs may cancel older branch runs; main runs are retained.

Try-on CI now covers the OS-facing API, credential, manifest and preview boundaries. Full Try-on APK/RTC validation and many source-text/fixture-only assertions were removed by this PR; this is a coverage change, not a claim that no tests were removed. The security negative cases listed above are retained.

- Full `npm run verify`: **62 commands pass**, including the restored security tests.
- App: **766 tests**, typecheck and lint pass using the CI-matched Bun version; dependency audit reports zero findings/waivers.
- Secret-scan regression: **12 tests pass**, using the CI scanner.
- Download retry/mirror: **7 tests pass**; native dependency checksum/offline tests pass.
- Proactive host suites: **121 + 67 + 120 + 189 + 20 checks pass**; Try-on OS boundary host suites pass.
- Agent/Home release APK builds locally; Assistant and Broker compile with **0 missing Android API references**.
- Source commit's remote checks: **17/17 successful** before the final documentation/test-restoration/pin commit; final-head checks must also pass before merge.

## Isolated emulator acceptance

Only `Taku_PR185_Verify` (`emulator-5594`, ARM64, hardware GPU) was used. Agent/Home **0.5.28 / code40** and the rebuilt Assistant were installed; the matching Broker was temporarily bind-mounted for this disposable boot. The user's Connector emulator was left untouched.

- Synthetic Feed card published through `content://org.agentos.agent.home-feed` → `feed/publish`, then read through `feed/get`: three repeated rows match the supplied state and render in Home.
- Unsigned UID **10204** receives explicit manual `taku.control` and `taku.root` grants; both effective grants are verified. Card/Feed boundary probe: **30 passes**; shortcut/recording/workspace probe: **46 passes**.
- Platform-signed Agent UID **10171**: card probe **29 passes**, shortcut probe **44 passes**.
- Permission mode restored to `deny`. No account, real conversation, external write or live model request was used.

[Feed API receipt](device-feed-repeat.json), [UID boundary receipts](device-boundaries.json).

![Three repeated rows rendered by the release APK on the emulator](feed-repeat.png)

This is component regression coverage, not a full ROM, physical-device or live-model acceptance result.

## Published APK and pin

Release: [Agent 0.5.28 / code40](https://github.com/Taku-OS/taku-os/releases/tag/agent-ui-0.5.28-code40-1e47e3309).

- Asset: `TakuAgent-0.5.28-code40-arm64.apk`.
- Source: `1e47e33090929434b8ef1a743972e994e07e6cad`.
- SHA-256: `20976802d42c345e4a7cc7e077bcd0d0b2e07ed4937339ee0cf5920fa924066c`.
- Source lock: `image/runtime-assets.lock.json`. [Publication receipt](published-apk.json).

The release was downloaded again and its bytes matched the local tested APK. GitHub reports `immutable: false`; the repository lock enforces the exact SHA-256, and this unique source-qualified tag/asset must not be replaced.

The pin is updated because Feed runtime code and the app toolchain inputs changed. No cloud build was necessary.
