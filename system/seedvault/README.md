# Seedvault setup restore

The Taku setup restore screens (06.1–06.8) run inside Seedvault. The wizard opens the system package
`com.stevesoltys.seedvault` with the protected action
`com.stevesoltys.seedvault.RESTORE_BACKUP`. Seedvault owns storage access,
recovery code verification, backup and app selection, the Android restore session,
and optional file restoration. The wizard can advance on `RESULT_OK`, which can
also mean the user chose to set up as new.

## Native ROM integration

The Core integration step applies `image/apply-seedvault-setup.py` to the pinned
`packages/apps/Seedvault` project. Existing Soong source and resource globs pick
up the restore UI. The upstream `Seedvault` module retains its platform certificate,
package name, version, privileged system_ext location and permission allowlists.
Keep the tracked Kotlin proto under `app/build/generated/` in the Lineage tree.
The standalone APK and Gradle signing inputs are never copied into the image.

Run these offline checks from the Taku root.

```bash
python3 -B image/apply-seedvault-setup.py --check-inputs
python3 -B tests/seedvault-setup.test.py
```

For an integrated checkout, set `ANDROID_BUILD_TOP` to the Lineage root and
`RESULTS` to a separate results directory. The following command verifies
source files without changing them.

```bash
python3 -B image/apply-seedvault-setup.py --source-root "$ANDROID_BUILD_TOP" \
    --results-dir "$RESULTS" --verify-only
```

Omit `--verify-only` to apply the layer to a clean pinned module. A repeated
application verifies the same bytes. A partial application, protected file
change or conflicting local edit stops integration. Inspect the affected
files before updating a previously patched tree. For a new UI revision,
regenerate the manifest from the pristine upstream source archive and review
the diff before replacing `image/seedvault-setup/manifest.json`.

```bash
python3 -B image/apply-seedvault-setup.py --print-manifest "$SOURCE" > "$RESULTS/seedvault-manifest.json"
diff -u image/seedvault-setup/manifest.json "$RESULTS/seedvault-manifest.json"
```

`seedvault-setup-integration.json` only certifies source integration. Check
`SYSTEM_EXT/priv-app/Seedvault/Seedvault.apk` in the built target files
and compare its signing certificate with the installed system package before
a data-preserving update. Verify the restore transport and actual restore
results separately.

## Prepare a fresh standalone test project

Use Python 3.9+, Git and a local, unmodified source tree from
[LineageOS Seedvault cd6ab3f](https://github.com/LineageOS/android_packages_apps_Seedvault/tree/cd6ab3fa1631d8c230b16a66239faca1e370b27e).
Set `SOURCE` to the extracted directory containing `settings.gradle.kts`.
Set `OUT` to a new absolute path outside the inputs. Run from the Taku repo root.

```bash
set -eu
: "${SOURCE:?Set SOURCE to the clean Seedvault tree}"
: "${OUT:?Set OUT to a new absolute project path}"
python3 system/seedvault/prepare.py "$SOURCE" "$OUT"
cmp "$SOURCE/app/src/main/AndroidManifest.xml" "$OUT/app/src/main/AndroidManifest.xml"
test -f "$OUT/app/src/main/res/drawable-nodpi/taku_setup_sky.png"
```

Preparation is offline. The script skips local configuration and build caches,
checks a digest of the upstream files, then applies `seedvault.patch` to a
temporary copy. It adds `src/`, `res/`, the Android design system (including
glass and generated resources), and the wizard sky drawable. It pins the version
suffix to `-cd6ab3f-taku` so an archive works without Git history. Existing
destinations, unexpected source changes and file collisions stop preparation.
Use a fresh output directory for each revision. The upstream manifest and
permission XMLs stay unchanged.

## Check progress and translations

Run `bash system/seedvault/test.sh` with a JDK, Python 3 and `kotlinc` on PATH
(or set `TAKU_KOTLINC` to its executable). The test checks duplicate package
callbacks, retry isolation, progress limits, and localized string placeholders.

## Build and verify the APK

Use a JDK with Java 17 support, Gradle 9.6.1 (`GRADLE_BIN` points to the
executable), and `ANDROID_HOME` with platform 37 and build tools 37.0.0.
The project uses AGP 9.2.1, targets API 37 and supports API 34+. On Apple
Silicon, the upstream macOS x86-64 `protoc` requires Rosetta. The offline build
requires a populated Gradle dependency cache. For a first build with dependency
downloads available, omit `--offline`.

```bash
set -eu
: "${GRADLE_BIN:?Set GRADLE_BIN to the Gradle executable}"
: "${ANDROID_HOME:?Set ANDROID_HOME to the Android SDK}"
"$GRADLE_BIN" -p "$OUT" --offline --max-workers=2 \
    -Dorg.gradle.jvmargs="-Xmx2200m -Dfile.encoding=UTF-8" \
    -Pkotlin.compiler.execution.strategy=in-process -Pandroid.builder.sdkDownload=false \
    --no-configuration-cache --console=plain :app:assembleRelease -x lintVitalRelease
apk="$OUT/app/build/outputs/apk/release/app-release.apk"
"$ANDROID_HOME/build-tools/37.0.0/apksigner" verify --verbose "$apk"
```

This smoke build skips release lint. The upstream Gradle release target uses
the public AOSP test signing identity. Keep the APK in the lab. Do not supply
production keys or distribute the test APK.

## Validate on a disposable emulator

Use a dedicated API 36 AOSP test AVD with the privileged Seedvault system app,
its existing permission allowlists, a registered backup transport, and the
authorized Taku setup wizard. A regular user-installed APK lacks the required
system privileges. Only update a preinstalled lab package with a matching test
signature. Set the dedicated ADB server port and emulator serial explicitly.

```bash
set -eu
: "${RESTORE_TEST_ADB_PORT:?Set the isolated ADB port}"
: "${RESTORE_TEST_SERIAL:?Set the disposable emulator serial}"
case "$RESTORE_TEST_SERIAL" in emulator-*) ;; *) exit 1 ;; esac
restore_lab_adb() {
    "$ANDROID_HOME/platform-tools/adb" -P "$RESTORE_TEST_ADB_PORT" -s "$RESTORE_TEST_SERIAL" "$@"
}
test "$(restore_lab_adb shell getprop ro.kernel.qemu | tr -d '\r')" = 1
restore_lab_adb shell pm list packages -s com.stevesoltys.seedvault |
    grep -F 'package:com.stevesoltys.seedvault'
restore_lab_adb install -r "$apk"
restore_lab_adb shell cmd package resolve-activity --brief \
    -a com.stevesoltys.seedvault.RESTORE_BACKUP -p com.stevesoltys.seedvault
restore_lab_adb shell bmgr list transports
restore_lab_adb shell sm list-volumes all
restore_lab_adb shell cmd wifi status
```

Check the resolved `RestoreActivity`, Seedvault transport and mounted volumes.
Open **Apps & data → Restore** in the wizard. Use only a disposable test backup.
Keep recovery codes and WebDAV credentials out of logs and screenshots.

| Screen | Check |
| --- | --- |
| 06.1 / 06.4 | Compare the source list before and after mounting a test USB drive. |
| 06.2 | Select an empty location. Check return to sources and the separate set-up-as-new path. |
| 06.3 | Disconnect all networks, choose WebDAV and check the Wi-Fi action and cancel path. |
| 06.5 | Verify the test backup in Seedvault. Confirm that the selected device and date match its metadata. |
| 06.6 | Select apps and start a real restore. Check package-driven progress and rotate without starting a second session. |
| 06.7 | Check the completed result, any per-app warnings and the remaining file step when applicable. |
| 06.8 | Interrupt access to the disposable source during restore. After a reported failure, test reconnect and retry, then repeat to check switching sources. |

The percentage and completion result come from the active restore session.
An available transport or a screenshot of the wizard advancing cannot establish
that data was restored. Verify the selected test app's data independently.
