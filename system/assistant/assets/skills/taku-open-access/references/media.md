# Local music and media playback

Use `taku_phone.media` or `content://org.agentos.assistant.media` to search local audio, albums and artists, inspect active Android MediaSessions and control playback. Never open, scroll or screenshot Music/Twelve to discover this information. The provider reads the current Android user's MediaStore and public MediaSession APIs, the same sources used by native players. It does not download audio, search streaming catalogs, generate music, or accept remote URLs.

This complements the existing Spotify-specific `taku_phone.media_playback`, which remains a Spotify playback observation tool. Use the existing Spotify tools for Spotify catalog/account workflows. `taku_phone.media` indexes local files and can observe/control any app that publishes an active Android MediaSession; a player's own streaming/network behavior is outside this provider.

## Actions and arguments

Tool actions and provider methods have identical names. JSON types are strict; unknown keys are errors. Text filters use MediaStore substring matching with literal wildcards and the platform’s case rules. `query` searches track title, artist, album and displayName. `artist` and `album` filter those individual fields. Metadata ID filters use exact nonnegative integers. Text arguments are at most 256 characters, with no NUL. `packageName` is an exact package match (empty or omitted means automatic selection).

| Action/method | Arguments | Result |
| --- | --- | --- |
| `tracks` | Optional `query`, `artist`, `album`, `albumId`, `artistId`, `musicOnly`, `sort`, `limit`, `offset` | Paginated track records with `contentUri` |
| `albums` | Optional `query`, `artist`, `musicOnly`, `limit`, `offset` | Paginated `{albumId, album, artist, trackCount, totalDurationMs}` |
| `artists` | Optional `query`, `musicOnly`, `limit`, `offset` | Paginated `{artistId, artist, albumCount, trackCount}` |
| `now_playing` | Optional `packageName` | `{sessions, activeSession, musicActive}` |
| `play`, `pause`, `next`, `previous`, `stop` | Optional `packageName` | `{command, packageName, appName, session, musicActive}` |
| `play_track` | Required positive integer `trackId`, optional `packageName` | `{track, launched: true, playerPackage, session}` |

Library reads default to `musicOnly: true`, excluding audio marked as notification/ringtone/nonmusic clips. Set `musicOnly: false` to include all indexed local audio. Trashed rows are excluded. Pending/unindexed files and another user's private library are unavailable. MediaStore tags can be empty, unknown or inaccurate; the provider does not invent missing tags.

`tracks.sort` defaults to `recent`: dateModifiedMs descending, then id descending. `title` sorts title ascending; `artist` sorts artist then title ascending; text sorts ignore case and ties use id ascending. Albums and artists are aggregated from the already filtered track set, so filtered counts/durations are not necessarily whole-library totals. They sort alphabetically by name with the respective ID as tie-breaker. An album's artist label comes from its first track by ID; compilations may have multiple artists.

Pagination is `{items, total, nextOffset}` with `limit: 20` by default (1..50), `offset: 0` by default (0..2147483647), and `nextOffset: null` at the end. `total` counts the filtered result before pagination. Counts and pages reflect live MediaStore reads and can change during concurrent writes.

Tracks and recordings use provider-side filtering and paging. Album and artist results aggregate at most 100,000 matching rows per request. Narrow the query on `RESULT_TOO_LARGE_NARROW_QUERY`. Library reads share up to two concurrent requests per caller and four across callers. `MEDIA_LIBRARY_BUSY` indicates the limit was reached. `MEDIA_LIBRARY_TIMEOUT` indicates a read exceeded two seconds and cancellation was requested.

Each track contains `id`, `title`, `artist`, `album`, `albumId`, `artistId`, `durationMs`, `trackNumber`, `year`, `mimeType`, `displayName`, `relativePath`, `sizeBytes`, `dateModifiedMs`, `isMusic` and `contentUri`. Modification timestamps convert MediaStore seconds to milliseconds. `trackNumber` retains MediaStore's encoded disc/track value when present. The content URI is `content://media/external/audio/media/<id>`; no raw file path or URL can be supplied to playback.

```json
{"action":"tracks","query":"piano","limit":20}
{"action":"tracks","musicOnly":false,"sort":"title"}
{"action":"albums","artist":"Alice"}
{"action":"artists"}
{"action":"now_playing"}
{"action":"play_track","trackId":42}
{"action":"pause","packageName":"org.lineageos.twelve"}
```

## Sessions and playback semantics

A session contains `packageName`, `appName`, numeric `state`, `stateName`, `positionMs`, `speed`, `updatedElapsedMs`, `title`, `artist`, `album`, `durationMs`, and `supportedActions`. State names are `none`, `stopped`, `paused`, `playing`, `fast_forwarding`, `rewinding`, `buffering`, `error`, `connecting`, `skipping_to_previous`, `skipping_to_next`, `skipping_to_queue_item`, or `unknown`. Position and speed are the player's last report, without extrapolation; `updatedElapsedMs` is Android elapsed realtime, not a Unix timestamp. Absent metadata is empty text/zero; an unreported position can be -1. `supportedActions` reflects the player's standard Android action bitmask, including capabilities this tool does not implement (such as `seek_to`). Custom session actions are not invoked.

`now_playing.sessions` always lists all active sessions. `packageName` selects only `activeSession` and transport targets. Selection prefers playing, then paused/buffering, then the first matching session; exact package selection never falls back to another package. No match means `activeSession: null` for reads and `MEDIA_NO_ACTIVE_SESSION` for transport commands. `musicActive` is global `AudioManager.isMusicActive()`, not proof that the selected player or track is audible. Audio without a MediaSession may still be active.

Transport invokes public `TransportControls` and polls up to 800 ms for play/pause/stop, or 250 ms for next/previous, returning actual observed state even if unchanged. Players may ignore unsupported commands; command delivery is not verified playback. Do not automatically retry next/previous after a timeout or lost reply: it could skip twice.

`play_track` verifies the exact MediaStore row, then resolves an ACTION_VIEW audio player: the requested package if supplied; otherwise Twelve (`org.lineageos.twelve`) when installed and able to handle that URI/MIME type; otherwise the Android default audio handler, or the first concrete eligible handler if no default is set. An invalid requested package does not fall back to another app. Launch uses a new task and grants read access only to that content URI. It may bring the player activity forward, but never needs UI inspection. It polls up to 2000 ms for a session from that player. `launched: true` means the activity launch was accepted, not that the track is playing; `session: null` is possible, and an existing/stale session may describe a different track. Read back before reporting playback success.

Session access uses `MediaSessionManager.getActiveSessions(null)`, falling back on the installed `NotificationAccessService` component if denied. A second denial returns `MEDIA_SESSION_ACCESS_DENIED`, never a fabricated empty list. All calls use public Android SDK interfaces. There is no queue/library API for streaming apps, no DRM access, no missing-file reconstruction, and no session history.

## Approval and caller boundary

`tracks`, `albums`, `artists`, and `now_playing` work in read-only conversations without approval. All playback writes are blocked read-only, show a native card in `ask` mode, and run directly in `full` mode. Do not call `confirm_action` separately. The `play_track` card resolves the exact Track title, Artist, Album, Duration and Target Player. Transport cards show the command plus current active-session metadata. Approval freezes the requested arguments and target player package, so a changed default/active app cannot silently receive the command. Sessions and file metadata may still change during approval; the provider reads the current source again when executing.

Root/system/ADB shell (UID 0/1000/2000) and platform-signed callers may call the provider directly; ordinary applications are denied before parsing or clearing Binder identity. Shared native media data cannot be unlocked by ordinary App Permission Center grants. The conversation bridge owns approvals/read-only enforcement, so agents should use `taku_phone.media` for mutations. Trusted diagnostic calls require the same user authorization.

```sh
# U is the active Android user ID supplied by the broker/host.
content call --user "$U" --uri content://org.agentos.assistant.media --method tracks --arg '{"query":"piano","limit":20}'
content call --user "$U" --uri content://org.agentos.assistant.media --method albums --arg '{"artist":"Alice"}'
content call --user "$U" --uri content://org.agentos.assistant.media --method artists --arg '{}'
content call --user "$U" --uri content://org.agentos.assistant.media --method now_playing --arg '{}'
# Authorized trusted-shell playback diagnostics only:
content call --user "$U" --uri content://org.agentos.assistant.media --method play_track --arg '{"trackId":42}'
content call --user "$U" --uri content://org.agentos.assistant.media --method play --arg '{"packageName":"org.lineageos.twelve"}'
content call --user "$U" --uri content://org.agentos.assistant.media --method pause --arg '{}'
content call --user "$U" --uri content://org.agentos.assistant.media --method next --arg '{}'
content call --user "$U" --uri content://org.agentos.assistant.media --method previous --arg '{}'
content call --user "$U" --uri content://org.agentos.assistant.media --method stop --arg '{}'
```

The internal read-only provider method `resolve_track` accepts `trackId`/`packageName` and returns `{id, title, artist, album, durationMs, playerPackage}` without launching or playing. The broker uses it for approval; it is not a tool action.

`Bundle.result` is `{"ok":true,"result":{...}}` or `{"ok":false,"code":"...","message":"..."}`. Untrusted callers receive `SecurityException: MEDIA_PERMISSION_DENIED`. Requests are limited to 32000 characters and responses to 450000 UTF-8 bytes. Only `call` is supported for data/actions; query/insert/update/delete authorize then throw `UnsupportedOperationException("Use call")`. `getType` also checks the caller before returning its MIME type. URI grants are disabled.

Errors: `MEDIA_PERMISSION_DENIED`, `MEDIA_ACTION_UNSUPPORTED`, `MEDIA_SOURCE_UNAVAILABLE`, `MEDIA_SESSION_ACCESS_DENIED`, `MEDIA_NO_ACTIVE_SESSION`, `MEDIA_TRACK_NOT_FOUND`, `MEDIA_PLAYER_UNAVAILABLE`, `MEDIA_PROVIDER_ERROR`, `MEDIA_PROVIDER_UNAVAILABLE` (broker transport), `INVALID_ARGUMENT`, `INVALID_TRACK_ID`, `INVALID_LIMIT`, `INVALID_OFFSET`, `INVALID_SORT`, `INVALID_JSON`, `REQUEST_TOO_LARGE`, `RESULT_TOO_LARGE_NARROW_QUERY`, `TOO_LARGE_TO_CONFIRM` (approval details). Raw provider exceptions/stacks are not exposed. A lost reply can follow a successful side effect; inspect the current session before retrying.

Host tests cover pure library/session logic, bridge validation/approval metadata, conversation routing and provider guard regressions. Device/GUI parity and actual player behavior still require separate on-device verification; host build/tests do not establish them.
