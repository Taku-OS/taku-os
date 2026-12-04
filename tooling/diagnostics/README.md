# Android diagnostics

CodecListProbe, DecodeProbe, and TextureDecodeProbe are development diagnostics. They are separate from the background-screen runtime and are not automatically deployed with Home / VirtualDisplayHost. Their source was moved from the original video diagnostics experiment without changing it.

```sh
bash tooling/diagnostics/build.sh
# Or: npm run build:android -- --with-diagnostics
```

Requires android-36, build-tools 36.0.0, and JDK 17+. Produces `out/diagnostics.jar` without installation or device operations. When using `app_process`, explicitly select a development device, supply public test media, and follow the probe's source parameters. See the [evidence index](../../evidence/README.md) for historical results. Successful compilation does not establish real-app video compatibility.

## Focus check

`tooling/diagnostics/focus-check.sh [-s serial] <display-id> <input-args...>` sends one `input -d <display-id>` command and exits non-zero if `mTopFocusedDisplayId` or the input `FocusedDisplayId` moved off display 0. Display 0 must be focused first. It sends real input: use an isolated emulator or a development device. Example: `tooling/diagnostics/focus-check.sh -s <serial> 3 tap 100 100`. Exit codes: 0 kept focus, 1 focus moved, 2 display 0 was not focused beforehand, 3 focus unreadable, 4 input failed, 64 usage. `npm test` covers it with fake `dumpsys` fixtures (`tests/display-focus-check.test.mjs`).
