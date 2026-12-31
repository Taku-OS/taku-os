# Files and Downloads

ALWAYS use `taku_phone.files` or the CLI for finding downloaded files, PDFs and documents or reading text files. NEVER open the Files app to scroll/tap. The source of truth is Android MediaStore, shared with the system Files UI; there is no shadow file index.

Only published, visible shared files under `Download/` or `Documents/` are exposed (exact root spelling; subdirectories allowed). Hidden names/directories, pending files, directory rows, arbitrary `Android/data`, DCIM, system paths and cloud-only documents are unavailable. A file not indexed by MediaStore cannot be found here. `collection: "all"` means these two folders together, not all device storage.

## Tool actions and provider methods

Authority: `content://org.agentos.assistant.files`. Tool `action` and provider `method` use the same names.

| Action / method | Arguments and result |
| --- | --- |
| `list` | Optional `collection` (`all` default, `downloads`, `documents`), `query`, `extension`, `mimePrefix`, `preset` or `from`/`to`, `includeTrashed` (false), `limit` (20, 1..50), `offset` (0, nonnegative integer). Returns `{items,total,limit,offset,nextOffset,timezone}`. |
| `get` | Required positive integer `fileId`; optional `includeTrashed` (true). Returns the authoritative record or `FILE_NOT_FOUND`. |
| `read_text` | Required `fileId`, optional integer `maxBytes` (65536, 1..131072). Requires a non-trashed UTF-8 text file of at most 1 MiB. Returns `{fileId,displayName,mimeType,sizeBytes,bytesRead,truncated,text}`. |
| `rename` | Required positive `fileId` (non-trashed), safe `newName`; optional boolean `overwrite:false`. Updates display name and extension-appropriate MIME; returns exact verified MediaStore metadata. Same ID/name/path is an idempotent no-op. |
| `move` | Required non-trashed `fileId` and `targetPath`; optional `newName` (source name), `overwrite:false`. Updates relative path/name/MIME through MediaStore; returns verified metadata. |
| `copy` | Required non-trashed `fileId` of size 0..64 MiB and `targetPath`; optional `newName` (source name), `overwrite:false`. Copies bounded bytes into a pending MediaStore.Files row, verifies source size/state, publishes and reads back. Returns the new item plus `sourceFileId`. Copying onto the same path/name (including case aliases) is invalid. |
| `trash` | Required `fileId`. Sets system trash and expiry to now + 30 days, then reads back with trash included. Returns the verified record; never permanently deletes. |
| `restore` | Required `fileId`. Finds the row including trash, clears trash and expiry, then reads back. Returns the verified record. |

Records contain `{fileId,collection,displayName,relativePath,mimeType,extension,sizeBytes,dateAddedMs,dateModifiedMs,dateIso,isTrashed,textReadable,revision}`. Non-trashed records also include `readUri: "content://org.agentos.assistant.files/items/<fileId>"`. A readUri is a scoped provider endpoint, not a raw storage path or a grant to an ordinary app.

`extension` is lowercase without a leading dot. Filters accept 1..16 ASCII letters/digits, normalized to lowercase; `.pdf`, wildcards and path separators are invalid. `mimePrefix` accepts 1..128 characters from `[a-zA-Z0-9.+/-]`, e.g. `application/pdf` or `text/`; comparisons are case-insensitive. `query` is a case-insensitive substring over displayName, relativePath and mimeType, at most 256 characters. Collection names are case-insensitive with surrounding whitespace removed. Booleans must be JSON booleans; IDs, offsets and times must be JSON integers, not strings or decimals.

With no time arguments, results are unbounded by time and newest first. Effective time is `dateModifiedMs > 0 ? dateModifiedMs : dateAddedMs`; ties sort by descending `fileId`. `dateIso` is that effective time in UTC. `preset` is `today`, `yesterday` or `last_7_days` in the returned device timezone; last_7_days includes today and six preceding calendar dates. Alternatively provide both `from` and `to` as epoch milliseconds, `[from,to)`, with `from < to`. Never combine the two forms. `total` counts filtered rows before pagination and `nextOffset` is null at the end.

Text-readable means `text/*`, `application/json`, `application/xml`, or an extension in `txt`, `md`, `csv`, `tsv`, `json`, `xml`, `log`, `yaml`, `yml`. PDF/binary files fail `read_text` with `FILE_NOT_TEXT`; use `content read` for their bytes. Malformed UTF-8 also fails. Clipping omits an incomplete trailing character and sets `truncated:true`; `bytesRead` counts the selected byte prefix, including any incomplete suffix omitted from `text`. Empty text files are allowed. Files above 1 MiB fail `FILE_TOO_LARGE`, even if maxBytes is small. Size or metadata changes during reading fail instead of returning inconsistent content.

`targetPath` must start with exactly `Download` or `Documents`; a missing final `/` is added. Maximum 240 characters including the final slash and eight path segments including the root. Leading or duplicate slashes, `.`/`..`, hidden segments, backslashes, NUL/ISO controls, Unicode format/bidi controls, and `: * ? " < > |` are rejected. `newName` is one nonblank visible filename, 1..200 characters, with the same forbidden characters and no separators or leading dot. File mutations use MediaStore only, never raw filesystem paths.

Destination collisions compare path and filename case-insensitively, including canonical Unicode normalization and case folding. Without overwrite, collisions fail `FILE_ALREADY_EXISTS`. With overwrite, each exact colliding target is moved to recoverable system Trash before finalizing the operation. Overwrite does not permanently delete targets. If the later rename/move/copy fails, the old target may remain in Trash; inspect both source and target before retrying or restoring. Failed copies delete only the newly inserted destination, including if publication succeeded but readback failed. Cleanup failure is reported explicitly.

Android MediaProvider can append or preserve extensions based on MIME. The provider preserves MIME for an unchanged extension and derives MIME from a changed extension (unknown extensions use `application/octet-stream`); it verifies the actual displayName, relativePath, sizeBytes and non-trash state. Normalization or renaming by MediaProvider fails `FILE_UPDATE_NOT_VERIFIED`, never a false success.

The read-only administrative `prepare` method accepts `operation:rename|move|copy` plus the operation parameters. It returns `{source,targetPath,newName,overwrite,collisions,state}` without mutation. The native broker uses `state` as the internal `expectedState` when dispatching an approved write; metadata or collision changes reject with `FILE_CHANGED_SINCE_APPROVAL`. This is a state check, not an approval token; trusted administrative calls remain subject to their own authorization.

Raw provider `copy` returns `{pending:true,operationId}`. Poll `operation/status` as the same UID until complete or request `operation/cancel` using the same ID. The native broker handles polling. Submit the copy once. At most two copies can run, one per UID. Conflicting writes or exhausted capacity return `OPERATION_BUSY`. Before publishing, the worker rechecks the source revision, destination, cancellation and 30-second deadline. Cancellation or timeout before publication removes the pending row and returns `OPERATION_CANCELLED` or `OPERATION_TIMEOUT`.

## CLI and binary reads

Run these commands on the phone as a trusted caller. Replace 42 with a current ID from `list`.

```sh
F=content://org.agentos.assistant.files
U=$(am get-current-user)
content call --user "$U" --uri "$F" --method list --arg '{}'
content call --user "$U" --uri "$F" --method list --arg '{"collection":"downloads","extension":"pdf","query":"invoice"}'
content call --user "$U" --uri "$F" --method list --arg '{"collection":"documents","mimePrefix":"text/","preset":"last_7_days","limit":20,"offset":0}'
content call --user "$U" --uri "$F" --method get --arg '{"fileId":42}'
content call --user "$U" --uri "$F" --method read_text --arg '{"fileId":42,"maxBytes":65536}'
content call --user "$U" --uri "$F" --method list --arg '{"includeTrashed":true}'
```

To obtain a PDF or other binary file, first inspect its metadata and use its exact `readUri`. Redirect bytes to a fresh workspace path, not into chat or a text decoder:

```sh
U=$(am get-current-user)
snapshot=$(mktemp /data/local/agentos/tmp/document-XXXXXX)
content read --user "$U" --uri content://org.agentos.assistant.files/items/42 > "$snapshot"
```

Binary reads accept only `content://org.agentos.assistant.files/items/<positiveId>` and mode `r`, with no query, fragment, extra path or encoded path aliases. The item must still be in scope, non-trashed, and `0 < sizeBytes <= 32 MiB`. The provider returns a copied, read-only private snapshot with its staging filename unlinked before copying. It never shares MediaProvider/FUSE FDs. At most two copies run simultaneously. The provider reserves 64 MiB of free space. Open snapshots, including copies in progress, are limited to four handles and 64 MiB per UID, eight handles and 128 MiB in total. Close the descriptor promptly to return capacity. Failed and cancelled opens release their reservations. After reading, process the local snapshot with the appropriate PDF/binary tool; do not claim `read_text` extracted a PDF. Retain or remove the local copy according to the task's needs.

## Approval and access

`trash` ALWAYS asks native approval, including full mode, showing the authoritative filename, relativePath, MIME type and size fetched by ID. Approval binds the Android user and file revision. The write checks the volume, file ID, MediaStore generation and previous trash state in the same update. `overwrite:true` on rename/move/copy also ALWAYS asks, even with no current collision; the card shows exact source and colliding target metadata plus destination. Non-overwrite rename/move/copy and `restore` ask in ask mode and run in full mode. All writes are blocked in read-only conversations, including queued approval after a mode change. Do not call `confirm_action` separately. Conversation agents must use the native tool for mutations so the raw trusted CLI cannot bypass approval.

For explicitly authorized administration outside a conversation, the equivalent CLI writes follow. To require an earlier selection, pass the exact `revision` string from `get` as `expectedRevision` on `trash` or `restore`. Without it the CLI conditions the update on the version read at the start of that call.

```sh
F=content://org.agentos.assistant.files
U=$(am get-current-user)
content call --user "$U" --uri "$F" --method rename --arg '{"fileId":42,"newName":"invoice-2026.pdf"}'
content call --user "$U" --uri "$F" --method move --arg '{"fileId":42,"targetPath":"Documents/Work/2026/"}'
content call --user "$U" --uri "$F" --method copy --arg '{"fileId":42,"targetPath":"Download/Archive/","newName":"invoice-copy.pdf","overwrite":false}'
content call --user "$U" --uri "$F" --method operation/status --arg '{"operationId":"<id from copy>"}'
# To cancel a pending copy:
content call --user "$U" --uri "$F" --method operation/cancel --arg '{"operationId":"<id from copy>"}'
content call --user "$U" --uri "$F" --method prepare --arg '{"operation":"copy","fileId":42,"targetPath":"Download/Archive/","newName":"invoice-copy.pdf","overwrite":true}'
content call --user "$U" --uri "$F" --method trash --arg '{"fileId":42}'
content call --user "$U" --uri "$F" --method restore --arg '{"fileId":42}'
```

UID 0/1000/2000 and platform-signed components are trusted. Ordinary apps, including those with broad App Permission Center grants, receive `SecurityException: FILES_PERMISSION_DENIED`; URI grants are disabled. Authorization precedes argument parsing and Binder identity changes. Calls return JSON in `Bundle.result`: `{ok:true,result:...}` or `{ok:false,code,message}`. Check `ok`; permission/source failures are never empty lists. Requests are limited to 32,000 characters and responses to 450,000 UTF-8 bytes. The write is conditional. The later verification read can still race with other changes. Refresh state after a lost response or verification error before retrying.

| Error | Meaning |
| --- | --- |
| `FILES_PERMISSION_DENIED` | Caller or upstream access denied. |
| `INVALID_JSON`, `REQUEST_TOO_LARGE` | Invalid JSON object/trailing JSON or oversized request. |
| `INVALID_COLLECTION`, `INVALID_EXTENSION`, `INVALID_MIME`, `INVALID_QUERY` | Invalid filter type, syntax or length. |
| `INVALID_PRESET`, `INVALID_TIME_RANGE`, `INVALID_LIMIT`, `INVALID_OFFSET` | Invalid time/pagination parameters. |
| `INVALID_FILE_ID`, `INVALID_MAX_BYTES`, `INVALID_ARGUMENT` | Invalid ID, read bound or boolean. |
| `INVALID_TARGET_PATH`, `INVALID_NEW_NAME`, `INVALID_DESTINATION` | Unsafe/out-of-scope destination, invalid filename, or copy onto itself. |
| `FILE_ALREADY_EXISTS` | A case-insensitive destination collision needs explicit overwrite approval. |
| `FILE_CHANGED_SINCE_APPROVAL`, `FILE_CHANGED_DURING_COPY` | Approved metadata/collision changed, or source byte count/state changed while copying. |
| `FILE_COPY_FAILED`, `FILE_COPY_CLEANUP_FAILED` | Insert/output unavailable, or failed-copy destination could not be removed. Inspect MediaStore before retrying. |
| `FILES_CONFIRMATION_REQUIRED`, `TURN_NOT_ACTIVE`, `PERMISSION_DENIED` | Tool dispatch lacks required approval, active turn or live writable permission. |
| `FILE_NOT_FOUND` | Missing, excluded, or (for reads/rename/move/copy) trashed file. |
| `FILE_NOT_TEXT`, `FILE_TOO_LARGE` | Unsupported text format/encoding or text input above 1 MiB. |
| `FILES_INVALID_URI`, `FILES_READ_ONLY`, `FILE_SIZE_LIMIT` | Invalid binary URI, non-read mode, or binary-read size outside 1 byte..32 MiB; copying above 64 MiB also returns FILE_SIZE_LIMIT. |
| `FILE_CHANGED` | The user or selected file changed, or the file was already in the requested state. Refresh the selection and obtain fresh approval before retrying. |
| `FILE_CHANGED_DURING_READ`, `FILE_UPDATE_NOT_VERIFIED` | Read changed concurrently or mutation did not verify; refresh before retrying. |
| `FILE_READ_BUSY`, `FILE_NO_SPACE`, `FILE_STAGE_UNAVAILABLE`, `FILE_STAGE_CHANGED` | Snapshot capacity, storage or private staging failure; no partial FD is returned. |
| `FILES_SOURCE_UNAVAILABLE`, `FILES_PROVIDER_ERROR` | Missing provider/cursor/response or unexpected internal failure. |
| `FILES_ACTION_UNSUPPORTED` | Unsupported method; no permanent delete or arbitrary-path read API. |
| `TOO_LARGE_TO_CONFIRM`, `RESULT_TOO_LARGE_NARROW_QUERY` | Approval details or response exceed bounds; narrow the query or maxBytes. |
| `CURRENT_ANDROID_USER_UNAVAILABLE` | Broker could not resolve the active Android user. |
