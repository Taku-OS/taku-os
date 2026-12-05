# Shared Core and device packs

`taku-core.mk` contains the shared apps, runtime, properties and overlays.
`integrate.py` is the only entry for the eight common framework/Launcher3 patches:

```sh
python3 image/core/integrate.py --source-root /src --results-dir /results
python3 image/core/integrate.py --source-root /src --results-dir /results --verify-only
```

Both commands require the pinned platform checkout and a complete input snapshot.
They run HOME, Launcher3, recents, display audio, display power, system-UID CLI,
Island and lock screen in that order. Each patch retains its source revision, hash, idempotence
and drift checks. Island precedes the lock screen's layered SystemUI manifest.
`--verify-only` may write verification receipts but never applies source changes.
Failure stops immediately; apply mode is not a transaction across all repositories.
Inspect any earlier applied patches before retrying after a later failure.

| Owner | Canonical entry | Responsibilities |
| --- | --- | --- |
| Shared Core | `image/core/taku-core.mk`, `image/core/integrate.py` | Common runtime and platform patches; no device, kernel, vendor or OTA selection |
| Pixel 9 | `image/devices/tokay/product.mk`, `build.sh` | Pinned caimito product/vendor inputs, kernel, carrier defaults, personal proxy opt-in, Pixel OTA and artifact verification |
| Goldfish ARM64 | `image/devices/emu64a/product.mk`, `BoardConfig.mk`, `build.sh` | Goldfish board, audio setup, screen dimensions, emulator images and disabled OTA feed |
| Vanilla GSI | `image/gsi/lineage_taku_gsi_arm64.mk`, `build.sh` | Upstream `lineage_gsi_arm64`, merged `system.img`, no Google apps, no OTA feed, DSU package |

`image/build.sh` dispatches `TAKU_DEVICE_PACK` or `devicePack` in
`image/build-config.json`. The checked-in default is `tokay`. Unknown names and
path traversal are rejected. The legacy `image/taku.mk`, `image/taku-core.mk`,
`image/emulator/build.sh` and emulator BoardConfig/product entries forward to the
canonical files. There is still only one emulator `AndroidProducts.mk`
registration. `WITH_ADB_INSECURE := true` remains exclusively in the old emulator
product entry, before Lineage inheritance; it is not part of Core.

New GSI or ODM device packs inherit Core and invoke the same integrator. They
provide their own product/board, manifests, signing and artifact contracts, and
must not call the Pixel pack's builder or reuse its kernel/OTA verifier. A Vanilla
product explicitly sets `TAKU_INCLUDE_GOOGLE_APPS := false` before Core inheritance.
The public Vanilla GSI is `image/gsi/` (`lineage_taku_gsi_arm64`, device pack
`gsi_arm64`); see [its README](../gsi/README.md).

Frozen historical snapshots keep their own controllers and product bytes. Create
a new complete snapshot for this layout; a controller-only repair cannot migrate
an old snapshot to Core/device packs.

## Pixel coupling audit

The [pinned caimito product](https://github.com/LineageOS/android_device_google_caimito/blob/030b8ea15f58ffbeb28504eb490dbca674d26e3f/lineage_tokay.mk)
selects `vendor/google/tokay/tokay-vendor.mk`. That vendor definition owns
`vendor.google.whitechapel.audio.audioext@4.0`,
`vendor.google.whitechapel.audio.extension-V8-ndk`, the parser service and its
`system_ext` init file, plus device framework compatibility matrix modules.
These remain Pixel device/vendor dependencies; their ABI/partition placement is
not rewritten into generic Core. The pinned
[device-tokay.mk](https://github.com/LineageOS/android_device_google_caimito/blob/030b8ea15f58ffbeb28504eb490dbca674d26e3f/device-tokay.mk)
also owns `DEVICE_PRODUCT_COMPATIBILITY_MATRIX_FILE`. Neither Core nor the emulator inherits the Pixel product,
vendor namespaces, Whitechapel packages or its VINTF matrix. Hardware services
are not removed from Pixel images to make the shared fragment look generic.

The carrier workaround remains device-scoped in the unchanged
`image/carrier-defaults/telecom-volte.patch`: `"tokay".equals(device)`. Executable
Java tests cover eligible SIMs on tokay and reject emulator/GSI/MTK names, similar
names, case changes, empty strings and null. No new runtime model branch is added.

## Resolver and Treble boundary

The loopback resolver config is installed only at `/system_ext/etc/resolv.conf`.
Core no longer writes `/system/etc/resolv.conf` or adds an artifact-path exemption.
The target-files verifier rejects a stale `SYSTEM/etc/resolv.conf` even when the
new `SYSTEM_EXT` file is present. There is no symlink, bind mount or init-time
write into `/system`.

This is not a claim that musl discovers `/system_ext/etc/resolv.conf`: it does
not. Its [resolver implementation](https://git.musl-libc.org/cgit/musl/tree/src/network/resolvconf.c?h=v1.2.5)
uses `127.0.0.1` when `/etc/resolv.conf` is missing or contains no nameserver.
That is the same endpoint already served by `taku_resolver` / `ResolverBridge`.
Bionic continues to use Android's resolver. The system_ext file is available to
clients that explicitly select it. The older standalone SDK-AVD installer is a
separate lab workflow and keeps its AVD-specific DNS setup.

Reproduce the host DNS check on Linux with bubblewrap and a musl compiler:

```sh
python3 tests/musl-resolver-smoke.py --cc /absolute/path/to/musl-gcc
```

It builds a static `getaddrinfo` client, hides `/etc/resolv.conf`, mounts the image
config only in system_ext, and answers a real loopback DNS query in a private
network namespace. The deterministic response is `192.0.2.7`; host DNS and
devices are untouched. This validates musl's fallback, not a full Codex model
request or device boot. Full ROM and on-device runtime checks remain separate.

## Source checks

`npm run check:images` includes Make expansion parity across both products,
legacy entry parity, device boundaries, target-files DNS location and the
complete seven-patch integration test. `tests/core-integration.test.py` fetches
exact upstream bytes from the pinned manifest, or reads them from
`TAKU_PLATFORM_SOURCE`; it verifies each hash before use. Only Git HEAD metadata
is simulated, while patch application and all source hashes execute unchanged.
Network/input failures fail the test rather than being counted as acceptance.
