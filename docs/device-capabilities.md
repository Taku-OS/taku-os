# Device capabilities (`device.capabilities`)

`device.capabilities` reports what this phone can do, one record per capability:

```json
{"id":"liveTalk","status":"degraded","reason":"AEC_UNAVAILABLE","source":"audio-engine","detail":"turn-taking: the microphone listens only between replies"}
```

`status` is `available`, `degraded` (works with a limitation) or `unavailable`. `reason` is a
stable code, null only when `status` is `available`. `source` names what decided the status;
`detail` is human-readable and may change. The result is
`{"schema":"taku.device-capabilities/1","capabilities":[...]}`.

Run it on the phone with `sh /system_ext/bin/taku-device device.capabilities`, or from a host with
`node sdk/cli/taku.mjs call device.capabilities --transport adb --serial <serial>`. Both run the
same `core/device-probe.sh`. The probe is read-only and reads no unique device identifiers.

| id | Source | Reasons |
| --- | --- | --- |
| `aec` | Taku Audio `content call --uri content://org.agentos.audio.open-access --method capabilities`, the same `AcousticEchoCanceler.isAvailable()` check that Live Talk and the Taku Audio status screen use. If Taku Audio does not answer, the vendor audio effects config | `AEC_UNAVAILABLE`, `AUDIO_ENGINE_UNAVAILABLE` |
| `liveTalk` | Taku Audio. `full-duplex` with AEC, else `turn-taking` | `AEC_UNAVAILABLE`, `AUDIO_ENGINE_UNAVAILABLE` |
| `camera.multi` | Streams `dumpsys media.camera` camera count and `LOGICAL_MULTI_CAMERA` entries. Available needs a logical multi-camera (lens switching); two or more separate cameras without one are degraded. Any non-zero `dumpsys media.camera` exit reports `CAMERA_SERVICE_UNREADABLE` even after partial output | `NO_LOGICAL_MULTI_CAMERA`, `SINGLE_CAMERA`, `NO_CAMERA`, `CAMERA_SERVICE_UNREADABLE` |
| `telephony` | `android.hardware.telephony` and `gsm.sim.state` | `NO_TELEPHONY_FEATURE`, `NO_SIM` |
| `volte` | `android.hardware.telephony.ims` and SIM state. IMS registration is not readable from shell | `NO_TELEPHONY_FEATURE`, `NO_IMS_FEATURE`, `NO_SIM` |
| `virtualDisplay` | `android.software.activities_on_secondary_displays`; the Agent's background display ID when open | `NO_SECONDARY_DISPLAY_FEATURE` |
| `rootRuntime` | `init.svc.taku_broker` | `RUNTIME_NOT_INSTALLED`, `RUNTIME_NOT_RUNNING` |
| `pageSize16k` | Running kernel page size and `ro.product.cpu.pagesize.max` | `BOOTED_WITH_4K_PAGES` (16 KB capable, booted 4 KB), `KERNEL_PAGE_SIZE_4K` |
| `displayCutout` | Queries SystemUI `content call --uri content://com.android.systemui.island --method state` first (`source: "systemui-island"`, reading authoritative `presentation.cutout` when non-null). If SystemUI does not answer or has not yet measured the status bar, falls back to `dumpsys display` top cutout bounds, display size, and rotation (`source: "display-manager-estimate"`, with `detail` starting `kind=<kind> estimate=bounding-box`). Landscape means wider than tall as shown (natural size swapped at 90°/270°), so a natively landscape tablet is landscape at rotation 0. `kind` is `none`, `center-hole`, `corner-hole`, `notch`, or `landscape` | `DISPLAY_UNREADABLE` |

The cutout kinds are the layouts the Dynamic Island handles (`IslandCutoutLayout`): a center
hole is wrapped by the capsule, a notch puts a compact capsule (disc and pill, no drawn camera) to its right (no secondary disc), and
none, a corner hole and landscape center the capsule. The Island reports the kind it laid out for
as `presentation.cutout` in its state (`null` until the status bar has been measured).

The AEC answer needs shell, system or root UID, or `taku.control` from the App Permission Center.
Other callers get the config fallback with `AUDIO_ENGINE_UNAVAILABLE`.
