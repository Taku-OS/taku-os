# Developer call protocol 0.1

Request: `{"protocol":"taku/0.1","type":"request","id":"req-1","method":"system.info","params":{}}`.

Success: `{"protocol":"taku/0.1","type":"response","id":"req-1","ok":true,"result":{}}`. Each method defines its own `result`.

Failure: `{"protocol":"taku/0.1","type":"response","id":"req-1","ok":false,"error":{"code":"PERMISSION_DENIED","message":"...","retryable":false}}`. The CLI prints one complete JSON document per run. Exit code 0 means success, and 1, 2 or other codes mean failure. The SDK throws `TakuError` on failure. If `device-report` partly fails, it keeps `errors` and exits non-zero.

`INVALID_REQUEST / INVALID_PARAMS / METHOD_NOT_FOUND / DEVICE_REQUIRED / INVALID_TRANSPORT / TRANSPORT_ERROR / TIMEOUT / INVALID_RESPONSE / PERMISSION_DENIED / UNSUPPORTED_PLATFORM / INVENTORY_UNAVAILABLE / EXTENSION_NOT_FOUND / CAPABILITY_NOT_DECLARED`. The code also emits `INTERNAL_ERROR` (any unexpected exception), `TRANSPORT_CLOSED` and `CONSUMER_BACKLOG` (audio bridge), `UNSUPPORTED_TRANSPORT`, `INVALID_EXTENSION` and `AUDIO_SESSION_FAILED`. Retry only when `retryable:true`. See [troubleshooting errors](#troubleshooting-errors) for real responses. Do not hide a permission error behind endless retries.

## Current methods

| Method | Input | Output | Entry point and limits |
| --- | --- | --- | --- |
| `methods.list` | `{}` | Array of the methods this repository implements | No device. Separate from the research capability list |
| `capabilities.list` | `{}` | The capability list as stored | Includes research, emulator and physical-device status. Not every listed capability is a callable method |
| `extensions.list` | `{}` | Registry array | Currently the trusted local `device-report` and [`screen-owner`](../examples/extensions/screen-owner/README.md) |
| `system.info` | `{}` | model/manufacturer/androidRelease/apiLevel/securityPatch/abi/buildType/selinux/callerUid strings | getprop, getenforce, id. Does not read unique device identifiers |
| `displays.status` | `{}` | displayIds:number[]; background:{displayId,active} or null | cmd display. `active` requires that the dynamic ID still exists |
| `tasks.status` | `{}` | tasks:{id,state}[]; source/includesPrompts/includesResults | The existing task service `state.json`. Needs root or system UID and a readable filesystem path |

The six methods above accept no parameters (`INVALID_PARAMS` otherwise). The six `audio.*` methods listed by `methods.list` validate their own parameters; see the [audio engine spec](audio-engine-spec.md). The SDK schema defines only the transport shape, and `core` validates business parameters. Android version support depends on the capability list and tested devices. These shell probes have been tested only on API 36 userdebug, so do not assume they behave the same on any stock phone.

For Android API detail, see the [API reference](https://docs.taku.ai/os/reference/).

## Troubleshooting errors

These are real responses from `node sdk/cli/taku.mjs` at commit `f4ef46d` on Ubuntu 24.04 and Node.js 24. Device cases ran against a stock Android 16 (API 36) x86_64 emulator, `emulator-5554`, whose adb shell is UID 2000. Run the no-device cases like this so a stray device setting is not inherited:

```sh
env -u TAKU_OS_TRANSPORT -u TAKU_OS_SERIAL node sdk/cli/taku.mjs call system.info
```

Every failure below printed a document like the first one and exited `1`. The other examples show only the `error` object. The `id` is always `cli` in CLI output.

```json
{
  "protocol": "taku/0.1",
  "type": "response",
  "id": "cli",
  "ok": false,
  "error": {
    "code": "DEVICE_REQUIRED",
    "message": "Provide Android transport",
    "retryable": false
  }
}
```

| Command | `error.code`, `message`, `retryable` | Cause and fix |
| --- | --- | --- |
| `call system.info` | `DEVICE_REQUIRED`, "Provide Android transport", `false` | `system.info`, `displays.status`, `tasks.status` and the `audio.*` methods need a device. Add `--transport adb --serial ID`, or use `methods.list`, `capabilities.list` or `extensions.list`, which run without one |
| `call system.info --transport adb` | `DEVICE_REQUIRED`, "Explicit --serial / TAKU_OS_SERIAL required", `false` | The adb transport never guesses a device. Pass `--serial ID` (see `adb devices`) or set `TAKU_OS_SERIAL`. The same message appears when only `TAKU_OS_TRANSPORT=adb` is set |
| `call system.info --transport adb --serial emulator-9999` | `TRANSPORT_ERROR`, "Android transport failed; verify explicit device, adb authorization and shell access", `true` | adb could not reach that serial. `adb devices` must list it as `device`, not `offline` or `unauthorized`. A wrong `--adb PATH` and `--transport device` without adb on `PATH` returned this same error, so the message does not say which of these it was |
| `call tasks.status --transport adb --serial emulator-5554` | `PERMISSION_DENIED`, "Task metadata requires root or system UID", `false` | The adb shell is UID 2000, and `tasks.status` reads the task service state file. Retrying will not help; this method needs a caller with root or system UID. `system.info` and `displays.status` succeeded on the same emulator |
| `call nope.method` | `METHOD_NOT_FOUND`, "Method is not implemented by current core", `false` | The method is not in `core/methods.json`. Run `call methods.list` for valid IDs |
| `call BadName` | `INVALID_REQUEST`, "Expected taku/0.1 request with id, method and object params", `false` | Method IDs are lowercase and dotted, such as `system.info`. `--params '[1]'` returns the same error, because params must be a JSON object |
| `call methods.list --params '{"x":1}'` | `INVALID_PARAMS`, "Current methods take no params", `false` | Only the `audio.*` methods take parameters. Remove `--params` |
| `call methods.list --bogus 1` | `INVALID_PARAMS`, "Use --transport adb\|device --serial ID --adb PATH", `false` | The CLI accepts only `--params`, `--transport`, `--serial` and `--adb`, each followed by a value. A flag with no value, such as a trailing `--transport`, returns the same error |
| `call methods.list --params '{bad'` | `INTERNAL_ERROR`, "Unexpected implementation failure", `false` | `--params` is not valid JSON. The CLI hides the parse error behind this generic code, so check the string with a JSON tool and quote it for your shell |
| `extension nope` | `EXTENSION_NOT_FOUND`, "Extension is not in checked-in registry", `false` | The ID is not in `spec/extensions.json`. Run `call extensions.list` |
| `taku.mjs` with no arguments | `INVALID_PARAMS`, "Usage: taku call METHOD \| taku extension ID [--transport adb --serial ID]", `false` | Start with `call` or `extension` |
| `call audio.session.open --transport adb --serial emulator-5554 --params '{}'` | `TRANSPORT_CLOSED`, "Android audio bridge disconnected", `true` | `pm list packages` shows no Taku package on the stock emulator, so the audio bridge is not there. Audio methods need Taku's audio engine on the device |

An extension run reports a missing device differently. `extension screen-owner` with no transport prints `"ok": true`, puts the failure under `result.errors`, and exits `1`:

```json
{
  "protocol": "taku/0.1",
  "type": "response",
  "id": "cli",
  "ok": true,
  "result": {
    "extension": "screen-owner",
    "input": {},
    "observations": {},
    "errors": {
      "displays.status": {
        "code": "DEVICE_REQUIRED",
        "message": "Provide Android transport",
        "retryable": false
      }
    },
    "verdict": "unknown",
    "displayId": null,
    "why": "Cannot read displays: DEVICE_REQUIRED Provide Android transport"
  }
}
```

Check the exit code or `result.errors`, not only `ok`. `device-report` behaves the same way. On the emulator it returned `system.info` and `displays.status` and put `tasks.status` under `errors` as `PERMISSION_DENIED`.

`CAPABILITY_NOT_DECLARED` is thrown when an extension calls a method that is not in its `capabilities` list in `spec/extensions.json`. Neither registered extension does, so there is no captured response. `extensions.list` shows the declared methods.

## Events

Reserved: `{"protocol":"taku/0.1","type":"event","event":"task.state.changed","timestamp":"ISO8601","requestId":"optional","data":{}}`. The schema defines the shape, but **subscriptions, ordering, cursor recovery and deduplication are not implemented**. `tasks.status` is a snapshot query, not a live event. Events would come only from the existing task service, with no second queue.

## Type-free JS example

```js
import {TakuClient} from '../sdk/client.mjs';
const client = new TakuClient({transport:'adb',serial:'emulator-5582'});
const device = await client.call('system.info');
```

Permissions come from the real transport: the process UID, SELinux and the approved ADB connection. An extension declaration in the protocol does not grant any Android permission. After a new extension is registered, its capabilities limit which SDK methods it can call. The current trusted-process model is not a sandbox.
