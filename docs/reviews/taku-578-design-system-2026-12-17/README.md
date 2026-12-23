# TAKU-578 design system · second emulator acceptance (2026-12-17)

Branch `vela/578-design-system` at `21bf32679`, on an isolated ARM64 emulator (Android 17 / API 37,
1080 × 2424, 420 dpi) with TakuAgent 0.5.53 (66) and Assistant 20261207-assistant (83) built from
it. The full report, with every screenshot, is the acceptance comment on TAKU-578 in Linear.

| Item | Result |
| --- | --- |
| Native popup menu (`TakuPopupMenu.show`) with cross-window blur on | **Failed**: the labels behind showed through the menu in both themes |
| Preview links `taku-agent://components?design=light|dark` and the status bar | Passed |
| React Native components (8 Figma frames) | Passed |
| Android native components called from Java | Passed, apart from the menu above |

## The menu

`show` opened the menu in a `TYPE_APPLICATION_PANEL` window and asked that window to blur what is
behind it. On this emulator the blur did not take effect although `wm disable-blur` reported it
supported and on, so the translucent popup surface let the settings list read through:

| Panel window, blur on (failed) | Same content in the host's window (clear) |
| --- | --- |
| ![Light: Share over Main assistant](screenshots/menu-panel-window-light.png) | ![Light: same-window menu](screenshots/menu-same-window-light.png) |
| ![Dark: Delete over Voice replies](screenshots/menu-panel-window-dark.png) | ![Dark: same-window menu](screenshots/menu-same-window-dark.png) |

The fix (`e02f006db`) places the menu in the anchor's own window, where the liquid glass frosts what
is behind it, and keeps a panel window only for a root that cannot hold the menu, with an opaque
surface. The surface is translucent only where the glass frosts (`TakuPopupMenu.frosted`). It has
not yet been run on the emulator.

## Passed items

| Glass preview, light | Safe area after scrolling, dark | Native settings, light | Native dialog, blurred backdrop |
| --- | --- | --- | --- |
| ![](screenshots/preview-glass-light.png) | ![](screenshots/preview-safe-area-dark.png) | ![](screenshots/native-settings-light.png) | ![](screenshots/native-dialog-blur.png) |
