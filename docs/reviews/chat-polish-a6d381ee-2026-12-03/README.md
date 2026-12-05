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

## Dark-mode interaction gallery

Captured on the installed `a6d381ee1` native build. These are unretouched emulator screenshots. One short travel-planning request produced the completed reply; its long-press menu and quote were exercised, then the reply was pinned through the UI and opened from Panels. The quote was not sent and the temporary quote draft was cleared. The community plugin list was allowed to finish loading. Panel previews retain their own page/card styling inside the dark app.

### Completed travel task

![Completed travel task](task-completed.png)

### Long-press reply actions

![Long-press reply actions](reply-actions.png)

### Quote in the composer

![Quote in the composer](quote-composer.png)

### Panels overview

![Panels overview](panels-overview.png)

### Travel reply pinned as a Panel

![Travel reply pinned as a Panel](travel-panel.png)

### Community Plugins

![Community Plugins](plugins.png)

## Earlier acceptance on this branch

Issue #131's six original cases passed on `9c6352a2f`: F01 readable completed-task summaries/quotes, F02 clean historical and new quote previews, F04 historical image thumbnail/full viewer, V03 short Stop button and actual task cancellation, F03 Markdown/plain HTTPS links opening the browser, and V04 Bot badge sizing. These are earlier device results, not a claim that all six were rerun on `a6d381ee1`.

The additional R01 header-overlap finding is resolved by the latest targeted recheck above. R02 (Bot stays working under an open sidebar) has a source fix in `343beff63` and passing host tests, but its live completion transition has not been rerun on the latest APK.

## Limits and release verification

- No physical-device or full-ROM verification in this acceptance round.
- The screenshot follow-up exercised the quote composer, Panel list/detail and Plugins list on the latest installed build. This is not exhaustive coverage of their operations or the pinned-task strip.
- The earlier Assistant/broker deployment remains on the emulator; the latest targeted update replaced only TakuAgent. The broker override is temporary and needs redeployment after a reboot.
- The original APK lock failure is resolved: TakuAgent **0.5.20 (32)** was rebuilt from `ac24231724952cd0938dfb624ab401dfb3e16503`, published as [agent-ui-0.5.20-code32-ac242317](https://github.com/Taku-OS/taku-os/releases/tag/agent-ui-0.5.20-code32-ac242317), and pinned in `image/runtime-assets.lock.json`.
- Release verification: native release build, typecheck and lint passed; APK identity/signature validation passed with the existing platform development certificate. The exact APK installed over the previous version on `emulator-5596`; the existing travel conversation rendered, and data/input-method/appearance settings were preserved.
- The standard asset-fetch script downloaded the release into an empty cache. The remote, local and installed APKs all match SHA-256 `5347b8e85f89709cd84c48574533fc00599aadaa5e9705b7f23ef525e24eb579` (65,569,379 bytes). `python3 image/agent_ui.py check` passes. See [release verification receipt](release-verification.json).
- The release differs from the screenshot-tested app source only by the version bump; this delivery smoke check does not replace the earlier scenario-level acceptance or claim a new full-ROM build.
