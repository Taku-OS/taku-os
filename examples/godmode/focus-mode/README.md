# Focus Mode plugin

A God Mode `tool-provider` plugin that lets Agent check and switch Do Not
Disturb. After a change it reads the setting back from the system and reports
that state, so Agent never claims a change that did not happen. It makes no
network requests and reads no user data.

## Package contents

```text
manifest.json                 Plugin identity, capabilities, and launch configuration
server.sh                     Local MCP service
skills/focus-mode/SKILL.md    When Agent should call this plugin
build.sh                      Build a distributable ZIP and SHA-256
```

## Tools

| Tool | Input | Result |
| --- | --- | --- |
| `get_focus_mode` | none | `{"doNotDisturb": "on" \| "off" \| "unknown"}` |
| `set_focus_mode` | `{"enabled": true \| false}` | `{"requested": "on" \| "off", "doNotDisturb": "on" \| "off" \| "unknown"}`, read back from `settings get global zen_mode` after the change |

`set_focus_mode` runs `cmd notification set_dnd on|off`, then polls the state for
up to about 3 seconds. If the command fails or the state never matches the
request, the result has `"isError": true`. Arguments other than exactly
`{"enabled": true}` or `{"enabled": false}` return a `-32602` error and change
nothing. Each request is parsed as JSON with `awk`, so malformed messages and
repeated keys are rejected before any command runs. `get_focus_mode` is annotated as read-only, `set_focus_mode` is not.

Any `zen_mode` value of
1, 2 or 3 (priority only, total silence, alarms only) is reported as `on`.

## Installation and invocation

```sh
adb push examples/godmode/focus-mode /data/local/tmp/focus-mode
adb shell
taku-plugin godmode install /data/local/tmp/focus-mode
taku-plugin godmode tools
taku-plugin godmode call-tool org.taku.focus-mode set_focus_mode '{"enabled":true}'
taku-plugin godmode call-tool org.taku.focus-mode get_focus_mode '{}'
taku-plugin godmode call-tool org.taku.focus-mode set_focus_mode '{"enabled":false}'
```

Remove it with `taku-plugin godmode remove org.taku.focus-mode`.

## Packaging

```sh
bash examples/godmode/focus-mode/build.sh /tmp/taku-focus-mode
```

## Manual checks

Run both checks from the repository root. The protocol test uses local stubs
for Android commands and leaves the device's Do Not Disturb setting unchanged.

```sh
node --test system/plugins/tests/focus-mode-manifest.mjs
python3 system/plugins/tests/focus-mode-test.py
```

## Not covered

- Only the on/off switch. It does not edit Do Not Disturb schedules, rules or
  allowed contacts.
- `cmd notification set_dnd` needs shell or system privileges, which the God
  Mode host provides. It is not expected to work from an ordinary app UID.
