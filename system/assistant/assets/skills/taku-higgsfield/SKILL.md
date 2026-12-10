---
name: taku-higgsfield
description: Find product photos in the phone album, make or resume a video through official Higgsfield MCP, and verify the record, download, and playback in background Chrome. Also use for Higgsfield 相册找图、产品视频、生成记录和导出.
---

# Higgsfield on Taku

Use the authorized Higgsfield MCP for upload, quoting, submission, and status. Use the real Higgsfield Assets page in background Chrome for record verification and download. Keep the selected filenames, confirmed media IDs, quoted settings, and job ID together so the same job can be resumed.

## Connection and authorization

Taku offers the official OAuth MCP endpoint `https://mcp.higgsfield.ai/mcp` once in
`/data/local/agentos/home/.codex/config.toml` as `[mcp_servers.higgsfield]` with only
`url`; no API key is needed. Existing, disabled, edited or subsequently removed
configuration is respected. The receipt `taku-higgsfield-mcp.offered-v1` in the same
directory records that the offer was made; it is not a credential. After a failed
first write or deliberate removal, restore the connector explicitly with
`codex mcp add higgsfield --url https://mcp.higgsfield.ai/mcp` if the user requests it.

Before an MCP creation workflow, inspect the current MCP catalog/auth status
(`mcpServerStatus/list`, or `codex mcp list`). If `higgsfield` is `notLoggedIn`,
requires OAuth, or has no tools because authorization is missing, clearly tell the
user: “需要先完成 Higgsfield MCP 授权登录，完成后我才能继续使用接口。”
The on-device entry is `codex mcp login higgsfield`: it prints the authorization
link; open that link on this phone and let the user complete the original login
UI. Do not request, read or copy OAuth tokens or credentials. After login, reload
with `config/mcpServer/reload` (or start a new conversation) and verify the catalog
and workspace. If status is `unknown` and the tool list is empty, say that the
connection/authorization could not be verified and offer this login entry; do not
claim that the account is connected. Missing/disabled configuration also needs an explicit explanation.
Do not silently switch an unauthenticated MCP task into browser clicking. If the
user explicitly requested Cinema Studio or website operation, follow the Chrome
workflow below; that choice does not require MCP authorization.

## Check the account and find the photos

- Discover the `higgsfield` server and its live tools through the current conversation's MCP catalog. Use the authorized account and workspace. If an earlier submission is uncertain, check the existing job or the recent video records (`show_generations` with `type: "video"` and `only_completed: false`), plus the real website's Assets and account Usage, before starting another. A missing record alone does not resolve a transport timeout or establish the credit outcome.
- Locate photos through the assistant's read-only image library, available to the Agent without direct MediaProvider or shared-storage permissions. Get the Android user with `am get-current-user`. Query `content query --user "$android_user" --uri 'content://org.agentos.assistant.photos/images?album=NightLamp&limit=50'`, substituting the user's album and URL-encoding filter values. Results include `_id`, `_display_name`, `datetaken`, `relative_path`, `mime_type`, `_size`, `bucket_display_name`, `width`, and `height`. Filters are exact `album` / `name`, capture-time `from` (inclusive) / `before` (exclusive) in Unix milliseconds, `afterId` for pagination, and `limit` (1–100, default 50). Results are ordered by ascending `_id`; when a page is full, continue using its last ID as `afterId`. Convert the user's capture window using their time zone; picker dates can differ. Only published, non-trashed images are returned.
- Read an exact candidate with `content read --user "$android_user" --uri 'content://org.agentos.assistant.photos/images/ID' > /data/local/agentos/work/candidate-ID.jpg`, replacing ID with the returned numeric ID and choosing the correct extension. The provider streams read-only bytes, at most 64 MiB per item. Check the command succeeds and the file is nonempty before `view_image`; delete a partial staging file on failure. Match the visible product to the description and keep precise names and count. The interface rejects SQL selections/projections, writes, arbitrary content URIs and filesystem paths. Never include a distractor just to reach the count.
- On an older assistant without this provider, or on `PHOTO_SOURCE_UNAVAILABLE`, `PHOTO_READ_UNAVAILABLE`, `DeadObjectException`, or storage `Permission denied`, do not retry raw `content://media` queries or `ls /storage/emulated/0` in a loop, and do not conclude the album is empty. Use the Chrome system picker below or ask the user for the exact album/filenames. Never change SELinux, storage permissions, or credential boundaries to find photos.

## Create in background Chrome Cinema Studio

When the user requests Cinema Studio/browser creation, do the upload, settings, quote and submission in the real Chrome page; do not also submit through MCP. Hold Chrome with `request_apps`, call `open_app`, open `https://higgsfield.ai/cinema-studio`, then observe the loaded account/page. Use Desktop site only when the needed controls are absent in the mobile layout.

1. Identify the intended photos with the read-only library above before opening the upload dialog. On the visible reference-image/upload control, choose the device upload option, then use the Android picker's **Albums** or **Browse / Images** route to the confirmed album. Use its displayed filenames/thumbnails to select the exact photos and count, then its **Add / Open / Done** control. Labels vary: observe after each action rather than guessing coordinates or repeatedly toggling desktop/mobile mode. If a separate picker App needs ownership, acquire it through `request_apps` before operating it. Returning to Chrome is not proof of upload: verify the intended thumbnails have finished uploading.
2. Bound a blocked selection step: after two targeted attempts or two minutes without progress, stop repeating taps, searches, or navigation. If album identity/count is uncertain, use `ask_user`. If a user can resolve the picker, file upload, login or system permission, show that exact blocked page, call `hand_over_screen` as the last phone action, and end the turn. Tell the user to open the workspace card, select the named photos or confirm the specific permission, then reply when done. Tell them not to press Generate. Resume by observing the selected files and count; never claim the upload succeeded merely because control was handed over.
3. Set the requested duration, aspect ratio, resolution and available camera/light options. Focus the visible webpage prompt editor and use `type_text(target="web")`; observe the resulting text. On `BACKGROUND_WINDOW_UNAVAILABLE`, obtain a fresh observation and refocus once. If still unavailable, hand over the prompt editor; do not use global clipboard/key injection, cross-display input or repeated blind retries.
4. Observe the full photo count, settings and numeric credit quote. Explicit user confirmation of that quote and scope is required before Generate or any other paid submission. Upload permission and a handoff are not spending permission. If settings/price change, ask again. Submit only once after confirmation; preserve the job identity and reconcile an uncertain submission through Assets/Usage before any retry. No test or troubleshooting step may submit a paid generation.

## Choose a model from the live MCP catalog

1. Call `models_explore` with `{"action":"list","type":"video","limit":100}`. When `has_more` is true, repeat with the returned `next_page_token` as `after` until all pages are read. For a named preference, match its display name or ID against the live results. For a candidate's details, always send `{"action":"get","model_id":"ID_FROM_CATALOG"}` with the exact nonempty ID from the list. Use `model_id` for this call and `model` inside the generation and estimate `params`. If the preferred model cannot be found, consider the other live candidates unless the user explicitly requires that model.
2. Keep models whose schema supports the requested duration, resolution, aspect ratio, and all selected photos as separate image references in a generation mode. Check the reference limit, roles, required inputs, and mode in the model details. A first frame or an optional last frame alone does not satisfy a multiple-reference request. Skip workflows that require a source video when the user supplied photos only. Respect plan restrictions shown in the current billing workspace. Keep the full photo count unless the user explicitly allows a smaller set.

## Upload and quote in MCP

1. Call `media_upload` with `files: [{filename, content_type}, ...]` for the selected photos, or an individual `filename` and `content_type`. Match each returned `uploads` entry to its local file and keep its `media_id`. PUT the bytes directly from the phone to that entry's HTTPS `upload_url`. Following the returned headers, use `curl -q --silent --show-error --fail --output /dev/null --write-out '%{http_code}\n' --request PUT --header "Content-Type: $content_type" --data-binary "@$local_file" "$upload_url"`. Preserve the `@` before the absolute path so curl reads the file. A bare path sends text and can still receive HTTP 200. Verify HTTP 200 for each transfer. Keep signed URLs out of the user's receipt and log output. Pass confirmed media IDs to generation.
2. Confirm the byte transfers with `media_confirm` and `type: "image"`, passing `media_ids` or the individual `media_id`. Verify the confirmation covers all selected images. If a PUT returns HTTP 412 or a slot holds the wrong body, request a new `media_upload` slot for that file and confirm its new ID. Reuse successfully confirmed IDs for the same photos when resuming or quoting alternatives.
3. Use only the read-only `estimate_video_cost` for quotes. Pass the full `params` object with the catalog model ID in `model`, the reference generation mode where required, the prompt, requested duration, resolution and aspect ratio, `count: 1` for a single video, and the exact confirmed `medias` using the model's roles. Put camera and lighting in the prompt when the model has no dedicated controls. For a credit-funded run use `use_unlim: false`. Use a project or folder only when requested or according to the current MCP project preference.
4. Require a successful quote with `quote_ref`, a numeric `cost.credits_exact` or `cost.credits`, sufficient workspace credits, and no adjustments that change the requested output or remove reference photos. If the preferred model has a qualifying quote, keep it. Otherwise compare eligible alternatives and choose the lowest qualifying quote. A catalog entry or quote alone does not prove plan eligibility, so respect the current plan and any provider rejection. If no candidate qualifies, report why without submitting. Keep the chosen model, full settings, and its `quote_ref` for the one authorized submission.

## Submit once and wait for that job

1. When the video and spend are authorized and the quote matches, call `generate_video` once with `{params: {ref: "<quote_ref>"}}` to submit the quoted request. A tool timeout or missing widget is not permission to retry. If no job ID is returned, look in MCP history and the real Assets and Usage pages for the original request. Report an unresolved result and leave it unsubmitted a second time. Stop on a billing or plan rejection and report what the provider returned.
2. Keep the returned job ID. Poll `job_status` with `jobId` for that same task, respecting `poll_after_seconds`, until it completes or fails. Keep its recorded model, output duration, and status. When resuming, locate the original job before considering anything new.

## Verify, download, and play on the phone

1. Find Chrome through `taku_phone.apps`, acquire it with `request_apps`, use `open_app` and `observe_background`, then `open_url` to [Higgsfield Assets](https://higgsfield.ai/asset/all). Use **Desktop site** when necessary. If the desktop page is wider than the phone, swipe horizontally to reach the remaining controls. Open the new record under Assets or Video and match it to the MCP job ID, or use its time, prompt, model, and thumbnail together when the page hides the ID. A cached earlier output is not evidence for the new job. Read the record's actual address with `read_web_address` if it has a shareable direct URL and verify it by reopening. If the URL remains the Assets list, return that verified entry point with the exact job ID.
2. If Chrome stays at `SCREEN_BLACK_FRAME` after `open_app` and a fresh observation, note the current job ID and release Chrome with `release_apps`. Request Chrome again, call `open_app`, and obtain a visible frame before navigating or retrying the existing Assets tab. Continue the same completed job through this recovery. A dispatched URL alone does not verify the page.
3. Use the record's visible **Download** control. Wait until Chrome finishes, then open that exact newly downloaded file through **Chrome → Downloads**. Tap Play in the local viewer and observe playback progressing and the total duration. The phone's `content://media/external/downloads/...` URI helps distinguish the downloaded file from a web preview. If a separate player opens in another task, acquire that app before interacting on the background screen.
4. Report the chosen filenames, charge, job ID, verified web record or Assets link, exact phone filename, and observed playback result. State which step failed if incomplete, keeping the original job and download for a later continuation.
