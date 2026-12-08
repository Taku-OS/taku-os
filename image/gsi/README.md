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
| Public device identity | `ro.product.property_source_order=odm,vendor,product,system_ext,system` in the product partition, so `ro.product.{brand,device,manufacturer,model,name}` resolve from the device's odm/vendor values; Taku identity stays in `ro.taku.*` and `ro.product.product.*`. Vendor TEEs such as TrustKernel license the device by brand/model and refuse a generic GSI name | verifier requires canonical non-symlink `build.prop` files (not group/world-writable, matching `init` `O_NOFOLLOW`/mode rules), exact `=` literal values (no unresolved `?=` or `$` expansion), no `import ` directives, no conflicting overrides across partitions, and no explicit `ro.product.{brand,device,manufacturer,model,name}` |
| APEX compression | none (`PRODUCT_COMPRESSED_APEX := false`): every APEX mounts without `/data`, including `com.android.tethering` (netbpfload) | `build.sh` requires `PRODUCT_COMPRESSED_APEX=false`; verifier rejects `.capex` files, non-false `apexd.config.compressed_apex` values (`true`/`1`/`y`/`yes`/`on`/`$` expansion), verifies every `.apex` is a valid uncompressed ZIP (`apex_payload.img` stored with ext4/erofs/f2fs magic, no `original_apex`, `apex_manifest.pb` with name + version > 0, `com.android.tethering` present), and checks resolved APEX SHA-256 parity against the packaged raw `system.img` when `debugfs` is supplied |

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
| `gsi-layout.txt` | `TARGET_COPY_OUT_SYSTEM_EXT` / `TARGET_COPY_OUT_PRODUCT` / `PRODUCT_COMPRESSED_APEX` |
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

Before launching either VM, both image paths must be readable regular files with a
nonzero size divisible by 4096 and the raw ext4 superblock magic. Sparse images, gzip,
empty/truncated files and other filesystems are rejected with the offending CLI argument.
These are the DSU packager's header/alignment checks, not a full filesystem integrity check.
Use `package-dsu.py --keep-raw` (and `--simg2img` for sparse input) to retain a raw image;
do not pass the `.gz` or `.zip` package to this harness. The output directory must not exist.

```sh
python3 image/gsi/cuttlefish-compare.py --cvd-host /abs/cvd-host_package \
  --cf-images /abs/aosp_cf_arm64_only_phone-img \
  --baseline /abs/lineage_gsi_arm64.system.raw.img --taku /abs/taku-gsi.system.raw.img \
  --output /abs/cf-compare
```

Optional host settings preserve the original defaults when omitted:

| Option | Default | Effect |
| --- | --- | --- |
| `--userdata-size-mb N` | `8192` | DSU userdata in MiB, converted to bytes for `gsi_tool install --userdata-size`; also included in the stock data disk calculation when `--userdata-format` is supplied |
| `--boot-timeout N` | `900` | Seconds for launch and each boot/transport wait; connection retries share the boot deadline |
| `--vm-manager NAME` | host package default | Passes `--vm_manager=NAME` to `launch_cvd` only when supplied; `crosvm`, `qemu_cli`, or `gem5` |
| `--userdata-format FORMAT` | host package default | Passes `--userdata_format=FORMAT`, `--data_policy=always_create` and a calculated `--blank_data_image_mb=N`; `ext4` or `f2fs`, recreating the stock CVD data filesystem. All three flags are omitted when this option is absent |
| `--adb-vendor-keys PATH [PATH ...]` | inherited `ADB_VENDOR_KEYS`, otherwise the caller's `$HOME/.android/adbkey` if present | Private key files or directories containing `*.adb_key` files; repeatable, merged with inherited paths and passed to both variants via `ADB_VENDOR_KEYS` |

Numeric options must be positive integers no greater than 2147483647. For example,
append `--userdata-size-mb 1024 --boot-timeout 1800 --vm-manager qemu_cli --userdata-format ext4`
for a 1 GiB DSU userdata image and a longer boot window. With an explicit format, both
variants get the same stock disk size in MiB. Let `R` be the expanded size of the stock
`--cf-images/super.img`, rounded up to MiB:

```text
P = ceil(max(baseline raw image bytes, Taku raw image bytes) / 1048576)
    + --userdata-size-mb + 2048
N = max(ceil(P * 100 / 55), ceil((P + R) * 100 / 95))
```

The 2048 MiB is an allowance for stock Android data and filesystem metadata, in addition
to a 5% filesystem reserve. The first term retains at least 40% available space after
both DSU partitions; this is conservative for the older
[Android 11 gsid check](https://android.googlesource.com/platform/system/gsid/+/dfe4505bc9a0193a514510e38974128a9cc8e6f7/partition_installer.cpp#125),
which checks 40% **before** each allocation. Newer
[gsid versions](https://android.googlesource.com/platform/system/gsid/+/d81b2517c52dc6a7713151d8a4c89f89f8de6456/partition_installer.cpp#138)
instead require space for an entire `super` partition **after** each allocation when
Virtual A/B is enabled on `/data`. The second term covers that reserve as well, even if
the supplied stock image does not enable Virtual A/B. Userdata is allocated before system.

Preflight requires a nonempty, readable `super.img` when a format is specified. It uses
raw file length or the expanded length from an Android sparse header, without expanding
the file; it rejects malformed sparse headers but does not validate all sparse chunks or
partition contents. It also rejects `N` above 2147483647 MiB before creating output or
launching either VM. For example, a 5 GiB GSI, 1 GiB DSU userdata and 4 GiB stock super
produce `--blank_data_image_mb=14895`. A 4 GiB GSI with the default 8 GiB userdata and
8 GiB super produces `26066`; a 32 GiB super increases that to `49584`.
An explicit positive size is required by the upstream
[Cuttlefish image-creation contract](https://android.googlesource.com/device/google/cuttlefish/+/refs/heads/main/host/libs/config/data_image.cpp).
Without `--userdata-format`, the host package retains its stock data policy and size;
ensure that disk also meets the stock gsid's free-space policy. The harness does not
check host free space or measure actual stock usage. The calculation assumes stock data
and filesystem metadata stay within 2048 MiB and the filesystem reserve within 5%; an
image exceeding these allowances can still fail installation. Real DSU acceptance
requires the matching stock package and an ARM64 KVM run.

ADB authentication remains enabled (`ro.adb.secure=1`); no insecure-ADB build option is
introduced. Each variant gets an isolated `HOME`, but the harness preserves the caller's
default `.android/adbkey` via `ADB_VENDOR_KEYS` when neither explicit nor inherited keys
are supplied. CLI paths are added to the inherited colon-separated list, resolved to
absolute paths and deduplicated. All selected paths must exist and be readable before
either VM starts; directories must also be searchable. Invalid paths, empty CLI paths and
empty components in a nonempty `ADB_VENDOR_KEYS` fail preflight, before the output directory
is created. The harness does not copy, modify or log key contents.
For example, append `--adb-vendor-keys /abs/trusted-adbkey /abs/adb-key-directory`;
see the upstream [ADB environment reference](https://android.googlesource.com/platform/packages/modules/adb/+/refs/heads/main/docs/user/adb.1.md).
The [ADB key loader](https://android.googlesource.com/platform/packages/modules/adb/+/refs/heads/main/client/auth.cpp)
loads only direct child files whose names end in `.adb_key` from a directory; it does
not recursively search. Passing `~/.android` will not load its usual `adbkey` file: pass
`~/.android/adbkey` explicitly instead. Preflight validates the directory's permissions,
not whether it contains a matching, valid key.

Supplying a private key does **not** grant trust on the device. Its matching public key
must already be trusted by both the stock and DSU images, or explicitly authorized on
the booted image. DSU starts with fresh userdata, so the stock system's saved user
authorizations are not carried over. ADB servers load keys in their own environment:
if reusing a running server, ensure it was started with these same keys. Changing a
client's environment alone does not reconfigure that server; arrange a dedicated server
or restart the intended server with the selected keys before this run. The harness does
not stop a shared ADB server or install trust into an image.

Every launch includes `--resume=false --enable_usb=false`; all device commands select
`--serial` (default `0.0.0.0:6520`). Use the dedicated Cuttlefish TCP endpoint, never a USB
phone serial. Host commands `adb connect <serial>` and `adb devices` do not use `-s`;
the device list is matched to the selected serial. TCP connection and `wait-for-device`
timeouts or transient nonzero exits are retried within one monotonic boot deadline after
launch, reboot and adbd root restarts. An `unauthorized` state is logged immediately with
the key/trust requirement; if it persists until the deadline, the error includes that
diagnosis and `--adb-vendor-keys` / `ADB_VENDOR_KEYS`, rather than just a boot timeout.
After reboot, `sys.boot_completed=1` is accepted only with a different boot ID. The
disconnect wait is bounded by the smaller of 180 seconds and `--boot-timeout`; missing
that signal is logged and still followed by the full new-boot check. A failed boot check
raises an error instead of producing a passing report.

The installation sequence uses the host package's `adb` and the selected serial:

```sh
adb -s <serial> root
adb connect <serial>   # retry and adb -s <serial> wait-for-device as needed
adb -s <serial> shell gsi_tool wipe
adb -s <serial> shell -T gsi_tool install --gsi-size <raw-image-bytes> \
  --userdata-size <DSU-userdata-bytes> --no-reboot < system.raw.img
adb -s <serial> shell gsi_tool enable
# Record /proc/sys/kernel/random/boot_id, then:
adb -s <serial> reboot
adb -s <serial> wait-for-disconnect
# Reconnect, wait for a new completed boot, then regain root if supported.
```

`wipe` is a separate command; `install --wipe` is unsupported. A failed wipe is tolerated
only if a successful `gsi_tool status` returns exactly `normal` (no installed/running DSU).
Other wipe/status failures abort. `shell -T` disables PTY processing of the binary image;
`--no-reboot` prevents the install command's automatic reboot from racing the harness's
explicit enable/boot-ID/reboot sequence. See the upstream
[gsi_tool command implementation](https://android.googlesource.com/platform/system/gsid/+/refs/heads/main/gsi_tool.cpp).

Crash-log read errors produce `CRASH_READ_FAILED` and fail `noCrashes`; only the count `0`
passes. AVC read failures likewise produce `AVC_READ_FAILED` and fail their checks. The
sentinels remain in the observations/report so a failed read cannot masquerade as a clean log.

Status: the GSI and its DSU set have been built and pass the offline gates above. Android 17
Cuttlefish trials exposed the harness issues addressed here; a full two-variant DSU boot
and Taku runtime acceptance pass remains unverified. The corrected harness has host tests,
including an actual subprocess transfer of binary stdin, but still needs an ARM64 KVM run.
