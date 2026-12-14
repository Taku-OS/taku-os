---
name: taku-hyper3d
description: Generate 3D models (GLB / PBR meshes) from text prompts or phone photos using Hyper3D Rodin v2 through Taku Proxy (taku_service). Also use for Hyper3D、Rodin、文生3D、图生3D、生成3D模型、GLB模型导出.
---

# Hyper3D Rodin v2 on Taku

Use the built-in `taku_service` tools (`list_services`, `read_docs`, `call`) to run Hyper3D Rodin v2 through `https://worker.taku.ai/service/hyper3d/*` with the user's signed-in Taku account. Never ask for or store a Hyper3D API key on the device.

## Workflow

1. **Check docs if needed (free)**: Call `taku_service.read_docs` with `{"service":"hyper3d"}` whenever you need to verify optional parameters or current pricing.
2. **Prepare input photos (for image-to-3D)**:
   - Allowed local upload roots are `/data/local/agentos/work`, `/sdcard`, `/storage/emulated/0`, and `/data/local/tmp` (at most 8 files, 24 MiB total).
   - If a selected album photo path is not directly readable, stage it under `/data/local/agentos/work/3d/input/` via `content read` first and inspect it with `view_image` to confirm the subject.
3. **Submit generation (`POST /rodin` — 108 credits, ~$0.30)**:
   - Call `taku_service.call` with:
     - `service`: `"hyper3d"`
     - `method`: `"POST"`
     - `path`: `"/rodin"`
     - `json_body`: `""`
     - `fields_json`: JSON object string with multipart fields, e.g.
       `{"tier":"Gen-2.5-High","geometry_file_format":"glb","material":"PBR","mesh_mode":"Raw","prompt":"A ceramic espresso cup with a wooden handle, clean geometry, matte glaze, single centered object"}`
     - `files_json`: `""` for text-to-3D, or `[{"field":"images","path":"/sdcard/DCIM/Camera/item.jpg"}]` for image-to-3D (multiple views: add `"condition_mode":"concat"` in `fields_json`, or `"fuse"` to blend subjects).
     - `query_json`: `""`
     - `save_dir`: `""`
     - `request_id`: `""` (or a caller-generated idempotency key)
   - Always pass `"tier":"Gen-2.5-High"` unless the user explicitly asks for another tier supported by `read_docs`.
   - Use `"mesh_mode":"Quad"` if the user explicitly wants clean quad topology for 3D editing; otherwise `"Raw"` preserves finer detail.
   - Taku OS automatically shows a native confirmation card pinning the exact cost, fields, and SHA-256 digests of attached images. If the user declines or asks for changes, nothing is charged — do not retry unchanged.
   - Save the returned `uuid` and `jobs.subscription_key` from the response.
4. **Poll until finished (`POST /status` — free, 0 credits, no confirmation card)**:
   - Call `taku_service.call` with:
     - `service`: `"hyper3d"`, `method`: `"POST"`, `path`: `"/status"`
     - `json_body`: `{"subscription_key":"<jobs.subscription_key>"}`
     - `fields_json`: `""`, `files_json`: `""`, `query_json`: `""`, `save_dir`: `""`, `request_id`: `""`
   - Wait 10–15 seconds between polls until every item in `jobs` has `status: "Done"` (typically 45–120 seconds) or `"Failed"`.
5. **Download artifacts directly to disk (`POST /download` — free, 0 credits, no confirmation card)**:
   - Call `taku_service.call` with:
     - `service`: `"hyper3d"`, `method`: `"POST"`, `path`: `"/download"`
     - `json_body`: `{"task_uuid":"<uuid>"}`
     - `save_dir`: `"/data/local/agentos/work/3d/<uuid>"` (or a user-requested directory under `/sdcard/...`)
     - `fields_json`: `""`, `files_json`: `""`, `query_json`: `""`, `request_id`: `""`
   - The broker downloads the returned files (`base_basic_pbr.glb`, `preview.webp`, etc.) directly to `save_dir` and strips signed CDN URLs from the tool result.
6. **Verify and report**:
   - Inspect the saved `preview.webp` with `view_image` to check geometry/texture quality before replying.
   - Report the exact saved file paths (`base_basic_pbr.glb`, `preview.webp`), file sizes, `task_uuid`, and credit charge (`108 credits`).

## Error handling and safety

- `OUTCOME_UNKNOWN`: A paid `/rodin` request was sent to the gateway, then failed with a network error or 5xx before a clear reply arrived. **Never auto-retry `/rodin`.** Report the returned `requestId` and tell the user to verify credit usage before trying again.
- `SIGN_IN_REQUIRED`: Ask the user to sign in to their Taku account in Taku AI settings.
- `INSUFFICIENT_CREDITS`: The account does not have enough Taku credits (108 credits required for `Gen-2.5-High`). Do not retry.
- `STALE_CONFIRMATION`: Attached files or parameters changed while the confirmation card waited; ask the user to confirm again.
- `PATH_NOT_ALLOWED` / `FILE_NOT_FOUND`: Move or stage files under `/data/local/agentos/work` or `/sdcard` before calling `taku_service.call`.
- `RATE_LIMITED` / `OFFLINE`: Retry free `/status` or `/download` calls after a short pause; never auto-retry a paid `/rodin` without a clear pre-charge error.
