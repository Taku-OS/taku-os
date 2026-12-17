# 05: Drive the phone from a terminal with the Taku SDK

Needs Node.js 22+.

```sh
git clone --depth 1 https://github.com/Taku-OS/taku-os.git && cd taku-os
node sdk/cli/taku.mjs call methods.list
node sdk/cli/taku.mjs call system.info --transport adb --serial emulator-5580
```

**Result:** `methods.list` returned 13 methods. `system.info` returned Android 17, API 37, arm64-v8a, userdebug, SELinux Enforcing.
