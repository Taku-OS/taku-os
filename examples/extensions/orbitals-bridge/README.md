# orbitals-bridge extension

Bridges Taku OS's read-only display state with [`@kvnloo/orbitals`](https://github.com/kvnloo/orbitals) (AODL Orchestration Elements + Voice Lanes Blackboard), the standalone `app.zer0.z0live` floating orb, and `kvnloo/elements`.

## One input, one result

Input (all fields optional):

```json
{"orb": "jarvis-orb", "theme": "jarvis", "sizeDp": 168, "topology": "parallel", "epoch": 2, "lanes": {"fast-1": "thinking", "large-1": "answered"}}
```

Result: one JSON object containing:

- `element`: validated AODL orchestration element ID (unknown topologies fail closed to `"unknown"`).
- `blackboard`: Orbitals Blackboard JSON (`epoch`, `entries`, `lanes`) ready for `@kvnloo/orbitals` (`mountLanesPanel` / `dist/orb-stage.html`).
- `orbConfig`: allowlist-validated `z0live.action.SET_ORB_CONFIG` payload (`jarvis-orb` / `ice-orb` / `thinking-orbs`, 8 themes, `sizeDp` clamped to `96..260`).
- `surfaceRoute`: Display-0-safe verdict (`act` / `wait` / `unknown`) derived from `displays.status` using the same ownership rules as `screen-owner`.

## Run it

```sh
node sdk/cli/taku.mjs extension orbitals-bridge --transport adb --serial emulator-5582 --params '{"orb":"ice-orb","theme":"glass","topology":"parallel"}'
```

## Call chain

CLI → `spec/extensions.json` registry → `run(scopedClient, params)` → SDK/facade → ADB → the read-only `displays.status` probe. The extension sends no input, launches no app, and requires no new permissions beyond `authorized-adb-shell-or-on-device-shell`.

## Limits

- Tested with fake `displays.status` responses only. See `tests/orbitals-bridge.test.mjs`.
- Broadcast delivery (`z0live.action.SET_ORB_CONFIG`) is performed by the caller or the `z0live-voice` / `orbitals-visualizer` community plugins, keeping this core extension strictly read-only.

## Author and license

Kevin Rajan ([@kvnloo](https://github.com/kvnloo)). Apache-2.0, same as the repository.
