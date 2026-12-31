# Camera and flashlight

Use `taku_phone.camera` or `content://org.agentos.assistant.camera` to inspect native Camera2 hardware, change the flashlight, capture one JPEG, or record a bounded MP4. There is no camera-app UI automation or private camera database. Hardware state comes from Android `CameraManager`; saved images go into the same MediaStore Images collection used by Gallery, Google Photos and `taku_phone.photos`. This tool performs no upload or other off-device transfer.

`capture_photo` ALWAYS requires native approval before the sensor opens, including in `full` mode. The card freezes and shows the exact lens, flash mode and destination folder, with: “Open the camera and capture a photo? The image will be saved to your photo library.” It checks the selected lens exists using `status`; this check does not open a camera. Do not call `confirm_action` separately. Declining the approval never starts capture. Both writes are blocked in `readOnly`. `torch` asks in `ask` and runs directly in `full`; its approval binds the exact selected camera ID and on/off state. Changing the conversation to read-only while approval is pending blocks execution.

| Action | Arguments | Result |
| --- | --- | --- |
| `status` | None | `cameraPermissionGranted`, `cameras`, `hasBackCamera`, `hasFrontCamera`, `hasFlashlight` |
| `torch` | Required boolean `enabled`; optional nonblank `cameraId` (<=128 characters, no controls) | `{cameraId,facing,enabled,applied:true}` |
| `capture_photo` | `lens`: `back` (default) or `front`; `flashMode`: `auto` (default), `on`, `off`; `saveTo`: `camera` (default) or `taku` | `{captured:true,lens,cameraId,flashMode,mediaId,displayName,relativePath,mimeType,sizeBytes,width,height,dateTakenMs,contentUri,readUri}` |

Each `cameras` item contains `cameraId`, `facing` (`back`, `front`, or `external`), `flashAvailable`, `sensorOrientation`, `maxWidth`, `maxHeight`, and `torchEnabled`. Maximum dimensions describe the largest advertised JPEG size, not the bounded capture size. `torchEnabled` is the latest observed boolean from `CameraManager.TorchCallback`, or **null** until a callback arrives / when the torch is unavailable. A successful `setTorchMode` request is reported as `applied:true`, not fabricated as an observed hardware state. Re-read `status` for observation. There is no camera-busy field because this interface does not have authoritative upstream ownership/session data.

Torch selection uses the exact supplied flash-capable camera, or the first back-facing flash-capable camera, then the first flash-capable camera of any facing. An unavailable or non-flash exact ID fails; it never silently falls back. Capture selects the first camera matching the requested facing, with no external-camera capture option. `flashMode=on` fails when the selected camera cannot flash; `auto` uses ordinary auto-exposure on cameras without flash. `off` disables flash. `enabled` must be a JSON boolean, not a string or number; unknown fields are rejected.

The `camera-capture` foreground channel shows “Taku is taking a photo” while opening/using the sensor, with immediate notification display. The camera foreground service is acquired before `openCamera`. Only one capture runs at once. Opening, session configuration, at least five preview frames, bounded AE/AF warmup and JPEG receipt share a 10-second hardware deadline. Focus uses continuous-picture where available, otherwise auto or fixed focus; flash modes use Camera2 AE. Camera/session, JPEG and preview readers, and the handler thread are closed on success, failure or timeout. If the service is destroyed during capture, its worker is interrupted and the unfinished image is discarded. Normal completion releases the service before MediaStore publication.

JPEG output is bounded to an advertised size up to 4032 pixels on the long edge, preferring a sufficiently sharp 4:3 size; no fallback to an oversized buffer. JPEG bytes are capped at 32 MiB and checked for the JPEG header and valid bounded dimensions without decoding full pixels. JPEG orientation assumes the phone's normal portrait position (`deviceRotation=0`): use the sensor orientation for both rear and front cameras, so the front sensor angle is not incorrectly inverted. This is not a rotation-aware preview/video API; hold the phone upright for capture.

`saveTo=camera` writes `DCIM/Camera`; `saveTo=taku` writes `Pictures/Taku`. The filename is `IMG_TAKU_<epoch-milliseconds>.jpg` with MIME `image/jpeg` and `DATE_TAKEN`. A new row is pending while the original JPEG bytes are copied, then published and read back to verify the exact media ID, byte size, dimensions (including a scanner's EXIF-oriented width/height), folder, MIME, non-trash and non-pending state. Failed publication removes only the new row. Returned `relativePath` includes MediaStore's trailing slash; use the returned filename if MediaStore disambiguates a collision. The camera notification is gone while publication finishes.

## Capture status and cancellation

The camera provider consumes the one-time approval before scheduling any work. An accepted `capture_photo` returns `{pending:true,operationId}` immediately. A single worker handles service startup, Camera2, writing and verification. The native tool polls automatically and returns the verified result shown above. Do not submit a second capture to check progress.

Only the submitting UID can query or cancel that capture. Pass the returned ID to the same provider. While work is outstanding both methods return the same pending ticket. A completed ticket returns the original result or error, including after a late cancellation. The provider keeps at most 16 completed results in memory for up to two minutes.

```sh
C=content://org.agentos.assistant.camera
content call --uri "$C" --method operation/status --arg '{"operationId":"<returned ID>"}'
content call --uri "$C" --method operation/cancel --arg '{"operationId":"<returned ID>"}'
```

Saving has a separate 20-second deadline checked before publication and between writes. An in-progress system I/O call can delay cancellation or timeout until control returns. Cancellation before publication removes the pending row. Once publication has started, check the final result before taking any further action. If the tool times out, inspect the photo library before requesting another capture.

Pass the returned `mediaId` to `taku_phone.photos` with `mediaType:"image"` to get/favorite/trash the image. `readUri` is `content://org.agentos.assistant.photos/images/<mediaId>`, the existing trusted read-only Photos image interface. `contentUri` is the underlying MediaStore image URI. `sizeBytes`, `width`, `height` and epoch-millisecond `dateTakenMs` are authoritative saved metadata; no base64 image is embedded in the tool result.

The provider allows UID 0/1000/2000 and platform-signed components. Ordinary apps are denied on every entry point, even with broad App Permission Center grants, before parsing or clearing Binder identity. URI grants are disabled. `query`, `insert`, `update` and `delete` are unsupported; use `call`. Calls return a `result` string containing `{ok:true,result:<object>}` or `{ok:false,code,message}`. `capture_photo` requires a live, single-use UI confirmation voucher bound (SHA-256) to the exact `lens`, `flashMode`, and `saveTo` at the provider boundary; direct CLI calls cannot bypass approval and fail with `CAMERA_CONFIRMATION_REQUIRED`. Use `taku_phone.camera` for the mandatory native conversation approval flow.

```sh
content call --uri content://org.agentos.assistant.camera --method status
content call --uri content://org.agentos.assistant.camera --method torch --arg '{"enabled":true}'
content call --uri content://org.agentos.assistant.camera --method torch --arg '{"enabled":false,"cameraId":"0"}'
# `capture_photo` requires a UI confirmation voucher from `taku_phone.camera`; direct CLI calls return CAMERA_CONFIRMATION_REQUIRED.
content call --uri content://org.agentos.assistant.photos --method media/get --arg '{"mediaId":42,"mediaType":"image"}'
```

An unknown, expired or foreign ticket returns `OPERATION_NOT_FOUND`. A cancelled capture returns `OPERATION_CANCELLED`. Publication deadline expiry returns `CAMERA_SAVE_TIMEOUT`. The native tool reports `OPERATION_TIMEOUT` if polling exceeds its deadline and requests cancellation.

Other errors include `OPERATION_FAILED`, `CAMERA_PERMISSION_DENIED`, `CAMERA_CONFIRMATION_REQUIRED`, `CAMERA_NOT_FOUND`, `TORCH_UNAVAILABLE`, `FLASH_UNAVAILABLE`, `CAMERA_BUSY` (another tool capture), `CAMERA_IN_USE` (system Camera2 contention), `CAMERA_DISABLED`, `CAMERA_DISCONNECTED`, `CAMERA_SOURCE_UNAVAILABLE`, `CAMERA_SERVICE_UNAVAILABLE`, `CAMERA_CAPTURE_FAILED`, `CAMERA_CAPTURE_TIMEOUT`, `CAMERA_OUTPUT_UNSUPPORTED`, `CAMERA_SAVE_FAILED`, `CAMERA_SAVE_NOT_VERIFIED`, `INVALID_LENS`, `INVALID_FLASH_MODE`, `INVALID_SAVE_DESTINATION`, `INVALID_ARGUMENT`, `INVALID_JSON`, `REQUEST_TOO_LARGE`, `RESULT_TOO_LARGE_NARROW_QUERY`, `CAMERA_ACTION_UNSUPPORTED`, `CAMERA_PROVIDER_ERROR`. Permission/availability failures are not an empty camera list or a successful capture. No video, live preview, zoom, burst, third-party camera-session control, remote upload, or hidden capture method is exposed.

## Video recording

`taku_phone.camera` with `action:"record_video"` uses provider method `record_video`.
Arguments are `lens:"back"|"front"` (default `back`), integer `durationSeconds:1..60`
(default 5), boolean `withAudio` (default true), and `saveTo:"camera"|"taku"`
(default `camera`). Unknown fields, fractional durations and string booleans fail.
The native card freezes and displays all four values. A trusted visible UI issues a
60-second, single-use voucher bound to card/thread/turn and the exact operation.
It is consumed by the provider before permission or hardware access. Neither root,
shell nor `full` mode bypasses approval; `readOnly` blocks recording. Never supply
or fabricate a `confirmation` field in tool arguments; never call `confirm_action`
separately. Cancelling does not open either sensor.

```json
{"action":"record_video","lens":"back","durationSeconds":5,"withAudio":false,"saveTo":"taku"}
```

The raw CLI syntax below intentionally fails with `CAMERA_CONFIRMATION_REQUIRED`;
use the native tool for the approval flow. There is no CLI voucher minting endpoint.

```sh
content call --uri content://org.agentos.assistant.camera --method record_video \
  --arg '{"lens":"back","durationSeconds":5,"withAudio":false,"saveTo":"taku"}'
```

Photo and video share one hardware lock (`CAMERA_BUSY`). A visible foreground
notification precedes Camera2 `openCamera` and `TEMPLATE_RECORD`. Silent recording
uses only the camera foreground type, never requests microphone access, and never
configures an audio source or encoder. Audio recording additionally checks
`RECORD_AUDIO` (`MICROPHONE_PERMISSION_DENIED`), uses camera+microphone foreground
types, CAMCORDER audio source and AAC. Both use H.264 MP4, 30 fps, a supported
MediaRecorder size up to 1920×1080, and normal portrait sensor orientation.
Initialization has a 10-second camera deadline; the recording interval starts after
MediaRecorder starts. The provider returns an operation ticket as for photos. Poll only that ticket with
the original UID. The broker allows the duration plus 35 seconds and never resubmits the write.

Video destinations are `DCIM/Camera/` or `Movies/Taku/`, NEVER `Pictures/`.
The camera writes directly to a pending MediaStore file descriptor. The MP4 must have an `ftyp` header and valid positive duration/dimensions;
silent output must lack an audio track and `withAudio:true` requires a confirmed audio track.
Cancellation is checked again after metadata inspection just before clearing pending. Hardware and foreground service are
closed before publishing the pending `MediaStore.Video.Media` row. Publication clears pending
and verifies the exact ID, size, folder, MIME, dimensions, duration and trash state.
Failure rolls back only the new row.

Result: `{recorded:true,lens,cameraId,durationSeconds,withAudio,mediaId,displayName,
relativePath,mimeType:"video/mp4",sizeBytes,width,height,durationMs,dateTakenMs,contentUri}`.
`durationSeconds` is requested time; `durationMs` is actual encoded duration.
Use the returned video ID with the photo/video library and `mediaType:"video"`.
Additional input error: `INVALID_VIDEO_DURATION`; other camera permission, busy,
source, capture, timeout and save errors above also apply. A lost response does not
prove nothing was saved; inspect the media library before requesting another recording.
