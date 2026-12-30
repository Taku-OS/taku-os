# Local recording

Open **Local recording** on an ARM64 Taku OS build with Taku Audio. Grant
microphone, notification and phone state access. Granting access never starts
capture. Tap **Start recording**, inform everyone nearby and confirm only if
everyone agrees. Resume requires fresh confirmation.

Start or resume while unlocked, outside a call. Once receiving audio, the
same session continues across screen off, lock, ringing, phone and VoIP calls.
Tell everyone on the call too. Speaker sound can reach the microphone.
This uses only MIC, with the platform concurrent recording bypass permission.
It never selects call audio, changes mode or routing, or requests audio focus.
Whether a particular device and route deliver useful samples requires testing.

Tap **Stop** on the SystemUI indicator, including while locked. Anyone holding
the device can stop capture. The indicator is separate from island ranking
and notification previews. It requires the matching SystemUI image. It shows
only state and a per-session stop control. The recorder waits for SystemUI
before opening the mic. Loss of the indicator for four seconds ends capture.
Dismissing the ongoing notification also stops capture. Use the app or the
notification to pause. A new confirmation is required after stopping.

Live has priority. A public Live foreground notice or active Taku Audio
capture interrupts local recording. Switching users, system microphone mute,
loss of permission, notification access or voice policy, and persistent
non-call microphone contention also end the session. Unlocking or ending
a call never starts the recorder.

## Microphone handoff

Hey Taku is unavailable while recording. If the signed Taku Audio provider
reports that the keyword listener is listening, request a pause and wait up
to one second for the microphone to be free. Leave an existing pause, stop
or disabled setting alone. If handoff fails, explain that recording could not
start. A separate failure message covers missing or silent input.

After opening the microphone, allow one second for Android to report our
session as the sole unsilenced client. Discard the queued audio. Release our
temporary pause as soon as the session is confirmed. The engine's normal
`WakeYield` policy keeps keyword capture off while another recorder is active
and permits it again after release, subject to user and call settings. Retry
restoration on exit if the handoff did not finish. If the process dies between
the engine's persisted pause and the resume request, or the engine cannot be
reached for restoration, the user may need to resume Hey Taku in Voice settings.

Only show **Recording** after a fresh read returns nonzero PCM, with safety
checks on both sides. This is a signal check, not speech detection. No usable
signal within two seconds ends the attempt. The startup probe is not saved.

## Signal gaps

After startup, a silenced or missing session or input route change invalidates
the current block. Two seconds of zero PCM or no new signal also mark a gap
from the last good block. An independent timer covers a stalled read. The
indicator and status API report missing input while the session remains
stoppable. Discard queued input and require two fresh nonzero blocks on a
stable route before reporting recovery. Never reopen the microphone on a
route transition. A read error ends the session.

Saved clips show their duration and adjacent gaps. A gap splits clips.
Timing uses elapsed time for gaps and sample counts for audio. These are
estimates during scheduling delays. No audio file is created for a gap.
If there was no usable audio after the initial probe, stopping during a gap
reports that nothing was saved.

## Storage and access

This APK has a separate UID, no Internet or routing permission, no backup,
no shared storage and no exported recording service. It has no transcription,
cloud connection, Live recall, Memory integration, player or export.
The control provider accepts only trusted status and stop requests. See the
[on-device voice guide](../assistant/assets/skills/taku-open-access/references/voice.md#local-recording).
No request can start or resume capture without the user's confirmation.

Each private mono 16 kHz WAV clip lasts at most one minute. Stop or pause
saves the checked part. Interruption or process death can lose the incomplete
minute. At 500 MiB or 320 clips the oldest completed clips are evicted first.
This is about 4.5 hours at full clip length, not a fixed expiration time.

While unlocked and stopped, choose **Delete** beside a timestamp and confirm.
Deletion and rotation retire the entire clip directory together, then remove
its files. On error the app warns that files may still be present. Cleanup
retries on the next store access. Persistent failure can prevent further store
operations. Nothing here migrates or erases data from other applications.

## Verification

Run `bash system/local-recording/test-host.sh` with the project's Android SDK,
JDK and Kotlin compiler. The host suite compiles the production Java against
Android stand-ins and the real keyword policy. It uses synthetic bytes and
temporary directories. No microphone or device is involved. Verify notification
visibility, permission revocation, phone and VoIP transitions, delayed session
registration, lock, user switches and keyword handoff on an isolated device
before release.
