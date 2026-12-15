# Device-scoped Mixed Build

`image/mixed_build.py` combines separately built Framework A with frozen Vendor
Base B. Device rules now live in `image/devices/<device>/mixed-build/`: a
`device.json`, two ownership lists and framework misc-info keys. The supplied
pack is `tokay`; another device needs its own reviewed pack.

A must retain separate SYSTEM, SYSTEM_EXT and PRODUCT trees and images. Partial
framework ZIPs are supported with complete Board/layout metadata. A merged
GSI/DSU system image is not a framework input. For tokay, pvmfw and system_dlkm
remain vendor-owned, even though vbmeta_system describes system_dlkm.

## Capture each input's build configuration

In each input's original Android source environment, after the matching lunch
and successful target-files build, capture the resolved variables:

```sh
build/soong/soong_ui.bash --dumpvars-mode \
  --vars='TARGET_PRODUCT TARGET_ARCH PLATFORM_SEPOLICY_VERSION BOARD_SEPOLICY_VERS TARGET_MAX_PAGE_SIZE_SUPPORTED TARGET_NO_BIONIC_PAGE_SIZE_MACRO' \
  > board-vars.txt
python3 /path/to/taku-os/image/mixed_build.py capture-contract \
  --target-files /artifacts/A.zip --build-vars board-vars.txt \
  --output /artifacts/A.board.json
```

Repeat for B. Do not capture today's variables for an older B. The output is a
trusted builder attestation bound to the archive and variable-file SHA-256s;
hashing cannot prove a hand-edited variable file came from that build. Retain
the build log. No private key enters this capture. Existing outputs are refused.

Before invoking a merge tool, all five contracts must pass:

| Contract | Evidence |
| --- | --- |
| Filesystem | Per-system-partition misc-info fs type; both must be ext4 or erofs and equal |
| vbmeta_system | Membership, algorithm, rollback location and AVB options; signing key paths may differ |
| Partition layout | Separate framework trees/images, complete dynamic group lists/capacities and consistent misc-info copies |
| SELinux | Captured platform/Board versions, actual Vendor split version and framework mapping files |
| Page size | Resolved maximum page size and Bionic page-size configuration; equal and at least 16 KB |

`disable_ublk`, which upstream OTA packaging can add after a build, is an OTA
transport compatibility option rather than partition geometry. The pipeline
honors a Vendor Base requirement to avoid UBLK and checks the actual snapshot
mode, full partition inventory and non-partial update
status. For VABC/userspace snapshots the payload must retain `disable_ublk`;
for kernel snapshots, upstream omits that inapplicable flag. A payload may not
silently change the snapshot mode declared in target-files.
An omitted `vabc_cow_version` is compared as version 2, matching the pinned
upstream merge tool's default. Explicit version differences still fail.

Unknown/missing values fail closed. If Boards differ, build device-specific
framework target-files using the shared `image/core/taku-core.mk` and
`image/core/integrate.py`. There is no force option. These configuration checks
supplement the Core ELF alignment verifier, not replace it.

## Signing inputs

The default signing variant is `release`. It resolves the product line's key
directory through `image/core/signing-keys.json`, e.g.
`TAKU_RELEASE_KEY_DIR_TOKAY`. The existing resolver rejects public test
certificates and shared platform keys across configured lines. Keep all keys
outside this repository. Supply a local JSON plan of this shape:

```json
{
  "schema": "taku.mixed-signing/1",
  "productLine": "tokay",
  "bootloaderPublicKeySha256": "<64 lowercase hex digits from the trusted AVB public key>",
  "keyMappings": {"vendor/example/security/platform": "platform"},
  "apexPayloadKeys": {"com.android.example.apex": "apex/com.android.example.pem"},
  "avbKeys": {
    "vbmeta": {"key": "avb/vbmeta.pem", "algorithm": "SHA256_RSA4096"},
    "boot": {"key": "avb/boot.pem", "algorithm": "SHA256_RSA2048"},
    "init_boot": {"key": "avb/init_boot.pem", "algorithm": "SHA256_RSA2048"},
    "vbmeta_system": {"key": "avb/vbmeta_system.pem", "algorithm": "SHA256_RSA2048"},
    "vbmeta_vendor": {"key": "avb/vbmeta_vendor.pem", "algorithm": "SHA256_RSA2048"}
  }
}
```

This illustrates the schema; it is not usable signing material. Destinations
resolve inside the product-line key directory. Include every non-presigned
APEX payload key and every nonstandard APK/APEX container certificate mapping,
including OTA and extra recovery certificates.
Release signing also requires explicit AVB keys for the root, every chain node,
and every additional signing key declared by the archive. Algorithms must match
the Board contract; missing mappings fail rather than inheriting source-tree keys.
Standard platform/shared/media/networkstack/releasekey names map to that
directory; testkey/devkey map to releasekey in release mode. Unknown keys and
EXTERNAL records stop signing. Core platform/presigned module boundaries are
enforced. Release signing replaces the imported signatures on TakuAgent
(platform) and TakuInputMethod (independent ime). The matching otatools
must include aapt2 to verify the [compiled IME signer](../README.md#independent-ime-signing).
Other PRESIGNED packages must stay byte-identical. Actual system and vendor
APK certificates and APEX container/payload signatures are checked after signing.
Repeated APK names in different partitions are allowed only when their signing
records agree. Signing must preserve the complete set of package paths.

The root AVB pin must match Vendor B and the intended bootloader trust. The
pipeline preserves root trust and rejects rollback decreases; it does not
provision a bootloader key or rotate an installed device's OTA trust. The first
transition from test OTA keys to independent keys needs an appropriate initial
installation. Generating a full OTA does not authorize that transition.

For an explicitly authorized isolated-key experiment starting from a public-key
development candidate, qualify and freeze a separate Vendor Base under the test
keys before this pipeline. Retain the original candidate unchanged and record
both hashes, the qualification commands and the new public root pin. This is a
new test trust domain, not evidence that an existing bootloader accepts its key.

Development-only `--signing-variant dev` uses the AOSP key directory relative
to `--source-root`, still requiring explicit APEX mappings. It does not satisfy
independent release-signing acceptance. Signing is non-interactive.

## Linux execution

Use matching pinned Linux otatools and their runtime dependencies (including
Java; set `JAVA_HOME` to the matching JDK). The sanitized tool search path includes
that JDK's `bin` directory. Required bin tools: merge_target_files, check_target_files_vintf,
checkvintf, sign_target_files_apks, avbtool, apksigner, ota_from_target_files,
img_from_target_files, check_ota_package_signature.

For upstream tools that select Treble labeling mode from ro.debuggable alone,
retain [lineage-treble-build-type.patch](lineage-treble-build-type.patch): apply
it in the isolated build/make checkout and rebuild merge_target_files. It
selects the actual userdebug policy variant even when ro.debuggable=0.

```sh
python3 image/mixed_build.py audit --device tokay /artifacts/B.zip
python3 image/mixed_build.py merge --device tokay \
  --framework /artifacts/A.zip --framework-contract /artifacts/A.board.json \
  --vendor /artifacts/B.zip --vendor-contract /artifacts/B.board.json \
  --otatools /src/out/host/linux-x86 --source-root /src \
  --signing-plan /secure/tokay-mixed-signing.json \
  --output /artifacts/tokay-mixed
```

`--dry-run` checks Board contracts and prints the merge command only. It does
not execute or attest any release gate. Normal execution performs:

1. merge_target_files --rebuild-sepolicy and ownership/layout checks. Only
   Vendor/ODM precompiled policy caches and corresponding regenerated images
   are exempt from source-byte preservation before signing; other selected
   members, including kernel modules and firmware, must match their input.
   The postinstall configuration may be reordered by releasetools, but its
   complete action/value map must match the selected input.
2. check_target_files_vintf, requiring vintf_enforce=true to prevent a skipped
   check from counting as success.
3. sign_target_files_apks -o with explicit mappings, actual APK/APEX signature
   verification, complete signed-archive audit and a second VINTF check.
4. avbtool cryptographic verification of every signed AVB node, matching chain
   keys/locations, zero flags, root trust and Vendor B rollback floors.
5. Full A/B OTA and fastboot update ZIP generation, both OTA signature-layer
   checks, and byte comparisons of fastboot OS images against signed target-files.
   RADIO firmware remains in target-files, not an invented firmware flash script.

Input hashes are rechecked before publication. Tools must all exit successfully.

## Delivery and acceptance

The unused output path is atomically created as a symlink to a private sibling
`.mixed-build-*/delivery` directory with target-files.zip, full-ota.zip,
fastboot.zip, report.json and logs/. Keep that sibling directory; resolve the
symlink when archiving the delivery. Reports include input/tool/artifact hashes,
command exits and signing checks. Signing scratch files are not exposed through
the delivery path. Failed attempts retain their report/logs at the printed
scratch path and never create the output link. Existing destinations are refused.
Allow space for unpacked inputs, signing scratch and all outputs; cleanup of
failed attempts is an operator action.

`physicalDeviceVerified` remains false. Host AVB compatibility does not prove
bootloader acceptance, split-policy loading or real A/B upgrade/rollback. Those
require physical-device observations bound to the delivered artifact hashes.
This tool does not flash, create keys, start cloud machines or publish releases.

On 2026-12-02, the complete Linux pipeline passed for tokay Framework build
`20261202142000` plus a separately qualified, frozen Vendor candidate, using
isolated independent test keys. The run covered real SELinux rebuild, VINTF,
APK/APEX re-signing and signature checks, AVB verification, full OTA and fastboot
generation, and both OTA signature layers. Its payload uses kernel snapshots
(`snapshotEnabled=true`, `vabcEnabled=false`); UBLK is inapplicable in that mode.
PR #120 records the input/output hashes and validation scope. The framework used
the shared Core with optional Google Apps disabled. This host validation does
not establish production signing trust or physical-device acceptance.

The offline regression suite contains 35 tests and is included in the passing
`npm run verify` run. Run it separately with:

```sh
python3 -B image/test_mixed_build.py
```
