# Hardware direct access: camera hub, peripheral bus and safety envelope

- Status: **P0b implemented in source, host-tested and accepted on an isolated API 37 emulator (9/9 scenarios). Not yet built into a ROM or run on a Pixel 9.** USB serial, Bluetooth and sensors are P1/P2.
- Date: 2026-12-07
- Baseline: `main@f04b3452`; Live camera code read from `feat/live-mode-moss-live` (Live Talk is not on `main` yet and is not changed here).
- Code: `system/hardware/` (app, client library, host spike, contract, emulator acceptance). Evidence: `evidence/builds/2026-12-07-hardware-broker-emulator.json`.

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
- `CameraHub` + `Camera2Backend`: one `CameraDevice`. Consumer surfaces and the frame reader (`ImageReader`, YUV, long side ≤ 1280) share one session. Snapshots and streams only change the repeating request; consumer changes reconfigure the session. If a reconfiguration wedges, the hub closes the device and reopens it once with the remaining outputs.
- `FrameFanout` + `FrameRing`: per-lease rate (1–30 fps) and drop-oldest queue; JPEG or planar I420, each encoded once per frame.
- `Leases`: TTL and heartbeat; for streams, every delivered frame is a heartbeat, and a closed reader ends the lease. The watchdog runs every 50 ms and never waits on Camera2 (camera teardown runs on its own executor).
- Consumer protection: Binder death → drop output (`CONSUMER_DIED`). A consumer that stops taking buffers stalls the shared request for everyone; the broker drops it after three `onCaptureBufferLost` reports for its surface, or when agent readers get no frame for 2.5 s (5 s right after subscribing) while consumers are attached (`CONSUMER_STALLED`).
- Lock screen: polled each watchdog tick; locking revokes camera leases, new camera leases and consumers fail with `DEVICE_LOCKED`.
- Emergency stop: revokes every lease (actuator safe stops first), drops every consumer, then releases the camera. Latched until the user confirms Clear (`ConfirmActivity`, or the Clear action on the latched notification).
- Visibility: while the camera is open, a camera foreground service posts an ongoing notification with a `taku.island.v2` capsule whose Stop button is the emergency stop.
- `client/HardwareCameraClient`: what Live Talk's video code will call (`attach(surface, listener)`, `detach()`). Not wired into `LiveVideoIo` yet, to stay clear of the Live branch; that change lands after it merges.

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
| `system/hardware/test.sh` | 62 host checks (hub fan-out, consumer death, wedged-reconfigure recovery, records, CDC-ACM, leases, watchdog, E-Stop, lock, access gate) + 10 static SELinux checks pass |
| `system/hardware/sepolicy/check-neverallow.py` | baseline compiles; worker model + 7 guards compile; 7/7 violations rejected |
| `system/assistant/test-system-ai-host.sh` | passes, including new hardware-scope policy tests |
| `system/assistant/test-native-turn-skills-host.sh`, `test-builtin-skill-host.sh` | pass with the new built-in skill |
| agent-app `appPermissions*.test.mjs` | 20/20 pass. Typecheck and lint not run (no `node_modules` on the build host). |
| `tests/taku-core.test.py`, `tests/sepolicy-contract.test.py`, image tests reading `taku-core.mk` | pass |
| Emulator, `system/hardware/tests/emulator_acceptance.py` | 9/9 scenarios (below) |

Emulator scenarios (stock API 37 `userdebug` image, the app installed as a privileged system app, all calls as UID 2000):

| Scenario | Observed |
|---|---|
| Background snapshot | 1280×960 JPEG with nothing in the foreground; the URI reads once only |
| Stream | 9.6 fps at 10 fps requested in a quiet run, 4–5 fps under host load; closing the reader ended the lease and closed the camera |
| Watchdog | an unread 1 s lease expired and was removed |
| Consumer death | probe (stand-in for Live) attached; after `force-stop` the death notice dropped its output; 119 agent frames arrived after the kill |
| Consumer freeze | the system froze the probe; the broker dropped it after 2.5 s, the wedged session reopened, and the agent stream ran the full 45 s (worst gap 3.9 s) |
| Emergency stop | 3 leases revoked in 0.45 ms; the camera was released 45 ms after the call; the consumer was told `ESTOP`; new leases got `ESTOP_ACTIVE`; `estop/clear` only showed the dialog; tapping Clear cleared it |
| Lock | locking with a PIN revoked the stream and refused a new one with `DEVICE_LOCKED`; unlocking restored access |
| Third-party app | `status`, `camera/snapshot`, `camera/stream/open`, `camera/consumer/attach` all `PERMISSION_DENIED`; a same-certificate probe passed |

Not covered yet: a Taku ROM build (the stock image runs the app as `priv_app_36`, and `taku_agent_worker` exists only on the ROM); the allowed path through a real App Permission Center (absent on the stock image, covered by host tests); island capsule rendering in Taku SystemUI; Pixel 9 frame rates; Live Talk itself.

## Next phases

| Phase | Scope | Done when |
|---|---|---|
| P0b follow-up | ROM build with `TakuHardware`; run the acceptance script on a Taku emulator image and on a Pixel 9; wire `HardwareCameraClient` into `LiveVideoIo` after the Live branch merges and remove its direct `openCamera`. | Same 9 scenarios on the Taku image with a worker-domain reader; Live video and an agent stream run together on a Pixel 9. |
| P1 | Peripheral bus in the same app: `usb/list`, CDC-ACM (CH343), CH340, CP210x, FTDI; `serial/open` with `safeStopHex`, `confirm/request`; BLE GATT and RFCOMM; `connectedDevice` foreground service; E-Stop ends the controlling turn's processes; port the arm control tool. | Pixel 9 with the CH343 arm: 2 Mbaud sustained, torque-off on a killed controller, a visual-servo loop at ≥10 Hz with the cloud model only planning; Bluetooth audio routing unaffected. |
| P2 | Sensor streams on the camera timestamp base, mDNS discovery, optional dedicated SELinux domain. | Emulator acceptance for sensors and mDNS; GUI and provider read and write the same grants. |
