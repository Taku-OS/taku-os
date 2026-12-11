# Surf and BScreen review — 2026-12-11

## Scope and build

- Branch: `vela/surf-bscreen-fix`.
- Original review: `17109ed4b`; fixed production source: `c5f8b54706761966f81c09b90ee547c92d22c1a4`.
- Isolated AVD: `Taku_Surf_Review_17109ed4`, `emulator-5594`, Android 17 / API 37, ARM64, userdebug. Started through `image/emulator/start.py` with the existing `20261210113000` development image. The user's `emulator-5582` was not changed.
- The rebuilt Surf APK was installed. Assistant and Broker compiled at `17109ed4b` but were not installed; their sources are unchanged by the follow-up fix. This is not full-ROM or BScreen device acceptance.
- Surf APK SHA-256: `62f2a099ad5331d2a400a778c2919a055badad02c93a74f2f187a061940a9841`.

## Confirmed defect and fix

`clear()` previously advanced the generation and cleared memory immediately, but deleted files later on the download pool. A load started after clear could read an old file before deletion and cache it under the new generation. The disk became empty while the old bitmap remained in memory.

The fix deletes the bounded disk cache while holding the same lock as generation changes and disk reads. In-flight requests are grouped by host and generation. Old downloads cannot populate negative results or deliver their bitmap after a clear. Disk-deletion failure is surfaced rather than silently reported as success.

An independent Android test APK compiled the production `SurfFavicons.kt`. A controlled executor replayed an allowed ordering: seed a disk icon, clear, let the new load run before the previously queued deletion, then finish deletion. This is a deterministic device probe, not a claim of reproducing the race by ordinary UI taps. It uses only its own test data.

| Device probe | Before | After |
| --- | --- | --- |
| Old icon restored in memory after clear | true — defect | false — fixed |
| Files remaining after clear | 0 | 0 |
| Save queued before clear rejected | true | true |
| Requests on opposite sides of clear separated | not measured | true |
| 600×600 page icon bounded | 128×128 | 128×128 |
| 520 stored icons | not measured | 512 disk files; 8,257,536 memory bytes, below 8 MiB |
| Clear 512 files | not measured | 7 ms in this run; not a performance guarantee |
| Google / GitHub HTTPS favicon downloads | 32×32 | 32×32 |
| Private address 10.0.2.2 | no icon | no icon |
| Non-platform app: bookmarks/list, history/list, data/clear | PERMISSION_DENIED | PERMISSION_DENIED |

[Raw device result](device-probe-result.json).

## Verification and agent parity

- `bash system/taku-surf/build.sh`: passed, installed and launched on the isolated emulator.
- `npm run verify`: all 62 commands passed after the fix (56.8 seconds).
- `git diff --check`: passed.
- Real Surf home, Google bookmark and history UI rendered. These are product screenshots, separate from the probe.
- ADB shell `content call --uri content://org.taku.surf.open-access --method history/list --arg '{}'` returned the same Google visit shown by the GUI.
- Tapping **Clear history**, then confirming, emptied the history sheet. The same ADB call returned `entries: []`.
- ADB shell `data/clear` returned `status: cleared` on the isolated device.
- The GUI and provider use `SurfBrowser` / `SurfState`; favicon clear is shared by the existing clear operations. No new setting or public method is introduced by the race fix. Existing commands and trusted-only access rules are documented in the Surf README and preinstalled `taku-open-access` skill.

## Screenshots

### Controlled device probe before the fix

![Old icon returned despite empty disk](01-probe-before.png)

### Controlled device probe after the fix

![Old icon no longer returned and cache limits verified](01-device-probe-after.png)

### Rebuilt Surf home

![Surf home with bookmark and recent visit](02-surf-after.png)

### History before and after GUI clear

![History contains the test Google visit](03-history-before-clear.png)

![History is empty after confirmation](04-history-after-clear.png)

## Remaining coverage

- BScreen preview, input, takeover and cross-session behavior require the matching Assistant/Broker deployment and are not marked device-tested here.
- No physical-device or full-ROM build was run. Published APK pins were not changed by this review.
- Explicit-grant third-party probes were not run on-device; the code rejects these browsing-data methods before consulting grants.
- Cross-host redirects, DNS rebinding, proxy-only networks and delayed page-icon callbacks do not have a complete device matrix. The real Android HTTPS downloader did run successfully for the two public hosts above.
- Clearing up to 512 files now happens synchronously under the cache lock. The measured 7 ms is one emulator result; slow-storage behavior is not characterized.
- Existing session/CDP exposure outside the new browsing-data operations is unchanged.

All screenshots contain isolated test data. No accounts, user chats, credentials or signing keys are included. No CI jobs were added.
