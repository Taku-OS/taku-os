# Taku NSH GenUI (`system/nsh-genui`)

`TakuNshGenUi` (`org.agentos.nshgenui`) is the isolated, non-privileged Android compiler worker and native `NshView` render host for on-device compiled NSH TSX generative UIs across Chat, Panels, and Home Feed.

## Key components

| Path | Responsibility |
| --- | --- |
| `compiler-jni/` | Rust JNI library (`libtaku_nsh_compiler.so`) wrapping pinned `longbridge/nsh` `v0.10.1` `nsh_bundler::bundle` (`features = ["bundle"]`, `split = false`) and `nsh_base::registry()` |
| `assets/taku-ui/` | Fixed on-device `taku-ui` (`v1.0.0`) foundation component library built on `nsh/base` and TakuOS semantic design tokens (`Tokens.kt` / `Theme.kt`) |
| `src/org/agentos/nshgenui/CompilerProvider.kt` | Isolated killable `:compiler` worker process with strict file/byte/output/timeout quotas and atomic artifact commits |
| `src/org/agentos/nshgenui/RenderHostSession.kt` | `NshView` lifecycle wrapper enforcing `setGrantedCapabilities`, `setLimits`, per-target `setStorageDirectory`, `setParams`, TakuOS theme overrides, `taku.*` host channels, and real first-frame reporting |
| `src/org/agentos/nshgenui/InlineRenderService.kt` | Cross-process inline embedding via `SurfaceControlViewHost` + `SurfacePackage` |
| `src/org/agentos/nshgenui/RenderActivity.kt` | Dedicated screen presentation and fallback entry for inline surfaces |
| `src/org/agentos/nshgenui/RenderHostProvider.kt` | Authenticated host control & inspection provider (`content://org.agentos.nshgenui.host`) |

## Isolation & Security

- Runs under its own non-privileged Android app UID (never platform-signed).
- Strips `INTERNET` and `ACCESS_NETWORK_STATE` from the upstream `nsh.aar` (enforced during `build.sh`).
- Compiler runs in a separate `:compiler` process killed automatically on timeout.
- Every exported ContentProvider and Service checks `CallerAuth.isTrusted` (`UID 0 / 1000 / 2000` or platform-signed `org.agentos.assistant` / `org.agentos.agent`).
- `NshView.setGrantedCapabilities` defaults to deny-all; external effects route through Taku Assistant's authoritative business operations.

## Build

```sh
bash system/nsh-genui/compiler-jni/build-compiler.sh
bash system/nsh-genui/build.sh
# Output: system/nsh-genui/out/TakuNshGenUi.apk
```
