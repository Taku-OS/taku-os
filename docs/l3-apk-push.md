# Standalone L3 APK push and rollback

L3 is the fastest loop: rebuild one Taku APK on the development host and replace the
installed copy on one device, keeping app data. It covers every Taku component that ships
as a single pure APK:

| Component | Package | Builder | Notes |
| --- | --- | --- | --- |
| `agent-app` | `org.agentos.agent` | `system/agent-app/scripts/build-android.sh` | Needs `npm ci --prefix system/agent-app`; set `TAKU_AGENT_ARCHITECTURES` for non-arm64 targets |
| `assistant` | `org.agentos.assistant` | `system/assistant/build.sh --apk-only` | Needs the Kotlin JVM compiler |
| `audio-engine` | `org.agentos.audio` | `system/audio-engine/build.sh` | Native models/voices outside the APK are unchanged |
| `memory` | `org.agentos.memory` | `system/memory/build.sh` | |
| `inputmethod` | `org.agentos.inputmethod` | `system/inputmethod/build.sh arm64-v8a` | Pushes the standalone packaging (`TAKU_IME_ROM_PREINSTALL=0`), whose JNI libraries extract to the data update. Signs with `TAKU_IME_KEYSTORE`; a device running the release-signed ROM IME rejects a development key |
| `surfaces` | `org.agentos.surfaces` | `system/surfaces/build.sh` | |
| `desktop-widgets/clock` | `org.taku.widgets` | `system/desktop-widgets/build.sh` | One build produces both widget APKs; push the second with `--no-build` |
| `desktop-widgets/weather` | `org.taku.weather` | `system/desktop-widgets/build.sh` | |
| `environment-signals/arrival` | `org.agentos.environment.arrival` | `system/environment-signals/arrival/build.sh` | |
| `plugins` | `org.taku.plugins.ui` | `system/plugins/build-android.sh` | The manifest has no versionCode (Soong assigns the ROM one). The tool passes the installed code as `TAKU_GODMODE_VERSION_CODE` so the push is never a downgrade |

Jars, init services, native sidecars and framework modules are not L3. Use
[L2 module sync](l2-module-sync.md) or a full image for those.

```sh
python3 scripts/push-l3-apk.py memory --serial <SERIAL> --backup-dir out/l3-backups/memory-01 --dry-run
python3 scripts/push-l3-apk.py memory --serial <SERIAL> --backup-dir out/l3-backups/memory-01
python3 scripts/push-l3-apk.py memory --serial <SERIAL> --backup-dir out/l3-backups/memory-01 --rollback
python3 scripts/push-l3-apk.py memory --serial <SERIAL> --restore-system
```

`--serial` is mandatory. Always pass the serial printed by `adb devices -l` for the intended
device, especially when several phones share the host.

## Checks

Before installing, the tool:

- pulls the installed APK for user 0 and refuses if the package is missing or uses splits;
- checks the candidate's package name, positive versionCode and v2+/v3 signer (`apksigner`);
- refuses if the signer differs from the installed copy, or if the versionCode is lower
  (a push never downgrades). An equal versionCode is allowed; Android accepts it as an update
  of a system app;
- saves the installed APK and its serial, package, versionCode, signers and SHA-256 in a new
  `--backup-dir`, which must not already exist.

After `adb install -r --user 0`, it pulls the installed APK again and compares its SHA-256 with
the candidate.

## Ways back

- `--rollback` reinstalls the APK saved in `--backup-dir` after checking that the metadata,
  serial and bytes still match. The tool adds `-d` only when that APK has a lower versionCode.
  App data is kept, so the older code must be able to read anything the newer one migrated.
- `--restore-system` runs `pm uninstall-system-updates <package>` and confirms the package
  resolves to `/system`, `/system_ext`, `/product`, `/vendor` or `/odm` again. This drops every
  L3 push at once and returns to the image's own APK. It does nothing if no update is installed.

## Timing

The final line `TIMING {...}` gives `total` (CLI entry to verified readback), `build` and
`install_and_readback` in seconds. This is package-manager visibility, not UI start time. See
[dev-fastpath-e2e-2026-12-02.md](dev-fastpath-e2e-2026-12-02.md) for the device measurements.

Host coverage: `python3 -B tests/push-l3-apk.test.py -v` (runs in `npm run check:dev-fastpath`).
