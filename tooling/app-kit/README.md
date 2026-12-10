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

Both read-only checks return 0 for a verified installation and 69 for missing or invalid files. Installation checks the ABI, compressed size and SHA-256, rejects unexpected paths and member types, and verifies each extracted file in a private staging directory. It switches the `/data/local/agentos/toolchain` link atomically. Concurrent installers share a lock. A verified installation skips transfer and extraction.

To prewarm a development device, select a serial whose adb shell can write the install directory. Supply a local archive for offline use, or omit it to use the pinned release.

```sh
sh tooling/app-kit/prewarm-toolchain.sh SERIAL out/app-kit/taku-app-kit-toolchain-v1.0.0-arm64-v8a.tar.gz
```

Both builders prefer the new directory. Set `TOOLCHAIN_DIR` for a unified installation with a `native/` subdirectory. Existing `APP_KIT_TOOLCHAIN_DIR` and `APP_KIT_NATIVE_DIR` overrides remain available for split layouts. Devices with only the legacy installation use `light-app-lab/toolchain` and its sibling `native`. Overrides must be absolute.

Preflight verifies the default toolchain against the ROM lock. Running the downloaded ELF binaries also requires permission to execute files under the runtime data directory. The hardened Agent worker policy grants ordinary file access there. Its executable types do not include `taku_data_file`. Use the development shell for the native compiler until the hardened runtime has a supported execution path.

APK signing requires a separate device-specific identity. The unified layout looks in `/data/local/agentos/app-kit-signing/`. Existing development setups can set `APP_KIT_SIGNING_DIR` to their private signing directory. Missing build files exit 69. A missing identity exits 78 (`APP_KIT_STATUS=missing_signing_identity`). Per-device key provisioning and the controlled install service are separate work. Supply the project path and `TAKU_APP_DISPLAY` when invoking the native builder.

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
