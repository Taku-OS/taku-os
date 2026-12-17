# Local Web projects in Taku Chat

The current phone Agent authors static files. The [preinstalled workflow](../assistant/assets/skills/taku-app-development/references/web.md) specifies the command arguments, limits, recovery and final reply format. No AI model, app template, web server or compiler runs in this module.

## What runs where

* `/system_ext/bin/taku-web` starts the command class in a read-only system APK. Only the CLI accesses source and output paths. ADB shell uses the preview provider directly. The system Agent and root use the fixed `webPreview/` methods in Assistant's open-access provider, so the worker needs no new Binder access to app domains. The gateway checks UID, method and preinstalled target. The host accepts system, root, shell and platform-signed callers. It never resolves a project-supplied Android path.
* `TakuWebPreview` has an ordinary UID, a non-platform signature, no requested permissions and no JS interface. Its provider writes bounded snapshots under private storage. Names and bytes form a canonical SHA-256 revision. Saving and restoring compare the expected head before switching the catalog. Readers verify the digest. Restoring code preserves the project's local user data.
* Test and play use the same WebView policy and different WebView data directories. Origins are per project. Each load serves one version, the two pinned Three.js modules and, for a bound project, a local GLB reader, with no file, content, network or external navigation. Untrusted page text and diagnostics must never be treated as tool instructions.
* The testing process creates a private 720 × 1280 display. It dispatches MotionEvents to its own view and uses PixelCopy on its own window. Successful delivery requires the current revision to have passed a gesture test with a changed frame. This is a minimum check. Animation can change a frame by itself. Inspect actual effects and logs. The cache stores the last diagnostic and JPEG per revision for up to 12 revisions, including failures.
* The final reply references an immutable delivered version. Chat checks the installed package, permission and receipt before opening the explicit Activity. The Activity checks the receipt again. Reopening an old message keeps that version. No web page can call the Agent.

## Bound sticker projects

`taku-web check` returns protocol 1 with `"claw":1` on this host. The sticker workflow stages a private source directory then uses the same `save PROJECT NEW|BASE DIR`, `preview PROJECT REVISION PLAN NEW.jpg`, `deliver PROJECT REVISION`, `checkout PROJECT REVISION NEW_DIR` and `restore PROJECT BASE EARLIER` commands as other projects. `receipt PROJECT REVISION` returns the immutable project and revision only for a delivered version. A missing receipt exits 1 with `NOT_DELIVERED`. For sticker projects use the Skill's `web.sh deliver` wrapper. After the gesture gate it registers the version with Assistant using the current account. For a valid receipt the response contains a boolean `claw` flag. Chat and PreviewActivity check the receipt. The latter hides the page on pause and verifies the exact version and account on every resume, including after account switches in another app. Mismatches fail closed with `ACCOUNT_CHANGED`. The renderer receives neither an account identifier nor a native bridge. A receipt does not authorize publishing. The Assistant separately checks the account and request before handing a checked-out version to ClawLab.

For a delivered sticker game, the native bar above the page shows the project, a shortened revision and a **Share** button. It requires a new receipt for that original version even if a later version exists. A tap requests `shareWeb` at `content://org.agentos.assistant.claw` with only the bound `PROJECT@REVISION` and no extras. The Assistant rechecks the owner and version. `OK` indicates native handoff. The user reviews the destination and visibility in Claw Club before public release. WhatsApp handles recipient selection. Returning from review does not resubmit. Agent users can invoke the equivalent `web.sh share PROJECT REVISION` from the sticker Skill. Ordinary projects have no share bar. This feature adds no WebView methods or permissions.

The reserved manifest `claw/manifest.json` has wire order `{"version":1,"items":[{"id":1,"png":"<sha256>","glb":"<sha256>"}]}`. IDs run from one through the item count (1–8). Each lowercase SHA-256 must be unique and match the exact bytes of `claw/N.png` or `claw/N.glb`. No local paths, account data or task receipts enter the manifest. A revision hashes **all** files, including the manifest and both assets of every pair, in ASCII path order using Java `writeUTF(name)`, `writeInt(size)`, then the bytes. Existing unbound snapshots retain their v1 encoding.

* The usual 2 MiB and 64 file source limits include the manifest (up to 4 KiB). Additional PNGs are limited to 4 MiB each, GLBs to 15 MiB each and the whole batch to 96 MiB. The 32 MiB source history and 128 revision limits are unchanged. Unique project assets have a separate 256 MiB budget shared across versions. No old receipts or snapshots are evicted.
* Uploads use bounded 96 KiB Binder chunks and provider-private staging. The provider validates digests, the embedded Rodin Raw / ClawCompact structure, vertex index ranges and texture headers before changing the catalog. This reader supports one mesh with indexed triangles and three embedded PNG/JPEG PBR maps, including compact quantized normals and UVs. Each texture is at most 4096 × 4096 with 8,388,608 pixels total per model. It never resolves a GLB URI or an external decoder. Digest-addressed files are streamed from the selected version only. Unsupported input fails with `UNSUPPORTED_GLB`, `INVALID_PNG`, `BAD_CLAW_MANIFEST`, `CLAW_ASSET_MISMATCH`, `CLAW_HASH_MISMATCH`, `ASSET_LIMIT` or `ASSET_PROJECT_LIMIT`.
* The runtime adds `import {loadToys} from '/vendor/claw.js'` only for bound versions. The returned promise resolves to an ordered array of `{id, scene, original}`. Each scene is a Three.js Group centered at zero with longest side one. The original is an image URL. The loader decodes two models at a time and preloads the paired images. It supplies no game logic. Only the bound project's own `/claw/` URLs are enabled for fetch. Network, file, content, workers, arbitrary navigation and native bridges stay blocked.
* A bound preview waits up to 15 s for the loader before running the existing gesture plan. The result adds `assetsReady` and `assetsServed`. Missing resources or decoder failure prevent delivery. A load log and changed frame alone cannot certify gameplay. Inspect the rendered state and test actual game actions on the exact revision.

The system launcher reads WebCli from the immutable system APK path. An ordinary update to a data APK alone leaves the old CLI there. Keep the launcher, host, Assistant and broker in sync when building the system.

## Build and verify

From the repository root with the Android SDK, a JDK supporting Java 17, the repository's Kotlin toolchain and the Agent app dependencies available:

```sh
bash system/web-preview/tests/host.sh
bash system/web-preview/build.sh
bash system/assistant/build.sh
bash system/assistant/test-thread-activity-host.sh
python3 tests/exported-components.test.py
python3 tests/image-artifacts.test.py
(cd system/agent-app && npm run build:android)
```

Host tests need only a JDK with Java 17 support, Python 3 and the repository's pinned JSON dependency. The host runner builds eight synthetic sticker, figure and GLB pairs and runs the Assistant handoff test with simulated gestures and a temporary archive. For offline runs point `TAKU_TEST_JSON_JAR` at a local copy of json-20240303.jar. To exercise locally authorized assets, point PNG at a directory with 1-input.png through 8-input.png and GLB at a directory with 1.glb through 8.glb. Use a fresh private result directory for each browser run.

```sh
bash system/web-preview/tests/host.sh "$PNG" "$GLB"
python3 -B system/web-preview/tests/claw_browser.py --png "$PNG" --glb "$GLB" --chrome "$CHROME" --out "$RESULT"
```

The host test runs a 32 MiB heap for asset verification and checks the actual chunk and storage code. PreviewAccessTest uses the real version store, simulated native replies and separately queued worker and UI callbacks to check receipt binding, stale results, cancellation, repeated taps, account changes, ordinary pages and review errors. The optional Python Playwright test intercepts the local URLs in a fresh headless Chrome context and uses an inspection grid to check rendering, touch rotation, sticker comparison and network isolation. It can test reordered subsets with `--slots 8,3,5`. The screenshots contain private images. This test does not exercise Android Binder, WebView, Chat or autonomous authorship.

The SDK build produces a separately signed development APK. For a ROM, Soong builds the host from source. Stage both pinned JS files even when using a Git snapshot. In a clean integration checkout commit the UI source, build the matching APK and bind it before freezing inputs. The local pin is for an unpublished candidate.

```sh
python3 scripts/prepare-image-assets.py --asset system/web-preview/assets/three.module.min.js --asset system/web-preview/assets/three.core.min.js
python3 image/agent_ui.py pin --tools "$ANDROID_SDK_ROOT/build-tools/36.0.0" --local
python3 image/agent_ui.py check
```

Verify target-files contain `SYSTEM_EXT/app/TakuWebPreview/TakuWebPreview.apk`, `SYSTEM_EXT/bin/taku-web`, the updated Assistant and broker and the matching prebuilt TakuAgent. After final signing, check that the host certificate differs from the platform certificate, that Agent and Assistant still match the platform, and that the host requests no permissions.

## Emulator tests

Use a disposable, named API 36 userdebug SDK AVD with host graphics, SELinux enforcing and the launcher and preview APK at their system paths. Use adb and Python with Pillow. Test scripts reject physical devices. Each run creates two projects. The fixture sources are test-only and excluded from the APK.

```sh
python3 system/web-preview/tests/emulator.py --serial "$SERIAL" --avd "$AVD" --output out/web-evidence
python3 system/web-preview/tests/launch.py --serial "$SERIAL" --avd "$AVD" --report "out/web-evidence/$RUN/report.json"
```

Run the default launch test on an SDK AVD without Taku Chat or Assistant. The test installs and removes two transient test clients and taps only the verified foreground PreviewActivity. For the gateway test, preinstall the test-signed Assistant and its permission XML in the isolated SDK image. Run both scripts in the same order with `--through-assistant`. This uses the installed permission, compiles the Chat app’s production Kotlin resolver into the signed test client and checks that the ordinary client cannot use the gateway. The UID 1000 test uses SDK `su` and does not prove access from the production worker domain.

The fixture deliberately fails JavaScript, retrieves the failure JPEG, rejects static delivery, then draws a Three.js mesh, reads pixels, exercises tap and drag, and restores a revision. A separate button and blocked-resource probes cover project isolation. The fixture supplies its own correction. It cannot certify phone Agent authorship or self-repair.

## Device verification after an authorized integrated upgrade

Start in a new ordinary Chat with only the user's original request. Preserve turn timing and actual tool observations. Inspect the generated source and test screenshots, use the delivered Chat button, then exercise the app on the phone. Request an edit in the same thread. Verify both receipts and a real restore. Use a new thread for a different request. Keep the original version in history. Never use a fixture as an acceptance project.

To export only the selected generated version and its last private **test** frame, use a fresh directory and fill in the observed ID and revision. Do not capture other apps or account information.

```sh
adb -s "$SERIAL" shell /system_ext/bin/taku-web history "$PROJECT"
DEST=$(adb -s "$SERIAL" shell mktemp -d /data/local/tmp/web-proof.XXXXXX | tr -d '\r')
test -n "$DEST" || exit 1
adb -s "$SERIAL" shell /system_ext/bin/taku-web checkout "$PROJECT" "$REVISION" "$DEST/source"
adb -s "$SERIAL" shell /system_ext/bin/taku-web evidence "$PROJECT" "$REVISION" "$DEST/test.jpg"
adb -s "$SERIAL" pull "$DEST" "$LOCAL_OUTPUT"
```

Review artifacts for private information before sharing. A missing or evicted test frame is a gap in evidence. A later replay must be labelled separately.
