# L2 module build and 差量 sync

L2 rebuilds one platform module in the existing ROM source tree and pushes only the files
that module changed to a userdebug device. Supported modules: `SystemUI`, `services`
(`services.jar`, restarts the framework) and `Launcher3QuickStep`.

```sh
TAKU_BUILD_MACHINE=cloud-c3d-standard-60 python3 scripts/push-l2-module.py SystemUI \
  --serial <SERIAL> --builder <user>@<builder-host> --docker 'sudo docker' \
  --report out/l2-reports/systemui-01.json
```

Use `--builder local` when Docker runs on this host. Add `--dry-run` to print the plan without
touching the builder or the device.

## What happens

1. **build**: on the builder, start a throwaway container `taku-l2-module-build` with the
   pinned builder image. It reuses the mounts of the last full-build container
   (`taku-pixel9-android17-build`): the writable `/src` source volume, the read-only
   reference volumes and the `/taku` snapshot. It runs the same `lunch` and environment as
   `image/build.sh`, then `m -j<ninjaJobs> <module>`. The tool refuses to run while the full build
   container is running, because both would write the same `out/`. The fixed container name also
   keeps a second L2 build from starting at the same time.
2. **export**: inside the container, [`scripts/l2_select.py`](../scripts/l2_select.py) reads
   `module-info.json` for the module's installed files plus their dexpreopt siblings
   (`oat/<arch>/<name>.odex|vdex|art`). It keeps only files rewritten by this build and copies them into
   the builder's `--export-dir` with a `l2-manifest.json` (path, size, SHA-256). The full
   `ANDROID_PRODUCT_OUT` never leaves the builder.
3. **fetch**: `rsync -az --delete <builder>:<export-dir>/ out/l2-staging/<module>/`, then checks
   that the staged files exactly match the manifest and its checksums.
4. **sync**: checks that the serial is online, reports `ro.product.device` (default `tokay`,
   override with `--expect-device`) and is a `userdebug`/`eng` build. Then it runs
   `adb root`, `adb remount` and `ANDROID_PRODUCT_OUT=<staging> adb sync <partition>`, only for
   partitions that have changed files. If `remount` asks for a reboot (first use with
   verity enabled), the tool stops unless you pass `--allow-reboot`.
5. **restart**: `SystemUI` and `Launcher3QuickStep` kill the process. For `services`, it
   runs `stop`/`start` on the framework. In both cases it waits until a new PID is running, and
   for the framework also until `pm path android` answers. That is the "visible on the device"
   point.

If the build changed nothing, the device is left untouched.

The JSON report contains `build` (wall time including container start), `containerBuildSeconds`
(`m` only), `fetch`, `sync`, `restart_visible` and `total`, plus the synced file list.

## Limits

- The source tree on the builder must already contain your change. L2 does not upload source.
- `adb sync` changes the device's system partitions through overlayfs. To go back, run
  `adb remount -R` or reflash. L2 is for development devices only, never a release device.
- Apps pushed this way keep their package-manager metadata until the next reboot. Changes to the
  manifest (permissions, components) still need a reboot or a full image.

Host coverage: `python3 -B tests/push-l2-module.test.py -v` (runs in `npm run check:dev-fastpath`).
