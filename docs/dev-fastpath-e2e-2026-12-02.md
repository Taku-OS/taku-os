# Development fast paths: end-to-end timing (2026-12-02)

This report compares the time from a code change to "visible on the device" for the full
image path with the new L2 and L3 paths. The baseline numbers come from
[android17-baseline-2026-10-20.md](archive/android17-baseline-2026-10-20.md) and
[macmini-android-build-performance-2026-10-21.md](archive/macmini-android-build-performance-2026-10-21.md).

**Status: the L2/L3 device columns are not measured yet.** On 2026-12-02 the Mac mini host had
no Pixel 9 on USB (only another phone, which was busy with other work), no Android SDK/JDK, and no
access to the builder. The tooling and host tests are complete. The cells below stay blank until
a run on real hardware fills them in. Never estimate or copy numbers into them.

## Comparison

| Path | Change → build | Build → transfer | Transfer → visible | End to end | Source |
| --- | --- | --- | --- | --- | --- |
| Full image, incremental integration (E, Mac mini) | `m` 30:59; container 32:40 | full OTA download/sideload | boot ≈ 40 s after reboot (I, flash) | > 33 min plus install | baseline §E, §I |
| Network copy of a full OTA (C, MacBook ← Mac mini) | n/a | ≈ 95 MB in 52.81 s (rsync) | n/a | n/a | baseline §C |
| L2 `SystemUI` (cloud builder → Pixel 9) | _not measured_ | _not measured_ | _not measured_ | _not measured_ | `push-l2-module.py --report` |
| L2 `services` (cloud builder → Pixel 9) | _not measured_ | _not measured_ | _not measured_ | _not measured_ | `push-l2-module.py --report` |
| L2 `Launcher3QuickStep` (cloud builder → Pixel 9) | _not measured_ | _not measured_ | _not measured_ | _not measured_ | `push-l2-module.py --report` |
| L3 `assistant` (Mac mini → Pixel 9) | _not measured_ | — | _not measured_ | _not measured_ | `push-l3-apk.py` `TIMING` line |
| L3 `memory` (Mac mini → Pixel 9) | _not measured_ | — | _not measured_ | _not measured_ | `push-l3-apk.py` `TIMING` line |
| L3 any component (Mac mini → arm64 emulator) | _not measured_ | — | _not measured_ | _not measured_ | `push-l3-apk.py` `TIMING` line |

"Visible" means: for L3, the package manager serves the new APK (verified by readback hash);
for L2, a new PID of the restarted process (for `services`, also `pm path android` answering);
for the full image, `sys.boot_completed` after reboot.

## How to fill it in

Confirm the serial first, and pass it explicitly to every command:

```sh
adb devices -l            # pick the tokay serial; never the other connected phone
SERIAL=<tokay serial>
```

L3, one run per component, then the two rollback paths:

```sh
python3 scripts/push-l3-apk.py assistant --serial "$SERIAL" --backup-dir out/l3-backups/assistant-e2e-01
python3 scripts/push-l3-apk.py assistant --serial "$SERIAL" --backup-dir out/l3-backups/assistant-e2e-01 --rollback
python3 scripts/push-l3-apk.py assistant --serial "$SERIAL" --restore-system
```

L2 needs the builder host and its last full-build container. Change the module source in the
builder's `/src` first, then:

```sh
TAKU_BUILD_MACHINE=cloud-c3d-standard-60 python3 scripts/push-l2-module.py SystemUI \
  --serial "$SERIAL" --builder <user>@<builder> --docker 'sudo docker' \
  --report out/l2-reports/systemui-e2e-01.json
```

Run each case twice (cold, then warm with a one-line change) and record both. Attach the
`TIMING` lines and the JSON reports next to the table.
