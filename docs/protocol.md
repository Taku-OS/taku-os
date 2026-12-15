# Developer call protocol 0.1

Request: `{"protocol":"taku/0.1","type":"request","id":"req-1","method":"system.info","params":{}}`.

Success: `{"protocol":"taku/0.1","type":"response","id":"req-1","ok":true,"result":{}}`. Each method defines its own `result`.

Failure: `{"protocol":"taku/0.1","type":"response","id":"req-1","ok":false,"error":{"code":"PERMISSION_DENIED","message":"...","retryable":false}}`. The CLI prints one complete JSON document per run. Exit code 0 means success, and 1, 2 or other codes mean failure. The SDK throws `TakuError` on failure. If `device-report` partly fails, it keeps `errors` and exits non-zero.

`INVALID_REQUEST / INVALID_PARAMS / METHOD_NOT_FOUND / DEVICE_REQUIRED / INVALID_TRANSPORT / TRANSPORT_ERROR / TIMEOUT / INVALID_RESPONSE / PERMISSION_DENIED / UNSUPPORTED_PLATFORM / INVENTORY_UNAVAILABLE / EXTENSION_NOT_FOUND / CAPABILITY_NOT_DECLARED`. Retry only when `retryable:true`. Do not hide a permission error behind endless retries.

## Current methods

[core/methods.json](../core/methods.json) registers 13 implemented methods: 3 metadata methods, 4 read-only device probes and 6 `audio.*` methods.

| Method | Mutates | Input | Output | Entry point and limits |
| --- | --- | --- | --- | --- |
| `methods.list` | `false` | `{}` | Array of the 13 methods this repository implements | No device. Separate from the research capability list |
| `capabilities.list` | `false` | `{}` | The capability list as stored | Includes research, emulator and physical-device status. Not every listed capability is a callable method |
| `extensions.list` | `false` | `{}` | Registry array | Currently the trusted local `device-report` and [`screen-owner`](../examples/extensions/screen-owner/README.md) |
| `system.info` | `false` | `{}` | model/manufacturer/androidRelease/apiLevel/securityPatch/abi/buildType/selinux/callerUid strings | getprop, getenforce, id. Does not read unique device identifiers |
| `displays.status` | `false` | `{}` | displayIds:number[]; background:{displayId,active} or null | cmd display. `active` requires that the dynamic ID still exists |
| `tasks.status` | `false` | `{}` | tasks:{id,state}[]; source/includesPrompts/includesResults | The existing task service `state.json`. Needs root or system UID and a readable filesystem path |
| `device.capabilities` | `false` | `{}` | `schema:"taku.device-capabilities/1"`; capabilities:{id,status,reason,source,detail}[] | See [device capabilities](device-capabilities.md). `status` is `available`, `degraded` or `unavailable`; `reason` is a stable code or null |
| `audio.capabilities` | `false` | `{purpose?, settingsScope?, language?}` | Available profiles, voices and readiness for the requested purpose/language | Authorized adb/device bridge and visible microphone host; native caller policy |
| `audio.session.open` | `true` | `{purpose?, settingsScope?, language?, profileId?, voiceId?, speed?, requestKey?, targetLanguage?, targetPackage?, output?, originalAudio?, outgoingProfileId?, outgoingVoiceId?, outgoingSpeed?, interruptible?}` | Opened audio session record including `sessionId` | Starts dictation, local reading (`SPEAK`) or experimental media/call translation; `MEDIA_TRANSLATE` and `CALL_TRANSLATE` require `targetPackage` |
| `audio.session.append` | `true` | `{sessionId, index, text}` | Updated speech queue/session state | Session owner, `SPEAK` only; `index` is a non-negative integer and `text` is 1–500 non-blank characters |
| `audio.session.finish` | `true` | `{sessionId}` | Finalized session state/transcript | Signals end of input for an open audio session (`sessionId` matches `^audio-[1-9][0-9]*$`) |
| `audio.session.close` | `true` | `{sessionId}` | Closed session state | Tears down an audio session and releases device audio resources |
| `audio.session.status` | `false` | `{sessionId}` | Current session state snapshot | Queries status of an existing audio session without mutating it |

### Parameter validation

The 7 metadata and device-probe methods (`methods.list`, `capabilities.list`, `extensions.list`, `system.info`, `displays.status`, `tasks.status`, `device.capabilities`) accept only `{}` and reject any extra parameter with `INVALID_PARAMS`. The 6 `audio.*` methods accept closed, purpose-specific parameter objects defined in [spec/audio.schema.json](../spec/audio.schema.json) and validated before transport in [core/audio-methods.mjs](../core/audio-methods.mjs):

- `purpose` defaults to `DICTATION` and allows `DICTATION`, `SPEAK`, `MEDIA_TRANSLATE` or `CALL_TRANSLATE`. `settingsScope: "assistant-entry"` is allowed only for `DICTATION` without `language` or `profileId` overrides.
- `interruptible` is a boolean valid only with `purpose: "SPEAK"`.
- `MEDIA_TRANSLATE` and `CALL_TRANSLATE` require a valid Android `targetPackage` and distinct source/target languages (`zh-CN`, `en-US`, `ja-JP`, `ko-KR`). `CALL_TRANSLATE` requires `output: "SPEECH"` and `originalAudio: "REPLACE"` and permits `outgoingProfileId`, `outgoingVoiceId` and `outgoingSpeed`.
- `audio.session.append`, `audio.session.finish`, `audio.session.close` and `audio.session.status` require `sessionId` matching `^audio-[1-9][0-9]*$`.

The SDK schema defines the transport envelope, and `core` validates business parameters before calling any device transport. Android version support depends on the capability list and tested devices. These shell probes have been tested only on API 36 userdebug, so do not assume they behave the same on any stock phone.

For Android API detail, see the [API reference](https://docs.taku.ai/os/reference/).

## CLI entry point (`sdk/cli/taku.mjs`)

| Command | Purpose |
| --- | --- |
| `node sdk/cli/taku.mjs call <method> [--params JSON] [--transport adb\|device --serial ID --adb PATH]` | Invoke any method from `core/methods.json` |
| `node sdk/cli/taku.mjs extension <id> [--params JSON] [--transport adb\|device --serial ID --adb PATH]` | Run a local extension registered in `spec/extensions.json` |
| `node sdk/cli/taku.mjs audio dictation [--params JSON] [--transport adb\|device --serial ID --adb PATH]` | Stream an interactive `DICTATION` audio session (`SIGINT` finishes cleanly) |
| `node sdk/cli/taku.mjs audio speak --params '{"text":"..."}' [--transport adb\|device --serial ID --adb PATH]` | Chunk and play text through a `SPEAK` audio session |

## Events

Reserved: `{"protocol":"taku/0.1","type":"event","event":"task.state.changed","timestamp":"ISO8601","requestId":"optional","data":{}}`. The schema defines the shape, but **subscriptions, ordering, cursor recovery and deduplication are not implemented**. `tasks.status` is a snapshot query, not a live event. Events would come only from the existing task service, with no second queue.

## Type-free JS example

```js
import {TakuClient} from '../sdk/client.mjs';
const client = new TakuClient({transport:'adb',serial:'emulator-5582'});
const device = await client.call('system.info');
```

Permissions come from the real transport: the process UID, SELinux and the approved ADB connection. An extension declaration in the protocol does not grant any Android permission. After a new extension is registered, its capabilities limit which SDK methods it can call. The current trusted-process model is not a sandbox.
