# Pending keyboard patch

`0003-settings-provider.patch` moves AI reply suggestions to Taku Agent's Settings › Keyboard
(TAKU-581): it adds `AiRepliesSettingsProvider` (`content://org.agentos.inputmethod.ai-replies`
`settings`, `read` and `configure`, for root, system, shell and platform-signed callers) and makes
`AiRepliesSettingsActivity` forward to Settings › Keyboard.

It is not under `patches/` yet because the ROM keyboard is a pinned APK signed by the key owner
(`rom-input-lock.json`), which Nightly does not rebuild. Until the next keyboard release, Settings ›
Keyboard says the keyboard needs an update and links to its existing page.

For that release:

1. Move the file to `patches/0003-settings-provider.patch` (it applies on top of 0001 and 0002).
2. Add to `source-lock.json` `patchedFiles`:
   - `app/src/main/AndroidManifest.xml`: `d01cf76524404a2471bc016241ae27a7d0a294489d5a945d66dfda1248868516`
   - `app/src/main/java/org/fcitx/fcitx5/android/input/ai/AiRepliesSettingsActivity.kt`: `6872fcc4407bd9854f03a8573ba4b9a0f0f2baf038f3c68e1be06f2adfb5c841`
   - `app/src/main/java/org/fcitx/fcitx5/android/input/ai/AiRepliesSettingsProvider.kt`: `466121988fb12c108aa8125cdc2d0cea9bc0fbef8e1e0288b65a39962594582c`
3. Build, sign with the original IME certificate and refresh `rom-input-lock.json` as `ROM.md` describes.
