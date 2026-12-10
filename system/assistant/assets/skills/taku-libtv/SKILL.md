---
name: taku-libtv
description: Use LibTV (LibTV/Liblib TV/哩布哩布) to build an editable storyboard and generate shots with the official MCP. Hand off the project in the native app for the user to preview or edit, or complete a requested timeline edit or local export for them. Also use for LibTV 分镜、画布、本地选图、首帧、剪辑或导出.
---

# LibTV on Taku

Use the official LibTV MCP to verify the project, upload references, write and read back storyboard rows, generate shots and verify playable outputs, all without opening Chrome. For an existing project, read back the saved work and resume at the first incomplete step. A storyboard-only request ends with the verified, editable rows. If a new login, CAPTCHA, purchase or new service agreement requires a decision, stop at that step and report the real requirement.

## Read the local inputs

- Read the script from the chat attachment or the named project folder. For shared storage, list the folder with `find "$project_dir" -maxdepth 1 -type f -print`, then read the matching text or Markdown file. Preserve the scene order, durations and the user's photo assignment for each shot. Resolve any ambiguous choice before uploading.
- On Enforcing builds, direct reads from `/sdcard` can return `Permission denied`. For authorized photos, use `content query --uri content://media/external/images/media --projection _id:_display_name:relative_path:_size` with a `--where` filter for the named folder or selected file. Match the folder and filename, then stage that row with `content read --uri "content://media/external/images/media/$id" > "$staged_file"`. Use a fresh request directory under `/data/local/agentos/tmp/`, check that the staged file is nonempty and matches the selected row's byte count, and upload it with the original display name. Remove the temporary copy once the attachment is verified. Composer-attached files can be read directly. If the script itself is inaccessible, request the script attachment.

## Prepare and verify the canvas with MCP

1. Discover the active `libtv` tools at `https://mcp.liblib.tv/mcp` using native OAuth. Call `doctor` to check the account, canvas execution and tool contracts. For an existing or resumed project, call `target_project` with the exact project and space. For a new project, call `create_project` once with a stable `idempotencyKey`, then use `target_project` on the returned project and space. Require `canEdit` and retain the title, `projectId` and matching official HTTPS `editorUrl` before submitting work. If a check fails, report it and preserve the project.
2. For each authorized photo, call `upload_ticket` with `file_name`, `file_size` and `projectId`. PUT the raw bytes to the signed HTTPS part URL without extra headers. For one part, use `curl -q --fail --silent --show-error --upload-file "$local_file" "$part_url"`. Follow the ticket's partition sizes for multiple parts. Call `upload_complete` with its `path` and `upload_id`. Pass the opaque `file_ref` as `fileRef` to `upload_media` with the same `projectId`, filename as `name`, `mediaType: "image"` and a distinct stable key per attachment. Keep the returned image node ID. Recheck a pending review with the same arguments and key. Stop on rejection. Keep signed URLs and credentials private.
3. Call `create_script_v2` with ordered rows and a stable key. Preserve each shot's composition, `plotDescription`, duration and reference filename. Register project assets where the live contract supports them. Read back the returned `scriptNodeId` with `read_script_v2` and check the editable rows against the script. For a storyboard-only request, return the project ID, editor link and verified row count here.
4. When generated footage is requested, use `search_models` and `get_model` to check `frameInputSchemas`. Respect user-specified settings and only use existing account credits. For an unspecified fast draft, prefer H3-Highspeed at 5 seconds, 768P and one output per shot. If unavailable or incompatible with the first-frame input, try Seedance 2.5 Flash at 5 seconds, 720P and one output. If the account reported by `doctor` differs from the account the user uses in the LibTV app, or you cannot verify that they match, ask the user which account to charge and submit paid generation only after they confirm and `doctor` shows that account. Call `generate_video` with the exact `inputContract.model`, `intent: "generate"`, the row's prompt, its uploaded image node as `startFrameNode`, accepted `params`, `run: true` and a distinct stable key per shot. Verify every requested playable output with `read_node` or `inspect_media` before handing off.

On interruption, including a voice timeout or reconnect, resume the same `projectId`. Keep source paths, row order, node IDs, original arguments, idempotency keys and any generation `task_id`. Reuse saved rows, attached photos and finished shots. Wait for the original pending call, or check `task_status` for its task and project. If a project creation or generation response was lost, replay the original arguments with the original key to recover the project or job. A write receipt alone does not establish playable footage. Submit a replacement generation only after confirmed failure and within the user's authorized retry limit.

## Hand off to the native LibTV app

1. When the user wants to watch, make adjustments themselves or take over the editor, look up the native LibTV app (`com.liblib.libtv`) with `taku_phone.apps`. Give the user the project title verified by MCP and the following route in the app. This handoff works without foreground control and keeps Chrome closed.
2. On the LibTV home screen, open the recent project card near the top with that title. Verify the account and saved content. If the same account shows stale content, reopen the existing project and check its storyboard and shots. If the project is still ambiguous, stop with its ID and title.
3. Open **视频合成 → ✎** to reach the timeline. If the project only has shot nodes, create **视频合成** downstream of the first verified shot. The user can play or trim the timeline here, or tap **导出 → 导出到本地** at the top right. Include the saved `projectId`, `editorUrl`, editable shot count and last verified stage in the handoff.

A request for a finished or exported video counts as asking you to export. When the user asks you to do the editing or export for them, carry it through to the requested result. If the active runtime provides direct foreground control of the native app, use the same timeline, keep existing clips and append missing shots in storyboard order. Check the order, duration and playback. For a local export, verify the new video in Android Movies or MediaStore and play it before reporting its path. If direct foreground control is unavailable, continue in background Chrome as described below.

## Fallback only — background Chrome

Use background Chrome for the remaining step only in these cases.

- The native LibTV app is not installed.
- The native app is signed into a different account from the verified MCP project.
- The user explicitly requests a web-only editing feature.
- The request calls for a timeline edit or a local export, and the active runtime cannot directly control the native app in the foreground. This also applies when the app is installed and signed into the correct account. Complete the requested edit or export using the controls below.

Open the verified MCP project and reuse its assets, rows and generation jobs.

1. Discover Chrome with `taku_phone.apps` and acquire it with `request_apps`. Use `open_app` and `observe_background` first, then `open_url` with the saved `editorUrl`. Keep the browser on the held display. If a frame is black, check `screen_status` and observe Chrome before retrying. For a locked or sleeping display, resume after unlock.
2. Enable **⋮ → 桌面版网站 / Desktop site** if needed. Check the signed-in account, project ID and saved rows or shot nodes. For an ambiguous link, use `read_web_address` with the displayed LibTV HTTPS origin and match the `projectId`. If login is needed, let the user complete it. Stop if the same project cannot be verified.
3. For a requested web-only storyboard edit, open the existing **剧本 V2** rows. To register an existing photo, use **下一步：准备资产 → 场景 → + 新增 → 从当前画布选择**. In a focused web cell, use `type_text` with `target: "web"` for text and `press_key` with `key: "AT"` to select the registered reference. Save and reopen the row before further MCP writes. If `WEB_CLIPBOARD_UNAVAILABLE` blocks a required web-only edit, report the failed step and retain the canvas.
4. For fallback editing or export, use **剪辑器 → 更多剪辑功能 → 画布资源** to add missing clips in storyboard order. Verify track contents, duration and playback. For a requested local file, use **导出成片 → 导出到本地**. Locate the new file in Chrome **下载内容** or Android Downloads, check playback, then report its exact filename with the saved project link.
