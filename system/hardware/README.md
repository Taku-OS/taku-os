# Taku hardware broker (`org.agentos.hardware`)

The one owner of the camera (and, from P1, USB serial and Bluetooth devices). A persistent,
platform-signed system app behind `content://org.agentos.hardware.open-access`. Design and status:
`docs/hardware-direct-access-design.md`. Agent guide: the `taku-hardware` built-in skill.

| Path | What |
|---|---|
| `src/` | Platform-independent logic: camera hub, leases, watchdog, E-Stop, frame records, access gate, CDC-ACM serial model |
| `android/` | The app: provider, Camera2 backend, frame fan-out, island notification, confirm screen |
| `client/` | `HardwareCameraClient` for system components that consume frames (Live Talk's encoder) |
| `contract/open-access.schema.json` | Provider contract |
| `sepolicy/check-neverallow.py` | Compiles the worker's hardware guards with `secilc` against a device policy |
| `sepolicy/taku_hardware.te.draft` | Optional dedicated SELinux domain (not built) |
| `tests/HardwareSpikeTest.java` | Host checks for `src/` |
| `tests/android/`, `tests/emulator_acceptance.py` | Probe APKs and the isolated-emulator acceptance run |

```sh
system/hardware/test.sh                     # host checks + static SELinux checks (JDK 17+)
system/hardware/build.sh                    # out/TakuHardware.apk with the development platform key
system/hardware/tests/android/build.sh      # probe APKs (trusted and third-party)
python3 system/hardware/tests/emulator_acceptance.py --adb "$ADB" --serial emulator-5600
```

The acceptance run needs the app installed as a privileged system app with its privapp permissions,
`CAMERA` granted, both probe APKs installed, and `adb unroot` so calls run as UID 2000.
