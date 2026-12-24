# PR 339 device review, 2026-12-23

Verified on a fresh, disposable Android 36 default arm64 AVD (`emulator-5562`,
720 × 1600, 280 dpi, two cores, 2560 MB RAM). Hardware GPU boots had failed on
this host, so the successful run used SwiftShader with Vulkan disabled. The
guest was in airplane mode with Wi-Fi and mobile data disabled. This checks
rendering and accessibility on the Android guest. No microphone, call, model,
account, physical device, or full Taku ROM was involved.

## Dictation, P2

The temporary local-only route rendered the production `DictationBar` three
times per theme with these synthetic inputs:

- Empty transcript and `Listening…` placeholder.
- `This is a long English dictated transcript containing several complete words. The newest words stay visible: END CLEAR.`
- `这是一段很长的中文听写文本，用来验证左侧裁剪渐变和最新输入文字的完整显示。末尾清晰可见。`

Both [dark](dictation-dark.png) and [light](dictation-light.png) captures show
the complete short placeholder without an edge fade. Both overflowing
transcripts fade only at the clipped leading edge, while `END CLEAR.` and
`末尾清晰可见。` remain fully visible at the trailing edge. Screenshots were
captured after touching an empty area of the fixture to leave keyboard-focus mode.

## Retry and Cancel, P3

[Dark prompt](prompt-dark-cancel.png) · [Light prompt](prompt-light-retry.png)

Initial device inspection of `af25791f8` showed each clickable `android.view.View`
as a separate parent of a text label and an unlabeled, non-clickable Button
node. Moving `Role.Button` into `clickable` alone still produced that split
tree on this guest. `TakuButton` now clears redundant descendant semantics and
sets its visible text and Button role together on the actionable node, while
preserving the outer clickable/keyboard handling.

Android UIAutomator reported each action as one `android.widget.Button` with
exact matching `text`, `clickable=true`, `enabled=true` and `focusable=true`.
Each selected Button had `focused=true` after Tab navigation. Enter invoked
the corresponding fixture callback in all four cases:

| Theme | Keyboard-focused button | Callback result |
|---|---|---|
| Dark | Cancel | [Cancel activated](activated-dark-cancel.png) |
| Dark | Retry | Retry activated |
| Light | Cancel | Cancel activated |
| Light | Retry | [Retry activated](activated-light-retry.png) |

The [disabled TakuButton probe](disabled-button.png) also reported
`android.widget.Button`, `text=Disabled action`, `enabled=false`, and
`focusable=false`. Tapping it and attempting Tab/Enter left the label unchanged
without invoking its callback. The Android accessibility role was inspected via
UIAutomator. Spoken TalkBack audio was not recorded.

## Reproduction

Use a scratch-only review route with the real `DictationBar`, the inputs above,
fixed level samples `[0.1, 0.5, 0.2, 0.6, 0.3, 0.4]`, `finishing=false`, and
an inert stop callback. Render within a composer-coloured horizontal row and
set the actual chat theme with `applyChatAppearance`. For the native fixture,
temporarily expose `LiveOpenScreen` to a local-only Activity in the same
package, render it with `showPrompt=true` and `TakuTheme(dark = isSystemInDarkTheme())`,
and display distinct markers on Cancel and Retry callbacks. The disabled probe
renders `TakuButton("Disabled action", onClick = { ... }, enabled = false)`.

Build the temporary signed release fixture APK with `:app:assembleRelease`,
using `-PreactNativeArchitectures=arm64-v8a -Pandroid.enableMinifyInReleaseBuilds=false -Pandroid.enableShrinkResourcesInReleaseBuilds=false`.
The temporary review-only route, Activity, manifest entry, and function
visibility adjustment were all removed afterward.

```sh
adb -s emulator-5562 shell cmd connectivity airplane-mode enable
adb -s emulator-5562 shell svc wifi disable
adb -s emulator-5562 shell svc data disable
adb -s emulator-5562 shell settings put secure taku_chat_appearance dark
adb -s emulator-5562 shell cmd uimode night yes
adb -s emulator-5562 shell am start -W -a android.intent.action.VIEW \
  -d 'taku-agent://pr-review-fixture?theme=dark' -n org.agentos.agent/.MainActivity
adb -s emulator-5562 shell input tap 350 1150
adb -s emulator-5562 exec-out screencap -p > dictation-dark.png
adb -s emulator-5562 shell am start -W -n \
  org.agentos.agent/org.agentos.agent.home.island.LiveOpenReviewFixtureActivity
adb -s emulator-5562 shell uiautomator dump /sdcard/pr339-ui.xml
adb -s emulator-5562 shell input keyevent KEYCODE_TAB
adb -s emulator-5562 shell uiautomator dump /sdcard/pr339-ui.xml
adb -s emulator-5562 exec-out cat /sdcard/pr339-ui.xml
# Repeat Tab and dump until the intended labeled Button has focused=true.
adb -s emulator-5562 shell input keyevent KEYCODE_ENTER
```

Repeat with `taku_chat_appearance=light`, URL `theme=light`, and `cmd uimode night no`.
Force-stop the fixture app between runs. The design-system JUnit suite (two
tests), Live Island host suite, Live Talk host suite, TypeScript, focused
fixture ESLint, and signed fixture release build also passed.
