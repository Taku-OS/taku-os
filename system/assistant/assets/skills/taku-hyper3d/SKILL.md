---
name: taku-hyper3d
description: Generate 3D models (GLB / PBR meshes) from text prompts or phone photos using Hyper3D Rodin v2 through Taku Proxy (taku_service). Also use for Hyper3D、Rodin、文生3D、图生3D、生成3D模型、GLB模型导出.
---

# Hyper3D Rodin v2 on Taku

Use the built-in `taku_service` tools (`list_services`, `read_docs`, `list_receipts`, `call`) to run Hyper3D Rodin v2 through `https://worker.taku.ai/service/hyper3d/*` with the user's signed-in Taku account. Never ask for or store a Hyper3D API key on the device.

Threads retain the dynamic tools they received at creation. If an older resumed conversation does not expose `taku_service`, ask the user to start a new conversation rather than trying to call Hyper3D directly.

## Workflow

1. **Check docs if needed (free)**: Call `taku_service.read_docs` with `{"service":"hyper3d"}` whenever you need to verify optional parameters or current pricing (refused in `readOnly` conversations because the service id leaves the device).
2. **Prepare input photos (for image-to-3D)**:
   - Allowed broker upload roots are `/data/local/agentos/work` and `/data/local/agentos/tmp` (at most 8 files, 24 MiB total, no symlinks).
   - Copy or stage album photos under `/data/local/agentos/work/3d/input/` via `content read` first and inspect them with `view_image` to confirm the subject.
3. **Submit generation (`POST /rodin` — estimated 108 credits, ~$0.30, only for tier `Gen-2.5-High` with no `addons` and an empty query)**:
   - The estimate applies only when all three hold: `tier` is `Gen-2.5-High`, `fields_json` has no `addons`, and `query_json` is empty. Otherwise the card shows "Billed in Taku credits" with no number; for example, the request below with `"query_json": "{\"mode\":\"fast\"}"` has no estimate. An estimate is not a charge: the credits charged are those the service's response or receipt states.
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
   - Inspect the saved `preview.webp` with `view_image` to check geometry/texture quality before replying.
   - Report the exact saved file paths (`base_basic_pbr.glb`, `preview.webp`), file sizes, `data.uuid`, and the credits actually charged as the service's response or receipt states them. The 108-credit estimate is only for the confirmation step: if neither states a charge, say the call was billed in Taku credits without quoting a number.

## Error handling and safety

- `OUTCOME_UNKNOWN`: A paid request was transmitted and failed with a timeout, dropped socket, or 5xx before a clear reply arrived. **Never auto-retry `/rodin`.** Call `taku_service.list_receipts` with `request_id` (or report the `requestId`) and tell the user to verify credit usage before trying again.
- `PAID_SAVE_FAILED`: A paid request succeeded upstream (HTTP 2xx) and charged credits, but reading or saving the response locally failed. **Never resubmit the paid request.** Check `taku_service.list_receipts` and report the `requestId`.
- `REQUEST_CONFLICT`: The gateway reported an HTTP 409 idempotency conflict for an existing or in-flight `requestId`; do not resubmit unchanged. (`CONFLICT` is a non-idempotency business HTTP 409, such as an upstream asset not yet ready.)
- `SIGN_IN_REQUIRED`: Ask the user to sign in to their Taku account in Taku AI settings.
- `INSUFFICIENT_CREDITS`: The account does not have enough Taku credits for this call. Do not retry.
- `STALE_CONFIRMATION`: Attached files, parameters, or signed-in Taku account changed while the confirmation card waited; ask the user to confirm again.
- `TOO_LARGE_TO_CONFIRM`: The paying account and request parameters exceed the native confirmation card's full-display limit (22 detail fields × 500 chars); shorten the prompt/parameters and retry.
- `ACCOUNT_UNIDENTIFIED`: A billable call (such as `/rodin`) needs the card to name the paying account, and the signed-in Taku account has no email to show, so no card was shown and nothing was charged. Tell the user; do not retry. Free `/status` and `/download` are not affected.
- `UI_CONFIRMATION_REQUIRED`: Paid service confirmation requires an explicit tap on a trusted user UI surface.
- `PATH_NOT_ALLOWED` / `FILE_NOT_FOUND`: Stage files directly under `/data/local/agentos/work` or `/data/local/agentos/tmp` without symlinks before calling `taku_service.call`.
- `TIMEOUT` / `RATE_LIMITED` / `OFFLINE`: Retry free `/status` or `/download` calls after a short pause; never auto-retry a paid `/rodin` without a clear pre-charge error.
