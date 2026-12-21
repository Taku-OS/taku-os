# 隨記

Native Android journal for Taku OS. From the repository root, with JDK 21,
Kotlin (tested with 2.5.0), Android SDK platform 37.0 and build-tools 36.0.0,
Python 3 and zip installed, run

```sh
bash system/suiji/build.sh
```

This verifies the pinned public development key and signs
`system/suiji/out/Suiji.apk`. Set ANDROID_SDK_ROOT, JAVA_HOME and TAKU_KOTLINC
for nonstandard installations. Internet is needed to fetch uncached public
test keys. Never use those keys in production. Tests run with
`bash system/suiji/test.sh`. Engine tests run with
`bash system/audio-engine/test.sh`. See [engine ROM inputs](../audio-engine/ROM.md)
for the separate engine build and lock process. For this lock use Kotlin
2.3.20, JDK 21, platform 36, build-tools 36.0.0 and Python 3.12.

## Install and revert

The engine is shared with Live. Replacing it terminates running engine
services. Wait until idle and preserve the exact previous APK before updating.
No flashing, clearing storage or uninstalling system packages.

```sh
adb="$HOME/Library/Android/sdk/platform-tools/adb"
pixel() { "$adb" -s 48020DLAQ006XF "$@"; }
pixel root
pixel wait-for-device
pixel shell content call --uri content://org.agentos.audio.open-access --method recording/status
# Only before the first update, with versionCode 4 installed
pixel pull /system_ext/priv-app/TakuAudioEngine/TakuAudioEngine.apk system/suiji/out/Pixel-v4.apk
python3 system/suiji/build-rollback.py
pixel install --no-incremental -r system/audio-engine/out/TakuAudioEngine.apk
pixel install --no-incremental -r system/suiji/out/Suiji.apk
pixel shell am start -n org.agentos.suiji/.MainActivity
```

The original build c7529b94 pins v4 SHA-256
`1888866bbe5d148d524e641b1673a66f82045a1dd9591e1d4ba1b42afdf80206`.
The ROM packages the same payload with a different whole-file hash.
The Pixel reports ro.debuggable=0. Before installing v5, build the rollback
APK from the original revision using the engine toolchain above. The script
checks each non-signature payload file except AndroidManifest.xml against
the installed v4. It only changes versionCode to 5 so the package manager
can replace the update without a downgrade, uninstall or data loss.
For rollback wait for idle, then run

```sh
pixel install --no-incremental -r system/suiji/out/TakuAudioEngine-v4-code5.apk
pixel shell pm disable-user --user 0 org.agentos.suiji
```

This preserves the journal. Re-enable with
`pixel shell pm enable --user 0 org.agentos.suiji`. V4 supports text but
cannot serve playback. The rollback retains a data-partition APK overlay with versionName 0.4.0 and versionCode 5.

## Journal and privacy

- No microphone permission. Network access is used only for opt-in summaries. The engine owns consent, capture,
  source switching and the lock notification. Two read-only rows report
  engine behavior because recording/configure has no switches for them.
- Private credential-encrypted storage uses one atomic JSON file per local
  date. Merge by utterance start and source, segment ID and event identity.
  Retain text indefinitely, deriving cuts and local excerpts on read.
  Midnight and source changes split days and conversations. Fragments stay
  searchable. The fallback uses the first meaningful words and up to three
  distinct verbatim excerpts, without a generated gist or speaker names.
- Each launch and a best-effort 30-minute job reread up to 24 hours. Foreground
  refresh overlaps the prior 15 minutes. Truncated replies are bisected.
  A locked or sleeping phone cannot sync. Material rotated out before the
  next unlocked read is unrecoverable. A missing transcript need not mean silence.
- No local audio copies. Playback is limited to today's sealed segments under
  24 hours old. The engine rotates by byte budget and can retain audio longer
  or shorter. 隨記 never deletes shared recordings. Segment access and trust
  rules are documented in the [agent reference](../assistant/assets/skills/taku-open-access/SKILL.md).
- No 設為重點 button. The [gateway](../assistant/agent-gateway.md) restricts
  generation to the Agent package. This APK has no gateway permission.
- Search ignores whitespace and case and permits one edit for queries of
  three or more characters. Exact short matches avoid a flood of false hits.

## Titles and gists

The unlocked Pixel 9 returned ML Kit Prompt 1.0.0 status 0 (UNAVAILABLE).
AICore reported error 606 FEATURE_NOT_FOUND for feature 636. The active
package was a production update over a factory stub. This was not the
DOWNLOADABLE state. No local generation model was available to this client.

The listening sheet's 雲端標題與摘要 switch starts off on a fresh installation.
With owner consent, after installing the matching release, provision it with

```sh
python3 system/suiji/provision.py 48020DLAQ006XF
pixel shell "content call --uri content://org.agentos.suiji --method cloud --arg '{\"enabled\":true}'"
pixel shell content call --uri content://org.agentos.suiji --method key/status
```

The helper checks the installed APK hash, reads ~/.config/taku/openrouter-key
and writes only the extracted credential via adb stdin. The app encrypts it
with AES-256-GCM under a dedicated Android Keystore key requiring unlock.
The credential is never returned. To remove it and disable generation use
`pixel shell content call --uri content://org.agentos.suiji --method key/remove`.

Only non-fragment conversations **starting after enablement** qualify.
The first unlocked sync at least 120 seconds after the final utterance
can queue one request. Foreground checks are every 15 seconds, background
checks are best effort. With no network a future sync can pick up the work.
The app sends only a JSON array of utterance texts and instructions, never
audio, timestamps, segment IDs or the rest of the journal. The fixed HTTPS
endpoint is OpenRouter, with Gemini Helium on Google AI Studio (minimal
reasoning; the model rejects reasoning off),
no provider fallback and data_collection set to deny. See the
[synthetic comparison](bench/README.md) for measurement and limitations.

The private summaries directory holds a persistent attempt marker and
a validated title (up to 14 characters), gist (one sentence up to 55
characters), source indices and a digest of the source lines. Failed
attempts, invalid responses, changed lines or oversized input use the
local fallback. There is no automatic resend after an attempt. Turning
the switch off stops new submissions and hides cached summaries. Already
sent requests cannot be recalled. Re-enabling shows matching cached notes
without sending conversations from before or during the disabled period.

## Visual checks

Run `bash system/suiji/build.sh --demo` and install **only on an isolated
emulator**. SuijiDemo.apk uses the same package, separate synthetic files and
simulated controls. Launch with
`adb -s emulator-5674 shell am start -S -n org.agentos.suiji/.MainActivity --es screen day`.
Valid demo screens are first, day, note, script, month, past, search and sheet.
Release builds ignore the extra and set FLAG_SECURE.

| View | Light | Dark |
| --- | --- | --- |
| First run | [Light](docs/light-first.png) | [Dark](docs/dark-first.png) |
| Day | [Light](docs/light-day.png) | [Dark](docs/dark-day.png) |
| Note | [Light](docs/light-note.png) | [Dark](docs/dark-note.png) |
| Transcript | [Light](docs/light-script.png) | [Dark](docs/dark-script.png) |
| Month | [Light](docs/light-month.png) | [Dark](docs/dark-month.png) |
| Earlier day | [Light](docs/light-past.png) | [Dark](docs/dark-past.png) |
| Search | [Light](docs/light-search.png) | [Dark](docs/dark-search.png) |
| Listening | [Light](docs/light-sheet.png) | [Dark](docs/dark-sheet.png) |
| Cloud setting | [Light](docs/light-cloud.png) | [Dark](docs/dark-cloud.png) |

[Lock screen](docs/lock.png) is the actual engine notification on stock
API 36 with silent notifications visible. System styling depends on ROM.
