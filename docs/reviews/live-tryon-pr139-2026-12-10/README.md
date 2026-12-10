# PR #139 merged-main review

Reviewed upstream head `eacea1bfb` with main `a86c62344`. This record separates source review, local checks and device acceptance.

## Previous CR

All ten comments on review commit `f950f63b7` have corresponding code fixes, checked in the merged tree:

| Finding | Current behavior / verification |
| --- | --- |
| Transient reminder failures revoke approval | Only not_authorized revokes approval; event rejection and registration failure are handled separately. Reminder host checks pass. |
| Redemption accepts an obsolete LIVE room | Fresh accessibility read binds source package, window and presenter; wrong room consumes/rejects admission. Admission and window host checks pass. |
| Garment readable before redemption | No grant in openDirect; redemption grants both JPEGs and binds reader UID. Provider requires exact URI grant and reader identity. |
| Settings steals reminder callbacks | Settings uses subscribe=false; disconnect removes only peers with the same messenger. |
| Empty cancel dismisses invitation | Returns no_active_attempt; verified on emulator. |
| Timeout returns failure after action starts | Queued work can be abandoned; started work waits for its actual result. MainThreadRequest host checks pass. |
| Wall-clock rollback extends cooldown | Same-boot elapsed clock; future/invalid timestamps do not extend cooldown. History and prompt checks pass. |
| Duplicate admission TTL | Uses LiveTryOnContract.ADMISSION_TTL_MS. |
| Shared host dependency cache race | Each suite uses mktemp; JSON dependency is hash checked. No new LIVE suite runs in CI. |
| Dead code and unused state | Removed LiveFrameWindow.read, encodeProduct, lastAcceptedReceiptAt and redundant capture branches/fields. |

## Security gap fixed in this review

`ObserverProvider.call` previously delegated to AgentAccess, accepting ordinary apps with taku.control. That exposed the user's global LIVE state and allowed configuring recognition, selecting a retained frame, starting or cancelling another session. Scope grants do not establish resource ownership.

All six global controls now require UID 0/1000/2000, the component itself, or a platform-signed caller, before parsing or dispatch. The separate redeem entry still requires the installed Try-On UID, signing identity, one-use admission and current LIVE identity. References remain private, exact-URI, read-only, expiring and bound to the redeemed UID. Proactivity register/inspect/event/disconnect derive package from Message.sendingUid and use package-prefixed registry keys with signer checks; the new subscribe flag cannot select another package's key.

## Merge and CI

- Resolved the sole textual conflict in image/taku.mk by retaining main's compatibility entry and moving the optional LIVE package block into image/devices/tokay/product.mk. Preserved hardened defaults and debug-only opt-in.
- Removed the added live-tryon CI job, automatic test-prompts invocation from check:proactivity, and the added LIVE product test from the automatic core suite. Manual LIVE/Pixel/prompt commands remain available.
- Kept the existing main export audit, updated its registry and expected count for the newly audited provider. The initial merged check caught the stale count (29 versus 30); the corrected audit passes.
- Agent APK source check passes unchanged: version 0.5.28/code 40, source 1e47e3309, SHA-256 20976802d42c345e4a7cc7e077bcd0d0b2e07ed4937339ee0cf5920fa924066c. No new Agent APK pin is needed. The changed Observer and Proactivity APKs were compiled locally and installed separately.

## Validation

- npm run verify: 61 of 62 commands passed initially; the export-count failure was corrected and that check rerun successfully.
- Manual check:live-tryon (including Pixel compatibility) and proactivity/test-prompts.sh passed; prompt suite reports 38 assertions.
- Both full Android component APK builds passed with SDK 37.0.
- Optional product expansion passed for user/userdebug/eng, flag off/on, and duplicate Try-On opt-in.
- Isolated ARM64 Taku emulator emulator-5594: all three API-configured switches appeared enabled in GUI; turning each off in GUI returned false through the API.
- Real ordinary probe UID 10204 was explicitly granted both taku.control and taku.root. All six controls still rejected it with permission_denied. Invalid redemption returned invalid_admission (7 checks).
- Platform-signed Agent UID 10171 reached all six controls; invalid redemption remained rejected (7 checks).
- Service-connected error paths: disabled, no_active_attempt, invalid_setting, source_outside_tiktok and invalid_admission. Final counters: zero captures, model calls and handoffs.
- Permission grants and accessibility setup are restored after testing. User emulator emulator-5582 was not modified.

![Agent-configured switches shown in GUI](settings-enabled.png)
![GUI switches restored off](settings-disabled.png)

Evidence: [explicit grants](grants.log), [untrusted UID](untrusted.log), [trusted UID](trusted.log), [GUI to API](gui-to-api.log), [error paths and counters](device-results.log).

## Limits

No real TikTok LIVE room, paid model recognition, front-camera/RTC round trip or full ROM/Soong build was run here. Host fixtures cover room changes, admission replay/TTL, reminder subscriptions and timeout boundaries; those are not a claim of end-to-end LIVE acceptance. The feature remains optional and disabled by default.
