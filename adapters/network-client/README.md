# Independent networking for the personal Pixel

The selected client is FlClash 0.9.0 (a mihomo client). The official ARM64 APK URL, SHA-256, and size are pinned in `image/runtime-assets.lock.json`. Run `python3 scripts/prepare-image-assets.py` to obtain and verify the public package. It is an ordinary app retaining its upstream signature, with no platform signature or system UID.

## Native libraries

The upstream APK sets `extractNativeLibs=true` and compresses its JNI libraries. Repacking them would break the upstream signature. Android never extracts a non-updated system app, so `/system_ext/app/TakuPersonalProxy/` would contain only the APK. Flutter would then fall back to copying `libflutter.so` into the writable `app_lib/` directory, and Android 17 refuses to load that copy for apps targeting API 37. The result is an `UnsatisfiedLinkError` on every launch after a clean flash or data wipe.

To prevent this, the ROM ships the libraries read-only, using the same pattern as `TakuInputMethod`:

- [`rom-jni-lock.json`](rom-jni-lock.json) pins each `lib/arm64-v8a/*.so` entry of the pinned APK by SHA-256, size, and ELF metadata. All entries are 16 KB aligned.
- `prepare-rom.py` extracts the libraries into the ignored `prebuilt/arm64-v8a/` directory. `scripts/prepare-image-assets.py` runs it automatically. Use `--verify-only` to check the staged files and `--target-files <zip>` to check a build.
- The generated [`Android.bp`](Android.bp) installs the libraries in `/system_ext/lib64/taku-flclash/`. The executable `libcrashlytics-trampoline.so` goes in `/system_ext/bin/taku-flclash/` and is reached through a symlink. `/system_ext/app/TakuPersonalProxy/lib/arm64` is a symlink to `/system_ext/lib64/taku-flclash`, so Android uses that directory as the app's `nativeLibraryDir`.
- Image snapshots seal the staged libraries. The image builder verifies them before Soong runs, and `image/verify-artifacts.py` checks the target-files whenever the APK is present.

When the pinned APK changes, update `image/runtime-assets.lock.json` first. Then run `python3 adapters/network-client/prepare-rom.py --write-lock`, review the lock and blueprint diff, and update the `required` list of `TakuPersonalProxy` in the root `Android.bp` with the module list the command prints. `tests/flclash-rom-jni.test.py` fails until all three agree.

On a device that was flashed with an affected image, the workaround is `adb shell pm install -r /system_ext/app/TakuPersonalProxy/TakuPersonalProxy.apk`. A fixed image needs no workaround.

`TAKU_PREINSTALL_PERSONAL_PROXY := true` enables preinstallation; the isolated personal Pixel build entry point sets this value. It is disabled by default for the generic product. FlClash 0.9.0's first-run notice explicitly prohibits commercial bundled sales; this configuration serves only the current personal phone and does not establish a commercial distribution plan.

Subscriptions, node keys, and Agent login data stay exclusively in their respective private phone data directories, never in APKs, source code, images, or reports. First use still requires importing personal configuration and confirming Android VPN authorization. This phone's existing subscription URL returned HTTP 403 on both phone and computer, so it temporarily uses a local configuration verified with real network access; automatic subscription updates have not been restored.

The Agent's native runtime reads `/data/local/agentos/network-proxy`, currently `http://127.0.0.1:7890`. This points to FlClash on the phone, without a computer IP, ADB reverse, or USB networking. The default is written automatically only when `com.follow.clash` is the ROM's preinstalled system package (a package name alone can be claimed by any app); the marker `/data/local/agentos/network-proxy.auto` records that, and an automatic setting is removed once the system FlClash is gone. An explicitly written setting is never changed.

An unmarked value, including `http://127.0.0.1:7890` left by an image before 2026-12-02, counts as explicitly written: its origin is unknown, so it is never marked or bypassed. Remove an unwanted one by hand.

The automatic setting is used only while FlClash accepts connections on that port, because the image writes it before the user has opened FlClash. Otherwise the broker connects directly, and Codex uses the HTTP proxy Android reports for the network in effect (Wi-Fi, VPN or `http_proxy`), as the phone's browser does, or connects directly when there is none. Android applies that proxy inside each app, so a native process has to be told; the bypass list is not passed on. Codex takes its proxy from the environment at startup, so the broker restarts an idle Codex process within about 5 seconds of FlClash starting or stopping or of Android's proxy changing, at once when a ChatGPT sign-in starts, and as soon as running work ends. A new conversation exists only in the process that created it until its first message, so the restart waits for that message, for up to 2 minutes or while it is queued. An explicit setting is always used, reachable or not. Magpie still reads the file once at its own startup.

Phone settings enable always-on VPN, a background battery-optimization exemption, and app autorun. VPN bypass remains allowed, and “Block connections without VPN” is disabled so captive-portal login on hotel and similar networks can still work. FlClash's port must match the Agent's private proxy address.

Routine Agent UI changes can be delivered through APK updates with the same signature and a higher version code. Changes to the base system, kernel, system services, or partitions still require the corresponding image/OTA build. No signed OTA service, download channel, or automatic phone system-update channel is deployed. These changes did not rebuild or flash a complete ROM. The current development device uses OverlayFS to update system components; revalidate against the build and device baseline before a formal OTA.

Official sources:
- https://github.com/chen08209/FlClash
- https://github.com/chen08209/FlClash/releases/tag/v0.9.0
- https://github.com/MetaCubeX/ClashMetaForAndroid
- https://github.com/KaringX/clashmi
- https://github.com/KaringX/karing
