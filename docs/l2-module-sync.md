# L2 module build and 差量 sync

L2 rebuilds one platform module in the existing ROM source tree and pushes only the files
that module changed to a userdebug device. Supported modules: `SystemUI`, `services`
(`services.jar`, restarts the framework) and `Launcher3QuickStep`.

```sh
TAKU_BUILD_MACHINE=cloud-c3d-standard-60 python3 scripts/push-l2-module.py SystemUI \
  --serial <SERIAL> --builder <user>@<builder-host> --docker 'sudo docker' \
  --report out/l2-reports/systemui-01.json
```

Use `--builder local` when Docker runs on this host. `--machine-profile` names the builder's
profile in `tooling/build-machines/` (default: `TAKU_BUILD_MACHINE`, then the product default). Add `--dry-run` to print the plan without
touching the builder or the device.

## What happens

1. **build**: on the builder, start a throwaway container `taku-l2-module-build` with the
   pinned builder image. It reuses the mounts of the last full-build container
   (`taku-pixel9-android17-build`): the writable `/src` source volume, the read-only
   reference volumes and the `/taku` snapshot. It runs the same `lunch` and environment as
   `image/build.sh` (including `WITH_AVB=true`, `BUILD_USERNAME`, `BUILD_HOSTNAME`, so Soong does
   not re-read product configuration), then `m -j<ninjaJobs> <module>`. It takes the same
   `/src/.taku-builder.lock` as `image/build.sh`, so it fails fast while a full build or an
   Updater/Google-apps/telephony preview owns the checkout, and vice versa. It also refuses
   while the full build container is running.
2. **export**: inside the container, [`scripts/l2_select.py`](../scripts/l2_select.py) reads
   `module-info.json` for the module's installed files plus their dexpreopt siblings
   (`oat/<arch>/<name>.odex|vdex|art`). It keeps files rewritten by this build plus every file the
   previous export of this module listed (copied again from the current product output), and
   copies them into `<--export-dir>/<module>` on the builder with a `l2-manifest.json` (module,
   path, size, SHA-256, carried paths). Carrying the previous files keeps a failed or interrupted
   delivery retryable: a rerun whose `m` rebuilds nothing still exports them. The full
   `ANDROID_PRODUCT_OUT` never leaves the builder. The export dir must be dedicated: if it
   contains anything other than partition trees and the manifest, the export stops instead of
   deleting it; an unreadable previous manifest also stops the export. The new file list is written
   to the manifest (marked incomplete) before the export is cleared, so an interrupted export is
   carried in full by the next run and is never fetched as is. If a run stopped while moving a
   manifest into place, `l2-manifest.json.tmp` is left behind: when the manifest in place is that
   run's incomplete one the leftover is dropped; otherwise the export stops and tells you to move
   the leftover into place (or clear the export directory and rebuild the module).
3. **fetch**: `rsync -az --delete <builder>:<export-dir>/<module>/ out/l2-staging/<module>/`, then
   checks that the manifest names this module and is complete (so `--skip-build` never pushes
   another module's or an interrupted export) and that the staged files exactly match it and its
   checksums.
4. **sync**: checks that the serial is online, reports `ro.product.device` (default `tokay`,
   override with `--expect-device`) and is a `userdebug`/`eng` build. It reads the device's
   `sha256sum` of every exported file; when all match the manifest it skips remount and sync.
   Otherwise it runs `adb root`, `adb remount` and `ANDROID_PRODUCT_OUT=<staging> adb sync
   <partition>` for the partitions in the export, then requires every exported file to report the
   manifest SHA-256 on the device before restarting anything. If `remount` asks for a reboot (first
   use with verity enabled), the tool stops before syncing unless you pass `--allow-reboot`; rerun
   the same command with `--allow-reboot --skip-build` (a plain rerun also works).
5. **restart**: `SystemUI` and `Launcher3QuickStep` kill the process. Taku's default HOME is
   `org.agentos.agent`, so Launcher3 is brought back through its read-only recents provider
   (`content call --uri content://com.android.launcher3.taku.recents --method list`) rather than a
   HOME intent. For `services`, it
   runs `stop`/`start` on the framework. In both cases it waits until a new PID is running, and
   for the framework also until `pm path android` answers. That is the "visible on the device"
   point.

If the export is empty, the device is left untouched. A non-empty export is always restarted, even
when the device already serves every file: matching files do not prove the running process loaded
them. Any failure after the export (fetch, remount, sync, checksum or restart) exits non-zero
and keeps the builder export, so rerunning the same command delivers it.

The JSON report contains `build` (wall time including container start), `containerBuildSeconds`
(`m` only), `fetch`, `sync`, `restart_visible` and `total`, plus the synced file list.

## Limits

- The source tree on the builder must already contain your change. L2 does not upload source.
- `adb sync` changes the device's system partitions through overlayfs. To go back, run
  `adb remount -R` or reflash. L2 is for development devices only, never a release device.
- Apps pushed this way keep their package-manager metadata until the next reboot. Changes to the
  manifest (permissions, components) still need a reboot or a full image.

Host coverage: `python3 -B tests/push-l2-module.test.py -v` (runs in `npm run check:dev-fastpath`).
