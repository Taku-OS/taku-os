# On-phone application development scaffold

Start with an available Web or Mini-App shell for menus, forms and other small utilities. Updating the content can take seconds and avoids recompiling an APK. Choose on-device Java when the request needs Android components, platform APIs or a separately installed native package.

## Local Web apps in Chat

For interactive HTML/CSS/JS projects, first run `/system_ext/bin/taku-web check`.
The [local preview host](../../system/web-preview/README.md) supplies versioned source,
offline ES modules, touch tests, screenshots and a verified Chat launch path. It uses
the current Agent and requires neither this kit's toolchain nor its API service.
See the [on-device workflow](../../system/assistant/assets/skills/taku-app-development/references/web.md).

## React / WebView path

This is the sole source for JSX/API seeds, on-device generation/build/packaging scripts, app API service, native APK shell, and web-preview Activity. Models freely write `App.jsx` and `api.mjs`; interfaces do not constrain apps to business configuration.

```sh
# Repository root: build the precompiled Java shell without installing.
bash tooling/app-kit/build-shell.sh
# Optional online preparation of pinned React, ReactDOM, Android ARM64 esbuild, and Ajv.
bash tooling/app-kit/bootstrap-dependencies.sh
```

`apk-shell/out/dex/classes.dex` is reused for each on-device package. `apk-shell/src/org/agentos/runtime/AppApiClient.java` serves both preview and independent APKs. `preview/src/.../WebActivity.java` retains preview/hot refresh; historical multi-option Minilab/Doric APKs are not imported. Complete preview-host assembly still needs a new development installer. Existing experimental-host source files symlink to these two implementations.

The device path remains `/data/local/agentos/light-app-lab/free-app-kit`. `generate.sh` calls on-phone Codex to generate arbitrary React/API code; `build.sh` bundles JSX and previews it; `package-app.sh` produces a real independent APK for the same app; `mini-app` calls its public interfaces. See [API.md](API.md), `api/example.mjs`, and `seed/`.

The preview path requires the Android-native Node and esbuild runtimes and the WebView host. Its standalone WebView packager uses the legacy development layout and the system local app installer.

Bootstrap pins React 18.3.1, ReactDOM 18.3.1, and Android ARM64 esbuild 0.25.10. The API lockfile pins Ajv 6.14.0. Downloads, node_modules, apps/state, generation logs, and APKs are ignored; corresponding MIT licenses are retained. Dependency updates need separate compatibility acceptance.

The API service listens only on localhost:8765 and exposes business functions/state to trusted local code under the experimental configuration. It provides neither cross-app permission isolation nor OS-wide open authorization. Start it explicitly; boot autostart is unverified. Device API notification verification requires root/shell; ordinary web JavaScript gains no root privileges from it.

## Java native APK path

[`build-native.sh`](build-native.sh) targets an already prepared Android development environment. Starting from a generated project's `src/` Java files and `AndroidManifest.xml`, it runs ECJ, D8, aapt2/aapt, and zipalign on the device, submits the unsigned APK to the system installer, and launches it on an explicitly selected display. It uses neither a precompiled business shell nor web assets. Because it installs and launches an app, it is not a read-only check or a host-only compilation command.

### Install the compiler on demand

The base image ships shell helpers and a checksum list. On ARM64, run the helper as the owner of `/data/local/agentos` or as root on a development image.

```sh
kit=/system_ext/etc/taku/app-kit
sh "$kit/install-toolchain.sh" --check
sh "$kit/install-toolchain.sh" --install
sh "$kit/install-toolchain.sh" --verify
# Offline or before publication
sh "$kit/install-toolchain.sh" --install --archive /data/local/tmp/toolchain.tar.gz
```

The read-only installer checks (`--check` and `--verify`) verify compiler integrity. Both take a shared lock and return 69 for a missing or invalid installation. Installation takes an exclusive lock, removes abandoned slots and staging files, and skips transfer when the active slot verifies. Before reading an archive or contacting the release server, it runs `aapt2 version` from `/system_ext/bin/taku-app-kit`, the copy the builders execute. Local files must be regular files of the pinned size. The installer reads at most one extra byte from a file or stdin to detect oversized input. It verifies the archive hash, paths, member types and extracted inventory, then atomically publishes the slot. The slot's native copies are only hashed, never executed.

To prewarm a development device, select a serial whose adb shell can write the install directory. Supply a local archive for offline use, or omit it to use the pinned release.

```sh
sh tooling/app-kit/prewarm-toolchain.sh SERIAL out/app-kit/taku-app-kit-toolchain-v1.0.1-arm64-v8a.tar.gz
```

Preflight returns 78 when the trusted installer cannot be reached by the current caller.
The builders read Java compiler inputs from the verified installation. On ARM64 the three
native executables live under `/system_ext/bin/taku-app-kit` and their libraries under
`/system_ext/lib64/taku-app-kit`. ARM64 snapshot preparation reuses a size- and SHA-256-verified archive
from the checkout or an emulator `--cache` root, then tries the pinned GitHub Release on a cache miss.
To prefetch it, run `python3 scripts/prepare-image-assets.py --app-kit-archive`. Before publication,
set `TAKU_APP_KIT_ARCHIVE` to a byte-identical local archive or supply a verified cache. The snapshot
seals only the locked native tools, libraries and notices. The x86_64 snapshot skips this archive.
The worker runs these ELF files from the read-only system partition with its existing SELinux permissions.

### Sign and install a local app

Local app installation under `org.agentos.localapp.*` uses the same installer for root
(UID 0), the system Agent (UID 1000), ADB shell (UID 2000), and platform-signed components.
Each request still requires approval for the exact APK. Ordinary apps are denied with
`SecurityException: Untrusted installer caller`; `LocalAppCli` exits 1 on rejection.
Check access with `content call --uri content://org.agentos.localinstaller --method check`.
Submit an aligned unsigned APK with
`CLASSPATH=/system_ext/framework/agentos-task-broker.jar app_process /system/bin org.agentos.lab.LocalAppCli /data/local/tmp/app.apk`.
The framework rejects direct `pm install` for this namespace with exit 1 and
`INSTALL_FAILED_VERIFICATION_FAILURE: Local apps require the system local app installer`;
use the shared installer above to preserve signing, policy validation, and approval.

Use a lowercase package under `org.agentos.localapp.` and target at least the current device SDK.
The installer accepts standalone APKs with no permissions or with only INTERNET and ACCESS_NETWORK_STATE.
It rejects shared UIDs, instrumentation, overlays, custom permission declarations and privileged component permissions.
From the system Agent, submit an unsigned, aligned APK using the same entry point as the builders.

```sh
CLASSPATH=/system_ext/framework/agentos-task-broker.jar app_process /system/bin org.agentos.lab.LocalAppCli build/aligned.apk
```

The platform-signed installer has a dedicated UID. It stages bounded Binder chunks in its
private no-backup directory. Android Keystore generates a non-exportable RSA key on first use.
The installer verifies the v2/v3 signature and checks the installed signer before replacement.
The Taku approval card shows the application label, package, version, permissions and exact APK digest. Both first
installs and updates require a fresh selection. Cancellation, dismissal and expiry discard the
request. The installer hashes the bytes written to its PackageInstaller session and checks the
approved digest before committing. A same-device update preserves app data. Clearing the signing
identity prevents replacement of previously signed packages. The system image reserves the namespace
at APK session validation for the dedicated installer UID.

#### Approval input review

The approval window hides non-system overlays. Actions require a new, unobscured touch
starting at least 500 ms after the buttons appear. Accessibility clicks cannot confirm.
The Agent CLI supplies `CODEX_THREAD_ID` at `begin`. Missing owner IDs default to `legacy`.
A caller may also name the `package` it means at `begin`; the installer then rejects an APK that
declares any other package before signing or asking for approval.
Updates require a strictly increasing versionCode and show the existing label, versions and
installation time. A different or unknown owner requires an explicit replacement confirmation.
The owner is caller-supplied provenance. Same-UID system input injection requires separate
platform isolation. Approval works on development devices without lock-screen credentials.

Run `bash system/localapp-installer/tests/host.sh` for signature, caller, and version policy tests.
With Android SDK 36 and Gradle 9.4.1, run `gradle -p tests/localapp-host --project-cache-dir "$PWD/out/localapp-gradle" testDebugUnitTest`
for the approval view, parsed components and replacement warnings.

### Reproduce and publish a release

The [toolchain lock](toolchain.lock.json) records upstream inputs, licenses, ELF dependencies, file sizes and SHA-256 hashes. Start with a clean directory containing the listed files. Place the five prepared Java archives at its root, the three ARM64 executables under `native/` and their transitive libraries under `native/lib/`. Copy library aliases as regular files under their required ELF names. Include the locked notices under `notices/`. The packager rejects signing material in the input tree.

```sh
python3 tooling/app-kit/package-toolchain.py --source /path/to/clean-inputs \
  --output out/app-kit/taku-app-kit-toolchain-v1.0.1-arm64-v8a.tar.gz
```

The packager normalizes member order, ownership, permissions and timestamps, then compares the compressed bytes with the lock before replacing the output. CI checks that the compact device lock matches the JSON.

Generate the device lock before building the ROM. The packager derives the download URL from the repository, tag and asset name in `archive.githubRelease`.

```sh
python3 tooling/app-kit/package-toolchain.py --print-device-lock > tooling/app-kit/toolchain.device.lock
```

The SDK packages carry the Android SDK agreement and component-specific notices. Confirm redistribution rights for these inputs before publishing. Upload the verified archive under the locked tag and asset name with `--latest=false` (so GitHub's `releases/latest` pointer continues tracking the latest full Taku OS ROM release rather than this standalone toolchain archive), then check its published size and SHA-256 against the lock.

Once published, [the v1.0.1 archive](https://github.com/Taku-OS/taku-os/releases/download/app-kit-toolchain-v1.0.1/taku-app-kit-toolchain-v1.0.1-arm64-v8a.tar.gz) is available to ROMs built with this lock. The installer follows HTTPS redirects without credentials and rejects a replacement whose size or checksums differ. Before publication, or if the download fails, supply the same archive with `--archive FILE`. The ARM64 snapshot and on-device installer share the archive identity in `toolchain.lock.json`. General image asset preparation does not fetch this architecture-specific archive.

The dedicated Android 16 / ARM64 emulator on 2026-10-15 verified Agent-generated small native apps, on-device compile/sign/install, same-signature upgrade preserving business data, shared Activity/ContentProvider state, API-to-UI synchronization, and rejection of unauthorized calls. See [native app acceptance](../../docs/archive/agent-system-app-acceptance-2026-10-15.md). The toolchain was deployed separately and is not part of the complete ROM. This experiment does not establish support for arbitrary native projects, physical phones, or full production permission isolation.
