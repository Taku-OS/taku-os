# Pixel 9 camera bridge

The development build for Pixel 9 (`tokay`) connects the Taku frame processor to
the existing `media.camera` service. The framework patch and its seven upstream
inputs are pinned in [upstream-lock.json](pixel/framework/upstream-lock.json).
The bridge checks the client identity, stream format, CPU usage, fences and
mapper layout before changing a frame. It isolates each stream's replacement
cache and passes the original frame through when a replacement is unavailable.

The system-ext init service uses a private SELinux domain. Boot leaves camera
replacement off. The development controller has an explicit property grant.
The processor exchanges frames with that controller through a private local
mailbox. The cloud relay preserves up to 720×960 portrait or 960×720 landscape
from the input and stays within a 400 KiB JPEG budget. Zoom's eventual resolution
depends on the captured stream and the call.

## Build the optional development image

The default Pixel image omits the camera runtime. Build with SDK 36 and
build-tools 36.0.0, an Android ARM64 NDK, JDK 17–23 and the locked MLKit/Gradle
inputs. Use the Android Gradle Plugin cache matching the pinned build if the
host lacks it. Keep the build outputs in the ignored `out/` directory.

```sh
python3 system/camera-pipeline/ai-effect/fetch-dependencies.py --engine mlkit
python3 system/camera-pipeline/ai-effect/build-service.py --engine mlkit \
  --output out/pixel-camera-effect-source-build
python3 system/camera-pipeline/pixel/integration/runtime.py stage \
  --build out/pixel-camera-effect-source-build --config /path/to/reviewed-calibration.properties
```

Supply `mode=lut`, `intensity=0`, `model_rotation`,
`camera_model_rotation.0` and `camera_model_rotation.1` in the calibration.
Use the reviewed mapping for the target Pixel, with quarter-turn angles.
Staging checks the complete runtime source receipt, exact ARM64 JNI closure,
and calibration, then seals only those inputs into `out/pixel-camera-runtime/`.
Run new Pixel image builds with `TAKU_BUILD_VARIANT=userdebug TAKU_RELEASE_HARDENED=false`
(`dev` variant) when this directory is staged. Resume and verify use the recorded snapshot and variant.
The builder applies
the pinned framework patch, builds the system-ext SELinux policy and checks the
compiled bridge, policy and byte-preserved payload. The APK is a system-ext
`app_process` payload. Use a fresh framework checkout for a default image if the
builder already contains the camera patch. Incremental builds can update the
runtime payload with the same framework integration. Changing the reviewed
framework patch, lock, or copied sources requires a cold build on a clean
checkout.

## Host checks

```sh
python3 system/camera-pipeline/pixel/framework/tests/test_framework.py --upstream /path/to/pinned/frameworks/av
python3 system/camera-pipeline/pixel/native/test-policy.py
python3 system/camera-pipeline/pixel/native/test-bridge-portability.py
python3 system/camera-pipeline/pixel/tests/test-java-profile.py
python3 -m unittest discover -s system/camera-pipeline/ai-effect/tests
python3 system/camera-pipeline/pixel/integration/test_runtime.py
```

The host tests exercise the production bridge and camera integration with test
doubles. A device build and camera session are needed to establish gralloc,
platform policy enforcement and the rendered Zoom picture on the target Pixel.
