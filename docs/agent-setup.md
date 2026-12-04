# Set up Taku OS with a coding agent

Identify the requested environment, inspect it, and follow the current installation guide. A command completing is not proof that the phone booted or the Agent works.

## Current release and authoritative manifest

Always resolve the live Pixel 9 (`tokay`) ROM release dynamically from the evergreen release manifest rather than relying on stale cached links:

- **Live manifest:** [latest.json](https://github.com/Taku-OS/taku-os/releases/latest/download/latest.json) (mirrored in-repo at [`releases/latest.json`](releases/latest.json))
- **Checksums:** [SHA256SUMS.txt](https://github.com/Taku-OS/taku-os/releases/latest/download/SHA256SUMS.txt)
- **GitHub Releases:** [Taku-OS/taku-os/releases/latest](https://github.com/Taku-OS/taku-os/releases/latest)

As of **TakuOS 1.4.4 (`v1.4.4-20261202140001`, Android 17, Pixel 9 `tokay`, build `20261202140001`)** — tracked in [`tokay-20261202140001.json`](releases/tokay-20261202140001.json):

| Artifact | Download | SHA-256 |
| --- | --- | --- |
| Full OTA (`tokay`) | [TakuOS-1.4.4-tokay-20261202140001-full.zip](https://worker.taku.ai/os-update/v1/download/taku-os/android/tokay/releases/20261202140001-0d4e1d392f9d852a/ab79e1decaf2159f1858f66146e763adb2725b506ca5d24321024e4733519e33/full.zip) (or reassemble `.full.zip.001` + `.full.zip.002` from GitHub Releases) | `c6265cbf0597978a864ab12541c36d3dd0e0fb06c7030881279332bd861bfbad` |
| Matching recovery (`tokay`) | [TakuOS-1.4.4-tokay-20261202140001-recovery.zip](https://github.com/Taku-OS/taku-os/releases/download/v1.4.4-20261202140001/TakuOS-1.4.4-tokay-20261202140001-recovery.zip) | `8943696bb8d38549ad4b2d8b2cdd1d0b8c9a154c2df3859649ed5e3cb4f49764` |
| ARM64 emulator image (`v1.4.0` baseline) | [TakuOS-emulator-arm64-images.tar.gz](https://github.com/Taku-OS/taku-os/releases/download/v1.4.0-20261118070714/TakuOS-emulator-arm64-images.tar.gz) | `1f086efaa4e658079ae83366af4cecb942a11b735964454b7a637caedbf3323d` |
| Windows x86_64 emulator (preview) | [emulator-x86_64-202612030738](https://github.com/Taku-OS/taku-os/releases/tag/emulator-x86_64-202612030738) (`TakuOS-Emulator-x86_64-Windows-20261203.zip`) | Verify against `.sha256` asset on release page |

> [!NOTE]
> If downloading the full OTA from GitHub Releases instead of `worker.taku.ai`, concatenate the split parts before verifying the SHA-256 digest:
> ```sh
> cat TakuOS-1.4.4-tokay-20261202140001-full.zip.001 TakuOS-1.4.4-tokay-20261202140001-full.zip.002 > TakuOS-1.4.4-tokay-20261202140001-full.zip
> ```

Fetch the live manifest before downloading so you always verify against the newest security-patched release:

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

Prerequisites: `git`, `python3`, and Android SDK (`emulator` + `platform-tools`). Clone the repository first if you do not already have a local checkout (needed for `image/emulator/start.py`), then verify, unpack, and boot in an isolated AVD directory without modifying existing AVDs:

```sh
git clone --depth 1 https://github.com/Taku-OS/taku-os.git && cd taku-os
curl -fLO "https://github.com/Taku-OS/taku-os/releases/download/v1.4.0-20261118070714/TakuOS-emulator-arm64-images.tar.gz"
# Linux:
echo "1f086efaa4e658079ae83366af4cecb942a11b735964454b7a637caedbf3323d  TakuOS-emulator-arm64-images.tar.gz" | sha256sum -c -
# macOS:
# echo "1f086efaa4e658079ae83366af4cecb942a11b735964454b7a637caedbf3323d  TakuOS-emulator-arm64-images.tar.gz" | shasum -a 256 -c -
mkdir -p taku-emu && tar -xzf TakuOS-emulator-arm64-images.tar.gz -C taku-emu
python3 image/emulator/start.py --images taku-emu --avd-home ~/.taku-avd --name TakuOS_1_4_0 --port 5580
```

### Option B — Windows x86_64 emulator (Preview)

On Windows x86_64 hosts, download `TakuOS-Emulator-x86_64-Windows-20261203.zip` and its `.sha256` file from [emulator-x86_64-202612030738](https://github.com/Taku-OS/taku-os/releases/tag/emulator-x86_64-202612030738) and follow the bundled launcher instructions (see [image/emulator/README.md](../image/emulator/README.md) for details and the ARM64-only modules omitted on x86_64).

### Option C — Component source development or phone-free SDK check

Developers building individual modules from source can follow [getting started](getting-started.md) on a separately created ARM64 API 36+ AVD. Preserve other AVDs and their account state.

For the optional Google-enabled default app experience on a custom development AVD, run `python3 scripts/install-default-apps.py --serial emulator-N` after installing the Taku components. See [default applications](getting-started.md#default-applications).

For a phone-free first step with Node.js 22+ and a local checkout:

```sh
env -u TAKU_OS_TRANSPORT -u TAKU_OS_SERIAL node sdk/cli/taku.mjs call methods.list
```

## Verify and hand back

After a supported installation, wait for `sys.boot_completed=1`, recheck the exact product/build, confirm the active APK paths, and test the specific user path. For the SDK, run:

```sh
node sdk/cli/taku.mjs call system.info --transport adb --serial SERIAL
```

Report which layers passed: download/hash, installation, boot, UI, actual model call, and requested plugin/task. Use the device's account connection UI; do not put passwords, tokens, or sign-in state in the repository or evidence. Reuse an existing authorized connection where possible. Do not claim an online model works merely because an account is configured.

If boot, checksum, or identity checks fail, preserve the output and follow the documented recovery route for the exact target. Unknown results are not permission to erase data or try another device's images.
