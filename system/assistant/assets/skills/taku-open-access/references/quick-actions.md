# System quick actions

Use `taku_phone.quick_actions` or `content://org.agentos.assistant.quick-actions` for screenshots,
silent screen recordings, the Android clipboard and wallpaper metadata/application. These operations
share the same MediaStore, ClipboardManager and WallpaperManager state that Android apps and the GUI use.

## Caller and approval rules

The exported provider checks the calling UID before parsing or clearing Binder identity on every
entrypoint. UID 0, 1000, 2000 and platform-signed components are trusted. Ordinary third-party apps
receive `SecurityException: QUICK_ACTIONS_PERMISSION_DENIED` (a permission-center grant does not
bypass this trusted-only media/clipboard boundary). URI grants are disabled. Use `call`; query, insert,
update and delete are unsupported, and the type is `application/vnd.taku.quick-actions+json`.

| Action / provider method | Conversation permission |
| --- | --- |
| `screen_record_status`, `clipboard_get`, `wallpaper_get` | Observation; allowed in readOnly, ask, full |
| `screenshot`, `screen_record_stop`, `clipboard_set`, `clipboard_clear` | Blocked in readOnly; approval in ask; runs in full |
| `screen_record_start`, `wallpaper_set` | Blocked in readOnly; mandatory native approval in both ask and full |

Call the high-risk phone tool directly to request its native confirmation. Do not call `confirm_action`
separately. The trusted UI mints a short-lived, single-use voucher bound to the exact frozen arguments,
card, thread and turn. Do not invent or reuse a `confirmation` object: it is not part of the tool schema.
A raw `content call` to `screen_record_start`, `consume_screen_record_voucher` or `wallpaper_set`
without a valid UI voucher fails with `QUICK_ACTIONS_CONFIRMATION_REQUIRED`.
The broker rechecks the live turn and permission before dispatch; revocation invalidates a queued write.

The shell examples below run on-device, for the current Android user. Successful calls return a Bundle
`result` string containing `{"ok":true,"result":{...}}`; provider failures return
`{"ok":false,"code":"...","message":"..."}`. Do not report success on a failed envelope.
Unknown fields, wrong types, fractional integer arguments and unknown actions fail validation.

```sh
Q=content://org.agentos.assistant.quick-actions
U=$(am get-current-user)
content call --user "$U" --uri "$Q" --method screen_record_status --arg '{}'
content call --user "$U" --uri "$Q" --method wallpaper_get --arg '{}'
content call --user "$U" --uri "$Q" --method clipboard_get --arg '{}'
```

## Screenshot

```json
{"action":"screenshot"}
```

```sh
content call --user "$U" --uri "$Q" --method screenshot --arg '{}'
```

Captures the current display using the trusted broker's `/system/bin/screencap -p`. It checks the PNG
signature and decodable dimensions, writes a pending MediaStore Images row, completes it and verifies
readback before returning. Destination: `Pictures/Screenshots/`. The image immediately belongs to the
same library as Gallery and `taku_phone.photos`.

Result: `captured`, `mediaId`, `displayName`, `relativePath`, `mimeType`, `sizeBytes`, `width`, `height`,
`dateTakenMs`, `contentUri`, `readUri`. `readUri` is
`content://org.agentos.assistant.photos/images/<mediaId>`; use the Photos access rules to read it.
Protected/secure surfaces may be blank or refused by Android; there is no bypass or reconstruction.

## Silent screen recording

```json
{"action":"screen_record_start","title":"Demo","maxDurationSeconds":30}
{"action":"screen_record_status"}
{"action":"screen_record_stop","sessionId":"<sessionId from start/status>"}
```

Start accepts optional `title` (string, at most 100 characters) and `maxDurationSeconds` (integer 1..180,
default 30). Title controls/path separators are removed; an empty sanitized title becomes
`ScreenRecording_<timestamp>`. The exact sanitized title, default timestamp and duration are frozen
before showing the approval and bound to its voucher. Only one screen recording can be active.

The broker asks the provider to atomically consume that voucher and start the visible
`ScreenRecordIndicatorService` before starting `/system/bin/screenrecord --time-limit <seconds>`.
The service uses `systemExempted`, not MediaProjection. The notification says screen recording is active
and offers Stop. Recording contains video only; it captures no microphone or playback audio.

Start returns `recording:true`, `sessionId`, `title`, `startedAtMs`, `elapsedMs`, `maxDurationSeconds`.
Status returns `recording` for a live capture, `finalizing` while saving after the process exits,
`activeSession` (those session fields or null) and `lastCompleted` (the last
saved result, or a stopped/unsaved state and error code, or null). It describes this broker's session;
Android does not expose arbitrary external screen-recording sessions through this interface.

```sh
content call --user "$U" --uri "$Q" --method screen_record_stop --arg '{}'
# Or require an exact session:
content call --user "$U" --uri "$Q" --method screen_record_stop --arg '{"sessionId":"<exact sessionId>"}'
```

Stop optionally accepts `sessionId`. A mismatch returns `RECORDING_SESSION_MISMATCH`; no active session
returns `NO_ACTIVE_RECORDING`. In ask mode, preparation reads status and freezes both the exact session
ID and title. Stop sends SIGINT for MP4 finalization, waits at most about five seconds, then force-kills
on timeout and reports failure. The Android SDK lacks `Process.pid()`, so a fixed shell exec records
its PID in a private sidecar; titles never become shell code.

A completion watcher also finalizes automatically at the time limit without requiring another tool call.
Manual stop and automatic completion share one completion owner. A valid, nonempty ISO BMFF/`ftyp` MP4
and measured video metadata are required before publishing to MediaStore Video, pending then complete,
under `Movies/ScreenRecordings/`. It verifies the stored row, removes private staging and stops the
indicator even on failure. The capture watchdog also stops on an Android user change or the 512 MiB
staging limit. Failed finalization is never reported as a saved video.

Saved result: `stopped:true`, `sessionId`, `mediaId`, `displayName`, `relativePath`, `mimeType`, `sizeBytes`,
`durationMs`, `contentUri` (plus measured dimensions/date). A later stop after automatic completion
returns `NO_ACTIVE_RECORDING`; status exposes `lastCompleted` for discovery.

## Clipboard and secret redaction

```json
{"action":"clipboard_get"}
{"action":"clipboard_set","text":"Shopping list","label":"Taku","sensitive":false}
{"action":"clipboard_clear"}
```

```sh
content call --user "$U" --uri "$Q" --method clipboard_set --arg '{"text":"Shopping list","label":"Taku"}'
content call --user "$U" --uri "$Q" --method clipboard_clear --arg '{}'
```

Read uses the current Android clipboard. Empty results have `hasClip:false`, `redacted:false`,
`text:null`, `mimeTypes:[]`. A present clip returns `hasClip`, `redacted`, `text`, original `charLength`,
`mimeTypes`, `label`, `timestampMs`, `truncated`.

The provider scans the complete text of all text items and HTML, including beyond the return-length
limit. `ClipDescription.EXTRA_IS_SENSITIVE`, `OneTimeCodeFilter` matches, bare numeric or mixed alphanumeric 4–8 character codes,
and credential/password/API-key patterns redact the content. Redacted results contain `text:null`,
`label:null`, `redacted:true`, and `redactionReason` equal to `SENSITIVE_CLIPBOARD_FLAG` or
`OTP_OR_SECRET_DETECTED`. Labels are checked too. There is no API to disable this redaction or retrieve
the secret. Pattern detection is conservative; an unlabeled arbitrary password may be indistinguishable
from ordinary text, so producers should set Android's sensitive flag for all secret clips.

Safe text is limited to 16,384 UTF-16 characters without splitting surrogate pairs; `charLength` remains
the original length and `truncated:true` indicates omitted text. URI/Intent clipboard items are not
coerced to text and no attached file is opened.

Set requires a nonempty string `text` up to 16,384 characters. `label` is optional, at most 100 characters,
default `Taku`; `sensitive` is an optional boolean, default false. The provider sets Android's sensitive
flag, verifies the exact clipboard readback and returns `set:true`, `charLength`, `label`, `sensitive`.
Sensitive or credential-bearing labels are returned as null. Approval previews escape control/bidi
characters, have a bounded length, and mask sensitive/OTP/secret text and labels. Clear verifies an
empty clipboard and returns `cleared:true`.

## Wallpaper

```json
{"action":"wallpaper_get"}
{"action":"wallpaper_set","mediaId":42,"target":"both"}
```

Get reads WallpaperManager: `wallpaperSupported`, `setWallpaperAllowed`, `desiredMinimumWidth`,
`desiredMinimumHeight`, `systemWallpaperId`, `lockWallpaperId`, `hasSeparateLockWallpaper`,
`isLiveWallpaper`, `liveWallpaperPackage`, `liveWallpaperService`, `systemColors`, `lockColors`.
Colors are null when unavailable; otherwise primary/secondary/tertiary are hex RGB strings or null.
A nonpositive lock ID means Android has no separate lock wallpaper. Android does not expose a reliable
original image path; no wallpaper file path is fabricated or returned.

Set requires a positive integer `mediaId` from MediaStore Images / `taku_phone.photos`. Optional `target`
is `both` (default), `home`, or `lock`. Only published, nontrashed, readable images from 1 byte through
33,554,432 bytes with decodable bounds are accepted; dimensions must not exceed 16,384 on either side
or 100 million pixels. Preparation can be inspected without changing wallpaper:

```sh
content call --user "$U" --uri "$Q" --method resolve_action --arg '{"action":"wallpaper_set","mediaId":42,"target":"home"}'
```

It returns `mediaId`, `target`, `displayName`, `width`, `height`, `imageSha256`. Native approval freezes
these values. The voucher binds media ID, target and the SHA-256 of the exact bytes. Execution consumes
the voucher once, re-reads the bytes and refuses `MEDIA_CHANGED` if the digest differs. It checks
wallpaper support/permission, applies that immutable byte snapshot with `WallpaperManager.setStream`,
and verifies the resulting wallpaper IDs.

Result: `applied:true`, `mediaId`, `target`, `displayName`, `imageSha256`, `systemWallpaperId`,
`lockWallpaperId` (plus the approved dimensions). A raw `wallpaper_set` cannot bypass approval.

## Failures and internal operations

Validation: `INVALID_ARGUMENT`, `INVALID_JSON`, `REQUEST_TOO_LARGE`, `INVALID_TITLE`,
`INVALID_MAX_DURATION`, `INVALID_SESSION_ID`, `INVALID_TEXT`, `INVALID_LABEL`, `INVALID_MEDIA_ID`,
`INVALID_TARGET`, `QUICK_ACTIONS_ACTION_UNSUPPORTED`.

Access/source: `QUICK_ACTIONS_PERMISSION_DENIED`, `QUICK_ACTIONS_CONFIRMATION_REQUIRED`,
`QUICK_ACTIONS_SOURCE_UNAVAILABLE`, `QUICK_ACTIONS_PROVIDER_ERROR`, `ANDROID_USER_CHANGED`.

Capture/media: `SCREENSHOT_FAILED`, `SCREEN_RECORDING_ALREADY_ACTIVE`, `NO_ACTIVE_RECORDING`,
`RECORDING_SESSION_MISMATCH`, `SCREEN_RECORD_SERVICE_UNAVAILABLE`, `RECORDING_FAILED`,
`RECORDING_FINALIZE_TIMEOUT`, `RECORDING_FINALIZE_FAILED`, `MEDIA_SAVE_FAILED`, `MEDIA_SAVE_NOT_VERIFIED`,
`INVALID_STAGED_FILE`. Wallpaper/clipboard: `MEDIA_NOT_FOUND`, `MEDIA_UNREADABLE`, `MEDIA_CHANGED`,
`WALLPAPER_UNAVAILABLE`, `WALLPAPER_UPDATE_NOT_VERIFIED`, `CLIPBOARD_LOCKED`, `CLIPBOARD_UPDATE_NOT_VERIFIED`.
Clipboard calls require an unlocked device (`CLIPBOARD_LOCKED` otherwise) and background clipboard permission (`QUICK_ACTIONS_PERMISSION_DENIED` otherwise), so denied Android reads are never misreported as an empty clipboard.

The trusted broker uses `publish_screenshot(stagedName,dateTakenMs)`,
`consume_screen_record_voucher(title,maxDurationSeconds,sessionId,startedAtMs,confirmation)`,
`finish_screen_record(sessionId,stagedName)` and `release_screen_record(sessionId)` internally.
Only generated UUID filenames inside the private capture directory are accepted, never arbitrary
paths; finish must match the approved active session. These are not model tool actions.
Broker socket operations `quickActionsScreencap` and `quickActionsScreenRecord` additionally require
an Assistant UID/SELinux-domain peer; root/shell clients cannot invoke these helpers directly.
Silent screen recording requires the `taku_broker` SELinux media/Codec2 rules from the ROM image; capture failures remain errors rather than empty fabricated results.
