# PR #140 merged-main verification

Base: main `04359dec3`; reviewed branch head `8dc98fd4`; build source `da528bb1` (APK code inputs match `011ab708`; the subsequent commit adds Try-On contract coverage to the source lock).

## CR resolution

All ten previous comments have code fixes in the merged branch: navigation opens without waiting for capture; reference encoding runs independently of the gateway; closeEntry ends the invocation; a new invocation clears the old attempt; stale cancellation is checked before clearing; API confirmation returns USER_CONFIRMATION_REQUIRED; exact TTL boundaries use `<`; intercepted typed drafts are cleared by revision; UI and Island share state labels; Island availability is evaluated once per request off the main thread. Character host tests pass (8), and the manually executed Island policy checks pass (163).

## Additional security fix

The new Character methods were trusted-only, but general Home methods still accepted ordinary app scope grants. `assistant/get` with content=true could disclose the fresh reference ID and confirmation state; dismiss/reset and other global session commands could interfere with the same user's session. `HomeAssistantProvider.call` now requires trusted identity for all methods, retaining only the existing authenticated system-gesture delivery path. Permissions are checked before session dispatch and identity clearing. Root/control scope grants do not establish session ownership.

Actual isolated emulator `emulator-5594`: ordinary UID 10204 with both grants verified is denied for get/request/confirm/cancel. Platform-signed Agent UID 10171 reaches those paths, and confirm still returns USER_CONFIRMATION_REQUIRED (4 checks per identity). No camera, model call or external account operation was performed. [Grants](grants.txt), [untrusted](untrusted.txt), [trusted](trusted.txt).

## Build, CI and pin

- Merged latest main and regenerated the combined Island patch/source manifest hashes.
- Removed newly added Character assertions from the automatic Island suite; ran them manually. Character host script remains manual and is not wired into CI.
- npm run verify: all 62 commands passed. App typecheck, lint and dependency audit passed. Of 766 app tests, one Markdown stress test exceeded its 5-second limit during parallel native compilation; the isolated rerun passed all 13 tests in that file.
- Full ARM64 Agent release APK built locally and installed successfully. Version 0.5.29 / code 41; SHA-256 3601c293a4a57e6d5e05e0b8fcf67bfce3a115718d08243d870b8ee62092155c.
- Published source-qualified release agent-ui-0.5.29-code41-da528bb1; downloaded bytes verified identical before pinning. Added system/tryon/contract/ to source lock inputs because Home now compiles that directory.

## Limits

Real TikTok invocation, cloud preview and camera/RTC end-to-end acceptance were not rerun. The SystemUI patch and user-only action guard were checked on host; the complete SystemUI/ROM image was not rebuilt. Existing images without the new protected Island capability use the app confirmation fallback. User emulator emulator-5582 was untouched.
