# On-phone application development scaffold

Start with an available Web or Mini-App shell for menus, forms and other small utilities. Updating the content can take seconds and avoids recompiling an APK. Choose on-device Java when the request needs Android components, platform APIs or a separately installed native package.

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

The preview path requires the Android-native Node and esbuild runtimes and the WebView host. Its standalone WebView packager uses the legacy development layout and a locally provisioned identity.

Bootstrap pins React 18.3.1, ReactDOM 18.3.1, and Android ARM64 esbuild 0.25.10. The API lockfile pins Ajv 6.14.0. Downloads, node_modules, apps/state, generation logs, and APKs are ignored; corresponding MIT licenses are retained. Dependency updates need separate compatibility acceptance.

The API service listens only on localhost:8765 and exposes business functions/state to trusted local code under the experimental configuration. It provides neither cross-app permission isolation nor OS-wide open authorization. Start it explicitly; boot autostart is unverified. Device API notification verification requires root/shell; ordinary web JavaScript gains no root privileges from it.

## Java native APK path

[`build-native.sh`](build-native.sh) targets an already prepared Android development environment. Starting from a generated project's `src/` Java files and `AndroidManifest.xml`, it runs ECJ, D8, aapt2/aapt, zipalign, and apksigner on the device, installs the APK, and launches it on an explicitly selected display. It uses neither a precompiled business shell nor web assets. Because it installs and launches an app, it is not a read-only check or a host-only compilation command.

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

The read-only installer checks (`--check` and `--verify`) verify compiler integrity. Both take a shared lock and return 69 for a missing or invalid installation. Installation takes an exclusive lock, removes abandoned slots and staging files, and skips transfer when the active slot verifies. Before reading an archive or contacting the release server, it copies the ROM's Toybox binary into staging and runs its `true` command there. Local files must be regular files of the pinned size. The installer reads at most one extra byte from a file or stdin to detect oversized input. It verifies the archive hash, paths, member types and extracted inventory, runs the staged `aapt2 version`, then atomically publishes the slot.

To prewarm a development device, select a serial whose adb shell can write the install directory. Supply a local archive for offline use, or omit it to use the pinned release.

```sh
sh tooling/app-kit/prewarm-toolchain.sh SERIAL out/app-kit/taku-app-kit-toolchain-v1.0.0-arm64-v8a.tar.gz
```

Run `sh "$kit/build-native.sh" --check-env` in the shell that will build the project. Both native builders use the ROM-locked toolchain at `/data/local/agentos/toolchain` and the separate identity at `/data/local/agentos/app-kit-signing/{debug.pk8,debug.x509.pem}`. Provision these as individual nonempty, readable regular files. The public build commands reject alternate compiler, native and signing directories, including the legacy `light-app-lab` paths. Key provisioning and controlled installation are separate work.

Preflight checks the signing files, verifies the full SHA-256 inventory under a shared lock and executes the verified `aapt2 version` with its own libraries. Success prints `APP_KIT_TOOLCHAIN_SOURCE=verified`, the resolved directory and `APP_KIT_STATUS=ready`. Builds hold the same read lock through the last tool invocation. Pass the project and `TAKU_APP_DISPLAY` to the native builder.

| Exit | Next step |
| --- | --- |
| 2 | Remove unsupported path overrides or correct the arguments. |
| 69 | Restore missing ROM files or install the locked compiler on a supported development image. |
| 70 | Inspect the executable or loader diagnostic. |
| 75 | Retry preflight after the installer releases its lock. |
| 77 | The caller cannot execute native code from the data directory. Use an available Web, Mini-App or Chat route. |
| 78 | Provision the device's signing identity. Downloading compiler tools cannot supply it. |

The enforcing Agent worker policy denies execution from runtime data. Harness advertises `nativeCompilerPrepared` only on a known permissive development runtime after the native preflight succeeds. Run preflight again in the actual build shell before preparing inputs.

### Reproduce and publish a release

The [toolchain lock](toolchain.lock.json) records upstream inputs, licenses, ELF dependencies, file sizes and SHA-256 hashes. Start with a clean directory containing the listed files. Place the five prepared Java archives at its root, the three ARM64 executables under `native/` and their transitive libraries under `native/lib/`. Copy library aliases as regular files under their required ELF names. Include the locked notices under `notices/`. The packager rejects signing material in the input tree.

```sh
python3 tooling/app-kit/package-toolchain.py --source /path/to/clean-inputs \
  --output out/app-kit/taku-app-kit-toolchain-v1.0.0-arm64-v8a.tar.gz
```

The packager normalizes member order, ownership, permissions and timestamps, then compares the compressed bytes with the lock before replacing the output. CI checks that the compact device lock matches the JSON.

Generate the device lock before building the ROM. The packager derives the download URL from the repository, tag and asset name in `archive.githubRelease`.

```sh
python3 tooling/app-kit/package-toolchain.py --print-device-lock > tooling/app-kit/toolchain.device.lock
```

The SDK packages carry the Android SDK agreement and component-specific notices. Confirm redistribution rights for these inputs before publishing. Upload the verified archive under the locked tag and asset name, then check its published size and SHA-256 against the lock.

Once published, [the v1.0.0 archive](https://github.com/Taku-OS/taku-os/releases/download/app-kit-toolchain-v1.0.0/taku-app-kit-toolchain-v1.0.0-arm64-v8a.tar.gz) is available to ROMs built with this lock. The installer follows HTTPS redirects without credentials and rejects a replacement whose size or checksums differ. Before publication, or if the download fails, supply the same archive with `--archive FILE`. Keep the optional asset out of `image/runtime-assets.lock.json` so ROM preparation and its fetch checks stay independent of publication.

The dedicated Android 16 / ARM64 emulator on 2026-10-15 verified Agent-generated small native apps, on-device compile/sign/install, same-signature upgrade preserving business data, shared Activity/ContentProvider state, API-to-UI synchronization, and rejection of unauthorized calls. See [native app acceptance](../../docs/archive/agent-system-app-acceptance-2026-10-15.md). The toolchain was deployed separately and is not part of the complete ROM. This experiment does not establish support for arbitrary native projects, physical phones, or full production permission isolation.
