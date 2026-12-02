# Public Vanilla GSI (product C) and DSU trial package

`lineage_taku_gsi_arm64` is a generic system image: the pinned upstream
`vendor/lineage/build/target/product/lineage_gsi_arm64.mk` plus the shared Taku Core
(`image/core/taku-core.mk`, `image/core/integrate.py`). It replaces only `/system` on a
Treble device and keeps that device's vendor, boot and kernel.

| Property | Value | Where it is enforced |
| --- | --- | --- |
| Google apps/services | none (`TAKU_INCLUDE_GOOGLE_APPS := false` before Core) | `build.sh` refuses `true`; verifier rejects GMS/internal payload |
| Layout | `system_ext` and `product` merged into one `system.img` (`/system/system_ext`, `/system/product`) | `build.sh` checks `TARGET_COPY_OUT_*`; verifier checks the tree, the root symlinks inside `system.img` and that no other partition image is produced |
| OTA | none; `lineage.updater.uri=http://127.0.0.1:9/gsi-no-ota` | verifier |
| Debuggable | dev release block (`ro.debuggable=1`), applied by `release_variant.py apply-product` | `check-build-vars`, verifier |
| ADB | authentication stays on (`ro.adb.secure=1`); `WITH_ADB_INSECURE` is never defined | `release_variant.py scan`, `check-build-vars`, verifier |
| Release-preview | not offered for the GSI | `build.sh` refuses `TAKU_RELEASE_HARDENED=true` |

## Build

Same isolated builder contract as the emulator: the pinned platform checkout at `/src`, a
sealed development input at `/taku` (create it with `image/emulator/prepare-input.py`; it is
product-independent) and an empty `/results`. No Google mounts are needed.

```sh
export TAKU_GSI_BUILD_NUMBER=YYYYMMDDHHMMSS
export TAKU_GSI_JOBS=24
TAKU_DEVICE_PACK=gsi_arm64 bash /taku/image/build.sh   # or: bash /taku/image/gsi/build.sh
```

The build runs the Core integrator (apply and verify-only), builds `droid` for
`generic_arm64`, then writes to `/results`:

| File | Content |
| --- | --- |
| `release-variant.json` | resolved build variables (dev, AVB on, no `WITH_ADB_INSECURE`) |
| `gsi-layout.txt` | `TARGET_COPY_OUT_SYSTEM_EXT` / `TARGET_COPY_OUT_PRODUCT` |
| `checkvintf-system.log` | `checkvintf --check-one` over the built `/system` |
| `island-artifacts.json`, `assistant-pair.json` | the shared SystemUI/Agent/Assistant checks |
| `gsi-artifacts.json` | GSI layer + Core gate (modules, platform signer, 16 KB ELF alignment, no vendor/odm) |
| `dsu/` | DSU set, below |

## DSU package

`package-dsu.py` converts a sparse image with `simg2img` if needed and writes, reproducibly:

- `taku-gsi-arm64-<build>.system.img.gz`: raw image, gzip;
- `taku-gsi-arm64-<build>-dsu.zip`: one `system.img` entry (DSU zip / DSU Sideloader);
- `dsu-manifest.json`: raw/gzip/zip sizes and SHA-256 plus the install command;
- `SHA256SUMS`: `sha256sum -c SHA256SUMS`.

Install on an unlocked device (Developer options → DSU, or the command from the manifest):

```sh
adb push taku-gsi-arm64-<build>.system.img.gz /storage/emulated/0/Download/
adb shell am start-activity -n com.android.dynsystem/com.android.dynsystem.VerificationActivity \
  -a android.os.image.action.START_INSTALL \
  -d file:///storage/emulated/0/Download/taku-gsi-arm64-<build>.system.img.gz \
  --el KEY_SYSTEM_SIZE <raw bytes from dsu-manifest.json> --el KEY_USERDATA_SIZE 8589934592
```

Restarting from the DSU notification returns to the original system.

## Cuttlefish control group

`cuttlefish-compare.py` needs an ARM64 Linux host with `/dev/kvm`, the
`aosp_cf_arm64_only_phone` images and the matching `cvd-host_package`. For each of the raw
`lineage_gsi_arm64` and `lineage_taku_gsi_arm64` system images it boots a fresh Cuttlefish,
installs the image through DSU (`gsi_tool`, the same gsid path a phone uses), reboots into it
and records boot, DSU state, SELinux, the device's `vintf` compatibility result, AVC denials,
crashes and the root symlinks. For Taku it also checks the product identity and properties, the
five Core init services, the Taku packages, HOME/assistant roles, the input method, the
offline voice models, the virtual display feature and the `device.capabilities` probe. Logs,
`logcat`, `dmesg`, `getprop` and `report.json` go to `--output`.

```sh
python3 image/gsi/cuttlefish-compare.py --cvd-host /abs/cvd-host_package \
  --cf-images /abs/aosp_cf_arm64_only_phone-img \
  --baseline /abs/lineage_gsi_arm64.system.raw.img --taku /abs/taku-gsi.system.raw.img \
  --output /abs/cf-compare
```

Status: the GSI and its DSU set have been built and pass every offline gate above. The
harness has not run on a Cuttlefish host yet; its decisions and boot handling are unit-tested only.
