# Release variants: `TAKU_BUILD_VARIANT` and `TAKU_RELEASE_HARDENED`

Pixel 9 (`lineage_tokay`) images default to a hardened `user` build (`TAKU_BUILD_VARIANT=user`,
`TAKU_RELEASE_HARDENED=true`) with enforcing SELinux, `WITH_AVB=true`, and ADB authentication
(`ro.adb.secure=1`). `userdebug` builds support two modes controlled by `TAKU_RELEASE_HARDENED`:

| Mode | Switches | `ro.debuggable` | Dev/RE tools | Use |
| --- | --- | --- | --- | --- |
| `user` (default) | `TAKU_BUILD_VARIANT=user` (default), `TAKU_RELEASE_HARDENED=true` (default) | `0` | excluded | Production / release acceptance |
| `release-preview` | `TAKU_BUILD_VARIANT=userdebug`, `TAKU_RELEASE_HARDENED=true` (default) | `0` | excluded | Hardened userdebug acceptance |
| `dev` | `TAKU_BUILD_VARIANT=userdebug TAKU_RELEASE_HARDENED=false` | `1` | included | `adb root`, `adb remount && adb sync` on an unlocked phone |

```bash
# hardened user candidate (default)
python3 scripts/pixel9-image.py start
# hardened userdebug release-preview candidate (TAKU_RELEASE_HARDENED defaults to true)
TAKU_BUILD_VARIANT=userdebug python3 scripts/pixel9-image.py start
# debuggable development candidate (adb root, L2/L3 sync)
TAKU_BUILD_VARIANT=userdebug TAKU_RELEASE_HARDENED=false python3 scripts/pixel9-image.py start
```

Setting `TAKU_RELEASE_HARDENED=false` with `TAKU_BUILD_VARIANT=user` (or unset) is rejected.

The controller records the choice as `releaseHardened` in `run-input.json` and passes
it to the builder. `resume`, `verify` and `retry` keep the recorded value; an explicit
`TAKU_RELEASE_HARDENED` that differs from it is rejected before the controller exports,
archives, renames or deletes anything. Module previews use the same check. `rebuild` starts a new
candidate and reads the switch again. Candidates recorded before this switch have no
`releaseHardened` and keep their historical verification. Any value other than `true`,
`false` or empty fails.

The emulator product (`image/emulator/`) is always `dev`: its build refuses
`TAKU_RELEASE_HARDENED=true`.

## Where `ro.debuggable` comes from

At the pinned sources (`image/manifests/platform.xml`):

1. `build/soong/scripts/gen_build_prop.py` writes `ro.debuggable` into
   `system/build.prop`. For `userdebug` it writes `0` only when
   `ProductNotDebuggableInUserdebug` is true.
2. `build/make/core/soong_extra_config.mk` exports that value with
   `add_json_bool, ProductNotDebuggableInUserdebug, $(PRODUCT_NOT_DEBUGGABLE_IN_USERDEBUG)`.
   `add_json_bool` is true for **any non-empty value**, so `:= false` still produces
   `ro.debuggable=0`. Only an empty value is "debuggable".
3. `vendor/lineage/config/common.mk` sets `ro.adb.secure=1` and
   `PRODUCT_NOT_DEBUGGABLE_IN_USERDEBUG := true` for every non-eng product that does not
   define `WITH_ADB_INSECURE` (it uses `ifdef`, so even `WITH_ADB_INSECURE=false`
   turns ADB authentication off). `WITH_ADB_INSECURE` controls `ro.adb.secure`; the
   debuggable change is a side effect of leaving it undefined.

This means the Pixel images built before this switch already had `ro.debuggable=0`
(as in `evidence/builds/2026-10-14-pixel9-install.json`). The `dev` variant changes
that to `ro.debuggable=1`.

`PRODUCT_NOT_DEBUGGABLE_IN_USERDEBUG` is a single-value product variable. An inherited
node such as `image/taku.mk` cannot clear Lineage's value: the first inherited non-empty
value wins. So `image/build.sh` runs `image/release_variant.py apply-product` before
`lunch`, in every build mode. It writes this block as the last statement of
`device/google/caimito/lineage_tokay.mk`, after every `inherit-product`:

```make
# BEGIN Taku release variant (image/release_variant.py apply-product; do not edit)
# dev: ro.debuggable=1. Must stay after every inherit-product.
TAKU_RELEASE_VARIANT := dev
PRODUCT_NOT_DEBUGGABLE_IN_USERDEBUG :=
# END Taku release variant
```

`release-preview` writes `TAKU_RELEASE_VARIANT := release-preview` and
`PRODUCT_NOT_DEBUGGABLE_IN_USERDEBUG := true`. The value is written into the file
rather than read from the environment, so product configuration does not depend on
which variables `soong_ui` passes to Kati.

## Gates

| Stage | Check | Evidence |
| --- | --- | --- |
| CI / `npm run check:images` | `tests/release-variant.test.py`: switch parsing, product-config semantics (GNU Make), block placement, build-var and property gates, repository leak scan | test output |
| Integration (`build.sh`) | `release_variant.py scan /taku`: the input snapshot does not assign `WITH_ADB_INSECURE`, `PRODUCT_NOT_DEBUGGABLE_IN_USERDEBUG`, `ro.adb.secure=0`, `ro.debuggable=1` or `ro.force.debuggable=1` outside the emulator product, and no other product pulls in emulator configuration | build log |
| After `lunch` | `release_variant.py check-build-vars`: `get_build_var` for `TARGET_BUILD_VARIANT=userdebug`, `WITH_ADB_INSECURE` empty, `WITH_AVB=true` and `BOARD_AVB_ENABLE=true` as Kati resolved them, no non-zero `--flags` in `BOARD_AVB_MAKE_VBMETA_IMAGE_ARGS`, `TAKU_RELEASE_VARIANT`, and `PRODUCT_NOT_DEBUGGABLE_IN_USERDEBUG` (empty for dev, non-empty for release-preview). This also catches leaks from upstream device trees | `/results/release-variant.json` |
| Artifact (`verify-artifacts.py`) | every occurrence (including duplicate lines, since init keeps the first `ro.*` value, and optional `key?=value` lines) in every `build.prop` / `prop.default` in target-files: `ro.debuggable` matches the variant and is present in `SYSTEM/build.prop`; `ro.adb.secure=1` (present in `SYSTEM_EXT/etc/build.prop`); `ro.secure=1`; `ro.force.debuggable=0`; `avb_enable=true`; release-preview root vbmeta flags `0` | `baseline-receipt.json` `releaseVariant`, `status.json` `releaseVariant` |

The leak scan covers build configuration (`.mk`, shell, Python, JSON, YAML, `.bp`,
`.rc`, `.prop`, `.xml`, patches) and skips `docs/`, `tests/` and `evidence/`, which
may describe the flags. It flags assignments in any Make or shell form (`=`, `:=`, `?=`, `+=`, `!=`,
`define`, `override`, `export`) and `key=` / `key?=` properties, not reads such as
`get_build_var WITH_ADB_INSECURE`. Any reference to `lineage_taku_emu_arm64.mk`, or an
`include` / `inherit-product` of an `emulator/` path (absolute or `$(LOCAL_DIR)/../emulator/`),
outside `image/emulator/` is rejected. In a git checkout, untracked files are scanned too. Run it locally with
`python3 image/release_variant.py scan`.

The only allowed `WITH_ADB_INSECURE` is the exact line
`WITH_ADB_INSECURE := true` in `image/emulator/lineage_taku_emu_arm64.mk`. A future GSI
or device product (Phase 2.1 `image/gsi/`, Dimensity 8300) is covered by the same scan.

## Not verified yet (Stage 4, Pixel 9)

These gates check build configuration and generated properties only. Before a
`release-preview` candidate is accepted on the phone, the device run still needs to show:

- `getprop ro.debuggable` is `0` and `getprop ro.adb.secure` is `1`.
- Taku's init services that run in the userdebug `su` domain (`u:r:su:s0`) still start.
  That domain is defined by userdebug sepolicy, not by `ro.debuggable`, and the
  2026-10-14 phone ran them with `ro.debuggable=0`. The new candidate still has to show it.
- Whether `adb root` is refused. Lineage's adbd can still grant root on a userdebug
  build with `ro.debuggable=0` (observed on 2026-10-14), so `ro.debuggable=0` alone does
  not prove that ADB root is off. Record what the device actually does.
- For `dev`: `adb root`, `adb remount` (after `adb disable-verity` on an unlocked
  bootloader) and `adb sync` work.
