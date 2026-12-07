# Hardware direct access: camera hub, peripheral bus and safety envelope

- Status: **P0b implemented in source, host-tested and accepted on an isolated API 37 emulator (10/10 scenarios after the first review round). Not yet built into a ROM or run on a Pixel 9.** USB serial, Bluetooth and sensors are P1/P2.
- Date: 2026-12-07
- Baseline: `main@f04b3452`; Live camera code read from `feat/live-mode-moss-live` (Live Talk is not on `main` yet and is not changed here).
- Code: `system/hardware/` (app, client library, host spike, contract, emulator acceptance). Evidence: `evidence/builds/2026-12-07-hardware-broker-emulator-r2.json` (current), `…-emulator.json` (first round).

## Summary

Agents on a Taku phone should be able to see through the camera and later drive a USB robot arm in a tight loop: look, move a little, look again, ten or more times a second. Before this change they could not. The camera belonged to Live Talk while it ran, the Live snapshot only covered the screen, and the only way to reach a USB serial arm was a shell script writing a device node byte by byte. On a Pixel 9 run with a 14-joint ST3215 arm, a 707 s task spent 72.7 s (10.3 %) moving; the rest went to 39 cloud model round trips (5.22 s mean time to first token) and a 25.4 s stall in a hand-written `dd bs=1` serial writer.

`org.agentos.hardware` is now the one owner of the camera. It is a persistent, platform-signed system app. Agents get snapshots and bounded frame streams; Live Talk attaches its encoder surface as an ordinary consumer over Binder; every stream is a lease with a watchdog; one emergency stop revokes everything. The cloud model plans and supervises, and a small local loop on the phone reads frames directly.

```mermaid
flowchart LR
  subgraph worker[Agent turn - taku_agent_worker]
    plan[Cloud model: plan, confirm, supervise]
    loop[Local loop 10-30 Hz]
  end
  subgraph hw[org.agentos.hardware - persistent platform app]
    leases[Leases + watchdog + E-Stop]
    hub[Camera hub: one CameraDevice]
    bus[P1: USB serial, BLE / P2: sensors, mDNS]
  end
  live[Live Talk encoder surface in org.agentos.audio]
  gate[App Permission Center]
  island[Island capsule: Stop]
  plan -- call JSON --> leases
  loop -- content read pipe --> hub
  live -- Binder Surface + death token --> hub
  island --> leases
  gate -. third-party apps .-> leases
```

## Decisions (林謙, 2026-12-07)

| # | Question | Decision |
|---|---|---|
| 1 | Where the camera hub lives | A single hardware bus: the hub is in `org.agentos.hardware`. `org.agentos.audio` attaches Live Talk's encoder surface over Binder as an ordinary consumer, and a Binder death notification drops its output, so an audio crash, freeze or switch does not affect agent vision. |
| 2 | USB serial path for the WCH CH343 (`1A86:55D3`) | Android USB host API: `MANAGE_USB` silent grant, `claimInterface(force)` detaches `cdc_acm`. No `/dev/ttyACM*` for apps. (P1) |
| 3 | Frame and byte transport | `openFile` pipes with a fixed 36-byte record header, read with `content read`. |
| 4 | Lock screen | Locking revokes camera leases; a running arm continues under its heartbeat watchdog, which sends the torque-off frame when the controller stops. |
| 5 | Peripheral bus host | The same `org.agentos.hardware` process (one hardware bus). |
| 6 | Clearing an emergency stop | Agents may ask (`estop/clear`), but it takes effect only after the user confirms on screen. The three new scopes are granted only by the user and are bound to the app's certificate. |

## What P0b ships

### The app

`system/hardware/AndroidManifest.xml`, `Android.bp` (`TakuHardware`, privileged, platform certificate, `system_ext`), added to `image/taku-core.mk`.

- `HardwareProvider`: `content://org.agentos.hardware.open-access`. Methods: `status`, `camera/info`, `camera/snapshot`, `camera/stream/open`, `camera/consumer/attach`, `camera/consumer/detach`, `lease/heartbeat`, `lease/close`, `estop`, `estop/clear`. Contract: `system/hardware/contract/open-access.schema.json`.
- `CameraHub` + `Camera2Backend`: one `CameraDevice`. Consumer surfaces and the frame reader (`ImageReader`, YUV, long side ≤ 1280) share one session. Snapshots and streams only change the repeating request; consumer changes reconfigure the session. Consumers whose registration is already gone are pruned before configuring. If a reconfiguration wedges, the hub reopens the device once; if the change still fails it retries with only the outputs that remain registered, and if that fails too it closes the device, drops every registration and reports a camera loss once. It never leaves an open device that nothing owns. A pruned consumer is dropped by the broker and told `CONSUMER_DIED`, which frees its slot. A late `onOpened` for an open that already timed out is closed.
- `FrameFanout` + `FrameRing`: per-lease rate (1–30 fps) and drop-oldest queue; JPEG or planar I420, each encoded once per frame. Closing a ring wakes its waiters at once.
- Lifecycle: admission (emergency stop, lock) and registration of every lease and consumer happen together under one state lock, which the emergency stop and lock transitions also take. Camera2 work runs outside that lock; afterwards the registration is checked again and undone if it was revoked meanwhile. Camera leases are pending while the camera starts (an emergency stop or lock revokes them, the TTL does not run), so a slow start never hands out a dead URI.
- Readers and leases: revoking a snapshot or stream lease stops its frames, wakes a waiting snapshot (which then fails instead of publishing), cancels its writer and releases the camera off the safety thread. A stream URI can be opened within `max(ttlMs, 10 s)` of being handed out; after that its liveness follows the reader's pipe: an idle reader waiting for frames stays alive (so a frozen Live consumer cannot expire the agent's stream), a reader that holds the pipe without draining it expires after `ttlMs`, and a closed reader ends the lease at once.
- `StreamWriter` + `PipeSink`: the write end of each pipe is non-blocking; every write waits at most 100 ms for space, so a stalled reader never pins a broker thread and cancellation takes effect within one slice. The watchdog runs every 50 ms and never waits on Camera2.
- Consumer protection: Binder death → drop output (`CONSUMER_DIED`). A consumer that stops taking buffers stalls the shared request for everyone; the broker drops it after three `onCaptureBufferLost` reports for its surface, or when agent readers get no frame for 2.5 s (5 s right after subscribing) while consumers are attached (`CONSUMER_STALLED`).
- Lock screen: polled each watchdog tick; locking revokes camera leases and drops every camera consumer (`DEVICE_LOCKED`, Live included); new camera leases and consumers fail with `DEVICE_LOCKED` until unlock.
- Emergency stop: revokes every lease (actuator safe stops first) and every consumer, then releases every camera output that nothing owns when that release runs, so a stream opened after the user cleared the stop keeps its camera. A request that a stop, lock or loss revoked records why and is refused even if the stop is cleared before it finishes. Latched until the user confirms Clear (`ConfirmActivity`, or the Clear action on the latched notification; both need an unlocked phone).
- Visibility: while the camera is open, a camera foreground service posts an ongoing notification with a `taku.island.v2` capsule whose Stop button is the emergency stop.
- `client/HardwareCameraClient`: how Live Talk's video code gets the camera (`consumerSizes()`, `attach(surface, listener)`, `detach()`). `LiveVideoIo` no longer opens the camera: it sizes its encoder from `consumerSizes`, attaches the encoder surface, ends the capture with the broker's reason when the consumer is dropped, and detaches before releasing the encoder. The engine build compiles this client into `TakuAudioEngine.apk`, and the audio ROM lock covers its source.

### Background camera access

The broker is a persistent app, which counts as foreground for camera access. On the API 37 emulator, snapshots and streams triggered from the shell with nothing in the foreground opened the camera without any bridge activity. The camera foreground service is there for the user-visible indicator, not for access.

### Permissions

`AppPermissionPolicy` adds `hardware.camera.read`, `hardware.peripheral.io` and `hardware.sensor.read`:

- in `LATER_SCOPES` (older grants read as undecided, `manual:unset`) and `MANUAL_ONLY_SCOPES` (Auto never grants them);
- YOLO does not open them, Block mode refuses them, an agent's `setScope` cannot grant them (`PERMISSION_DENIED`), anyone can revoke;
- a manual grant counts only for the certificate recorded with it (same rule as `taku.root`).

The App permissions screen (agent-app) lists the three switches with plain labels and shows "Hardware" in an app's summary. `isTrustedEnforcementHost` needs no change: it already passes platform-signed packages.

### SELinux

- The broker runs as `platform_app_all` (platform-signed privileged app); no new domain.
- One new rule: `allow taku_agent_worker platform_app_all:fifo_file { read getattr };`. App domains may already read each other's pipes (`appdomain → appdomain fifo_file`), but `taku_agent_worker` is not an app domain, so it needs this to read the frame pipes it receives over Binder (`fd use` already comes from `binder_call(taku_agent_worker, platform_app_all)`). The broker uses plain `createPipe`, so no socket permission is needed. This corrects the P0a statement that no new allow rule was needed.
- Guards in `taku_agent_worker.te`: the worker never finds `cameraserver_service`, `usb_service`, `bluetooth_manager_service` and never touches `usb_device` or `camera_device` nodes.
- `system/hardware/sepolicy/check-neverallow.py` compiles these against the API 37 platform policy with `secilc` (neverallow checks on): the device policy alone, then a CIL model of the worker's relevant rules plus the guards (compiles), then one deliberate violation per guard (each rejected). The real `.te` build happens in the ROM tree.
- `taku_hardware.te.draft` keeps an optional dedicated domain for later isolation; it is not built.

### Agent documentation

`system/assistant/assets/skills/taku-hardware/SKILL.md`, registered as a built-in skill: state, snapshot, stream with a Python record reader, emergency stop, lock rule, errors, scopes, and what is not available yet.

## Verification

| Check | Result |
|---|---|
| `system/hardware/test.sh` | 74 core checks; 73 broker lifecycle checks (the production `HardwareBroker` against scripted Android stand-ins, `tests/host/`), including one case per review finding (rounds 1 and 2, each failing on the version it fixes) and a 30 s per-case timeout; 10 static SELinux checks |
| `system/hardware/sepolicy/check-neverallow.py` | baseline compiles; worker model + 7 guards compile; 7/7 violations rejected |
| `system/assistant/test-system-ai-host.sh` | passes, including new hardware-scope policy tests |
| `system/assistant/test-native-turn-skills-host.sh`, `test-builtin-skill-host.sh` | pass with the new built-in skill |
| agent-app `appPermissions*.test.mjs` | 20/20 pass. Typecheck and lint not run (no `node_modules` on the build host). |
| `tests/taku-core.test.py`, `tests/sepolicy-contract.test.py`, image tests reading `taku-core.mk` | pass |
| Emulator, `system/hardware/tests/emulator_acceptance.py` | 10/10 scenarios (below) |

Emulator scenarios (stock API 37 `userdebug` image, the app installed as a privileged system app, all calls as UID 2000):

| Scenario | Observed |
|---|---|
| Background snapshot | 1280×960 JPEG with nothing in the foreground (2.2 s cold); the URI reads once only |
| Stream | 9.6 fps at 10 fps requested; closing the reader ended the lease and closed the camera |
| Open window | an unopened stream stayed openable for its 10 s window and then lapsed |
| Consumer death | probe (stand-in for Live) attached; after `force-stop` the death notice dropped its output; 118 agent frames arrived after the kill |
| Consumer freeze, default `ttlMs` 2000 | the system froze the probe; the broker dropped it after 2.5 s and the same agent stream ran the full 45 s (401 frames, worst gap 3.4 s) |
| Emergency stop | 3 leases revoked in 0.2 ms; camera released 0.2–0.4 s after the call; the consumer was told `ESTOP`; new leases got `ESTOP_ACTIVE`; Clear only after a tap |
| Lock | a stream and a Surface consumer: both dropped, the consumer told `DEVICE_LOCKED`, camera closed; new leases refused; unlocking restored access |
| Stalled readers | 5 readers holding the pipe without reading: all revoked; broker threads and FDs the same before and after (37 / 110) |
| Third-party app | `status`, `camera/snapshot`, `camera/stream/open`, `camera/consumer/attach` all `PERMISSION_DENIED`; a same-certificate probe passed |

The emergency-stop and lock races inside a waiting snapshot or an in-flight attach, the loss handling and the stop-then-clear ordering (review M01, M04, M06, M08, M09) are covered by the host lifecycle tests; their timing cannot be forced on a device.

Not covered yet: a Taku ROM build (the stock image runs the app as `priv_app_36`, and `taku_agent_worker` exists only on the ROM); the allowed path through a real App Permission Center (absent on the stock image, covered by host tests); island capsule rendering in Taku SystemUI; Pixel 9 frame rates; Live Talk itself.

## Next phases

| Phase | Scope | Done when |
|---|---|---|
| P0b follow-up | ROM build with `TakuHardware`; run the acceptance script on a Taku emulator image and on a Pixel 9; Live Talk already uses `HardwareCameraClient` instead of its own `openCamera`. | Same 10 scenarios on the Taku image with a worker-domain reader; Live video and an agent stream run together on a Pixel 9. |
| P1 | Peripheral bus in the same app: `usb/list`, CDC-ACM (CH343), CH340, CP210x, FTDI; `serial/open` with `safeStopHex`, `confirm/request`; BLE GATT and RFCOMM; `connectedDevice` foreground service; E-Stop ends the controlling turn's processes; port the arm control tool. | Pixel 9 with the CH343 arm: 2 Mbaud sustained, torque-off on a killed controller, a visual-servo loop at ≥10 Hz with the cloud model only planning; Bluetooth audio routing unaffected. |
| P2 | Sensor streams on the camera timestamp base, mDNS discovery, optional dedicated SELinux domain. | Emulator acceptance for sensors and mDNS; GUI and provider read and write the same grants. |
