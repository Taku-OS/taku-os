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

## Version 4 with engine 8, opt-in trial

On the journal day page, tap 正在聽 → 說話人 · 本機試用 → 建立我的聲紋.
The shortcut opens the latest talk on the displayed day that contains at
least 30 s of eligible audio. It starts with nothing selected. To pick a
specific conversation open its 逐字稿 → 辨識我的聲音 · 未啟用.

This uses retained clips. There is no live 30-second microphone prompt.
For fresh examples, speak alone in one conversation for several 4–6 s
phrases separated by quiet pauses. Allow time for sync. Only linked,
non-media ambient speech clips of 3 s to under 8 s qualify. Select your
own solo clips in order just until the total reaches 30 s. Tap 下一步,
check 確認這些原音只有我說話 and choose 建立並啟用 to enrol. The first 30 s
form one encrypted local profile.
No speaker features run before enrolment. Remove from the listening sheet
with 移除我的聲紋. Both the enrolment sample selection and the match action
use the same journal and engine validation as the [Agent commands](../assistant/assets/skills/taku-open-access/SKILL.md#隨記-v4-and-engine-v8-speaker-trial).

The background worker checks new closed talks at unlocked sync, at most once
per minute, over the current import horizon. Calls show unambiguous sides.
Tap 重新辨識本段 to process older retained audio. On closed ambient talks up to five minutes
long, 含匿名分組 also tries to find repeated speakers. This is a slow,
optional whole-talk pass. Groups can split or merge and may be absent.
Changing membership resets the displayed alias for that group. The plain
owner-only rerun can replace previous automatic groups. Tap a time to mark an unknown
turn manually, or a label to change it or give that speaker a name within
this talk. The local sidecar keys labels by immutable raw ID and checks the
conversation start and enrolment epoch. A new estimate replaces only an
earlier estimate. Explicit unlabelling is a manual decision and survives
recomputation. Missing or deleted audio cannot generate a new estimate.
Removal clears all speaker labels, including manual labels and names.
Search, notes, title/gist generation, text cleanup and audio correction use
the same original inputs as before. No names, speaker decisions or embeddings
are added to those requests. Audio correction, if separately enabled, can
still transmit voices. See [measured limits](../audio-engine/tests/speakers/RESULTS.md).

### Pixel 9 acceptance, engine 8 and journal 4

On 21 December 2026 the previous engine sealed the active span before
replacement. Recording was restored through 开始录音 → 开始. On-device
comparisons of complete raw rows, including metadata, and stored layer and
summary files found no missing or changed entries. There were 1,391 raw
lines, 1,371 with segment IDs, 440 with model provenance, 29 layer files
and 20 summaries both before and after installation. No journal contents
left the phone. Taku Live remained bound at the post-install checks.

Over 1,216 s all 64 samples showed active, unsilenced speech-only capture.
X-ASR reported 39 nonempty and four empty decodes. No configuration failures,
decoder failures, drops or thermal deferrals were observed. The phone read
`retention=cap`, with cloud audio, calls and speaker enrolment disabled.
No voice samples were selected. The enrolment shortcut, unchecked selection
list and confirmation prompt were verified on an isolated emulator with
public audio. Fresh preferences returned cap and an explicit days → cap
round trip restored the same value displayed on the listening sheet.

### Pixel v8 and journal v4 rollback

The exact displaced engine v7 and journal v3 binaries are
`system/audio-engine/out/before8-audio.apk` and
`system/audio-engine/out/before8-suiji.apk`. Use the same-code copies
below on a phone that blocks downgrades. The version codes are 8 and 4
and the version names are 0.7.0 and 0.3. Signer, alignment and payload
checks passed. An isolated Android 36 emulator accepted both copies over
v8/v4 and retained all 22 public fixture lines and the explicit cap policy.

Use only for an approved rollback while unlocked and idle. Coordinate
with other installers. Do not clear data. Journal v3 understands the raw
provenance and text layers. Speaker settings require v4. If the owner
enrolled after installation, ask whether to remove the profile before
reverting. A package update does not erase private data.

From the repository root, run in a shell that stops on errors. The
install check reads Android's active session list before each replacement.

```sh
set -e
pixel() { "$HOME/Library/Android/sdk/platform-tools/adb" -s 48020DLAQ006XF "$@"; }
ready_for_install() {
  pixel shell dumpsys trust | grep -q 'deviceLocked=0'
  pixel shell 'dumpsys package | sed -n "/^Active install sessions:/,/^Finalized install sessions:/p"' |
    awk '/^Active install sessions:/{a=1;next} /^Finalized install sessions:/{b=1;exit} NF{busy=1} END{exit !(a&&b&&!busy)}'
}
out=system/audio-engine/out
uri=content://org.agentos.audio.open-access
ready_for_install
pixel install --no-incremental -r "$out/suiji-v3-code4.apk"
ready_for_install
pixel shell content call --uri "$uri" --method recording/stop
pixel shell content call --uri "$uri" --method recording/status
```

Repeat the status read until enabled and finishing are both false to seal
the current span. Keep the phone unlocked. If an install is blocked or
fails after stopping, restart the existing engine through consent.

```sh
ready_for_install
pixel install --no-incremental -r "$out/audio-v7-code8.apk"
pixel shell content call --uri "$uri" --method recording/start
```

On the phone tap 开始录音 and then 开始. Confirm recording and speechOnly
are true, silenced is false, and the explicit retention setting remains cap
with enabled and calls false.

```sh
pixel shell content call --uri "$uri" --method recording/status
pixel shell content call --uri content://org.agentos.suiji --method correction
pixel shell 'dumpsys accessibility | sed -n "/Bound services:/,/Enabled services:/p" | grep -o "label=Taku Live"'
```

## Version 3 with engine 7

The Pixel v6 deployment and exact v5 rollback
are in the [engine README](../audio-engine/README.md#pixel-update-and-binary-rollback-from-v5).
The v6 field run on 21 December had 64 active, unsilenced samples over
1,211 seconds, 28 nonempty decodes, eight blanks, no queue drops,
exceptions, configuration failures or observed thermal deferrals.
The checked 16 new utterances matched the journal exactly, all with
punctuation. Chinese dictation reported available after starting its host.

### Pixel 9 acceptance, 21 December 2026

Engine 7 and journal 3 were installed and the engine consent flow restored
recording. All 951 original raw lines matched after migration using private
on-device comparisons. 931 linked to a retained older segment. Twenty had
no matching audio, including fourteen beyond the final sealed continuous
file. An interrupted v6 segment is a possible explanation. We cannot
prove their audio existed immediately before the replacement. All 151
already sealed continuous files remained present.

During 1,216 seconds of observation, all 64 status samples showed active,
unsilenced capture. No configuration or decoder failures, queue drops or
thermal deferrals. The 0.2 Silero path retained 123 spans (447.808 s,
2,287,386 bytes). Eighteen sample intervals showed no storage increase.
There were 78 nonempty X-ASR results, 45 blanks, and 1,029 journal lines
at the end. All 78 new lines had the segment link, offset, time, source
and X-ASR revision. The day and script screens opened in both themes.
Checks used screen state and view counts with no screenshots or visual
typography review. Playback position advanced at zero gain for both
a retained speech file and a legacy continuous file. Both cloud audio
permissions stayed off and the default deletion policy was unchanged.

### Pixel v7 and journal v3 rollback

The original APK backups are `before7-audio.apk` and `before7-suiji.apk`
in system/audio-engine/out. The local rollback copies keep the installed
version codes 7 and 3, since this phone blocks downgrades. Their manifests
differ from the backups only in versionCode. All other payload entries and
the signer were verified against the installed APKs.

Use an unlocked, idle phone. Preserve v3 journal files privately on the
device first because v2 can read the first four fields but drops newer
provenance on a subsequent save. The following example assumes root adb.
Do not copy the private journal to the workstation. Only replace the two
packages when rollback is explicitly requested.

```sh
pixel() { "$HOME/Library/Android/sdk/platform-tools/adb" -s 48020DLAQ006XF "$@"; }
out=system/audio-engine/out
uri=content://org.agentos.audio.open-access
pixel shell content call --uri content://org.agentos.suiji --method sync
pixel shell 'cd /data/user/0/org.agentos.suiji/files && test ! -e journal-v3-backup && cp -a journal journal-v3-backup'
# Confirm the preceding copy succeeded. Never overwrite a previous backup.
pixel install --no-incremental -r "$out/suiji-v2-code3.apk"
pixel shell content call --uri "$uri" --method recording/stop
pixel shell content call --uri "$uri" --method recording/status
# Wait for enabled=false and finishing=false so the current span is sealed.
pixel install --no-incremental -r "$out/audio-v6-code7.apk"
pixel shell content call --uri "$uri" --method recording/start
# Select 开始录音 and confirm 开始 immediately on the device.
pixel shell content call --uri "$uri" --method recording/status
```

Check recording=true and silenced=false. Restoring the old APKs does not
merge future v2 changes back into a v3 backup. Avoid rolling back the
journal unless necessary. Existing sealed continuous files stay under
the same engine cap after an upgrade. Replacing a running engine interrupts
capture and can lose its current unsealed file. On future upgrades stop
and wait for sealing just before installing the replacement.

## Historical v4 to v5 installation, only at that revision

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

- No microphone permission. Network access is used only for the separately consented cloud features. The engine owns consent, capture,
  source switching and the lock notification. Two read-only rows report
  engine behavior because recording/configure has no switches for them.
- Private credential-encrypted storage uses one atomic JSON file per local
  date. Merge raw lines by SHA-256 of start, end, call flag and exact UTF-8 text.
  Retain text indefinitely, deriving cuts and local excerpts on read.
  Midnight and source changes split days and conversations. Fragments stay
  searchable. The fallback uses the first meaningful words and up to three
  distinct verbatim excerpts, without a generated gist or speaker names.
- Each launch and a best-effort 30-minute job reread up to 24 hours. Foreground
  refresh overlaps the prior 15 minutes. Truncated replies are bisected.
  A locked or sleeping phone cannot sync. Material rotated out before the
  next unlocked read is unrecoverable. A missing transcript need not mean silence.
- No local audio copies. Playback requires an exact retained segment
  and offset. The journal checks the engine on day and line reads.
  Deletion after correction is described below. Segment access and trust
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

The listening sheet's 雲端標題、摘要與逐字稿清理 switch starts off on a fresh installation.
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
can queue a summary and text cleaning requests in groups of up to 16 lines. Foreground checks are every 15 seconds, background
checks are best effort. With no network a future sync can pick up the work.
This text switch sends only a JSON array of utterance texts and instructions, never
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

## Evidence and idle correction

The four old fields remain the prefix of each row. Schema 2 appends
segment ID, offset ms, model, model revision, availability, speech-only
flag and device playback activity. A four-field line stays unknown until
an exact engine match can supply metadata. Loading never guesses the
model or a nearby recording. Raw speech, IDs and notes' zero-based raw
citations are independent of display choices. Notes are digest checked.
A best-effort unlock sync must ingest the line before an idle job can use
it. Old raw text remains searchable even when no audio survives.

One atomic file per accepted layer and raw ID contains the entire aligned
line, model, prompt version, creation time, raw ID, source and time range.
Every sentence in it points to that same one line, with no finer word timing.
Audio results additionally identify the segment, offset, SHA-256 of the
submitted decoded WAV and model confidence. A hash cannot reconstruct audio.
Open 逐字稿 to see the preferred layer. Tap the layer label for the original,
the text for retained audio, or a citation for raw evidence. Search covers
both derived layers and the raw line. Device media activity and suspected
background media are separate, reversible display tags. The player never
uses the nearest segment as a substitute. Re-transcription through the
engine produces separate archive versions, outside the journal's default view.

The listening sheet has two **additional**, initially off controls for
audio and for calls. The latter requires the former and has its own start
time. Turning off audio clears call consent. Enabling audio wraps the same
credential a second time under a dedicated Keystore alias usable with
screen off after first unlock. Disabling, replacing or removing the key
removes access to that copy. Text-only generation retains the unlock gate.
On upgrade an existing text opt-in starts cleaning at first eligible sync.
Audio consent never follows from text consent. A request already sent
cannot be recalled.

Job 2 runs at best every 15 minutes. It reads synced closed conversations
from oldest to newest after two minutes of quiet, including short fragments.
It requires screen off, charging, validated unmetered connectivity and
thermal status below moderate. The signed journal fetches one exact sealed
VAD span in memory, rejects unavailable or near-silent samples and sends
only WAV plus instructions via OpenRouter to Gemini Helium on Google AI
Studio, with fallback disabled and data collection denied. No draft hint.
The request uses the checked network. A durable marker prevents a second
upload even if the response is lost. The job resumes at the next span.
Each local day defaults to USD 1 for audio only. Reserve USD 0.005 per
request before sending, then reconcile to reported cost rounded up to
microdollars. Unknown charges retain the reservation. The estimate assumes
today's prices, 8 seconds or less and 384 output tokens. It cannot enforce
a provider-side billing limit after a price change.

Validation requires a live label, confidence at least 0.90, exact speech
and time mapping, plausible length and ordered overlap. Only punctuation,
case and bounded filler removals pass automatically. Even plausible
homophone edits can change facts. The text prompt includes known terms
but the guard deliberately declines unconstrained lexical changes.
Neither a high confidence nor an accepted match constitutes proof.

By default, corrected and uncorrected audio both stay until the engine
rotates the oldest files under the storage cap (500 MiB by default).
The listening sheet shows 校正費用與原音保留 → 保留至空間上限. The value
is `cap`. No correction-triggered deletion runs with this policy.
An explicit preference survives upgrades. To select cap without changing
either upload permission use the unlocked trusted device shell command

```sh
content call --uri content://org.agentos.suiji --method correction --arg '{"retention":"cap"}'
content call --uri content://org.agentos.suiji --method correction
```

Immediate and days remain available. Days counts from the correction.
For these two policies the journal verifies the link again before deleting
the validated file. Job 3 sweeps hourly on a best effort basis independently
of upload consent, including after upload is disabled.
Policy changes cover existing corrections. All files remain subject to the
engine budget. Uncorrected audio can rotate first. See the
[public measurements and retention estimates](bench/CORRECTION.md).

On an isolated emulator only, use the engine test APK's CorrectionFixture
with ASCEND 153b, 055b, 032b and 071b WAV files under the engine files
directory. Enable the audio option with a dedicated credential and keep
calls off before seeding. Run the instrumentation, sync after one minute,
then turn the screen off and wait until the final span is two minutes old.
Force job 2 with `cmd jobscheduler run -f org.agentos.suiji 2`. Verify
the media and call controls survive, inspect links with lines, and switch
retention to immediate to exercise job 3. Remove the test key. Development
signing and public fixtures only. Never seed or enable this on a user phone.
