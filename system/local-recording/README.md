# Local recording

Open **Local recording** on an ARM64 Taku OS build with Taku Audio. Grant
microphone, notification and phone state access. Granting access never starts
capture. Tap **Start recording**, inform everyone nearby and confirm only if
everyone agrees. Resume requires fresh confirmation.

The first version **stops on screen off or lock**. Switching apps is supported.
Use the app or the ongoing notification to pause or stop. Dismissing the
notification stops recording. Phone calls, competing microphone clients, system
mute, loss of notification access or unavailable voice policy interrupt capture.
Unlocking or ending a call does not restart it.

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
