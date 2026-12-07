# Hardware direct access: camera hub, peripheral bus and safety envelope (P0a)

- Status: **P0a design and host spike. No ROM change yet.** Four topology choices below need a product decision before P0b starts.
- Date: 2026-12-07
- Baseline: `main@f04b3452`; Live camera code read from `feat/live-mode-moss-live` (Live Talk is not on `main` yet).
- Spike: `system/hardware/` (run `system/hardware/test.sh`, plain JDK 17, no SDK or device).

## Summary

Agents on a Taku phone should be able to see through the camera and drive a USB robot arm in a tight loop: look, move a little, look again, ten or more times a second. Today they cannot. The camera belongs to Live Talk while it runs, the Live snapshot only covers the screen, and the only way to talk to a USB serial arm is a shell script writing to a device node byte by byte. On a Pixel 9 run with a 14-joint ST3215 arm, a 707 s task spent 72.7 s (10.3 %) moving; the rest went to 39 cloud model round trips (5.22 s mean time to first token) and a 25.4 s stall in a hand-written `dd bs=1` serial writer.

This design adds one broker that owns the camera and the peripherals and hands out leases. Live Talk keeps its encoder; agents get snapshots and bounded frame streams from the same open camera; serial devices are opened through the Android USB host API; every actuator lease carries a safe-stop frame that the broker writes on close, timeout or emergency stop. The cloud model plans and supervises; a small local control process runs the fast loop against the broker.

```mermaid
flowchart LR
  subgraph worker[Agent turn - taku_agent_worker]
    plan[Cloud model: plan, confirm, supervise]
    loop[Local control loop 10-30 Hz]
  end
  subgraph broker[Hardware broker - platform app]
    leases[Leases + watchdog + E-Stop]
    hub[Camera hub: one CameraDevice]
    bus[Peripheral bus: USB serial, BLE, sensors, mDNS]
  end
  live[Live Talk encoder]
  gate[App Permission Center]
  plan -- call() JSON --> leases
  loop -- content read/write pipes --> hub
  loop -- content read/write pipes --> bus
  hub --> live
  leases --- hub
  leases --- bus
  gate -. third-party apps .-> leases
```

## Current state (what the code does today)

| Area | Fact | Where |
|---|---|---|
| Live camera | Opens the back camera exclusively with one output: the MediaCodec input surface (≤720p long side, encoder limited to 2 fps). No `ImageReader`. | `system/audio-engine/src/org/agentos/audio/LiveVideoIo.kt` `startCamera` (Live branch) |
| Live snapshot | Screen only. `LiveVideoIo.snapshot()` mirrors `Display.DEFAULT_DISPLAY` into an `ImageReader` and returns a PNG on a pipe. With the camera source it returns `SCREENSHOT_UNAVAILABLE`. | same file, `snapshot()`; `AudioEngineService.kt`; `LiveTalk.kt` |
| Background camera | Opening the stock camera app on a background screen fights Live Talk for camera 0 (`onDisconnected` → `CAMERA_UNAVAILABLE`) and screenshots of its preview hang. | device observation |
| Worker policy | `taku_agent_worker` has `sensorservice_service`, `location_service`, `net_domain`; no `cameraserver_service`, `usb_service`, `bluetooth_manager_service`, `servicediscovery_service`, no `/dev/bus/usb`, no `/dev/ttyACM*`. It already has `binder_call(taku_agent_worker, platform_app_all)`. | `image/sepolicy/taku_agent_worker.te` |
| Pipe data plane | Platform apps already return pipe read ends to the worker (Live screen snapshot, assistant open-access `openFile`). This path works under enforcing SELinux today. | `LiveVideoIo.snapshot()`, `AgentOpenAccessProvider.openFile` |
| Permission Center | Scopes `memory.read`, `memory.write`, `taku.control`, `taku.root`, `taku.agent.invoke`; `LATER_SCOPES`, `MANUAL_ONLY_SCOPES`, fail-closed `check`. `isTrustedEnforcementHost` already passes every platform-signed package. | `system/assistant/broker/org/agentos/lab/AppPermissionPolicy.java`, `system/assistant/src/org/agentos/assistant/AppPermissionCatalog.java` |
| Camera filter bridge | `system/camera-pipeline` is an optional userdebug-only `frameworks/av` effect bridge, off on the default Pixel image. It does not overlap with this work. | `system/camera-pipeline/README.md` |

Platform note: Android 17 images run platform API 37; the Taku apps target SDK 36, so platform-signed apps land in `platform_app_36`, covered by `platform_app_all` (see `tests/sepolicy-contract.test.py`).

## Decision 1: where the camera hub lives

Both options keep one `CameraDevice` and fan out with several `OutputConfiguration`s in one `SessionConfiguration`.

| | A. Co-host in `org.agentos.audio` (`LiveVideoIo` becomes the hub) | B. New `org.agentos.hardware` owns Camera2, Live's encoder surface crosses Binder |
|---|---|---|
| Works on API 36/37 | Yes, no new mechanism. | Yes. A `Surface` is a Binder handle to a BufferQueue producer; the camera already writes into surfaces owned by other processes. |
| Live start/stop | Hub adds or removes the encoder surface in-process. | Audio must send its encoder surface to the hardware app and wait for a session reconfigure on every Live start, codec change and rotation. A crashed audio process leaves an abandoned output that the hub must detect and drop. |
| Camera FGS and while-in-use | Audio already declares `camera` FGS type and has `LiveCameraBridgeActivity` for while-in-use access. | Needs its own FGS, permission and bridge activity. |
| Process lifetime | Audio calls `stopSelf()` after Live ends and gets frozen. An agent stream lease must keep its camera FGS up, which the hub does while any reader is subscribed. | Separate lifetime. |
| Cost | Smallest. | Larger, plus a cross-process protocol to maintain. |

**Recommendation: A for P0b.** The hub sits behind a small interface (`CameraHub.Backend` in the spike) so it can move later without changing the contract. The provider authority `org.agentos.hardware.open-access` is declared by the audio APK in P0b, so agents never learn which process hosts the camera.

Design detail the spike checks: the frame reader is configured whenever the camera is open, so a snapshot or stream only changes the repeating request. Ten snapshots during Live cause zero session reconfigurations and zero reopens (`snapshotsNeverReconfigureTheLiveSession`). The sensor already runs at its native rate (the encoder, not the camera, drops to 2 fps), so the reader can deliver up to 30 fps without touching Live's bitrate.

## Decision 2: USB serial path for the WCH CH343 (`1A86:55D3`)

The CH343 in this ID presents a standard CDC-ACM interface pair, which is why the Pixel 9 kernel binds `cdc_acm` and creates `/dev/ttyACM0`.

| | A. Android USB host API in the broker | B. Broker opens `/dev/ttyACM*` |
|---|---|---|
| Permission | Platform app with `MANAGE_USB` grants itself the device without a dialog (`UsbManager.grantPermission`). | Needs a new `chr_file` allow for an app domain on a device type, a `ueventd` mode change, and checks against core neverallows on app domains and device nodes. |
| Kernel driver | `claimInterface(iface, force = true)` disconnects `cdc_acm` from that interface; the node disappears while claimed. | Uses `cdc_acm` as is. |
| Device node in policy | None. `system_server` opens `/dev/bus/usb/...` and passes the fd. | Yes, and it would be the first raw device grant to an app domain in this tree. |
| Other chips | One userspace driver per family (CDC-ACM now; CH340, CP210x, FTDI in P1). | Kernel drivers (`ftdi_sio` is loaded; CH340/CP210x depend on the kernel build). |
| Throughput | 2 Mbaud is about 200 KB/s; USB full-speed bulk with several queued `UsbRequest`s carries that with room. | Kernel tty, comparable. |

**Recommendation: A.** No SELinux grant, works on `user` builds, and the same code path covers vendor chips. The spike encodes `SET_LINE_CODING` for 1 and 2 Mbaud, claims both interfaces with `force`, raises DTR/RTS and checks the bytes (`cdcAcmClaimsWithForceAndSetsLine`).

Not verified yet, needs a device: sustained 2 Mbaud with round-trip latency under 5 ms, and the CH343 reattaching cleanly to `cdc_acm` after release.

The Pixel 9 has one USB-C port. While it is in host mode for the arm, wired ADB is off; development uses wireless debugging, or a powered USB-C hub with PD pass-through if the phone must charge at the same time. `usb/list` reports `hostMode` so agents can explain this instead of failing silently.

## Decision 3: how frames and serial bytes reach the agent

| | A. Pipes from `openFile`, length-prefixed records | B. `SharedMemory`/memfd ring buffer |
|---|---|---|
| SELinux | Already works: platform app pipe → worker. | New rules for the shared memory object class from the broker domain, plus a signalling channel; needs a `secilc` build to confirm. |
| Consumers | `content read --uri … | python3 loop.py`, C, Rust, shell. | Needs `mmap` and a futex or eventfd protocol in every language; not usable from `content`. |
| Back pressure | Broker keeps a small per-lease queue and drops the oldest frame; a slow reader never stalls the camera. | Overwrite in place; readers must detect torn frames. |
| Bandwidth | 640×480 JPEG at 30 fps is about 1–2 MB/s; raw 640×480 YUV at 30 fps is about 14 MB/s. Pipes carry both. | Zero-copy, useful only well above that. |

**Recommendation: A.** Record format: `TKF1` magic, sequence, `elapsedRealtimeNanos` timestamp, width, height, format, length, payload (big-endian, fixed 36-byte header; `FrameRing` in the spike). Serial uses two pipes per lease (`rxUri` for `content read`, `txUri` for `content write`). Shared memory stays a later option for native vision code that measures a real need.

## Decision 4: foreground services, background start and the lock screen

| Capability | Android rule that applies | Plan |
|---|---|---|
| Camera from a background agent | Camera access needs while-in-use state. A `camera` FGS started from the background does not get it unless the caller is exempt. | Reuse the existing `LiveCameraBridgeActivity` pattern: a translucent activity brings the host to the foreground for one moment, then the camera FGS starts. Check on the emulator whether the platform build's exemptions (`START_ACTIVITIES_FROM_BACKGROUND`, system UID caller) already cover a start triggered through the provider. |
| Serial and BLE while the agent works in the background | `connectedDevice` FGS type needs a matching permission (USB device permission or `BLUETOOTH_CONNECT`). Background FGS starts are allowed for holders of `START_FOREGROUND_SERVICES_FROM_BACKGROUND`. It is not a while-in-use type. | Broker holds an FGS of type `connectedDevice` while any peripheral lease exists, so the freezer cannot stop the watchdog. |
| Locked phone | The platform does not stop an FGS camera when the keyguard shows. | Product rule in the broker: while locked, no new camera or actuator lease (`DEVICE_LOCKED`); locking revokes camera leases; running actuator leases continue under their watchdog. |
| Sensor privacy toggle | Camera opens fail for everyone. | Reported as `SENSOR_PRIVACY`. |
| Indicators | Android shows its camera privacy dot for the broker's camera use. | Add a Taku island capsule for active hardware leases with a stop button. |

To verify on the isolated emulator before P0b: the exact while-in-use exemptions for a provider-triggered camera start on API 37, and that a `connectedDevice` FGS started from the background by the broker is not deferred.

## Safety envelope

- Every camera stream and actuator port is a lease with a TTL (200 ms to 10 s, default 1 s) and heartbeats. The watchdog runs at a quarter of the shortest TTL.
- `serial/open` requires `safeStopHex` (1–256 bytes, e.g. a torque-off broadcast for the servo bus). On close, expiry or emergency stop the broker writes it, then closes the port.
- Actuator resources are exclusive per device and need a user confirmation for that caller and resource (`confirm/request`, shown as `confirm_action`). An emergency stop clears all confirmations.
- `estop` latches: safe stops run actuators first, every lease is revoked, the camera hub stops, and the turn's process group is ended through the existing turn process cleanup in the broker. The spike stops 48 leases in well under the 100 ms budget, and one failing safe stop does not block the others.
- `estop/clear` is callable by agents (the GUI and agents share every operation), but it only takes effect after the user confirms on screen.

## SELinux delta

With the recommended topology (camera in `org.agentos.audio`, peripherals in a platform-signed `org.agentos.hardware`, both `platform_app_all`), **no new allow rule is needed**: the worker reaches both over existing Binder rules and reads pipe ends it already reads today. Camera, USB and Bluetooth stay behind `cameraserver`/`system_server` and the public APIs.

The draft `system/hardware/sepolicy/taku_hardware.te.draft` has two parts:

1. Neverallows to add now, so the boundary is enforced by `secilc`: the worker never finds `cameraserver_service`, `usb_service` or `bluetooth_manager_service`, and never touches `usb_device` or `camera_device` nodes.
2. An optional dedicated `taku_hardware` domain, only if we later want the broker isolated from other platform apps. It extends both existing neverallows (`taku_secret_file`, `taku_system_app` token socket) to the new domain and allows no filesystem socket between the worker and the broker.

`tests/hardware-sepolicy-draft.test.py` checks that the draft never grants the worker raw hardware, that the existing guarantees in `taku_agent_worker.te` are unchanged, and that the draft is not in the built policy. The type names in part 1 still need a `secilc` build against the Pixel 9 policy before they move into `image/sepolicy/`.

## App Permission Center delta

- New scopes in `AppPermissionPolicy.SCOPES`: `hardware.camera.read`, `hardware.peripheral.io`, `hardware.sensor.read`.
- All three join `LATER_SCOPES` (existing grants stay undecided, `check` says `manual:unset`) and `MANUAL_ONLY_SCOPES` (Auto mode never grants them).
- YOLO mode must not open them either. Add a `HARDWARE_SCOPES` set that `effectiveScopes` treats like `taku.root` without the `allowRootInYolo` switch: only a manual grant bound to the app's certificate (`isRootGrantBoundToApp` pattern) allows them.
- Not in `BLOCK_EXCEPTION_SCOPES`: Block mode denies them.
- `isTrustedEnforcementHost` needs no change: it already passes platform-signed packages, which covers `org.agentos.hardware`.
- `AppPermissionCatalog` labels and the per-app page get three switches with plain descriptions ("See through the camera", "Control connected devices", "Read motion and location sensors").

## Agent documentation

A preinstalled `system/assistant/assets/skills/taku-hardware/SKILL.md`, structured as:

1. When to use it (camera frames for a task, USB serial devices, BLE, sensors).
2. `status` and `usb/list` with real output samples.
3. Snapshot and stream recipes with `content call` and `content read`, plus a 20-line Python reader for `TKF1` records.
4. Serial: confirm, open with a safe-stop frame, heartbeat, write through `txUri`, read `rxUri`, close.
5. A local control loop template (observe → decide → act at 10–30 Hz) with the heartbeat in the same loop, so a hung loop stops the arm.
6. Errors table from the contract, the single-port USB note, the lock-screen rule and E-Stop behaviour.

## What the spike proves and what it does not

`system/hardware/test.sh` runs 53 host checks: camera fan-out without exclusive reopen, snapshot without reconfigure, camera loss reported to every consumer, drop-oldest queue, record round trip, CH343 driver match, line coding, forced interface claims, watchdog safe stop, heartbeat survival, E-Stop timing and failure isolation, confirmation and exclusivity, lock-screen gating, third-party default deny (including a failing permission provider), plus seven static SELinux checks.

It does not touch Android. Everything marked "verify" above needs the isolated emulator (FGS and while-in-use behaviour, SELinux build) or a Pixel 9 with the arm (throughput, latency, driver reattach).

## Phases

| Phase | Scope | Done when |
|---|---|---|
| P0b | Camera hub in `LiveVideoIo` (encoder + reader), `camera/snapshot` and `camera/stream/open`, leases, watchdog, E-Stop, island capsule, the three scopes, SKILL.md camera part. | Isolated emulator: Live Talk with camera keeps streaming while an agent takes snapshots and a 10 fps stream; E-Stop from the island ends both within 100 ms; a third-party app is denied by default; lock screen refuses new leases. Independent code review with no blocking findings. |
| P1 | Peripheral bus app: USB list, CDC-ACM, CH340, CP210x, FTDI; BLE GATT and RFCOMM; `connectedDevice` FGS; serial pipes; local control loop template; port the arm control tool onto it. | Pixel 9 with the CH343 arm: 2 Mbaud sustained, watchdog torque-off on a killed controller, a visual servo demo loop at ≥10 Hz with the cloud model only planning; Bluetooth audio routing unaffected. |
| P2 | Sensor streams on the same timestamp base, mDNS discovery and device directory, Permission Center UI for the three scopes, optional dedicated SELinux domain. | Emulator acceptance for sensors and mDNS; GUI and provider read and write the same grants. |

## Decisions needed before P0b

1. Camera hub host: A (co-host in audio) or B (separate app).
2. USB path: A (USB host API, no new SELinux grant) or B (device node).
3. Data plane: A (pipes) or B (shared memory).
4. Lock-screen rule: locking revokes camera leases but lets running actuator leases continue under their watchdog, or locking also stops actuators.
5. Peripheral bus host for P1: a separate platform-signed `org.agentos.hardware` app (recommended, so a frozen audio process can never hold a motor), or the audio app as well.
