# Pinned recovery source fixtures

`recovery.cpp`, `recovery_ui/screen_ui.cpp` and `recovery_ui/include/recovery_ui/screen_ui.h`
are unmodified copies of `LineageOS/android_bootable_recovery` at commit
`c0d862b4094df9890755dee23f05617d5bd37132` (the `bootable/recovery` pin in
`image/manifests/platform.xml`). `tests/recovery-branding.test.py` checks them against the
`beforeSha256` values in `image/recovery/manifest.json` and applies the real
`image/recovery/recovery.patch` to them in a temporary directory. Their upstream license
headers are retained. The replaced upstream images are pinned by hash only and are not copied here.
