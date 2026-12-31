# Device, apps and media

Use the [shell helpers and access rules](../SKILL.md) for these commands.

## Local app installation

Local app installation under `org.agentos.localapp.*` uses the same installer for root
(UID 0), the system Agent (UID 1000), ADB shell (UID 2000), and platform-signed components.
Each request still requires approval for the exact APK. Ordinary apps are denied with
`SecurityException: Untrusted installer caller`; `LocalAppCli` exits 1 on rejection.
Check access with `content call --uri content://org.agentos.localinstaller --method check`.
Submit an aligned unsigned APK with
`CLASSPATH=/system_ext/framework/agentos-task-broker.jar app_process /system/bin org.agentos.lab.LocalAppCli /data/local/tmp/app.apk`.
The framework rejects direct `pm install` for this namespace with exit 1 and
`INSTALL_FAILED_VERIFICATION_FAILURE: Local apps require the system local app installer`;
use the shared installer above to preserve signing, policy validation, and approval.

Callers that drive `content://org.agentos.localinstaller` directly upload through
`begin`, `append`, `finish` and `status`, and may bind the request to one package with the
optional string extra `package` at `begin`. Without that key the request accepts any valid
local app package. A `package` key that is null, not a string or not a valid
`org.agentos.localapp.*` name fails `begin` with
`SecurityException: Package outside the local app namespace` and creates no request.
With a valid name, `finish` still returns at once; if the uploaded APK declares another
package, `status` later reports `state=failed` with
`error=SecurityException: APK is not the requested package`, before signing or approval.
`LocalAppCli` does not send `package`, so the binding is active only on the direct provider path.

## Default desktop on Taku images

```sh
getprop ro.taku.home.package
cmd role get-role-holders --user 0 android.app.role.HOME
cmd role get-role-holders --user 0 android.app.role.ASSISTANT
cmd package resolve-activity --brief --user 0 -a android.intent.action.MAIN -c android.intent.category.HOME
settings --user 0 get secure assistant
settings --user 0 get secure voice_interaction_service
```

On supported ROMs the read-only product property and both role holders are `org.agentos.agent`. HOME resolves to `org.agentos.agent/.home.HomeActivity`. Both secure settings point to `org.agentos.agent/.home.assistant.SystemAssistantService`. Shell/root can repair with `cmd package set-home-activity --user 0 org.agentos.agent/org.agentos.agent.home.HomeActivity` and `cmd role add-role-holder --user 0 android.app.role.ASSISTANT org.agentos.agent`. Check command errors and re-read holders and the resolved component. Use the target Android user's ID when inspecting another user. An empty property indicates older images without the policy. On policy-enabled ROMs, clearing HOME restores Taku if available, while a missing/disabled Home uses Android recovery. Setup wizard and locked-user FallbackHome remain platform-owned.

Open Home with `am start --user 0 -a android.intent.action.MAIN -c android.intent.category.HOME`. Use `taku_call "$A" system/open` for system AI input and `assistant/get` to confirm. `UNAVAILABLE` or `TIMEOUT` can indicate a failed handoff. `am start -a android.intent.action.VOICE_ASSIST -n org.agentos.agent/.home.HomeActivity` can activate the microphone. Cancel with `assistant/voice-cancel`.

### Automatic Camera Menu Scan

```sh
C=content://org.agentos.agent.menu-capture
taku_call "$C" status
taku_call "$C" setEnabled '{"enabled":false}'
```

`status` takes no argument or an empty object. `setEnabled` takes one Boolean `enabled`. Both return `{enabled,lastScan}`. The setting defaults to enabled and persists per Android user. `lastScan` describes this Agent process and can be `idle`, `scanning`, `menu`, `no_menu`, `failed` or `cancelled`. Disabling prevents automatic OCR on subsequent camera captures and discards results from a scan still running. The camera continues to save photos.

Both operations require the ordinary `taku.control` permission. Errors are `PERMISSION_DENIED`, `INVALID_ARGUMENT`, `UNKNOWN_METHOD` and `SETTINGS_UNAVAILABLE`. The separate capture trigger accepts a photo descriptor only from the installed system Aperture camera while the device is unlocked. The settings operations expose no photo, OCR data, or way to trigger a scan.

### Photo library

ALWAYS use `taku_phone.photos` or the CLI below to search photos/videos, list/create albums, move media, favorite, trash/restore, or save images. NEVER open Gallery/Google Photos to scroll or screenshot. This is the same local Android MediaStore library shown in Gallery/Google Photos for the current Android user; cloud-only media and unpublished items are unavailable. Video metadata is supported; video byte export is not. The existing image `content query` / `content read` contract below remains unchanged.

`taku_phone.photos` takes an `action`: `list`, `get`, `albums`, `favorite`, `trash`, `restore`, `save`, `create_album`, or `move`. CLI methods map respectively to `media/list`, `media/get`, `albums/list`, `media/favorite`, `media/trash`, `media/restore`, `media/save`, `albums/create`, and `media/move`. Pass JSON in `--arg`; check the JSON envelope in `Bundle.result`: `{ok:true,result:{...}}` or `{ok:false,code,message}`. Permission or source failures never mean an empty library.

`media/list`, `albums/list` and `media/save` run on bounded workers. The native tool polls automatically. With the CLI, a result of `{"pending":true,"operationId":"..."}` means the operation is still running. From the same UID and Android user, replace `ID` below with that value and poll until the final result or error.

```sh
content call --user "$(am get-current-user)" --uri content://org.agentos.assistant.photos --method operation/status --arg '{"operationId":"ID"}'
```

Use `operation/cancel` with the same argument to request cancellation. Poll until the final result or `OPERATION_CANCELLED`. A save that has already published can still succeed. Check the library before retrying. Each provider accepts at most two concurrent jobs per UID and four in total. Excess work returns `OPERATION_BUSY`. The provider retains up to 16 completed results for up to two minutes in memory. Missing or expired tickets return `OPERATION_NOT_FOUND`.

```sh
P=content://org.agentos.assistant.photos
android_user=$(am get-current-user)
content call --user "$android_user" --uri "$P" --method media/list --arg '{"mediaType":"all","preset":"last_7_days","limit":20}'
content call --user "$android_user" --uri "$P" --method media/list --arg '{"mediaType":"video","query":"trip"}'
content call --user "$android_user" --uri "$P" --method albums/list --arg '{}'
content call --user "$android_user" --uri "$P" --method media/get --arg '{"mediaId":42,"mediaType":"image"}'
content call --user "$android_user" --uri "$P" --method media/favorite --arg '{"mediaId":42,"mediaType":"image","favorite":true}'
content call --user "$android_user" --uri "$P" --method media/trash --arg '{"mediaId":42,"mediaType":"image"}'
content call --user "$android_user" --uri "$P" --method media/restore --arg '{"mediaId":42,"mediaType":"image"}'
content call --user "$android_user" --uri "$P" --method albums/create --arg '{"album":"旅行","root":"Pictures"}'
content call --user "$android_user" --uri "$P" --method media/move --arg '{"mediaId":42,"mediaType":"image","album":"旅行"}'
content call --user "$android_user" --uri "$P" --method media/move --arg '{"mediaId":43,"mediaType":"video","album":"旅行","root":"Movies"}'
content call --user "$android_user" --uri "$P" --method media/save --arg '{"sourcePath":"/data/local/agentos/work/result.png","album":"Taku","displayName":"result.png"}'
```

| Method | Arguments and behavior |
| --- | --- |
| `media/list` | Optional `mediaType`: `all` (default), `image`, `video`; exact `album`; case-insensitive `query` substring in display name, album or relative path; `favoriteOnly:false`; `includeTrashed:false`; `limit:20` (1–50); `offset:0` (nonnegative). Optional `preset`: `today`, `yesterday`, `last_7_days`, or both `from`/`to` epoch milliseconds, inclusive/exclusive. Never combine preset and range. With neither, all dates are included. Presets use the device timezone and `last_7_days` includes today plus the preceding six local days. |
| `media/get` | Required positive integer `mediaId`; optional `mediaType:image|video`; `includeTrashed:true` by default. If type is omitted, both collections are checked; an ID matching both yields `PHOTO_AMBIGUOUS_ID` and must be retried with a type. |
| `albums/list` | Optional `mediaType:all|image|video`, `limit:50` (1–100), `offset:0`. Non-trashed media grouped by `(album,relativePath)`, with `imageCount`, `videoCount`, `totalCount`, `latestDateMs`; newest first, then album and path. |
| `albums/create` | Required `album`: 1..64 ASCII letters/digits/spaces/hyphens/underscores/CJK, outer spaces trimmed, no traversal/separators/dots/control/bidi. Optional `root:Pictures` (default), `Movies` or `DCIM`. Safely creates the shared `<root>/<album>/` directory; rejects symlink roots/targets. Returns `{album,relativePath,created,alreadyExisted}`; an existing regular directory is a successful no-op. |
| `media/move` | Required positive non-trashed `mediaId` and safe `album`; optional `mediaType:image|video` (omit to search both; ambiguous ID fails). Images allow `root:Pictures` (default) or `DCIM`; videos allow `root:Movies` (default) or `DCIM`. Videos cannot move into Pictures, images cannot move into Movies (`INVALID_ALBUM_ROOT`). Updates the authoritative Images/Video collection and verifies exact album/path, filename/size and non-trash state. Returns updated metadata plus `previousRelativePath`. |
| `media/favorite` | Required `mediaId` and Boolean `favorite`; optional `mediaType:image|video`. Trashed items cannot be favorited. Returns the verified updated item. |
| `media/trash` | Required `mediaId`, optional `mediaType:image|video`. Sets system Trash and a 30-day expiry; never hard-deletes. Returns the item read back with trash explicitly included. |
| `media/restore` | Required `mediaId`, optional `mediaType:image|video`. Includes trashed rows when locating the item, clears Trash and expiry, and returns the verified item. Already-restored items are accepted. |
| `media/save` | Required `sourcePath`: a symlink-free regular file strictly inside `/data/local/agentos/work` or `/data/local/agentos/tmp`, without `.`/`..` path segments. Size 1–64 MiB. Magic bytes must identify JPEG, PNG, WebP or GIF; MIME never comes from the extension. `album` defaults to `Taku`: 1–64 ASCII letters/digits/spaces/hyphens/underscores or CJK characters (outer spaces trimmed), no paths or dots. Optional `displayName`: 1–120 characters, no path separators, `..`, leading dot or control characters. Omit to generate a name with the detected extension. Publishes to `Pictures/<album>/` through a pending row; a failed save removes its new row. |

Empty newly created album directories are not returned by `albums/list`: Android MediaStore derives albums from published media rows. An album becomes visible once an image/video is saved or moved into it. Directory creation pins the matched public root directly (never opening `/` or search-only ancestors) and checks root and target with `NOFOLLOW_LINKS`.

Lists return `{items,total,limit,offset,nextOffset}` (`nextOffset:null` at the end); media lists also return `timezone`. Media items contain `mediaId,mediaType,displayName,album,relativePath,mimeType,sizeBytes,width,height,durationMs,dateTakenMs,dateAddedMs,dateIso,isFavorite,isTrashed`. Dates in the response are milliseconds (MediaStore's seconds-based `date_added` is converted); `dateIso` and sorting use positive capture time, otherwise added time, descending with ID descending as a tie-breaker. Image `durationMs` is zero. Only non-trashed images have `readUri:content://org.agentos.assistant.photos/images/<id>` for the existing byte-reading interface. No filesystem media paths are exposed.

The native tool always asks for approval for `trash` and `save`, even in full mode. Trash cards show authoritative filename, album, relative path, size and type; save cards show the source file and destination album/name. `favorite`, `restore`, `create_album` and `move` ask in ask mode and run in full mode. Create cards show the target album/path; move cards show real media ID/type/name/current path and the target album/path. The broker passes the `revision` from `media/get` as internal `expectedMedia` for approved moves. The update matches the volume, ID, MediaStore generation and published, non-trashed state. A stale revision or zero matching rows returns `PHOTO_CHANGED_SINCE_APPROVAL`. Inspect the item again before requesting a new approval. All writes are blocked in read-only conversations, including queued approvals after the mode changes. Do not call `confirm_action` separately. Direct trusted CLI calls use the same store/validation but do not pass through conversation approval; use the native tool for interactive confirmation.

New call errors include `INVALID_MEDIA_TYPE`, `INVALID_MEDIA_ID`, `INVALID_LIMIT`, `INVALID_OFFSET`, `INVALID_PRESET`, `INVALID_TIME_RANGE`, `INVALID_QUERY`, `INVALID_ALBUM`, `INVALID_DISPLAY_NAME`, `INVALID_ARGUMENT`, `INVALID_JSON`, `REQUEST_TOO_LARGE`, `RESULT_TOO_LARGE_NARROW_QUERY`, `PHOTO_AMBIGUOUS_ID`, `INVALID_ALBUM_ROOT`, `PHOTO_INVALID_ALBUM` (directory unavailable/not a directory/root replaced), `PHOTO_SYMLINK_REJECTED`, `PHOTO_CHANGED_SINCE_APPROVAL`, `PHOTOS_CONFIRMATION_REQUIRED`, `TURN_NOT_ACTIVE`, `PERMISSION_DENIED`, `PHOTO_INVALID_SOURCE`, `PHOTO_SIZE_LIMIT`, `PHOTO_UNSUPPORTED_FORMAT`, `PHOTO_SOURCE_CHANGED`, `PHOTO_PERMISSION_DENIED`, `PHOTO_NOT_FOUND`, `PHOTO_SOURCE_UNAVAILABLE`, `PHOTO_UPDATE_NOT_VERIFIED`, `PHOTO_SAVE_FAILED`, `PHOTO_SAVE_NOT_VERIFIED`, `PHOTO_ACTION_UNSUPPORTED`, and `PHOTO_PROVIDER_ERROR`. Fix validation errors; resolve ambiguous IDs with a media type. A mutation may have taken effect before a verification error: read its state before retrying. If a save reply is lost, inspect the target album before saving again.

The legacy query/read interface exposes only published, non-trashed images:

Run on the device and replace the example filters and item ID with the user's actual selection. Quote each URI, and URL-encode individual filter values before constructing it.

```sh
P=content://org.agentos.assistant.photos
android_user=$(am get-current-user)
content query --user "$android_user" --uri "$P/images?album=NightLamp&limit=50"
content query --user "$android_user" --uri "$P/images?album=NightLamp&limit=50&afterId=42"
content query --user "$android_user" --uri "$P/images/42"
```

Query `/images` for a list or `/images/<id>` for metadata on one item. The columns are `_id`, `_display_name`, `datetaken`, `relative_path`, `mime_type`, `_size`, `bucket_display_name`, `width` and `height`. Results are ordered by ascending `_id`. For a next page keep the same filters and set `afterId` to the last returned ID. An empty query is valid and may mean no matching published images. The accepted URI parameters are:

| Parameter | Value |
| --- | --- |
| `album`, `name` | Exact album display name and exact filename. Each is 1–255 characters. |
| `from`, `before` | Capture time in Unix milliseconds. `from` is inclusive, `before` is exclusive, and `from` must be less than `before`. |
| `afterId` | Nonnegative lower bound for the image ID, exclusive. |
| `limit` | 1–100 rows, default 50. |

`content read --user "$android_user" --uri "$P/images/42"` writes the original image bytes to stdout. Use the same filters on the item URI to ensure it still belongs to the intended selection. For an authorized workflow that needs a local file, redirect to a private task-specific temporary path, check stderr and verify the byte count against `_size`, and remove the temporary copy when finished. An item must have a published size greater than zero and at most 64 MiB. Close the read descriptor when done so its anonymous snapshot can be freed.

Root, system, ADB shell (UID 0/1000/2000) and platform-signed callers may query, read or call. Ordinary third-party apps have no access, even with broad App Permission Center grants. Direct `insert`/`update`/`delete` and writable file descriptors remain unsupported; writes use the bounded `call` methods above. The legacy query/read errors are:

| Code | Meaning and action |
| --- | --- |
| `PHOTO_READ_BUSY` | Two snapshots are being prepared, or this calling process already has one in progress. Wait briefly and retry once. |
| `PHOTO_CHANGED_DURING_READ` | The returned length differed from the selected published size. Re-query, confirm the same selection and retry once. |
| `PHOTO_READ_TIMEOUT` | The snapshot could not be prepared within 30 seconds. Report that the read timed out. |
| `PHOTO_NO_SPACE` | The staging filesystem cannot reserve the image bytes while keeping 64 MiB free. Report insufficient storage. |
| `PHOTO_SIZE_LIMIT` | The reported size is missing, zero or over 64 MiB. Report the unsupported size. |
| `PHOTO_SOURCE_UNAVAILABLE`, `PHOTO_READ_UNAVAILABLE` | The source query or byte read failed. Report that the library or item could not be read. |
| `PHOTO_STAGE_UNAVAILABLE`, `PHOTO_STAGE_CHANGED` | Secure local staging could not be prepared or verified. Report that the read is unavailable. |
| `PHOTO_NOT_FOUND` | The selected item no longer matches or no longer opens. Re-query for the current selection. |
| `PHOTO_INVALID_URI`, `PHOTO_INVALID_FILTER`, `PHOTO_INVALID_NUMBER`, `PHOTO_INVALID_TIME_RANGE` | Correct the URI, duplicate or unsupported filters, ID or numeric value, or capture-time range. |
| `PHOTO_USE_URI_FILTERS` | Use URI parameters with the fixed column set and ordering. |
| `PHOTO_READ_ONLY`, `PHOTO_TRUSTED_CALLER_REQUIRED` | The operation or caller is outside this provider's access. |

A provider lookup or reading failure does not establish an empty album. If the source is unavailable or absent on an older build, offer the system photo picker if the user can select the files there.

### Taku Surf

Surf is the Agent's browser; the image does not make it the default browser, and Android Settings owns that choice. Read it with `cmd role get-role-holders --user 0 android.app.role.BROWSER`. `am start -a android.intent.action.VIEW -d 'https://example.org/'` opens a link in the user's default browser, which is Surf only if the user chose it; add `-p org.taku.surf` to open it in Surf. On an unlocked user, shell/root and designated Taku callers can control Surf via `$S`. Other apps go through the App Permission Center: `taku.control` allows `capabilities`, `settings/read` and `webapps/list`; every other method needs `taku.root`; `agent/execute` and `agent/revoke` are for the Broker only. Otherwise the call returns `PERMISSION_DENIED`.

```sh
taku_call "$S" capabilities '{}'
taku_call "$S" settings/read '{}'
taku_call "$S" settings/set '{"userAgentOverride":"Taku Surf QA"}'
taku_call "$S" settings/set '{"userAgentOverride":null,"searchEngine":"duckduckgo","desktopMode":true,"textZoom":110}'
taku_call "$S" bookmarks/list '{}'
taku_call "$S" bookmarks/add '{"url":"https://example.org/","title":"Example"}'
taku_call "$S" bookmarks/remove '{"url":"https://example.org/"}'
taku_call "$S" history/list '{"limit":20}'
taku_call "$S" history/clear '{}'
taku_call "$S" data/clear '{}'
taku_call "$S" sessions/create '{"url":"https://example.org/","group":"Research","pinned":false}'
taku_call "$S" sessions/show '{"sessionId":"SESSION_ID"}'
taku_call "$S" sessions/stop '{"sessionId":"SESSION_ID"}'
taku_call "$S" sessions/list '{"limit":50,"offset":0,"query":"example","group":"Research"}'
taku_call "$S" sessions/list '{"offset":NEXT_OFFSET}'
taku_call "$S" sessions/update '{"sessionId":"SESSION_ID","group":"Research","pinned":true}'
taku_call "$S" sessions/groups '{}'
taku_call "$S" sessions/deduplicate '{}'
taku_call "$S" sessions/closeGroup '{"group":"Research","includePinned":false}'
taku_call "$S" sessions/closeInactive '{"olderThanMs":604800000,"includePinned":false}'
taku_call "$S" sessions/closeAll '{"includePinned":false}'
taku_call "$S" cdp/send '{"request":{"id":1,"method":"Target.getTargets"}}'
taku_call "$S" cdp/send '{"targetId":"TARGET_ID","documentId":"DOCUMENT_ID","request":{"id":2,"method":"Runtime.evaluate","params":{"expression":"document.title","returnByValue":true}}}'
taku_call "$S" webapps/inspect '{"sessionId":"SESSION_ID","documentId":"DOCUMENT_ID"}'
taku_call "$S" webapps/install '{"candidateId":"CANDIDATE_ID"}'
taku_call "$S" webapps/list '{}'
taku_call "$L" layout/get '{}'
taku_call "$L" layout/move '{"key":"pwa:WEBAPP_ID","page":1,"index":0}'
```

`settings/read` returns `userAgentOverride`, `effectiveUserAgent`, `defaultUserAgent`, `searchEngine` (`google`, `duckduckgo`, `bing`, `kagi`), `desktopMode` (boolean), and `textZoom` (`75`..`175`). `settings/set` accepts any non-empty subset of those fields. `bookmarks/add` normalizes `url` and updates an existing entry if already bookmarked (returns `BOOKMARK_LIMIT` above 200); `bookmarks/remove` accepts `bookmarkId` or `url`. `history/list` accepts optional `query` and `limit`; `history/clear` clears all recorded visits and the stored site icons. `data/clear` is the settings page's **Clear cache & cookies**: it clears cached files, stored site icons, every site cookie and site storage (`localStorage`, IndexedDB, Web SQL), and returns `{status:"cleared"}`. An open page keeps what it already loaded and can store it again, so reload or close signed-in tabs afterwards. History, bookmarks, tabs and installed websites are kept. `sessions/stop` stops a loading page and leaves the session `ready` on the page that is on screen. `sessions/stop` requires `taku.root` for third-party callers. `bookmarks/*`, `history/*` and `data/clear` are for trusted callers only (ADB shell, system, root and Taku Assistant): any other app gets `PERMISSION_DENIED`, whatever it was granted. Any other app reaches only the sessions it created: `sessions/list`, `Target.getTargets` and `sessions/closeAll` cover only those, another session ID returns `SESSION_NOT_FOUND` and another target ID `TARGET_GONE`. Surf does not keep that link across a Surf restart, after which only trusted callers reach the session.

A Surf window on another display, such as a BScreen, shows only the sessions opened on that display and those of its BScreen allocation. Its start page, suggestions and **Tabs** sheet leave out the owner's bookmarks, history and other tabs, and its menu and settings page have no bookmarks, history or clearing. Showing any other tab there returns `SESSION_NOT_FOUND`. To read or change the owner's data, call `$S` as a trusted caller.

The **Tabs** sheet shows the sessions in `sessions/list` as a visual card grid with search (when 4+ tabs are open, and for as long as a search is active so it can always be cleared), horizontal tab-group / **Pinned** filter chips, a live renderer count (`live/max live`), long-press tab actions (**Pin/Unpin**, **Move to group**, **Close**), a **Clean up** menu (close duplicates, close 7+ day inactive, close unpinned, close all), and lazy 40-tab pagination. The grid decodes previews off the UI thread only for the cards on screen (at most 16 at a time) and drops them when the cards scroll away. The current tab appears first, followed by pinned tabs and recently used tabs. Tap a card to run `sessions/show` or its close button to run `sessions/close`. **New tab** calls `sessions/create` (optionally passing `url`, `group`, `pinned`) and shows the returned session.

Capacity is separate per owner: the phone owner's tabs up to **500**, each agent BScreen allocation **32**, each ephemeral display **32**, and each ordinary app (`taku.root` caller) **32**, with **128** for all apps together (sessions an app created stay in the apps' pool after a Surf restart, when Surf no longer knows which app it was). `capabilities` reports `maxOwnerSessions`, `maxAgentSessionsPerAllocation`, `maxAppSessionsPerApp` and `maxAppSessions`; a full pool returns `SESSION_LIMIT` and closing a session frees its place. Live WebView renderers adapt dynamically (4–8 by available RAM, shrinking to 2–3 under memory pressure). An evicted tab hibernates its WebView back/forward state and a WebP preview to disk (`hibernated:true`) and `sessions/show` restores that history. A tab restores only the snapshot of its latest hibernation: once a hibernated tab is live again its snapshot is spent, and when a later snapshot cannot be kept (over 256 KiB, a failed write, or over the storage budget) the tab reopens from its last confirmed GET (`recoverableUrl`) instead of older history. A page reached by a form submission is never treated as a GET after a restore. Previews and snapshots share a disk budget: 24 MiB per app, 64 MiB for all apps, 384 MiB in total; a write over budget is skipped (no preview, or reopening from `recoverableUrl`).

`sessions/list` accepts optional `limit` (`1..500`), `offset`, `query` (matches title, URL and group), `group` and `pinnedOnly`, returning `totalCount`, `offset`, `hasMore`, `nextOffset` (null on the last page), `liveTargetCount`, `maxLiveTargets` and `groups` alongside `sessions` (each carrying `group`, `pinned` and `hibernated`). Every page, groups included, fits the provider's response limit: while `hasMore` is true, call again with `offset` set to `nextOffset` to read every session. Group names are 1–40 printable characters; names that differ only in case are one group everywhere (`groups` counts, the `group` filter, `sessions/closeGroup`, `sessions/deduplicate` and the sheet's chips), and a tab assigned `research` joins an existing `Research` group under that spelling. The **Pinned** chip and `pinnedOnly` are not groups, so a group named `__pinned__` is an ordinary group. `sessions/update` updates `group` (or `null`/empty to clear) and/or `pinned` on a `sessionId`. `sessions/groups` lists group names with `count` and `pinnedCount`. `sessions/deduplicate` (optional `group`) closes unpinned duplicates of the same URL but never a tab shown in any window or the main display's current tab; only when no copy of a URL is shown or pinned does it keep the most recently used one. It returns `{status:"deduplicated",closedCount,remainingCount}`. `sessions/closeGroup` (`group`, optional `includePinned` default `false`) and `sessions/closeInactive` (`olderThanMs`, optional `includePinned` default `false`; never a tab shown in a window) close matching tabs; `sessions/closeAll` accepts optional `includePinned` (default `true`) and closes all visible sessions, returning `{status:"closed",closedCount}`. Affected browser views show the start page. An empty scope returns `closedCount:0`. Website sign-ins and installed websites are preserved. Read `sessions/list` to confirm. `STORAGE_UNAVAILABLE` means Surf could not save the change. `INVALID_ARGUMENT` rejects unexpected fields.

Passkeys (WebAuthn): `capabilities` returns `webAuthentication` (whether passkeys work for the caller's display: the Agent's leased display, the calling window's, or else the phone's own) and `webAuthenticationSupport` `{available, engineSupported, credentialProvider, displayId, reason}`, with `reason` one of `AVAILABLE`, `ENGINE_UNSUPPORTED` (the WebView cannot pass WebAuthn to Credential Manager), `DISPLAY_UNSUPPORTED` (any display but the phone's own, such as a BScreen), `NO_CREDENTIAL_PROVIDER` (no credential provider service installed) or `SETUP_FAILED` (the WebView refused the browser setting). Where passkeys are not available, Surf hides WebAuthn from pages (no `PublicKeyCredential`; `navigator.credentials` requests with `publicKey` fail with `NotSupportedError`) so sites offer their other sign-in methods; password and other credential requests are untouched.

The error card uses `sessions/reload`. Read `status` and `error` from the session after navigation. **More options > Developer tools > Diagnostics** shows `capabilities {}`. In a standalone web app, **Open in browser** uses `sessions/showBrowserChrome`.

**More options > Settings** shows the WebView default, the effective User-Agent from `settings/read`, and the current tab's `appliedUserAgent` from `sessions/list`. Save calls `settings/set` with `userAgentOverride`. Restore passes `null`. Values must be 1–512 printable ASCII characters after trimming spaces. Other values return `INVALID_ARGUMENT`. Existing tabs keep their applied value until reload. Back returns to the same tab.

Close or reload a session with `sessions/close` or `sessions/reload` and `{sessionId}`. `sessions/back`, `sessions/forward`, and `sessions/showBrowserChrome` take the same parameter. `sessions/navigate` adds `url`. Omit `url` from `sessions/create` for an empty session. When a session is dormant, use `sessions/show` to restore it from its last confirmed GET.

For CDP, `Target.getTargets` needs no target. `Page.navigate {url}`, `Page.reload {}`, `Page.getNavigationHistory {}` and `Page.removeScriptToEvaluateOnNewDocument {identifier}` need `targetId`. `Runtime.evaluate {expression,returnByValue:true}` and `Page.addScriptToEvaluateOnNewDocument {source}` also need the current `documentId`. Read registrations with `scripts/list {targetId}`. Inspect both the outer `ok` and inner CDP `error`. Surf advertises `taku.surf.cdp/1`, a device-only subset. Discover the installed WebView's capabilities before using scripts. A provider without isolated-world, document-bound execution returns `NO_WEBVIEW_FEATURE` for evaluation. Evaluation returns only synchronous JSON values or `undefined`; promises, page globals, remote handles and iframe contexts are unavailable. Script bodies and evaluation results are limited to 32 KiB. Start scripts apply to top-level same-origin documents for the lifetime of that target. After `TIMEOUT`, read state before further operations and do not automatically resubmit a script.

An install preview binds to the current document and lasts 60 seconds. Follow `kind` and the preview metadata to distinguish a PWA from a shortcut. `webapps/open` and `webapps/remove` accept `{webAppId}`. The Home position is in `layout/get` under `pages[].items[]` with `type:"webApp"`, `webAppId`, `key`, `label`, `page` and `index`. `layout/move` accepts an optional `index`. Missing placement returns `NOT_ON_HOME` and folder moves for web apps return `INVALID_ARGUMENT`. Repeat installs preserve the existing position. After `HOME_UNAVAILABLE`, inspect Surf sync state and Home layout before repeating an operation. Closing or removing a web app keeps its website data.

Common errors include `INVALID_ARGUMENT`, `UNKNOWN_METHOD`, `USER_LOCKED`, `PERMISSION_DENIED`, `SESSION_NOT_FOUND`, `SESSION_LIMIT`, `TARGET_LIMIT`, `TARGET_GONE`, `STALE_DOCUMENT`, `DOCUMENT_NOT_READY`, `TARGET_BUSY`, `NO_HISTORY`, `DISPLAY_REQUIRED`, `RESULT_TOO_LARGE`, `CANDIDATE_EXPIRED` and `WEBAPP_NOT_FOUND`. Refresh IDs via their corresponding list after a navigation, eviction, or restart.

#### Native Agent Surf tool

When the active thread advertises `taku_phone.surf`, send `{action,...fields}`. Threads retain the tools they received at creation. Start a new thread if an older one lacks Surf. Results use the same `ok`, `result`, `code` and `message` envelope as the device methods. `SCRIPT_EXCEPTION` includes bounded exception details. `SURF_UNAVAILABLE` means the Surf provider could not be reached; a refusal keeps its own code (for example `PERMISSION_DENIED`).

| Actions | Additional fields |
| --- | --- |
| `capabilities`, `settings_read`, `session_groups`, `targets_list`, `webapps_list`, `webapps_layout` | None |
| `sessions_list` | Optional `limit` (1–500), `offset`, `query`, `group`, `pinnedOnly` |
| `settings_set` | `userAgentOverride` (string or null) |
| `session_create` | Optional `url`, `group`, `pinned` |
| `session_update` | `sessionId` and at least one of `group` (string, or null to clear) and `pinned` |
| `sessions_close_all` | Optional `includePinned` (default true) |
| `sessions_deduplicate` | Optional `group` |
| `sessions_close_group` | `group`, optional `includePinned` (default false) |
| `sessions_close_inactive` | `olderThanMs`, optional `includePinned` (default false) |
| `session_show`, `session_close`, `back`, `forward`, `reload`, `show_browser_chrome` | `sessionId` |
| `navigate` | `sessionId`, `url` |
| `navigation_history`, `scripts_list` | `targetId` |
| `evaluate` | `targetId`, `documentId`, `expression` |
| `script_add` | `targetId`, `documentId`, `source` |
| `script_remove` | `targetId`, `identifier` |
| `webapp_inspect` | `sessionId`, `documentId` |
| `webapp_install` | `candidateId` |
| `webapp_open`, `webapp_remove` | `webAppId` |
| `webapp_move` | `webAppId`, `page`, optional `index` |

For session, target, script, inspect, install and web app open operations, request and open Surf with the current thread's `request_apps` and `open_app` tools. The Broker supplies the BScreen lease and scopes all resulting IDs to that allocation. Sessions the agent creates belong to that allocation: they are listed again after Surf restarts or is reopened on the screen, and they are closed when the allocation ends, except one the user is viewing on the main display, which becomes an ordinary tab. `readOnly` permits local reads such as session lists and navigation history. `webapp_inspect` may request the open page’s manifest and icons. Both inspection and evaluation require a writable conversation. In `ask` mode, review the action and its target on the approval card. A screen under user control or a changed allocation can return `SCREEN_AGENT_PAUSED` or `SCREEN_CHANGED`. After `DISPLAY_REQUIRED`, open Surf on the allocated screen and read its current sessions. For example, use `{"action":"session_create","url":"https://example.org/"}` after opening Surf, then `session_show` with the returned ID and `sessions_list` to read the committed document.

`sessions_list` and `session_groups` are reads. `session_create`, `session_update`, `sessions_close_all`, `sessions_close_group`, `sessions_close_inactive` and `sessions_deduplicate` are writes: `readOnly` refuses them with `PERMISSION_DENIED`, `ask` shows them on the approval card first, and they obey the same lease rules as `session_close`. Each reaches only the sessions of the caller's own allocation (those `sessions_list` returns there); another allocation's sessions, groups and tabs are never listed, renamed or closed. Page through a long list with `{"action":"sessions_list","offset":NEXT_OFFSET}` until `hasMore` is false. Field values outside the ranges above, a `null` group outside `session_update`, or a `session_update` without a change return `INVALID_ARGUMENT` before anything reaches Surf.

### Taku recent tasks (Quickstep presentation)

```sh
R=content://com.android.launcher3.taku.recents
taku_call "$R" list
taku_call "$R" show
taku_call "$R" open TASK_ID
taku_call "$R" remove TASK_ID
taku_call "$R" home
```

`list` returns `tasks[]` (`taskId,userId,component,label`) in Android recent order for the current user and visible profiles, excluding HOME/Recents. Restored tasks may have no live activity, labels may be null, and split tasks may be separate. The interface exposes neither thumbnails nor visual grouping. `show` queues the native overview animation (`queued:false` if visible); a disconnected SystemUI or full queue returns an error. Pass a current integer task ID to `open` or `remove`; invalid/stale IDs fail. `remove` dismisses a task and preserves app data. Check visibility with `dumpsys activity activities` and underlying tasks with `dumpsys activity recents`. Older images may lack the provider. Keep Quickstep as the system recents/gesture service.

### Native video delivery

`taku_phone.save_video` and the Android provider use the same permission-checked downloader. Root, system, shell, and platform-signed components have direct access. Ordinary apps need `taku.control` from App Permission Center. Native phone writes still require the conversation's ordinary write approval.

```sh
content call --uri content://org.agentos.assistant.media-delivery --method submit --arg '{"url":"HTTPS_MP4_URL","stableId":"app/job/output","maxBytes":268435456}'
content call --uri content://org.agentos.assistant.media-delivery --method status --arg JOB_ID
content call --uri content://org.agentos.assistant.media-delivery --method cancel --arg JOB_ID
```

`submit_native` takes the same fields plus `thread` (1–120 letters, digits, `_` or `-`) and a caller-generated UUID `jobId`; `cancel_native` takes that UUID and can cancel before submission completes. Both are restricted to root, system, shell and platform-signed components. Ordinary apps cannot select a conversation namespace.

Submission returns a job ID. Poll status from the same UID until it returns `state:"complete"` with a `receipt`, or an error. The same UID can cancel an in-flight job. If publication already completed, the gallery video remains and can be reused. The tool polls with backoff and cancels on turn interruption or timeout. It returns `{mediaUri,devicePath,bytes,reused,scanned,notificationPosted}` when complete. `notificationPosted:false` means notifications are disabled.

The provider accepts HTTPS MP4, a stable ID (1–200 characters), and an optional 16–268435456 byte limit. Each request and redirect connects only to validated public IP addresses. The downloader retries transient network and truncation failures and HTTP 408/429/5xx up to three attempts within a 15-minute transfer window. A read stalls out after 25 seconds without data. The provider verifies size and `ftyp` before publishing. Native and privileged direct callers share `Movies/Taku/` and reuse the verified video for the same stable ID. Ordinary apps have separate folders and a quota of 128 stored videos totaling 1 GiB. The provider reserves concurrent writes and keeps 64 MiB of storage free. Up to four jobs run at once, with one per native conversation or direct caller. Errors include `MEDIA_HOST_NOT_ALLOWED`, `MEDIA_HTTPS_URL_REQUIRED`, `MEDIA_SIZE_LIMIT_INVALID`, `MEDIA_TOO_LARGE`, `MEDIA_INVALID_MP4`, `MEDIA_HTTP_403`, `MEDIA_TRANSFER_FAILED`, `MEDIA_STORAGE_QUOTA`, `MEDIA_STORAGE_LOW`, `MEDIA_CALLER_BUSY`, `MEDIA_TARGET_BUSY`, `MEDIA_DELIVERY_BUSY`, `MEDIA_CANCELLED`, `MEDIA_SCAN_FAILED`, `MEDIA_EXISTING_INVALID`, and `PERMISSION_DENIED`. Preserve `stableId` when retrying. Refresh expired signed URLs through the original creative job and keep URLs out of receipts.

## Device capabilities

Read what this phone can do before relying on hardware: Live Talk barge-in, lens switching,
calls, background screens, root runtime, 16 KB pages or the Island cutout layout.

```sh
sh /system_ext/bin/taku-device device.capabilities
taku_call "$V" capabilities
```

`taku-device device.capabilities` returns `{"ok":true,"result":{"schema":"taku.device-capabilities/1","capabilities":[...]}}`.
Each entry is `{id,status,reason,source,detail}`. `status` is `available`, `degraded` (works with a
limitation) or `unavailable`; `reason` is a stable code, null only when available; `detail` is
human-readable and may change. Ids and reasons:

| id | Reasons |
|---|---|
| `aec` | `AEC_UNAVAILABLE`, `AUDIO_ENGINE_UNAVAILABLE` |
| `liveTalk` | `AEC_UNAVAILABLE` (degraded: turn-taking), `AUDIO_ENGINE_UNAVAILABLE` |
| `camera.multi` | `NO_LOGICAL_MULTI_CAMERA` (separate front/rear only), `SINGLE_CAMERA`, `NO_CAMERA`, `CAMERA_SERVICE_UNREADABLE` |
| `telephony` | `NO_TELEPHONY_FEATURE`, `NO_SIM` |
| `volte` | `NO_TELEPHONY_FEATURE`, `NO_IMS_FEATURE`, `NO_SIM` (IMS registration is not checked) |
| `virtualDisplay` | `NO_SECONDARY_DISPLAY_FEATURE` |
| `rootRuntime` | `RUNTIME_NOT_INSTALLED`, `RUNTIME_NOT_RUNNING` |
| `pageSize16k` | `BOOTED_WITH_4K_PAGES`, `KERNEL_PAGE_SIZE_4K` |
| `displayCutout` | `DISPLAY_UNREADABLE`; `detail` starts with `kind=none`, `center-hole`, `corner-hole`, `notch` or `landscape` |

The probe is read-only and reads no unique identifiers. Its AEC and Live Talk rows come from
`$V` method `capabilities` (no argument, no extras), which returns
`{"ok":true,"result":{"schema":"taku.audio-capabilities/1","aecAvailable":true,"liveTalkDuplex":"full-duplex","liveTalkDegradedReason":null}}`.
That is the same check Live Talk and the Taku Audio status screen use. It is read-only: no
settings, keys or session data. Shell, system, root and platform-signed callers read it directly;
other apps need `taku.control` or get `PERMISSION_DENIED`. A running session's actual mode
(including `AEC_STOPPED` mid-session) is `result.liveTalk.duplex` and `degradedReason` from
`assistant/get`. The Island's laid-out shape is `cutout` in its state.

### Optional TikTok LIVE outfit preview

The Observer controls are trusted-only (UID 0/1000/2000, self, or platform-signed).
Ordinary applications get `SecurityException("permission_denied")` even with
`taku.control` or `taku.root`, because the LIVE session is global, not caller-owned.

Read `content://org.agentos.shopping.api` method `status` for consent switches,
connection, current LIVE eligibility and preparation state. When connected,
`progressNotifications` reports the observer's `ready`, `notifications_disabled`
or `channel_disabled`. Blocked progress can yield `phase=needs_progress_notifications`
or `acceptanceStage=progress_unavailable` with the reason in `acceptanceCode`.
`reminderState=not_connected` is expected outside LIVE. In a verified room,
check for `connecting`, `ready`, `pending_approval`, `not_authorized`,
`registration_failed`, `disconnected`, or a Proactivity notification error
(`notifications_disabled`, `channel_disabled`, `notification_unavailable`).
Review updated observer approval and both apps' notification permissions.
A publication receipt does not establish that SystemUI displayed the choice.
When a product title is unreadable, vision can send a LIVE screenshot to
system AI before Try on, even with a visible product card. Upgrading from the
older no-card policy leaves `vision` off and keeps the other two settings.
Explain this scope and obtain fresh consent before setting `vision=true`.
Closing XMax does not remove the uploaded outfit reference from provider storage.

`configure` only
changes the actual boolean switches `enabled`, `classification` and `vision`.
Call `tryOn` after the user's explicit request. It uses the verified current
LIVE reference and the saved Outfit provider. Recognition and model usage may be
billable. Use `retry` only after a new explicit user request.
`select` opens the frozen-frame picker, or accepts paired integer `x` and
`y` from 0 to 1000 for a point on that frame. `cancel` releases active preparation or
an open confirmation. It returns `no_active_attempt` when neither exists and leaves an
invitation visible. `runtime_busy` means the command was still queued and did not run.
See the setup guide for command results and fixed error codes.

For a running preview, `content://org.taku.tryon.api`
methods `minimize` and `expand` restore the existing preview without starting
a model. Use `status.position` for its bounds. The Observer reports
`phase=preview_active` and withdraws automatic invitations while it is open.
Verified TikTok LIVE detail surfaces still require the native room anchors.

Use `status.visionAttemptedThisVisit` and `status.reminderShownThisVisit` to
inspect visit deduplication. A confirmed exit followed by reentry permits a new
judgment subject to the global 60-second intervals. Product changes and temporary
unreadable windows preserve the visit.

XMax needs the separate fal matting credential. Read only `mattingKeyConfigured`,
`status.code` and `diagnostics`; `reference_matting_failed` and
`reference_matting_timeout` are pre-camera errors. A recognized XMax business
rejection can include `rtc.providerApiCode` alongside `providerStep` and
`providerHttpStatus`. Code `46017` means insufficient balance.

See the [Observer setup and device checks](../../../../../shopping-observer/README.md).

## Go2 development panel

The panel and CLI are optional. Check `pm path org.taku.go2lab` and `test -r /data/local/agentos/go2-lab/go2` first. If either is missing, report that the development kit is unavailable. Do not install it or grant permissions automatically. Run commands on the target phone as the system agent, root or ADB shell. In this section `go2` means `sh /data/local/agentos/go2-lab/go2`.

Read preferences with `go2 settings` or `content read --uri content://org.taku.go2lab.agent/settings`. The provider checks the Binder UID. Platform-signed callers are trusted. Ordinary callers require an App Permission Center decision for `taku.control`. Development signing cannot act as a trusted permission host, so a missing decision denies access. The session pipe is restricted to trusted callers. Never print or log its contents.

| Task | Commands and validation |
| --- | --- |
| Language | `go2 language` reads the choice. `go2 language en` and `go2 language zh` persist the same preference as the panel. Reopen the panel to refresh all labels. |
| Runtime | `go2 start simulation` starts offline. Only with explicit user consent, `go2 start PRIVATE_IPV4` selects a real device on the same LAN and attempts to connect. This replaces the previous session. Termux needs the RUN_COMMAND permission and may require the app in the foreground. `go2 phone` reads actual mode, IP and keyConfigured. `go2 stop` stops the runtime. |
| Connection | `go2 inspect`, `go2 connect`, `go2 disconnect`. Check source, connected and fresh telemetry. Never describe simulation as a real reading. `go2 device-key` accepts exactly 32 hexadecimal characters on stdin only while disconnected in real mode. Use the private settings UI for user entry. Never include a key in chat, logs or arguments. |
| Audio | `go2 audio`, `go2 audio-library`, `go2 audio-select ID`, `go2 audio-import clip.wav < clip.wav` (up to 10 MiB), `go2 audio-volume N` (integer 0–10), `go2 audio-refresh`, `go2 audio-prepare`, `go2 audio-play`, `go2 audio-stop`. Read back clip, state, volume and any requestError. |
| Camera | `go2 camera-start`, `go2 camera-frame`, `go2 camera-stop`. The binary packet starts with a 4-byte little-endian JSON length, then metadata and an optional JPEG. Check source, freshness and frame age. |
| Ownership and following | `go2 mode ai` or `go2 mode manual`, `go2 assistant-state`, `go2 assistant-stop`, `go2 follow-state`, `go2 follow-stop`. Only use `go2 follow-start REQUEST_ID` with a current single-use requestId issued by a user-requested follow plan. `go2 follow-observe JSON` takes token, frameKey and target from that same session. The real controller keeps locomotion disabled. Never retry a rejected or expired request automatically. |
| Observation | `go2 navigator-state`, `go2 navigator-sensors`, `go2 navigator-prepare`, `go2 navigator-clear`. The phone accuracy and freshness are separate from robot localization. `go2 map-state` reports provider configuration without the key. Use the installed taku-go2 skill for route and navigation arguments. |

A command error returns a nonzero exit code. `PHONE_SESSION_REQUIRED` means the service must be started from the matching app. For `PERMISSION_DENIED`, `TERMUX_PERMISSION_REQUIRED` or `FOREGROUND_REQUIRED`, tell the user which permission or foreground action is missing. `INVALID_MODE_OR_IP`, `INVALID_LANGUAGE` and `INVALID_DEVICE_KEY` leave the rejected value unapplied. `DISCONNECT_BEFORE_CONFIGURING_KEY`, `CONTROL_BUSY`, `FOLLOW_REQUEST_EXPIRED` and `OBSERVATION_ONLY` are runtime restrictions. Never infer successful actuation from a submitted command or bypass a requested confirmation.
