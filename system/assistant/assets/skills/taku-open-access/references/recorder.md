# Voice recorder

Use `taku_phone.recorder` or `content://org.agentos.assistant.recorder` for voice memos. Do not open, scroll or screenshot Recorder to discover recordings. The source of truth is Android MediaStore Audio under `Recordings/`, shared with `org.lineageos.recorder` (including `Recordings/Sound records/`). Music, Ringtones, Alarms, Notifications and unpublished files are excluded. No private app database or separate recording catalog is maintained.

`start` and `trash` always request a native approval card, including in `full` conversations. Starting opens the microphone and requires a live, single-use UI confirmation voucher bound (SHA-256) to the exact title and maximum duration; direct CLI calls to `start` cannot bypass approval and fail with `RECORDER_CONFIRMATION_REQUIRED`. Trashing shows the authoritative title, filename, path, duration and byte size. Do not call `confirm_action` separately. All writes (`start`, `stop`, `trash`, `restore`) are blocked in `readOnly`. `stop` and `restore` ask in `ask`, run directly in `full`; stop approval binds the current session ID, including a retry for an interrupted save. Cancelled approvals perform no write. Use `taku_phone.recorder` for the native conversation approval flow.

| Action | Arguments | Result |
| --- | --- | --- |
| `status` | None | `recording`, `activeSession`, `pendingSave`, `lastResult`, `recordingsCount` (non-trashed, null while busy), `micPermissionGranted` |
| `list` | Optional `query` (<=256 chars), `includeTrashed=false`, `limit=20` (1..50), `offset=0` (0..2147483647) | `{items,total,nextOffset}`; nextOffset is null at the end |
| `get` | `recordingId` (positive integer) | Recording metadata, including trashed items |
| `start` | Optional `title` (<=100 chars), `maxDurationSeconds=300` (1..3600) | `{recording:true,sessionId,title,startedAtMs,maxDurationSeconds}` or a pending operation |
| `stop` | Optional `sessionId` (must match, required to retry a pending save) | `{stopped:true,sessionId,recording:<metadata>,interrupted}` or a pending operation |
| `trash` | `recordingId` | `{recording:<verified metadata>,trashed:true}` |
| `restore` | `recordingId` | `{recording:<verified metadata>,trashed:false}` |

Items contain `id`, `title`, `displayName`, `relativePath`, `mimeType`, `durationMs`, `sizeBytes`, `dateAddedMs`, `dateModifiedMs`, `isTrashed`, and `contentUri` (`content://media/external/audio/media/<id>`). Pass the returned `id` as `recordingId`. Search matches a literal substring of the title, filename or path using MediaStore case matching. Results sort by modified time descending, then id descending. Dates are epoch milliseconds; duration is milliseconds. `activeSession` contains `sessionId`, `title`, `startedAtMs`, `elapsedMs` and `maxDurationSeconds`.

Capture uses the existing in-process AudioRecord → AAC-LC MediaCodec → MediaMuxer recorder (16 kHz mono, 64 kbit/s), never MediaRecorder output into private system-UID storage. It stages a single M4A in private storage excluded from backup and publishes into MediaStore Audio with MIME `audio/mp4`, path `Recordings/`, and filename `<sanitized title>.m4a`. Titles strip controls, slash/backslash and `..`, collapse whitespace and fall back to `Recording_<timestamp>` when empty. MediaStore may disambiguate duplicate filenames; use returned metadata. The private file stays available until publication and metadata are verified. Duration is read from MediaStore or from the published file's metadata if scanning has not populated it yet.

The foreground notification’s Stop button applies only to its original session. Capture ends automatically at the deadline or the 64 MiB cap. Meeting and song capture share the microphone reservation. If Android silences the microphone, the recorder posts a warning, stops, and tries to save any playable audio. Report `interrupted:true` and the `CAPTURE_SILENCED` warning to the user. Unfinished audio cannot be guaranteed after a process or encoder failure.

Startup and finalization run on a worker. When `start` or `stop` returns `pending:true`, poll `status` for the returned `sessionId`. The active phases are `STARTING`, `RECORDING` and `STOPPING`. A stop during startup requests cancellation. The `pendingSave` field reports `SAVING` while publishing and `PENDING_SAVE` if a finalized file needs another attempt. Check `lastResult` for the matching session's saved metadata or error, including after an automatic stop.

For `PENDING_SAVE`, retry `stop` with the exact `pendingSave.sessionId`. The recorder reuses the private file without starting capture. It retries the existing destination unless MediaStore confirms that the row was deleted or expired. In that case it publishes a replacement. An unavailable volume or failed lookup leaves the private copy pending. The pending save survives process restart and blocks a new recording until verified. A repeated stop of the last saved session returns its result while the process is idle.

Trash uses MediaStore `IS_TRASHED` and a 30-day expiry, never permanent deletion. Restore clears trash/expiry. Both verify the resulting row and are idempotent. Queries including trash and restoration updates explicitly include `QUERY_ARG_MATCH_TRASHED=MATCH_INCLUDE` for Android 17.

The provider admits root/system/shell (UID 0/1000/2000) and platform-signed components, checking all entry points before parsing or Binder identity changes. Ordinary apps cannot use it, including with broad App Permission Center grants; URI grants are disabled. `query`, `insert`, `update` and `delete` are unsupported; use `call`. Every call returns a `result` string containing `{ok:true,result:<object>}` or `{ok:false,code,message}`. `resolve_item` is an internal read helper for approval; it accepts `recordingId` and returns the same authoritative metadata as `get`.

```sh
content call --uri content://org.agentos.assistant.recorder --method status
content call --uri content://org.agentos.assistant.recorder --method list --arg '{"query":"memo","limit":20,"offset":0}'
content call --uri content://org.agentos.assistant.recorder --method get --arg '{"recordingId":42}'
# `start` requires a UI confirmation voucher from `taku_phone.recorder`; direct CLI calls return RECORDER_CONFIRMATION_REQUIRED.
content call --uri content://org.agentos.assistant.recorder --method stop --arg '{"sessionId":"<returned-session-id>"}'
# Only after approval to trash this exact item:
content call --uri content://org.agentos.assistant.recorder --method trash --arg '{"recordingId":42}'
content call --uri content://org.agentos.assistant.recorder --method list --arg '{"includeTrashed":true}'
content call --uri content://org.agentos.assistant.recorder --method restore --arg '{"recordingId":42}'
```

`status.recording` describes only this provider's session. LineageOS Recorder has no upstream session control interface here: its saved `Recordings/` files are discoverable, but its in-progress sessions cannot be inspected/stopped through this provider. There is no transcript, waveform, microphone-capture pause/resume, editing, remote upload, or permanent-delete method.

Errors include `RESOURCE_BUSY`, `CAPTURE_SILENCED`, `RECORDING_CANCELLED`, `RECORDER_SAVE_PENDING`, `MEDIA_LIBRARY_BUSY`, `MEDIA_LIBRARY_TIMEOUT`, `MICROPHONE_PERMISSION_DENIED`, `RECORDER_PERMISSION_DENIED`, `RECORDER_CONFIRMATION_REQUIRED`, `RECORDING_ALREADY_ACTIVE`, `NO_ACTIVE_RECORDING`, `RECORDING_SESSION_MISMATCH`, `RECORDING_NOT_FOUND` (also out-of-scope IDs), `RECORDER_SOURCE_UNAVAILABLE`, `RECORDER_SERVICE_UNAVAILABLE`, `RECORDER_UPDATE_NOT_VERIFIED`, `RECORDER_SAVE_FAILED`, `RECORDER_SAVE_NOT_VERIFIED`, `RECORDING_UNSUPPORTED`, `RECORDING_UNAVAILABLE`, `RECORDING_NOT_STARTED`, `RECORDING_FAILED`, `RECORDING_FINALIZE_TIMEOUT`, `RECORDING_FINALIZE_FAILED`, `INVALID_RECORDING_ID`, `INVALID_TITLE`, `INVALID_MAX_DURATION`, `INVALID_SESSION_ID`, `INVALID_QUERY`, `INVALID_LIMIT`, `INVALID_OFFSET`, `INVALID_ARGUMENT`, `INVALID_JSON`, `REQUEST_TOO_LARGE`, `RESULT_TOO_LARGE_NARROW_QUERY`, `TOO_LARGE_TO_CONFIRM`, `RECORDER_ACTION_UNSUPPORTED`, `RECORDER_PROVIDER_ERROR`. Permission/source errors never mean an empty library. A stop failure may have already ended capture; check status before retrying.

## Playback of shared voice memos

`playback_status` is an observation allowed in `readOnly`. The same object appears
at `status.playback`: `{playing:boolean,paused:boolean,state:"idle"|"preparing"|"playing"|"paused",
recordingId:long|null,title:string|null,displayName:string|null,positionMs:long,durationMs:long}`.
Idle has null identity and zero positions. State and timing come from this provider's
MediaPlayer; other apps' current playback is not exposed here.

`play` accepts optional positive integer `recordingId` and optional integer
`positionMs` in `0..durationMs`. An explicit ID starts the verified, published,
non-trashed MediaStore Audio item under `Recordings/`; any prior player is released.
An omitted ID resumes only a paused memo and rechecks its current trash state.
An omitted position starts at zero for a new ID and preserves the paused position
for resume. Seeking waits for the player; seeking exactly to duration can finish
immediately and return idle after completion. The native tool waits for the verified
playback object. The raw provider returns `{pending:true,operationId}` for `play`.
Poll `operation/status` as the same UID until complete. Preparation and seeking
share an eight-second deadline. Use `stop_playback` to interrupt a pending start.
A second play during preparation returns `OPERATION_BUSY`. A stopped attempt
returns `OPERATION_CANCELLED` and cannot start later.
`pause` requires playing state and returns paused state. `stop_playback`
accepts preparing, playing or paused state, releases playback, and returns the idle object
plus `stopped:true`. Both idle stop and idle/non-playing pause fail with
`NO_ACTIVE_PLAYBACK`; stop is intentionally not idempotent.

These three writes ask in `ask`, run in `full`, and are blocked in `readOnly`.
They do not require a high-risk voucher. Play approval freezes the requested memo
and position; resume approval resolves the paused memo/position before displaying.
Execution rechecks the current turn and permission. MediaPlayer uses `USAGE_MEDIA`
and `CONTENT_TYPE_SPEECH`; completion/error releases it and resets idle. Play during
microphone capture fails `RECORDING_ALREADY_ACTIVE`; a newly approved `start` stops
any active playback under the same lock before opening the microphone.

```sh
content call --uri content://org.agentos.assistant.recorder --method playback_status
content call --uri content://org.agentos.assistant.recorder --method play --arg '{"recordingId":42,"positionMs":0}'
content call --uri content://org.agentos.assistant.recorder --method operation/status --arg '{"operationId":"<id from play>"}'
content call --uri content://org.agentos.assistant.recorder --method pause
content call --uri content://org.agentos.assistant.recorder --method play
content call --uri content://org.agentos.assistant.recorder --method stop_playback
```

Playback errors: `INVALID_RECORDING_ID`, `INVALID_POSITION`, `RECORDING_NOT_FOUND`
(including non-Recordings/pending IDs), `RECORDING_IS_TRASHED`, `RECORDING_ALREADY_ACTIVE`,
`NO_ACTIVE_PLAYBACK`, `RECORDER_PLAYBACK_FAILED`, and existing permission/source errors.
Failed replacement or invalid seek may have stopped the previous player; inspect status.
