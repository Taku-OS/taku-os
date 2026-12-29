# Set up Taku OS with a coding agent

Identify the requested environment, inspect it, and follow the current installation guide. A command completing is not proof that the phone booted or the Agent works.

## Authoritative evergreen release endpoints

Always resolve URLs and SHA-256 checksums dynamically from the live `releases/latest` endpoints rather than relying on hardcoded version strings or digests:

| Artifact | Evergreen download | Checksum source |
| --- | --- | --- |
| Live release manifest (`tokay`) | [latest.json](https://github.com/Taku-OS/taku-os/releases/latest/download/latest.json) (in-repo snapshot: [`releases/latest.json`](releases/latest.json)) | Contains exact `fullOta.url`, `fullOta.sha256`, `recovery.url`, `recovery.sha256`, `emulator.arm64`, `gsi.arm64`, and `verification` flags |
| Full OTA (`tokay`) | Read `fullOta.url` from `latest.json` (served from CloudFront CDN; also linked in [latest release](https://github.com/Taku-OS/taku-os/releases/latest)) | `fullOta.sha256` in `latest.json` / [SHA256SUMS.txt](https://github.com/Taku-OS/taku-os/releases/latest/download/SHA256SUMS.txt) |
| Matching recovery (`tokay`) | [TakuOS-tokay-recovery.zip](https://github.com/Taku-OS/taku-os/releases/latest/download/TakuOS-tokay-recovery.zip) | `recovery.sha256` in `latest.json` / [SHA256SUMS.txt](https://github.com/Taku-OS/taku-os/releases/latest/download/SHA256SUMS.txt) |
| ARM64 emulator image | Read `emulator.arm64.url` from `latest.json` (served from CloudFront CDN; also linked in [latest release](https://github.com/Taku-OS/taku-os/releases/latest)) | `emulator.arm64.sha256` in `latest.json` / [TakuOS-emulator-arm64-images.tar.gz.sha256](https://github.com/Taku-OS/taku-os/releases/latest/download/TakuOS-emulator-arm64-images.tar.gz.sha256) |
| Vanilla GSI / DSU (`gsi_arm64`) | Read `gsi.arm64.systemImgGz.url` or `gsi.arm64.dsuZip.url` from `latest.json` (served from CloudFront CDN) | [dsu-manifest.json](https://github.com/Taku-OS/taku-os/releases/latest/download/dsu-manifest.json) / [SHA256SUMS](https://github.com/Taku-OS/taku-os/releases/latest/download/SHA256SUMS) |
| Windows x86_64 emulator (preview) | [emulator-x86_64-202612030738](https://github.com/Taku-OS/taku-os/releases/tag/emulator-x86_64-202612030738) (check [GitHub Releases](https://github.com/Taku-OS/taku-os/releases) for newer `emulator-x86_64-*` tags) | Companion `.sha256` asset on the release page |

> [!NOTE]
> Large release archives (>2 GiB, including the Pixel 9 full OTA, ARM64 emulator image, and Vanilla GSI) are served directly from immutable CloudFront CDN URLs recorded in `latest.json` with HTTP Range resume support. If you download an older release tag that published split GitHub parts (`*-full.zip.001` + `*-full.zip.002`), concatenate them before checking SHA-256 (`cat TakuOS-*-full.zip.001 TakuOS-*-full.zip.002 > TakuOS-full.zip`).

Fetch the live manifest before downloading so you always verify against the latest release:

```sh
curl -fsSL https://github.com/Taku-OS/taku-os/releases/latest/download/latest.json -o latest.json
```

The [mobile installation and update guide](https://docs.taku.ai/quickstart/mobile/) and [GitHub Release notes](https://github.com/Taku-OS/taku-os/releases/latest) contain the exact recovery, sideload, and OTA steps. Follow that procedure and its supported device/build conditions; do not invent a second fastboot procedure. A full OTA ZIP is not a fastboot image bundle. **Never run `fastboot flashing lock` after installing a preview build** (preview builds use public AOSP development keys without custom AVB key enrollment, so re-locking the bootloader prevents booting).

Check `verification` inside `latest.json` for exact per-build verification status (`firstInstallFromStockVerified` and `nativeUpdateAndRebootVerified`). Do not label unverified paths verified or run a data-erasing step without the user's explicit approval.

## Inspect before changing anything

Read the user's existing authorization. Ask only for missing target information or a destructive step not already authorized. Use an explicit serial for every device command; never select whichever device happens to appear first.

```sh
adb devices -l
adb -s SERIAL shell getprop ro.product.device
adb -s SERIAL shell getprop ro.build.fingerprint
adb -s SERIAL shell getprop ro.taku.product.version
adb -s SERIAL shell getprop ro.build.display.id
```

For the phone downloads above, the device must be `tokay`. If it is another model, stop the physical-device path. Preserve data and current partitions. Before an approved install, verify the downloaded bytes against the live release manifest, show the planned commands, and explain any unlock or erase step. A checksum mismatch stops installation; retain the failed download for diagnosis rather than overwriting existing evidence.

For an existing compatible Taku installation, prefer the system updater procedure in the mobile guide and verify its declared source/target builds. Do not treat a modified boot partition as an unmodified incremental OTA source.

## Emulator and source development

### Option A — ARM64 emulator (Apple Silicon Mac M1+ or ARM64 Linux with KVM)

Prerequisites: `git`, `python3`, and Android SDK (`emulator` + `platform-tools`). Clone the repository first if you do not already have a local checkout (needed for `image/emulator/start.py`), then download, verify against the companion `.sha256`, unpack, and boot in an isolated AVD directory without modifying existing AVDs:

```sh
git clone --depth 1 https://github.com/Taku-OS/taku-os.git && cd taku-os
curl -fsSL "https://github.com/Taku-OS/taku-os/releases/latest/download/latest.json" -o latest.json
EMU_URL=$(python3 -c 'import json; print(json.load(open("latest.json"))["emulator"]["arm64"]["url"])')
EMU_FILE=$(python3 -c 'import json; print(json.load(open("latest.json"))["emulator"]["arm64"]["filename"])')
curl -fL "$EMU_URL" -o "$EMU_FILE"
curl -fLO "https://github.com/Taku-OS/taku-os/releases/latest/download/TakuOS-emulator-arm64-images.tar.gz.sha256"
# Linux:
sha256sum -c TakuOS-emulator-arm64-images.tar.gz.sha256
# macOS:
# shasum -a 256 -c TakuOS-emulator-arm64-images.tar.gz.sha256
mkdir -p taku-emu && tar -xzf "$EMU_FILE" -C taku-emu
python3 image/emulator/start.py --images taku-emu --avd-home ~/.taku-avd --name TakuOS_Latest --port 5580
```

### Option B — Windows x86_64 emulator (Preview)

On Windows x86_64 hosts, download the latest `TakuOS-Emulator-x86_64-Windows-*.zip` and its `.sha256` file from [GitHub Releases](https://github.com/Taku-OS/taku-os/releases) (currently [emulator-x86_64-202612030738](https://github.com/Taku-OS/taku-os/releases/tag/emulator-x86_64-202612030738)) and follow the bundled launcher instructions (see [image/emulator/README.md](../image/emulator/README.md) for details and the ARM64-only modules omitted on x86_64).

### Option C — Component source development or phone-free SDK check

Developers building individual modules from source can follow [getting started](getting-started.md) on a separately created ARM64 API 36+ AVD. Preserve other AVDs and their account state.

For the optional Google-enabled default app experience on a custom development AVD, run `python3 scripts/install-default-apps.py --serial emulator-N` after installing the Taku components. See [default applications](getting-started.md#default-applications).

For a phone-free first step with Node.js 22+ and a local checkout:

```sh
node sdk/cli/taku.mjs call methods.list
```

## Verify and hand back

After a supported installation, wait for `sys.boot_completed=1`, recheck the exact product/build, confirm the active APK paths, and test the specific user path. For the SDK, run:

```sh
node sdk/cli/taku.mjs call system.info --transport adb --serial SERIAL
```

Report which layers passed: download/hash, installation, boot, UI, actual model call, and requested plugin/task. Use the device's account connection UI; do not put passwords, tokens, or sign-in state in the repository or evidence. Reuse an existing authorized connection where possible. Do not claim an online model works merely because an account is configured.

If boot, checksum, or identity checks fail, preserve the output and follow the documented recovery route for the exact target. Unknown results are not permission to erase data or try another device's images.
