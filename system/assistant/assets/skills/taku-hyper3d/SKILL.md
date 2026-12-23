---
name: taku-hyper3d
description: Generate 3D models (GLB / PBR meshes) from text prompts or phone photos using Hyper3D Rodin v2 through Taku Proxy (taku_service). Also use for Hyper3D、Rodin、文生3D、图生3D、生成3D模型、GLB模型导出.
---

# Hyper3D Rodin v2 on Taku

Use the built-in `taku_service` tools (`list_services`, `read_docs`, `list_receipts`, `call`) to run Hyper3D Rodin v2 through `https://worker.taku.ai/service/hyper3d/*` with the user's signed-in Taku account. Never ask for or store a Hyper3D API key on the device.

Threads retain the dynamic tools they received at creation. If an older resumed conversation does not expose `taku_service`, ask the user to start a new conversation rather than trying to call Hyper3D directly.

For sticker claw machines, first follow /data/local/agentos/home/.codex/skills/taku-sticker-claw/SKILL.md for on-device originals and cache checks. Use its claw_start and claw_status workflow, never a parallel manual batch. Never resubmit an accepted or uncertain job.

For a figurine app or desktop figurine viewer, rather than only a `.glb` file, switch to the built-in `taku-figurine-3d` skill before submitting `/rodin`. Generate only after its `--check-env` preflight exits 0 and prints both `FIGURINE_VIEW_STATUS=ready` and `APP_KIT_STATUS=ready`; never skip that check. A request for the `.glb` file itself follows the workflow below.

## Workflow

1. **Check docs if needed (free)**: Call `taku_service.read_docs` with `{"service":"hyper3d"}` whenever you need to verify optional parameters or current pricing (refused in `readOnly` conversations because the service id leaves the device).
2. **Prepare input photos (for image-to-3D)**:
   - Allowed broker upload roots are `/data/local/agentos/work` and `/data/local/agentos/tmp` (at most 8 files, 24 MiB total, no symlinks).
   - Copy or stage album photos under `/data/local/agentos/work/3d/input/` via `content read` first and inspect them with `view_image` to confirm the subject.
   - For a photo the user attached in chat, cut the subject out with `crop_subject_image` instead (see below), then pass the returned `path` to `/rodin`.

### Cropping a subject from an attached photo (`crop_subject_image`)

Cropping is local and free: it decodes the attached photo, cuts the box, and saves a JPEG under `/data/local/agentos/work/3d/input/`. Nothing leaves the device and no credits are charged. The paid upload is a separate step: `taku_service.call` with `/rodin` stages the crop and shows its own confirmation card with cost and file digest.

```json
{"path": "image:1", "box": [0.22, 0.10, 0.78, 0.95]}
```

- **Which photo (`path`)**: `image:1` … `image:9` name the pictures submitted with the current turn, in the order they were attached; or pass the exact local path of one of those pictures. Album `photo:` ids, files under `work/` or `tmp/`, earlier crops, and pictures from earlier turns are refused. To crop a library photo, ask the user to attach it.
- **Box**: normalized `[left, top, right, bottom]` edges from 0 to 1 on the original photo as it appears upright (EXIF orientation is applied before cropping). Look at the photo with `view_image` first and leave a little margin around the subject. Each side must cover at least 24 pixels of the original photo.
- **Result**: `{"path": "/data/local/agentos/work/3d/input/….jpg", "width": 1050, "height": 700}`. The crop keeps the photo's resolution up to 2048 pixels on the longer side (larger crops are scaled down). A photo over 16,777,216 pixels (about 16.7 megapixels) is first decoded at a reduced size that fits that limit, so a crop from it comes out proportionally smaller even when it is under 2048 pixels: a 1500-pixel-wide box on an 8000×6000 photo comes out about 890 pixels wide. Inspect it with `view_image` before submitting it.
- **Mode**: `full` crops immediately. `ask` shows "Allow saving this image crop in the local 3D workspace?"; the crop runs only after the user allows it, and a decline saves nothing. `readOnly` refuses the call without a card ("This conversation is read-only; the phone operation was blocked") and saves nothing; switching to `readOnly` while the `ask` card waits also refuses, even if the user then allows it.
- **Lifetime**: attached pictures are croppable only during the turn they were submitted in. Once the turn ends, `image:N` no longer resolves; in a later turn ask the user to attach the photo again.
- **Crop storage**: crops share a budget of 32 files and 64 MiB. Cropping the same region of the same photo again returns the same file. A crop is kept while the turn that made it, or a turn that passes its `path` to `taku_service.call`, is still running. After that it stays until a new crop needs room; then the least recently used crops are deleted first. If a later `/rodin` call reports `FILE_NOT_FOUND` for an old crop, ask the user to attach the photo again and crop it. Only crops made by this tool are ever deleted. Photos you stage in `work/3d/input/` yourself, and crop files changed since they were saved, are never deleted.
- **Image steers**: when the user sends a new message with pictures during the turn and the runtime accepts it, those pictures replace the turn's list: `image:1` now means the first newly attached picture. A message without pictures keeps the list. A crop that was already requested (for example while its `ask` card waits) still uses the picture it named when it was called.
- **Errors**:
  - `IMAGE_NOT_ATTACHED`: no picture with that number in this turn. Ask the user to attach the photo.
  - `PATH_NOT_ALLOWED`: the path is not a picture submitted with this turn, or the attached file was empty, larger than 24 MiB, or not a regular file when the user sent it. Use `image:N`, or ask for a different photo.
  - `ARTIFACT_CHANGED`: the attached file was replaced or modified after the user sent it. Ask the user to attach the photo again in a new message, then crop the new `image:N`.
  - `INVALID_IMAGE_BOX`: `box` is missing or is not four numbers between 0 and 1.
  - `IMAGE_BOX_TOO_SMALL`: the box is narrower or shorter than 24 pixels of the original photo, or than 16 pixels after a photo over 16.7 megapixels is decoded smaller, or right/bottom are not greater than left/top. Widen it around the subject.
  - `INVALID_IMAGE_SIZE`: the photo is over 16384 pixels on a side or over 64 megapixels. A photo the decoder cannot read fails with the decoder's message. Ask for a different photo.
  - `CROP_STORAGE_FULL`: crops held by running turns fill the budget, so nothing was saved and nothing was deleted. Upload or finish with the crops you already have, then try again in a later turn.
  - `TURN_NOT_ACTIVE`: the turn ended before the crop ran. Ask the user to attach the photo again.
3. **Submit generation (`POST /rodin` — estimated 108 credits, ~$0.30, only for tier `Gen-2.5-High` with no `addons` and an empty query)**:
   - The estimate applies only when all three hold: `tier` is `Gen-2.5-High`, `fields_json` has no `addons`, and `query_json` is empty. Otherwise the card shows "Billed in Taku credits" with no number; for example, the request below with `"query_json": "{\"mode\":\"fast\"}"` has no estimate. An estimate is never the charge: report credits charged only as the service's response or receipt states them; when neither states an amount, say the call was billed in Taku credits without quoting a number.
   - Call `taku_service.call` with string arguments, e.g.:
     ```json
     {
       "service": "hyper3d",
       "method": "POST",
       "path": "/rodin",
       "json_body": "",
       "fields_json": "{\"tier\":\"Gen-2.5-High\",\"geometry_file_format\":\"glb\",\"material\":\"PBR\",\"mesh_mode\":\"Raw\",\"prompt\":\"A ceramic espresso cup with a wooden handle, clean geometry, matte glaze, single centered object\"}",
       "files_json": "[{\"field\":\"images\",\"path\":\"/data/local/agentos/work/3d/input/item.jpg\"}]",
       "query_json": "",
       "save_dir": "",
       "request_id": ""
     }
     ```
   - For text-to-3D, pass `"files_json": ""`. For multi-view photos of one object, add `"condition_mode":"concat"` in `fields_json` (or `"fuse"` to blend subjects).
   - Always pass `"tier":"Gen-2.5-High"` unless the user explicitly asks for another tier supported by `read_docs`.
   - Use `"mesh_mode":"Quad"` if the user explicitly wants clean quad topology for 3D editing; otherwise `"Raw"` preserves finer detail.
   - Taku OS stages attached files inside the broker and displays a native confirmation card showing the estimated cost, the paying Taku account and every executed argument and attached file path/digest in full, each on rows of its own. Only the user's tap on a trusted UI surface can confirm; if the user declines or asks for changes, nothing is charged — do not retry unchanged.
   - Save `data.uuid` and `data.jobs.subscription_key` from the returned envelope (`{"status":201,"requestId":"...","data":{"uuid":"...","jobs":{"subscription_key":"..."}}}`).
4. **Poll until finished (`POST /status` — free, 0 credits; confirmation card in `ask` mode, refused in `readOnly` mode)**:
   - Call `taku_service.call` with `json_body` as a JSON string containing ONLY `subscription_key`:
     ```json
     {
       "service": "hyper3d",
       "method": "POST",
       "path": "/status",
       "json_body": "{\"subscription_key\":\"<data.jobs.subscription_key>\"}",
       "fields_json": "",
       "files_json": "",
       "query_json": "",
       "save_dir": "",
       "request_id": ""
     }
     ```
   - Wait 10–15 seconds between polls until every entry in `data.jobs` reaches `"Done"` (typically 45–120 seconds) or `"Failed"`.
5. **Download artifacts directly to disk (`POST /download` — free, 0 credits; `save_dir` required)**:
   - Call `taku_service.call` with `json_body` containing ONLY `task_uuid` and a mandatory `save_dir`:
     ```json
     {
       "service": "hyper3d",
       "method": "POST",
       "path": "/download",
       "json_body": "{\"task_uuid\":\"<data.uuid>\"}",
       "fields_json": "",
       "files_json": "",
       "query_json": "",
       "save_dir": "/data/local/agentos/work/3d/<data.uuid>",
       "request_id": ""
     }
     ```
   - In `ask` mode, the broker shows a confirmation card for every `taku_service.call` (including free `/status` and `/download`) with all executed parameters in full; in `readOnly` mode, all `taku_service.call` and `taku_service.read_docs` requests are refused before fetching tokens.
   - The broker downloads all files over HTTPS into `save_dir`, using only public addresses it validated, connected directly or requested from the configured loopback HTTP proxy (never overwriting existing files) and returns `{"status":201,"requestId":"...","saved":[{"name":"base_basic_pbr.glb","path":"...","bytes":...}, ...]}` without exposing signed CDN URLs. If `saved` is empty and `ready:false`, poll `/status` again.
6. **Verify and report**:
   - Inspect the saved `preview.webp` with `view_image` to check the shape and subject before replying. It does not show the model's colors or textures: never judge or describe them from it.
   - When delivering the GLB file itself, report the exact saved file paths (`base_basic_pbr.glb`, `preview.webp`), file sizes, `data.uuid`, and the credits actually charged as the service's response or receipt states them. The 108-credit estimate is only for the confirmation card and is never the charge: if neither states one, say the call was billed in Taku credits without quoting a number. A figurine app is delivered by its receipt instead, as `taku-figurine-3d` describes; keep these details out of that reply.
7. **Figurine apps**: to turn a character from the user's picture into a figurine app end to end, use the built-in `taku-figurine-3d` skill from the start, as above. To package a GLB you already have as a standalone viewer with height, base and STL export, or to change an installed figurine's settings, follow [figurine apps](../taku-app-development/references/figurine.md).

## Error handling and safety

- `OUTCOME_UNKNOWN`: A paid request was transmitted and failed with a timeout, dropped socket, or 5xx before a clear reply arrived. **Never auto-retry `/rodin`.** Call `taku_service.list_receipts` with `request_id` (or report the `requestId`) and tell the user to verify credit usage before trying again.
- `PAID_SAVE_FAILED`: A paid request succeeded upstream (HTTP 2xx) and charged credits, but reading or saving the response locally failed. **Never resubmit the paid request.** Check `taku_service.list_receipts` and report the `requestId`.
- `REQUEST_CONFLICT`: The gateway reported an HTTP 409 idempotency conflict for an existing or in-flight `requestId`; do not resubmit unchanged. (`CONFLICT` is a non-idempotency business HTTP 409, such as an upstream asset not yet ready.)
- `SIGN_IN_REQUIRED`: Ask the user to sign in to their Taku account in Settings (Taku Agent sidebar → gear).
- `INSUFFICIENT_CREDITS`: The account does not have enough Taku credits for this call. Do not retry.
- `STALE_CONFIRMATION`: Attached files, parameters, or signed-in Taku account changed while the confirmation card waited; ask the user to confirm again.
- `TOO_LARGE_TO_CONFIRM`: The paying account and request parameters exceed the native confirmation card's full-display limit (22 detail fields × 500 chars); shorten the prompt/parameters and retry.
- `ACCOUNT_UNIDENTIFIED`: A billable call (such as `/rodin`) needs the card to name the paying account, and the signed-in Taku account has no email to show, so no card was shown and nothing was charged. Tell the user; do not retry. Free `/status` and `/download` are not affected.
- `UI_CONFIRMATION_REQUIRED`: Paid service confirmation requires an explicit tap on a trusted user UI surface.
- `PATH_NOT_ALLOWED` / `FILE_NOT_FOUND`: Stage files directly under `/data/local/agentos/work` or `/data/local/agentos/tmp` without symlinks before calling `taku_service.call`.
- `TIMEOUT` / `RATE_LIMITED` / `OFFLINE`: Retry free `/status` or `/download` calls after a short pause; never auto-retry a paid `/rodin` without a clear pre-charge error.
