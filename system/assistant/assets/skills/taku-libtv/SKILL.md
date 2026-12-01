---
name: taku-libtv
description: Use LibTV (LibTV/Liblib TV/哩布哩布) on this phone to turn a local script and photo references into an editable storyboard, generate shots from real first frames, and export a playable video. Also use for LibTV 分镜、画布、本地选图、首帧、剪辑或导出.
---

# LibTV on Taku

Carry the user's request through in one turn. Keep track of the exact source script, the reference assigned to each shot, the saved project, each generation submission and its state, and the local export. Use the assigned background Chrome and its visible LibTV controls for project work. Use ordinary Android file access only for the authorized local inputs and for verifying the downloaded result.

## Read the local inputs

- Read the script before opening the canvas. Use the local path for a text file selected in the chat, or locate the user-named script in the project folder they identified. For a named folder in shared storage, list its immediate files and read the matching `.txt` or `.md` with the on-device shell, such as `find "$project_dir" -maxdepth 1 -type f -print` and `sed -n '1,240p' "$script_path"`. Quote paths and keep the search to the files relevant to this request. Confirm the content and the names of the intended image files before upload. Read enough of the script to cover all requested scenes.
- Keep the scene order and story beats. Assign one or more of the user-selected photos to each row. When the request names a folder containing exactly the required number of matching photos, use those files. If the source is missing or several candidates remain ambiguous after lookup, identify the missing choice before uploading.

## Open the desktop canvas and upload the photos

1. Discover Chrome with `taku_phone.apps`, acquire it with `request_apps`, then open `https://www.liblib.tv/` with `open_url` on the held browser. Call `observe_background`. In Chrome's menu (`⋮`), enable **桌面版网站** / **Desktop site** for LibTV if the mobile layout appears. Confirm the desktop canvas loads and the account is signed in. For a new storyboard, start from **画布创作 → 新建画布创作**. If a project is named in the request, open and identify that existing project first.
2. Use **添加节点 → 图片**, select the resulting image node, and use **+ 上传 → 本地上传** to open the Android picker. In the picker, navigate to the actual source folder or search by the exact filename. Select each reference, then **选择** / **打开**. Use multi-select if available and it visibly identifies every intended file. Otherwise upload one at a time. The image card with the actual photo and filename is the source node. The empty image-generation card may remain visible beside it. Confirm the expected number of photo cards with recognizable previews before using them.
3. Use the canvas zoom menu near the lower left (**适合屏幕** / **缩放至 50%**) if nodes, controls or connectors are outside the viewport. Close the node panel or drag the canvas or node title to make room. Base every tap and drag on the current screenshot.

## Build and save editable storyboard rows

1. Use **添加节点 → 脚本 / 剧本 → 剧本生成器 → 自己编写分镜脚本** to open the editable shot table. The resulting node may be labelled **剧本 V2**. Use **添加镜头** until the table has a separate row for each requested shot. Set duration where the script specifies it. Fill **画面描述**, and use the shot size, lighting, dialogue, sound or camera fields where they apply.
2. Tap the cell and focus the actual editing area. Use `taku_phone.type_text` with `target: "web"` for Chinese or other webpage text. In a cell that offers **输入@选择资产**, place the cursor where the reference belongs and call `taku_phone.press_key` with `key: "AT"`. Observe the asset menu and choose the matching uploaded image by its name and preview. Confirm the active asset mention appears in the cell. Use **保存** and verify the rendered row. Repeat for each different photo and its corresponding row.
3. Give the canvas a recognizable name using its project title or rename control when available. Verify the same saved rows, duration and references by closing and reopening the storyboard. Verify persistence again by reopening the saved project from LibTV's recent projects or workspace list, or loading its verified project URL. A saved canvas must reopen with the same editable storyboard rows and assets.

## Generate and export

1. When the user asks for a generated preview or finished video, create the video for each required shot from its assigned real photo. On the filled photo card, open the right connector **+ → 视频**. That route brings the image into the new node. Select **图生视频** or **首尾帧**, depending on the available model. Before generating, verify that the correct uploaded image is visibly assigned to **首帧**. Reopen the image-generated node or use the visible first-frame picker if the reference landed in a different slot. Write a video prompt from the corresponding saved row.
2. Honor specified model, duration, count and budget. For a fast draft without specific settings, prefer **H3-Highspeed**, **768P**, **5 秒**, and **1 个** per shot. If it is unavailable or cannot accept the first frame, try **Seedance 2.5 Flash**, **720P**, **5 秒**, and **1 个**. Confirm the model and setting labels, the image thumbnail, and the displayed cost before submitting. Use the permitted existing account credits. Reopen the existing node or check the visible task history after an uncertain response. Submit again only after an explicit failure and within the user's retry limits. Keep the successful nodes and check that the previews play.
3. Open **剪辑器 → 更多剪辑功能** and add the intended generated video cards through **画布资源** in storyboard order. Verify track contents, order and duration in the player. Use **导出成片 → 导出到本地**. If Android offers a suffixed filename for a duplicate, keep the separate file and leave unrelated preferences as they are. Confirm the finished download in Chrome **下载内容** or Android Downloads. Open the new file and play it far enough to verify the exported shots.

## Return a verified project link

- Use `taku_phone.read_web_address` on the held browser with `packageName: "com.android.chrome"` and `expectedOrigin: "https://liblib.tv"` (or the exact matching LibTV origin if Chrome shows `www.liblib.tv`). The project link must contain the saved project's identity, such as the actual canvas `projectId`. If the initial canvas URL contains a creation or guide parameter, use LibTV's recent projects or workspace list to reopen the saved canvas and read its canonical address there. Confirm the name or assets and both the actual URL and the editable rows on reopen.
- If Chrome elides the scheme or address, tap the address bar. In Chrome versions that show the current page below an empty field, tap the pencil on that current-page row to put its original URL into the field. Call `taku_phone.press_key` with `key: "SELECT_ALL"` on the focused address, then call `read_web_address` again. Keep the original address text and stay on the current tab.
- Return the verified canvas link, the number of editable shots, and the exact local filename if export completed. Include the actual stage and concrete error if any deliverable remains incomplete. Keep the existing project access settings for this workflow.

## Background screen restrictions

- `open_url` confirms dispatch. Use `observe_background` to verify the loaded page. If the screen is off, rendering times out, or it displays only the Android clock or lock screen, use `screen_status` and confirm the same held workspace. Re-observe once or reopen the exact authorized URL after the device is ready. Leave any saved project or task intact. Explain that this setup requires the device to be unlocked and awake if Chrome still cannot render. Authenticate only via the user's ordinary device interaction.
- On device builds with the main and workspace displays in the same power group, sleep or keyguard can affect the workspace display. The display's reported `alwaysUnlocked` and `keptAwake` flags alone do not establish independent operation. For system diagnosis, use the standard read-only `dumpsys display`, `dumpsys power`, and `cmd statusbar lockscreen state` interfaces documented in `taku-open-access`.
- Use the same scoped tools to resume from the last verified canvas or node. If a new login, CAPTCHA, purchase or new service agreement requires a decision, stop at that step and report the real requirement.
