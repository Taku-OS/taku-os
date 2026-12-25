# Pinned TeleService fixture

`src/com/android/phone/EmergencyDialer.java` is an unmodified copy of the same file from
`LineageOS/android_packages_services_Telephony` at commit `ba9e999ccc7b9d710ec8e887d201688e99521684`
(the `packages/services/Telephony` pin in `image/manifests/platform.xml`). `tests/emergency-dialer.test.py`
checks it against `beforeSha256` in `image/emergency-dialer/manifest.json` and applies the real
`image/emergency-dialer/telephony.patch` to it in a temporary directory. The upstream license header is retained.
