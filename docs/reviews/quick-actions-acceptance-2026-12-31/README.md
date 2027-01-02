# Quick actions on an isolated emulator

On 2026-12-31, an Android 16 (API 36) ARM64 userdebug AVD ran the Assistant
background task dialog with enforcing SELinux, emulated cameras, airplane mode
on, Wi-Fi off and mobile data off. All data was synthetic. The image was AOSP
`sdk_phone64_arm64` build `BE2A.250530.026.D1/13818094` with a Pixel 5 profile
and host GPU. Assistant `20261207-assistant` (83), Taku Surfaces and the broker
were built locally from `bebf9a3d3327badcc849f433ae7fb646833004fc`. Their
installed hashes matched the build outputs. No physical device or full ROM
was used.

A local driver seeded a running task, started a broker turn and called
`NativeBridge.acpTool` with `quick_actions`. Each decision came from tapping
the production background task card. A driver-only observer counted gated
dispatches and retained approved provider input in memory for one identical
retry. No voucher values were logged. The chat composer was outside this run.

Assistant and the broker driver ran as UID 1000. Shell checks ran as UID 2000.
The SDK image lacks the Taku broker domain and data labels. The fixture used
`system_app_data_file` for task state and `media_rw_data_file` for the private
recording directory so mediaserver could inspect it. This run exercised the
production capture and publication code. ROM SELinux policy and vendor codecs
still require separate verification.

## Results

| Permission and decision | Observed for each gated request |
| --- | --- |
| `readOnly` | Blocked immediately, no card, no action dispatched. |
| `full`, Don't allow | One card, `success:false`, no action dispatched. |
| `full`, Allow once | One card, exactly one authorized dispatch. The same input was refused on reuse. |

| Request | Displayed details | Authorized arguments | Reuse error |
| --- | --- | --- | --- |
| [`screen_record_start`](record.png) | Quiet demo, 45 seconds, no audio or microphone, visible notification, `Movies/ScreenRecordings/` | `{"title":"Quiet demo","maxDurationSeconds":45}` | `QUICK_ACTIONS_CONFIRMATION_REQUIRED` |
| [`wallpaper_set`](wallpaper.png) | Image 23, home, ocean.png, Pictures/, external_primary, revision 44, image/png, 720 × 1560, SHA-256 below | `{"mediaId":23,"target":"home","imageSha256":"e9176faae0c82d24462518683fd22baa2eb7602cc26c8d03b5ed7b337bf63930"}` | `QUICK_ACTIONS_CONFIRMATION_REQUIRED` |

While the [wallpaper card](changed.png) was open, the fixture replaced the
bytes of image 26. The name, revision 59, size of 3,372,325 bytes and dimensions
stayed the same. SHA-256 changed from
`51fc359e780e63c04ead2bc9258550080837b6a5b575db6cb322d1858dc45e01` to
`3bedbd098d64993d08b7015b5a4f73890e202fd0892a6fc40e2bbac2a8cea6b8`.
Allow once returned `MEDIA_CHANGED`. System and lock wallpaper IDs remained
0 and −1.

## Silent recording

Manual stop used `screen_record_stop` with the returned session ID. The two
10-second sessions expired without a stop request. In all three runs,
`screen_record_status` went from recording to finalizing to idle. The
[foreground notification](indicator.png) (ID 110) appeared during recording
and cleared on completion. The staging directory was empty after each run.

An independent reader queried the [published videos](published.png) and
decoded a frame at the midpoint of each. All three rows had `is_pending=0`,
`video/mp4`, 1080 × 2340 and `Movies/ScreenRecordings/`. The byte counts
matched the files read through the MediaStore URIs.

| Stop condition | ID | Duration | Bytes | Video samples | Audio tracks |
| --- | --- | --- | --- | --- | --- |
| Manual, 45-second limit | 19 | 3657 ms | 2,134,086 | 84 | 0 |
| Expiry, mostly static screen | 20 | 3882 ms | 2,107,344 | 86 | 0 |
| Expiry, repeatedly opening and closing the notification shade | 27 | 9406 ms | 8,672,194 | 285 | 0 |

The limit is wall time. The mostly static session was still recording at
9689 ms, although the encoded stream was shorter. Android MediaExtractor
reported one `video/avc` and two `application/octet-stream` tracks in each
published file and both previously rejected files. Independent MP4 inspection
found one `vide/avc1`, two `meta/mett` and no `soun` tracks. Each metadata
track held one Winscope timestamp table. The v1 and v2 frame counts matched
the video sample count in each file.

The old check rejected every file with more than one track. The pending
output now requires exactly one video, either alone or with the validated
Winscope pair. Host tests also verified rollback on audio, missing or extra
video, unknown MIME types and malformed timestamp tables.

## Wallpaper and Home

The broker's `wallpaper_get` and the shell provider agreed with the writes.
The Home screenshots below use the existing local TakuAgent APK (113).
The merged app is version 0.5.107 (120) and still needs a new build and
source pin before full Home acceptance.

| Target | Image | System / lock IDs | Observed result |
| --- | --- | --- | --- |
| `home` | 23, ocean.png | 2 / 0 | [Teal Home](home.png) |
| `lock` | 24, amber.png | 2 / 3 | System file SHA-256 and Home comparison region unchanged. |
| `both` | 25, rose.png | 4 / −1 | [Rose Home](both.png), shared wallpaper. |
| External app | Purple with a yellow circle | 6 / 4 | [Home on resume](external.png) matched a process restart. |
| External clear | No wallpaper file | 7 / −1 | Home returned to the initial bundled image on resume and restart. |

The comparisons used a 1080 × 930 region below the icons and above the task
surface. The merged `HomeActivity.kt` and `Backdrop.kt` compiled against API 36
and Compose with stand-ins for app dependencies. A separate platform-signed
fixture ran the merged backdrop loader on the AVD. Both appearances rendered
the external static wallpaper. Clearing it restored the bundled daytime image
and [night gradient](night.png). Live wallpaper was not exercised.

## Additional provider checks

- [Screenshot 22](screenshot.png) was read back and decoded from MediaStore
  at 1080 × 2340, 614,377 bytes, `image/png`, `Pictures/Screenshots/`,
  `is_pending=0`. The tool reported `dateTakenMs=0`.
- A foreground app read the Agent's “Green apples and tea”. The Agent read
  “Android grocery list” written by the app. A sensitive clip and an unflagged
  numeric code returned `SENSITIVE_CLIPBOARD_FLAG` and `OTP_OR_SECRET_DETECTED`
  respectively. Both hid text, label and MIME types. Clear left no clip.
- The independent app's direct provider request failed with
  `QUICK_ACTIONS_PERMISSION_DENIED`.
