---
name: taku-hardware
description: Use the phone's camera as a live sensor from the background (single snapshots or a bounded frame stream for a control loop), check what hardware is in use, and stop everything with the emergency stop. Use for camera frames during a task, visual servoing, watching something over time, or when the user says stop. Also use for 相机画面、拍一张、连续帧、视觉闭环、硬件急停.
---

# Taku hardware

`content://org.agentos.hardware.open-access` owns the camera for the whole phone, and no camera app is opened. System components such as Live Talk's video attach to the same camera as consumers (Live Talk is moving to this path), so an agent snapshot or stream does not interrupt them. Results come back as JSON in `Bundle.result` (`ok` true or false with `code` and `message`). Image bytes never travel in JSON; they come from a pipe you read with `content read`.

```sh
H=content://org.agentos.hardware.open-access
hw() { content call --uri "$H" --method "$1" --arg "${2:-{\}}"; }
```

## Check state

```sh
hw status
# {"ok":true,"estop":null,"locked":false,"leases":[],"camera":{"open":false,"consumers":0,"readers":0,"lastLoss":""},"lastStop":null}
hw camera/info
# {"ok":true,"consumerSizes":["320x240","640x480","1280x720","1280x960"],"maxReaderLongSide":1280,"sensorOrientation":90,"timestampSource":"realtime"}
```

`estop` is the reason text while an emergency stop is latched. `locked` is true while the phone is locked. Frames are in sensor orientation: rotate them clockwise by `sensorOrientation` degrees to get the phone's natural orientation.

## One frame

```sh
hw camera/snapshot '{"format":"jpeg"}'
# {"ok":true,"uri":"content://org.agentos.hardware.open-access/camera/snapshot/3b5d…","width":1280,"height":960,"format":"jpeg","bytes":103810,"timestampNanos":51552656986}
content read --uri "content://org.agentos.hardware.open-access/camera/snapshot/3b5d…" > /data/local/tmp/frame.rec
```

The URI can be read once, by the same caller, within 60 seconds. A cold camera takes a few seconds while exposure settles; pass `"settle":false` to take the first frame instead.

## A stream of frames

```sh
hw camera/stream/open '{"fps":10,"format":"jpeg","queue":2,"ttlMs":2000}'
# {"ok":true,"leaseId":"L3","uri":"content://org.agentos.hardware.open-access/camera/stream/L3","ttlMs":2000,"fps":10,"format":"jpeg"}
content read --uri content://org.agentos.hardware.open-access/camera/stream/L3 | python3 loop.py
```

- `fps` 1–30, `queue` 1–8 frames, `format` `jpeg` or `yuv` (planar I420).
- Open the URI within 10 seconds (or `ttlMs`, if longer). While your reader is open and keeps up, the lease stays alive, also while no frames arrive. A reader that holds the pipe but stops reading loses the lease after `ttlMs`; closing the reader ends it at once and releases the camera. Without a reader, keep it alive with `hw lease/heartbeat '{"leaseId":"L3"}'`.
- A slow reader never stalls the camera: the oldest queued frame is dropped.
- End it with `hw lease/close '{"leaseId":"L3"}'` or by closing the reader.

Every record on the pipe is big-endian: `u32 magic 0x544B4631 ("TKF1")`, `u64 sequence`, `i64 timestampNanos`, `u32 width`, `u32 height`, `u32 format` (`0x100` JPEG, `0x23` YUV I420), `u32 length`, then `length` payload bytes. Timestamps use the camera's sensor clock (`timestampSource` `realtime` means `SystemClock.elapsedRealtimeNanos`).

```python
import struct, sys
def frames(stream):
    while True:
        head = stream.read(36)
        if len(head) < 36:
            return
        magic, seq, ts, w, h, fmt, n = struct.unpack('>IqqIIII', head)
        assert magic == 0x544B4631
        yield seq, ts, w, h, fmt, stream.read(n)

for seq, ts, w, h, fmt, data in frames(sys.stdin.buffer):
    pass  # observe → decide → act, here, every frame
```

Run the fast loop on the phone. Use your own model turns to plan, set targets and check results, not to decide every frame.

## Emergency stop

```sh
hw estop '{"reason":"user said stop"}'
# {"ok":true,"revoked":["L6","L7","L8"],"failed":[],"elapsedMs":18.3}
hw estop/clear
# {"ok":true,"confirmed":false,"pending":true,"message":"waiting for the user to confirm on screen"}
```

The emergency stop revokes every lease, disconnects Live Talk's camera feed and releases the camera. It stays on until the user confirms Clear on screen (the phone must be unlocked); `estop/clear` only shows that confirmation. While it is on, every new lease fails with `ESTOP_ACTIVE`. The user can also stop everything with Stop on the island capsule that appears whenever the camera is in use. Call `estop` yourself as soon as the user asks you to stop or something looks unsafe.

## Rules and errors

| Code | Meaning |
|---|---|
| `DEVICE_LOCKED` | The phone is locked: no new camera lease. Locking also ends running camera leases and a snapshot in progress. Ask the user to unlock. |
| `ESTOP_ACTIVE` | An emergency stop is latched (also returned by a snapshot or stream that was starting when it happened). Only the user clears it. |
| `PERMISSION_DENIED` | A third-party app without the user's `hardware.camera.read` / `hardware.peripheral.io` grant (App permissions). Agents and ADB always pass. |
| `CAMERA_UNAVAILABLE` | No frame in time, the camera was taken by a higher-priority client, or the device failed. `status.camera.lastLoss` says which. |
| `LEASE_NOT_FOUND` / `LEASE_EXPIRED` | Wrong owner, already closed, or missed its heartbeat. Open a new one. |
| `INVALID_ARGUMENT` | Out-of-range `fps`, `queue`, `ttlMs` or `format`. |

App permission scopes for third-party apps: `hardware.camera.read`, `hardware.peripheral.io`, `hardware.sensor.read`. Only the user grants them, per app and bound to its signing certificate. Auto review and Open access never grant them, and `setScope` from an agent returns `PERMISSION_DENIED`.

Not available yet: USB serial and Bluetooth devices (planned `serial/*`, `usb/list`), sensor streams. Do not fall back to writing `/dev/ttyACM*` by hand for physical devices.
