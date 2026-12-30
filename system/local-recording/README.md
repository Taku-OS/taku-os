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

Tap **Stop** once. Anyone with the locked phone can stop the current session.
The keyguard hosts the button below the status icons. A separate system panel
above the shade takes over during full-screen calls, credential entry and
shade expansion. Both require the matching SystemUI image. The recorder waits
for a visible, tappable control before opening the microphone. SystemUI checks
the window stack during startup, counting only the interactive portions of
its rounded-corner panels. After startup, a screenshot preview, authentication
prompt or power menu may cover the control without ending the session. Dismiss
the overlay to tap Stop. There is no time limit on external coverage alone.
The mounted control must still check in within four seconds. Panel-off and
mounted signals cannot authorize startup. Losing SystemUI or dismissing the
ongoing notification stops capture. Use the app or notification to pause.

Call mute and other non-call microphone users create a gap for as long as
input is unavailable. A muted communications client alone does not change
our capture. When valid signal returns, the same session continues. Unlocking
or ending a call never opens a new recorder.

Live takes priority. Its public foreground notice or active engine capture
ends local recording. User changes, system microphone privacy, loss of
permission, loss of notification access or explicitly disabled voice policy
also stop capture. An unavailable policy read is retried within the previous
six-second grant. Only a positive check can start or renew a grant.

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

Each private mono 16 kHz WAV clip lasts at most one minute. An orderly
interruption, stop or pause saves previously checked blocks and discards
the pending read. Abrupt process death or storage failure can still lose
the last incomplete clip. At 500 MiB or 320 clips the oldest clips are evicted
first. Full clips give about 4.5 hours. Repeated gaps split clips and can
reach the count limit much earlier.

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
