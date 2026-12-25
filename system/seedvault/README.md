# Seedvault setup restore

The Taku setup restore screens (06.1–06.8) run inside Seedvault. The wizard opens the system package
`com.stevesoltys.seedvault` with the protected action
`com.stevesoltys.seedvault.RESTORE_BACKUP`. Seedvault owns storage access,
recovery code verification, backup and app selection, the Android restore session,
and optional file restoration. The wizard can advance on `RESULT_OK`, which can
also mean the user chose to set up as new.

## Screens in setup

With the setup action, every page and prompt Seedvault shows is a Taku page
(`RestorePage`, the sky background, design-system rows, fields and buttons) or a
Taku prompt (`RestorePrompt`). Seedvault opened from Settings keeps upstream's
screens.

| Step | Setup page | Upstream screen it replaces |
| --- | --- | --- |
| 06.1 / 06.4 sources | `SetupSourcesFragment` | `StorageOptionsFragment` |
| Folder check | Checking for backups… in the footer | `StorageCheckFragment` |
| 06.2 empty, unreadable source | No backup found, Couldn’t read this backup | Invalid location dialog |
| 06.3 offline WebDAV | You’re offline, then the result below | Android Wi-Fi settings |
| WebDAV sign-in | `SetupWebDavFragment` | `WebDavConfigFragment` and its snackbars |
| Recovery code | `SetupRecoveryCodeFragment` | `RecoveryCodeInputFragment` and its toast |
| 06.5 backup choice | `SetupBackupFragment`, Restore this backup? | `RestoreSetFragment` |
| Backup errors | Wrong recovery code, No apps to restore, Couldn’t read this backup | `RestoreSetFragment` error state |
| App selection | `SetupAppsFragment` | `AppSelectionFragment` |
| App installation | `SetupInstallFragment`, Some apps weren’t installed | `InstallProgressFragment` and its dialog |
| 06.6 – 06.8 | `SetupProgressFragment` and its prompts | `RestoreProgressFragment` |
| View details | `SetupDetailsFragment` | `RestoreProgressFragment` |
| Reuse backup | `SetupRecycleFragment`, Reuse this backup? | `RecycleBackupFragment` |
| Files | `SetupFilesFragment`, Restore these files? | `RestoreFilesFragment`, `FilesSelectionFragment` |
| Files continue | `SetupFilesStartedFragment` | `RestoreFilesStartedFragment` |

Storage access doesn't use the system file picker. Seedvault holds
`MANAGE_DOCUMENTS` (`signature|role`, granted by its platform certificate), so it
lists the roots of exported `MANAGE_DOCUMENTS` providers itself and grants itself
the chosen root through its non-exported, windowless `PermissionGrantActivity`.
Only a build without that permission falls back to DocumentsUI.

Three system surfaces remain by design:

- If the phone already has a secure screen lock (for example after going back
  from 09 to 06), storing a recovery code first shows Android's lock-screen
  prompt, as upstream does. Setup can't replace this check.
- The restore and file restore services post Android notifications.
- A failed app installation isn't sent to an app store during setup. The app
  stays listed as Not installed and can be installed later.

Setup restores a chosen file backup in full. Folder choices remain available
when Seedvault is opened outside setup.

## Wi-Fi for WebDAV (06.3)

Choosing WebDAV without a usable network opens **You’re offline**. **Go back**
stays on the sources. **Wi-Fi** finishes Seedvault with this result:

| Field | Value |
| --- | --- |
| `resultCode` | `101` (`Activity.RESULT_FIRST_USER + 100`, setupcompat's `RESULT_FIRST_SETUP_USER`) |
| data extra | `org.agentos.setupwizard.extra.NEEDS_WIFI`, boolean, always `true` |

The wizard then shows its own Wi-Fi page. **Skip** returns to the setup backup page.
**Continue** opens `RESTORE_BACKUP` again. Seedvault starts at the sources (06.1), or at the backup
choice if a location was already saved. The wizard must treat `101` as neither
success nor cancel. Seedvault never opens Android's Wi-Fi settings in setup.

## WebDAV and recovery code

The WebDAV page tests the server with Seedvault's own WebDAV handler, then
checks the folder for a backup. A failed test shows an error under the fields.
Back cancels a test or folder check, except while Seedvault saves the
location. Credentials are never logged, kept in instance state or shown in a
prompt.

The recovery code page has twelve fields in a secure window. A four-letter
prefix of a recovery word expands to that word. Empty and unknown words show
an error under the field, and an invalid checksum shows one under the list.
The typed words survive rotation in memory only. Back returns to the wizard,
as upstream does. After a wrong code, **Enter code again** removes the code
and the location, like upstream's restart. Seedvault then exits and the wizard
stays on 06. The action is only offered for a code entered in this restore.

## Cancel, Back and results

The progress page (06.6) has a Cancel button. Cancel, Back and the page's back
arrow open **Stop restoring?**. **Keep restoring**, Back or an outside tap
close the prompt. **Stop** finishes Seedvault with `RESULT_CANCELED`, without
waiting for Android. The wizard stays on 06, shows its return message, and
offers Restore again or Set up as new.

Stopping does three things in the background:

- It ends the attempt. Late Android callbacks can't publish a result.
- It ends the `IRestoreSession` and stops the restore notification service.
- It sets a stop flag in `RestoreCoordinator`. Ending the session doesn't
  cancel a restore Android has already queued, so the transport returns
  `NO_MORE_PACKAGES` at the next package boundary.

Android finishes the app in progress. Apps restored before it keep their data,
and later apps get none, as after an upstream restore that stops early. App
installs already made by the previous step stay. Nothing is left half applied:
Android's restore queue ends normally and the session slot is released.

If a source stalls inside a transport read, Android continues only when that
read returns or fails. Setup doesn't wait for it. If you choose Restore again
before Android releases the old session, the new attempt reports **Restore
interrupted**, and Try again works once the old session ends. The stop flag
applies only to the restore prepared by the cancelled attempt. A new attempt,
or a restore for another token such as auto restore, clears it.

After a result, Back follows the result. A failure returns to the wizard with
`RESULT_CANCELED`. A success does the same as **Continue**. The result prompts
ignore outside taps.

If every app was deselected, the restore completes as a successful no-op
without opening a session. If Android doesn't list the chosen restore set yet,
Seedvault asks once more. Then `restorePackages()` decides, as upstream: it
rejects a token missing from the session's cached sets, which shows **Restore
interrupted** with Try again.

The pages use design-system tokens (`TakuColors.LIGHT`, `TakuPalette`). The
progress track uses `backgroundsTaskProgressInset`, the fill `accentsBrand`
and the percentage `labelsSolid`.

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
callbacks, retry isolation, progress limits, the attempt states (cancel, late
results, nothing selected, one restore-set retry), the Back decisions, the
Wi-Fi result contract, recovery word completion and errors, and localized
string names and placeholders. Every Taku string the layer uses must exist in
all six translations, and no unused string may remain.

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
| 06.3 | Disconnect all networks, choose WebDAV. Go back stays on 06.1; Wi-Fi returns result 101 with the extra. |
| WebDAV | Enter a wrong password, then the right one. Check the error, Back during the check and an empty folder. |
| Recovery code | Enter an unknown word, a wrong checksum and a four-letter prefix. Rotate. Check that capture is blocked. |
| 06.5 | Verify the test backup in Seedvault. Confirm that the selected device and date match its metadata. |
| 06.6 | Select apps and start a real restore. Check package-driven progress and rotate without starting a second session. |
| 06.7 | Check the completed result, View details, Reuse this backup and the file step when applicable. |
| Apps | Deselect apps after the list has loaded. Check the install list and Some apps weren’t installed. |
| 06.8 | Interrupt access to the disposable source during restore. After a reported failure, test reconnect and retry, then repeat to check switching sources. |
| Cancel | During 06.6, tap Cancel, then Keep restoring; press Back, then Stop. Check the return to 06, `dumpsys backup`, the restore notification and a second restore. Repeat with a stalled WebDAV server. |

The percentage and completion result come from the active restore session.
An available transport or a screenshot of the wizard advancing cannot establish
that data was restored. Verify the selected test app's data independently.
