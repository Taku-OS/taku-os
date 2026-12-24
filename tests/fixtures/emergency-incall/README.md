# Pinned Dialer fixtures

`AndroidManifest.xml` and `java/com/android/incallui/InCallActivity.java` are unmodified copies
from `LineageOS/android_packages_apps_Dialer` at commit `2ef6b575d85f33217522b6eac1c71ce9c6bba126`
(the `packages/apps/Dialer` pin in `image/manifests/platform.xml`). `tests/emergency-incall.test.py`
checks them against `beforeSha256` in `image/emergency-incall/manifest.json` and applies the real
`image/emergency-incall/dialer.patch` to them in a temporary directory. The upstream license headers are retained.
