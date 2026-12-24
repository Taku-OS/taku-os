# Voice recorder

Use `taku_phone.recorder` or `content://org.agentos.assistant.recorder` for voice memos. Do not open, scroll or screenshot Recorder to discover recordings. The source of truth is Android MediaStore Audio under `Recordings/`, shared with `org.lineageos.recorder` (including `Recordings/Sound records/`). Music, Ringtones, Alarms, Notifications and unpublished files are excluded. No private app database or separate recording catalog is maintained.

`start` and `trash` always request a native approval card, including in `full` conversations. Starting opens the microphone; approval shows the exact requested title, maximum duration and target folder. Trashing shows the authoritative title, filename, path, duration and byte size. Do not call `confirm_action` separately. All writes (`start`, `stop`, `trash`, `restore`) are blocked in `readOnly`. `stop` and `restore` ask in `ask`, run directly in `full`; stop approval binds the current session ID. Cancelled approvals perform no write. Trusted direct CLI callers are privileged and must obtain the user's approval before starting the microphone or trashing; use the tool for the native conversation approval flow.

| Action | Arguments | Result |
| --- | --- | --- |
| `status` | None | `recording`, `activeSession` or null, `recordingsCount` (non-trashed), `micPermissionGranted` |
| `list` | Optional `query` (<=256 chars), `includeTrashed=false`, `limit=20` (1..50), `offset=0` (0..2147483647) | `{items,total,nextOffset}`; nextOffset is null at the end |
| `get` | `recordingId` (positive integer) | Recording metadata, including trashed items |
| `start` | Optional `title` (<=100 chars), `maxDurationSeconds=300` (1..3600) | `{recording:true,sessionId,title,startedAtMs,maxDurationSeconds}` |
| `stop` | Optional `sessionId` (must match the active session) | `{stopped:true,sessionId,recording:<metadata>}` |
| `trash` | `recordingId` | `{recording:<verified metadata>,trashed:true}` |
| `restore` | `recordingId` | `{recording:<verified metadata>,trashed:false}` |

Items contain `id`, `title`, `displayName`, `relativePath`, `mimeType`, `durationMs`, `sizeBytes`, `dateAddedMs`, `dateModifiedMs`, `isTrashed`, and `contentUri` (`content://media/external/audio/media/<id>`). Pass the returned `id` as `recordingId`. Search is a case-insensitive substring of title, filename or path. Results sort by modified time descending, then id descending. Dates are epoch milliseconds; duration is milliseconds. `activeSession` contains `sessionId`, `title`, `startedAtMs`, `elapsedMs` and `maxDurationSeconds`.

Capture uses the existing in-process AudioRecord → AAC-LC MediaCodec → MediaMuxer recorder (16 kHz mono, 64 kbit/s), never MediaRecorder output into private system-UID storage. It stages an M4A in app cache and publishes into MediaStore Audio with MIME `audio/mp4`, path `Recordings/`, and filename `<sanitized title>.m4a`. Titles strip controls, slash/backslash and `..`, collapse whitespace and fall back to `Recording_<timestamp>` when empty. MediaStore may disambiguate duplicate filenames; use returned metadata. Bytes remain pending until copied and finalized, and cache files are removed after completion or failure. Duration is read from MediaStore or from the published file's metadata if scanning has not populated it yet.

A visible `voice-recorder` foreground notification remains while capturing: “Taku is recording a voice memo” / “Microphone is active. Tap Stop to finish and save.” Its Stop button saves immediately without requiring another agent conversation approval. A daemon deadline stops and publishes automatically at the requested maximum; capture is capped at 64 MiB. Only one tool session may record at a time. Capture/encoding failures close the microphone and remove unfinished output; a terminated Assistant process cannot promise recovery of unfinished cached audio. An automatic stop has no waiting tool result: use `status` and `list` to find the saved item.

Trash uses MediaStore `IS_TRASHED` and a 30-day expiry, never permanent deletion. Restore clears trash/expiry. Both verify the resulting row and are idempotent. Queries including trash and restoration updates explicitly include `QUERY_ARG_MATCH_TRASHED=MATCH_INCLUDE` for Android 17.

The provider admits root/system/shell (UID 0/1000/2000) and platform-signed components, checking all entry points before parsing or Binder identity changes. Ordinary apps cannot use it, including with broad App Permission Center grants; URI grants are disabled. `query`, `insert`, `update` and `delete` are unsupported; use `call`. Every call returns a `result` string containing `{ok:true,result:<object>}` or `{ok:false,code,message}`. `resolve_item` is an internal read helper for approval; it accepts `recordingId` and returns the same authoritative metadata as `get`.

```sh
content call --uri content://org.agentos.assistant.recorder --method status
content call --uri content://org.agentos.assistant.recorder --method list --arg '{"query":"memo","limit":20,"offset":0}'
content call --uri content://org.agentos.assistant.recorder --method get --arg '{"recordingId":42}'
# Only after approval of this exact title/duration and microphone use:
content call --uri content://org.agentos.assistant.recorder --method start --arg '{"title":"Voice memo","maxDurationSeconds":60}'
content call --uri content://org.agentos.assistant.recorder --method stop --arg '{"sessionId":"<returned-session-id>"}'
# Only after approval to trash this exact item:
content call --uri content://org.agentos.assistant.recorder --method trash --arg '{"recordingId":42}'
content call --uri content://org.agentos.assistant.recorder --method list --arg '{"includeTrashed":true}'
content call --uri content://org.agentos.assistant.recorder --method restore --arg '{"recordingId":42}'
```

`status.recording` describes only this provider's session. LineageOS Recorder has no upstream session control interface here: its saved `Recordings/` files are discoverable, but its in-progress sessions cannot be inspected/stopped through this provider. There is no transcript, waveform, pause/resume, editing, remote upload, or permanent-delete method.

Errors: `MICROPHONE_PERMISSION_DENIED`, `RECORDER_PERMISSION_DENIED`, `RECORDER_CONFIRMATION_REQUIRED`, `RECORDING_ALREADY_ACTIVE`, `NO_ACTIVE_RECORDING`, `RECORDING_SESSION_MISMATCH`, `RECORDING_NOT_FOUND` (also out-of-scope IDs), `RECORDER_SOURCE_UNAVAILABLE`, `RECORDER_SERVICE_UNAVAILABLE`, `RECORDER_UPDATE_NOT_VERIFIED`, `RECORDER_SAVE_FAILED`, `RECORDER_SAVE_NOT_VERIFIED`, `RECORDING_UNSUPPORTED`, `RECORDING_UNAVAILABLE`, `RECORDING_NOT_STARTED`, `RECORDING_FAILED`, `RECORDING_FINALIZE_TIMEOUT`, `RECORDING_FINALIZE_FAILED`, `INVALID_RECORDING_ID`, `INVALID_TITLE`, `INVALID_MAX_DURATION`, `INVALID_SESSION_ID`, `INVALID_QUERY`, `INVALID_LIMIT`, `INVALID_OFFSET`, `INVALID_ARGUMENT`, `INVALID_JSON`, `REQUEST_TOO_LARGE`, `RESULT_TOO_LARGE_NARROW_QUERY`, `TOO_LARGE_TO_CONFIRM`, `RECORDER_ACTION_UNSUPPORTED`, `RECORDER_PROVIDER_ERROR`. Permission/source errors never mean an empty library. A stop failure may have already ended capture; check status before retrying.
