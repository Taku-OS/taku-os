# Chat Polish emulator acceptance

Tested native APK source: `a6d381ee180da9f5c68ea6585ba860e791039187`, `vela/chat-polish`.
Device: Android 17 ARM64, `Taku_PR27_Fresh`, `emulator-5596`, 1080 × 2424 at 420 dpi. TakuAgent 0.5.19 (31).

## Latest targeted recheck

The Agent APK was rebuilt locally, including `:taku-agent-bridge:compileReleaseKotlin`, and installed without clearing data. Installed APK SHA-256 matches the built artifact: `3695bbe85a0b7a5666ce80515f060f874f38fb36f8537855766c0dce88892897`.

- PASS: light and dark chat text blurs and fades beneath the title/status area and composer.
- PASS: light and dark sidebar list content blurs at the top and beneath search.
- PASS: the effect survives scrolling and closing/reopening the sidebar.
- PASS: native build, typecheck, lint, all 657 Agent app tests (including the three Bot-state tests), structure checks and `git diff --check`.
- The emulator was restored to light appearance with the original Taku keyboard. No model requests were sent in this targeted recheck.

| Dark chat after reopening the sidebar | Dark sidebar during scroll |
| --- | --- |
| ![Dark chat](dark-chat.png) | ![Dark sidebar](dark-sidebar.png) |

![Before and after the light-mode blur fix](blur-before-after.png)

## Earlier acceptance on this branch

Issue #131's six original cases passed on `9c6352a2f`: F01 readable completed-task summaries/quotes, F02 clean historical and new quote previews, F04 historical image thumbnail/full viewer, V03 short Stop button and actual task cancellation, F03 Markdown/plain HTTPS links opening the browser, and V04 Bot badge sizing. These are earlier device results, not a claim that all six were rerun on `a6d381ee1`.

The additional R01 header-overlap finding is resolved by the latest targeted recheck above. R02 (Bot stays working under an open sidebar) has a source fix in `343beff63` and passing host tests, but its live completion transition has not been rerun on the latest APK.

## Limits and merge prerequisite

- No physical-device or full-ROM verification in this acceptance round.
- Plugins, Panels and the pinned task strip share the blur view, but were not individually exercised in the latest targeted recheck.
- The earlier Assistant/broker deployment remains on the emulator; the latest targeted update replaced only TakuAgent. The broker override is temporary and needs redeployment after a reboot.
- `python3 image/agent_ui.py check` currently fails: `TakuAgent build source file set differs from pinned APK`. The tested local APK has not been published/re-pinned. Update the distributable APK and source lock before merging for ROM builds.
