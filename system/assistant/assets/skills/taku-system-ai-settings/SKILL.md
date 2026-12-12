---
name: taku-system-ai-settings
description: Inspect and update Taku AI model routing and Taku Audio voice settings through their shared Android owners.
---

# Taku AI model settings

The Expo `/system-ai` page and Android content calls use the same backend settings owners.
Direct sections are `/system-ai?section=connection`, `account`, `usage`, `jev`, and `routing` (hand-edited model groups and scene bindings).
The background workspace entry opens `/workspaces`.

```sh
content call --uri content://org.agentos.assistant.open-access --method readSystemAi --arg '{}'
content call --uri content://org.agentos.assistant.open-access --method manageSystemAi --arg '{"operation":"setApp","app":"ime","enabled":false}'
content call --uri content://org.agentos.assistant.open-access --method manageSystemAi --arg '{"operation":"readConnection"}'
content call --uri content://org.agentos.assistant.open-access --method manageSystemAi --arg '{"operation":"selectConnection","mode":"openai","model":""}'
content call --uri content://org.agentos.assistant.open-access --method manageSystemAi --arg '{"operation":"readAccount"}'
content call --uri content://org.agentos.assistant.open-access --method manageSystemAi --arg '{"operation":"readLimits"}'
content call --uri content://org.agentos.assistant.open-access --method manageSystemAi --arg '{"operation":"readJev"}'
content call --uri content://org.agentos.assistant.open-access --method manageSystemAi --arg '{"operation":"setJev","enabled":false}'
content call --uri content://org.agentos.assistant.open-access --method manageSystemAi --arg '{"operation":"openFeature","feature":"audio"}'
```

`readSystemAi` returns `enabled`, `connected`, `assistantMode`, `assistantModel`,
`jevEnabled`, `models`, `groups`, `bindings`, `providers`, `apps`, `usage`,
`audioAvailable`, and `takuAccount`. `apps` contains `{id,name,enabled}` for each registered consumer.
`providers` contains `{name,configured}` without credentials. `usage` contains
`{consumer,model,at,elapsedMs,status,code}` for retained system AI calls.
`at` is epoch milliseconds. Requests, responses, images, and credentials are absent.
`audioAvailable` reports whether the Audio Engine service resolves, not whether
every voice model is ready.

`manageSystemAi` accepts exactly the fields for one operation.

| Operation | Required fields besides `operation` | Result |
| --- | --- | --- |
| `saveGroup` | `id` (`[A-Za-z0-9_-]{1,64}`), `name`, `members` (1–32 model ids in routing order), boolean `create` | `{group}`. `create:true` adds a group with `routing:"order"` and fails with `GROUP_EXISTS` if the id is taken; `create:false` replaces the name and members of an existing group or fails with `GROUP_NOT_FOUND`. Member ids are stored as typed, without a catalog check. Bad input returns `INVALID_GROUP` or `INVALID_MEMBERS`. |
| `bindScene` | `scene` (`[A-Za-z0-9_.-]{1,128}`), `group` id | Binds any scene id to an existing group. A built-in scene behaves exactly like `bindSystemAi` and returns its undo receipt; any other scene returns `{scene,binding}` without a compatibility check. |
| `unbindScene` | `scene` | `{scene}`. Removes an added scene's binding. A built-in scene returns `INVALID_SCENE` and an unbound one `SCENE_NOT_FOUND`. |
| `setApp` | `app` from `readSystemAi.apps[].id`, boolean `enabled` | `{app,enabled}`. Uses the system AI broker's existing app policy. |
| `readConnection` | None. | `{mode,model,models,running,message,version}` from the current broker. Reconciles composer options with the selected connection. |
| `selectConnection` | `mode`, `model` | The selected connection. `openai` requires an empty model. `magpie` requires an ID from `readConnection.models`. The broker rejects switching while tasks run or remain queued. |
| `readAccount` | None. | `{connected,type,planType,requiresOpenaiAuth}`. A service failure returns an error, not a disconnected account. |
| `readLimits` | None. | `limits` and `usage` arrays of `{key,label,value}`. Each array projects supported limit or usage fields. An unavailable request has `limitsError` or `usageError` instead. |
| `readJev` | None. | The existing Jev catalog with `models`, `selected`, and `enabled`. Runs the existing legacy credential and model migration before reading. |
| `setJev` | Boolean `enabled` | `{enabled}`. Enabling requires the selected scene model to remain in the decision catalog. |
| `testJev` | None. | `{connected:true}` after the existing synthetic text test completes. This consumes model quota and is not idempotent. It captures no screen. |
| `openFeature` | `feature` equal to `audio`, `ime`, or `memory` | Opens the owning app's existing settings entry. Returns an empty object after Android accepts the launch. |
| `setAssistScreenshots` | Boolean `enabled` | Updates Android `Settings.Secure` key `assist_screenshot_enabled` for the current user. `readSystemAi` returns `assistScreenshotsEnabled`. |

The `readAccount` projection excludes email addresses, tokens, authorization URLs, and
device codes. A pending sign-in's device code and official authorization page are
read through `accounts/read` in the installed open-access guide. Limits include returned percentage use, window duration, reset time,
credit state, token counts, and supported cost fields. `resetsAt` uses epoch seconds.
Absent upstream fields stay absent. An empty array means that upstream returned no
supported metrics. It does not mean zero usage or unlimited quota. The installed
open-access guide also documents the existing `account/usage/read` and
`account/rateLimits/read` methods for their full runtime responses.

Unknown fields, wrong JSON types, missing values, and control characters fail
before a mutation. Strings are at most 512 characters. Errors include
`INVALID_ARGUMENT`, `INVALID_CONNECTION`, `APP_NOT_FOUND`, `INVALID_FEATURE`,
`FEATURE_UNAVAILABLE`, and `UNSUPPORTED_OPERATION`, plus the owning service's
validation errors. Public calls also retain the runtime's user and unlock checks.
After a failed or interrupted write, read the current state before retrying.
Setting the same app or Jev value converges to the same preference. Opening a
feature or testing a connection performs the action on each call.

Model routing resides in the single `Settings.Global` value
`taku_system_ai_config`. The legacy `taku_magpie_groups`,
`taku_magpie_scene_bindings`, `taku_magpie_providers`, and `taku_magpie_models`
keys are migration sources and are removed after the unified value is published.

```sh
settings get global taku_system_ai_config
```

`groups` is an array of `{id,name,members,routing}`. `scenes` maps scene IDs to
`group/<id>`. Other fields include `providers`, `models`, `version`, `updated_at`,
and `updated_by`. Common scenes are `assistant`, `jev`, `memory.text`, `ime.vision`,
`screen`, and app-specific scenes. `group/taku-memory-jev` is the independent
Memory group. Select IDs from the actual catalog. Missing models remain visible
as unavailable and are not silently replaced.

Magpie management owns provider credentials and routing configuration. The Expo
page opens it in TakuAgent's console screen, never in a browser. ChatGPT sign-in and OpenRouter keys are
handled on the same Expo page, under `/system-ai?section=account`, through the
`accounts/*` methods in the installed open-access guide. `manageSystemAi` does not
accept secrets.
Do not place credentials in Global Settings. A direct `settings put global
taku_system_ai_config 'JSON'` replaces the entire object and requires Android
Settings permission. Preserve unrelated fields and avoid concurrent writes.
The Settings provider does not offer compare-and-swap.

## Chat appearance

Taku AI settings → **Chat appearance** chooses the chat assistant's background: **Dark** (the
default, Figma 300:661: 92 % black over a moderate blur of what lies behind the chat) or **Light**
(a 24 % white tint over a stronger blur, dark text). It applies to the chat, its Taku Home page and
the window behind them, at once and for the current Android user. The GUI and Agents share one
value, `Settings.Secure` `taku_chat_appearance`:

```sh
settings get secure taku_chat_appearance          # dark | light; null (never set) reads as dark
settings put secure taku_chat_appearance light    # the open chat switches at once
settings put secure taku_chat_appearance dark
settings delete secure taku_chat_appearance       # back to the default, dark
```

Any other value reads as `dark`. The settings page writes the same key; if Android refuses the
write it says so and keeps the previous appearance. Where the device cannot blur (battery saver, no
GPU blur) the window shows an opaque fallback instead: `#121212` for Dark, `#E3E3E3` for Light.


## Taku Account (Taku Credits fallback)

The built-in `taku-credits` provider is a secondary fallback channel for already-registered `taku.ai` users to spend Taku Credits. Configured BYOK providers and personal subscriptions (such as ChatGPT subscription) retain strictly higher priority. Signing in or out of Taku Credits never overwrites existing BYOK keys, ChatGPT connection mode, or Taku Audio voice settings.

Non-secret account status is mirrored in `Settings.Global` (updated by the same `TakuAuthManager` owner as the Taku Credits UI):

```sh
settings get global taku_account_state
```

`taku_account_state` contains sanitized JSON only (`authState`, `userUnlocked`, `providerId`, `providerRegistered`, `transientOffline`, `priorityHint`, `email`, `creditsBalance`, `creditsUpdatedAt`). Access tokens, refresh tokens, passwords, Keystore keys, and local relay tokens never enter Settings, command logs, or responses.

The Taku AI page is the only GUI for this account: open **Taku AI → Accounts and model services**
(`/system-ai?section=account`, or the **Taku Credits** row under **Account and connection**). Its Taku
Credits card signs in with Google or email, shows the balance, refreshes and signs out through the same
native `TakuAuthManager` authority as the methods below.

All account actions are available via `content://org.agentos.assistant.open-access` (with `taku.control` required for `taku_account/status`, `taku.root` required for mutating methods, and the primary Android user guard). Signing in (`login_password`, `login_oauth_start`) and signing out change whose Taku Credits the device spends, so, like `jev/connect`, they accept only trusted callers (root, system, shell, platform-signed) whatever the Permission Center grants; other apps get `PERMISSION_DENIED`.

```sh
content call --uri content://org.agentos.assistant.open-access --method taku_account/status
content call --uri content://org.agentos.assistant.open-access --method taku_account/login_password --arg '{"email":"user@example.com","password":"..."}'
content call --uri content://org.agentos.assistant.open-access --method taku_account/login_oauth_start --arg '{"launchBrowser":true}'
content call --uri content://org.agentos.assistant.open-access --method taku_account/cancel_oauth
content call --uri content://org.agentos.assistant.open-access --method taku_account/refresh
content call --uri content://org.agentos.assistant.open-access --method taku_account/logout
content call --uri content://org.agentos.assistant.open-access --method taku_account/clear_expired
```

Underscore aliases (`taku_account_status`, `taku_account_login_password`, `taku_account_login_oauth_start`, `taku_account_cancel_oauth`, `taku_account_refresh`, `taku_account_logout`, `taku_account_clear_expired`) are also accepted. Shell/root callers may alternatively supply `"passwordFile"` instead of `"password"` on `taku_account/login_password` to avoid exposing credentials in command arguments. Only a regular file of at most 4096 bytes is read (trailing newlines are dropped); a missing, unreadable, special (for example `/dev/zero`) or larger file returns `ERR_INVALID_ARGUMENT`. Because `org.agentos.assistant` runs as `system_app` (UID 1000), `/data/local/tmp` (`shell_data_file`) is denied by SELinux, so place `passwordFile` in an app-readable location (for example `/data/user/0/org.agentos.assistant/cache/` with matching label) or pass `"password"` directly. Unknown keys return `UNSUPPORTED_PARAMETER`.

| Method | Parameters | Response (`Bundle.result` `ok:true`) | Error codes |
| --- | --- | --- | --- |
| `taku_account/status` | None | Sanitized `TakuAccountState` JSON | `PERMISSION_DENIED`, `ERR_USER_LOCKED` |
| `taku_account/login_password` | `email`, `password` (or `passwordFile` for root/shell) | Verified `TakuAccountState` JSON (`signed_in`) | `PERMISSION_DENIED`, `ERR_USER_LOCKED`, `ERR_INVALID_ARGUMENT`, `ERR_INVALID_CREDENTIALS`, `ERR_TRANSIENT_OFFLINE` |
| `taku_account/login_oauth_start` | Optional `redirectUri` (`redirect_uri`), optional boolean `launchBrowser` | `{authState:"oauth_pending", authorizeUrl, redirectUri, browserLaunched?}` | `PERMISSION_DENIED`, `ERR_USER_LOCKED`, `ERR_ALREADY_SIGNED_IN`, `ERR_INVALID_REDIRECT_URI`, `ERR_INVALID_ARGUMENT` |
| `taku_account/cancel_oauth` | None | `TakuAccountState`; a pending Google sign-in returns to `signed_out`, any other state is unchanged | `PERMISSION_DENIED`, `ERR_USER_LOCKED` |
| `taku_account/refresh` | None | Refreshed `TakuAccountState` with `creditsBalance` | `PERMISSION_DENIED`, `ERR_USER_LOCKED`, `ERR_NOT_SIGNED_IN`, `ERR_TRANSIENT_OFFLINE`, `ERR_TOKEN_EXPIRED` |
| `taku_account/logout` | None | Cleared `TakuAccountState` (`signed_out`, `providerRegistered:false`) | `PERMISSION_DENIED`, `ERR_USER_LOCKED` |
| `taku_account/clear_expired` | None | `TakuAccountState`; `expired` returns to `signed_out` so a new sign-in can start, any other state is unchanged | `PERMISSION_DENIED`, `ERR_USER_LOCKED` |

`providerRegistered` reports whether the broker has confirmed the `taku-credits` provider for the current session. Right after a sign-in it can briefly be `false` while the broker or Magpie is starting; the assistant retries the registration on the next unlock and each time the broker starts its observer service (about once a minute). A sign-out takes effect immediately even if the broker is down, and the provider is removed on the same retry. A stored session that can no longer be decrypted (for example after a Keystore reset) is deleted and reported as `expired`.

Limitations and upstream boundary:
- Google OAuth (`taku_account/login_oauth_start`) generates the PKCE authorization URL and optionally opens the system browser; completing third-party Google sign-in and consent remains interactive in the browser and redirects back to `taku-account://auth/callback`, which opens the Taku AI account page. All other operations (`status`, `login_password`, `cancel_oauth`, `refresh`, `logout`, `clear_expired`) execute end-to-end without GUI interaction.
- On-device UI and Agent APIs are login-only (no signup or password reset flows); use an existing `taku.ai` account.

## Taku Audio settings

Open `org.agentos.audio/.AudioHomeActivity` for the Taku Audio app. It owns the
voice switch, Live Talk provider and keys, default fal translation model,
local reading preferences, and links to video translation, call translation,
and audio status. Opening it starts no recording or inference. OpenRouter
keys and global AI remain in Taku AI.

Use the same root settings owner as the Audio GUI through standard device-local
content calls. No private socket access is needed.

The provider is exported, and it checks the caller of every call itself. Root,
system, shell (UID 0, 1000, 2000), Taku Audio and platform-signed components may
use every command. Any other app needs a `taku.control` grant from App
Permission Center (`content://org.agentos.assistant.permissions`) and gets
`PERMISSION_DENIED` without it. Even with the grant, an app cannot save or remove
a key or the robot token (`saveFalKey`, `removeFalKey`, `saveLiveKey`,
`removeLiveKey`, `saveMossKey`, `removeMossKey`, `saveRobotToken`,
`removeRobotToken`) and cannot change the robot gateway address; those also
return `PERMISSION_DENIED`. With the grant it can read, select the Live Talk
provider and translation model, and change voice policy, standby, wake, reading
and dictation settings. Reads return only masked key status. The runtime
credential channel stays private.

```sh
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"read"}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"setAudioEnabled","enabled":false}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"configureReading","language":"en-US","voiceId":"en-US-local-0","speed":1.0}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"resetReading","language":"en-US"}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"configureDictation","scope":"assistant-entry","primaryProfileId":"zipformer","fallbackProfileId":null,"language":"system"}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"resetDictation","scope":"assistant-entry"}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"selectLiveProvider","profileId":"gemini-live"}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"saveLiveKey","key":"GEMINI_API_KEY"}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"removeLiveKey"}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"saveMossKey","key":"MOSS_API_KEY"}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"removeMossKey"}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"configureLiveRobot","enabled":true,"endpoint":"http://192.168.1.20:8785","fps":4}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"saveRobotToken","key":"ROBOT_GATEWAY_TOKEN"}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"removeRobotToken"}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"removeFalKey"}'
```

Each `arg` is a JSON object with exactly the fields for its action.

Live Talk and always-on wake keep a durable transition log in the Audio Engine.
It survives the engine process stopping or being killed:

```sh
content call --uri content://org.agentos.audio.open-access --method live --arg transitions
```

The result is `{transitions:[...],lastEndReason,wake:{armed,state}}`. Each
transition is `{at,subject,state,aspect?,reason?,session?}` with `at` in epoch
milliseconds; the newest 200 are kept. `subject` is `engine` (`started`,
`stopped` with reason `idle` or `wake_armed`), `wake` (the always-on wake
states, such as `listening`, `paused`, `off`) or `live` (`opened` with reason
`wake` or `request`, connection phases under `aspect:"connection"`, standby
states under `aspect:"standby"`, audio device switches under `aspect:"route"`
with the device kind as `state`, such as `speaker`, `bluetooth_sco` or
`usb_headset`, and reason `device_added`, `device_removed` or
`platform_changed`, and `ended` with the session's end reason such as
`NETWORK_FAILED`, or `AUDIO_ROUTE_UNAVAILABLE` when no usable audio device was
left). `lastEndReason` is the newest `live` `ended` entry, or
null. Only state names and reasons are recorded, never transcripts, audio or
keys. `wake` reports the running engine's current state; after the engine was
stopped it reads `armed:false`, `state:"off"`. `wake` transitions also include
`restored` (an armed listener came back after the engine process died) and
`rearm_required` with reason `reboot`. `subject:"ear"` entries follow one wake
word into Live Talk, keyed by `session`: `hit`, `attached` (Taku Agent took the
session), `upgraded` with the time from wake word to connected as reason (such
as `850ms`), `upgrade_failed` with the end code, and `attach_failed`. The same
caller rule as `settings` applies: trusted system callers, or apps granted
`taku.control`.

```sh
content call --uri content://org.agentos.audio.open-access --method live --arg ear
```

The result is `{wake:{armed,state},ear:{...}}` with the wake front-end counters
of the running engine process (reset when it restarts): `source`
(`always_on` or `cold_standby`), `capture` (`starts`, `failures`,
`droppedWindows` when inference fell behind, `queueHighWater`,
`recordOverruns` when the record buffer overflowed), `vad` (`windows`,
`speechWindows`), `keyword` (`windows` decoded, `hits`, `misses`,
`slowDecodes`), `wake` (`hits`, `upgrades`, `upgradeFailures`,
`attachFailures`, `lastUpgradeMs`, `lastHitAt`), `lastFailure` and
`failureCodes`. Counts and timings only, never audio or which words were said.

| Action | Required fields besides `action` |
| --- | --- |
| `read` | None. |
| `saveFalKey` | `key`, one string containing a complete fal API Key. |
| `removeFalKey` | None. |
| `selectFalModel` | `model`, a string ID from the latest returned `fal.models`. |
| `selectLiveProvider` | `profileId`: `moss-live`, `fal-grok`, or `gemini-live`. |
| `saveLiveKey` | `key`, one string containing a Google Gemini API key. |
| `removeLiveKey` | None. Removes only the Gemini key. |
| `saveMossKey` | `key`, one string containing a MOSS-Live API key. |
| `removeMossKey` | None. Removes only the MOSS-Live key. |
| `configureLiveRobot` | Any one, two or all three of `enabled` (boolean), `endpoint` (string) and `fps` (integer 1–5); a field left out keeps its saved value. An `endpoint` that differs from the saved address is for trusted callers only. See Live Talk camera and robot remote control below. |
| `saveRobotToken` | `key`, one string containing the robot gateway's bearer token (1–256 printable ASCII characters, no commas, not trimmed). Trusted callers only. |
| `removeRobotToken` | None. Removes only the robot gateway token. Trusted callers only. |
| `configureLiveStandby` | Any one or more of `enabled`, `lockScreenWakeEnabled` (booleans), `hotTimeoutSec` (integer 5–120) and `coldTimeoutSec` (integer 15–600); a field left out keeps its saved value. |
| `configureWake` | Any one or more of `alwaysOnWake` (boolean), `wakeMode` (`keyword` or `speech`; `speech` applies to cold standby only) and `keywords` (a unique nonempty subset of `["Hey Taku","嘿 Taku"]`); a field left out keeps its saved value, and `keywords`, when sent, replaces the whole list. |
| `wakeControl` | `mode`: `pause` or `resume` for an armed always-on listener. |
| `setAudioEnabled` | `enabled`, a JSON boolean. |
| `configureReading` | `language`, `voiceId`, and `speed`. |
| `resetReading` | `language`. |
| `configureDictation` | `scope:"assistant-entry"`, `primaryProfileId`, `fallbackProfileId`, and `language`. |
| `resetDictation` | `scope:"assistant-entry"`. |

The shared root validator accepts `zh-CN` and `en-US`. It accepts `voiceId` as
the language followed by `-local-` and one to three digits. The GUI offers its
narrower shipped VoiceCatalog choices. Use a voice available on that page.
`speed` is a finite JSON number from 0.5 through 2.0. Reset removes only the
selected language's override. Missing fields (except in the three patch actions
below), extra fields, unknown actions, wrong JSON types, invalid voices, and
invalid values fail before any write.
The API cannot select arbitrary operations, providers, files, or runtime sessions.

`configureLiveStandby` and `configureWake` are patches, like
`configureLiveRobot`. Send only the field you are changing; sending back the
others from an earlier read can undo a change made on the Taku Audio page in
between. A field left out keeps its saved value, or the default a read reports
when nothing is saved. The merged value is validated as a whole and saved in one
step. A command with none of its fields is `INVALID_ARGUMENT`:

```sh
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"configureLiveStandby","lockScreenWakeEnabled":false}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"configureWake","alwaysOnWake":false}'
```

Always-on wake (`configureWake` with `alwaysOnWake:true`) starts microphone
listening, so it has preconditions the other actions do not. The phone must be
unlocked with the screen on (otherwise `DEVICE_LOCKED`), and Taku Audio must hold
the microphone permission with notifications enabled (otherwise
`PERMISSION_DENIED`). Arming a listener that is not already running also needs
Taku Audio's settings page to be visible, because Android grants background
microphone access only from the foreground; otherwise it fails with
`FOREGROUND_REQUIRED`, and the user turns it on in Taku Audio. Changing `wakeMode`
or `keywords` of an armed listener needs no visible page (it still must be
unlocked, with both permissions), and `alwaysOnWake:false` always works. A refused
enable keeps the previous wake settings. `wakeControl` works only on an
armed listener; otherwise it fails with `WAKE_NOT_ARMED`.

`live.standby.alwaysOnWake` is only the saved preference. Read the actual state
from `live.standby.alwaysOnState`: `listening`; `paused` (the user paused it; this
holds for the rest of the boot, even if the Audio Engine process restarts, until
`wakeControl` `resume`); `rearm_required` (the preference is on but the listener
is not armed, as after a reboot: the phone shows one reminder notification, and
the user turns it on again in Taku Audio); `off`; a temporary yield (`call`,
`media`, `battery`, `locked`, `audio_busy`) that resumes by itself; or a reason it
cannot listen (`permission_unavailable`, `configuration_unavailable`, `disabled`,
`provider_unavailable`, `aec_unavailable`, `model_unavailable`, `capture_failed`,
`foreground_unavailable`). An armed listener that is not paused comes back by
itself if the Audio Engine process is killed or restarted.

`Bundle.result` contains `{ok:true,result:Snapshot}` on success. The snapshot has
`enabled`, `audioEnabled`, `systemRevision`, `audioRevision`, `reading`, `fal`, `live`,
and `dictation`.
`reading` maps language IDs to `{voiceId,speed}`. `fal` contains `configured`,
`masked`, `model`, `models` with `{id,name}` entries, `realtimeAvailable:false`, and
`error`, which is null, `KEY_UNREADABLE`, or `MODEL_UNREADABLE`. `masked` is null
when no readable key exists. The fal, Gemini and MOSS key setters trim whitespace at the ends,
require 1 through 4096 characters, and reject internal whitespace, control
characters, and commas. Reading or saving settings makes no provider validation
call and does not require OpenRouter or a model catalog refresh. Key replacement
and removal retain the selected model. Model selection requires a readable fal key.

`live.profileId` is the selected Live Talk provider: `moss-live` (MOSS-Live by MOSI),
`fal-grok` (Grok Voice via fal), or `gemini-live` (Google Gemini Live). Until one is
selected, a new device or one with a MOSS key uses `moss-live`; a device that already
has a fal key keeps `fal-grok`, and one with only a Gemini key keeps `gemini-live`.
The first key save stores that default. `live.gemini` and `live.moss` report
`configured`, `masked`, and `error` for the separate Gemini and MOSS-Live keys. `masked` is null without a readable key. `error` is null or `KEY_UNREADABLE`.
`live.configured` reports whether the selected provider has a saved, readable key.
`live.providers` is a read-only table of what each Live Talk provider supports, keyed
by profile id. Each row is
`{"camera":bool,"screen":bool,"robot":bool,"videoTransport":"none|encoded_stream|jpeg_frames","maxCameraFps":int,"standby":bool,"engineReconnect":bool,"silentContext":bool}`.
The Audio Engine, the Taku Audio page and Live Talk decide by this table. No action
changes it.

| Profile | `camera` | `screen` | `robot` | `videoTransport` | `maxCameraFps` | `standby` | `engineReconnect` | `silentContext` |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| `fal-grok` | false | false | false | `none` | 5 | false | false | false |
| `gemini-live` | true | true | true | `jpeg_frames` | 1 | false | false | false |
| `moss-live` | true | true | true | `encoded_stream` | 5 | true | true | true |

`camera` and `screen` are the video sources the provider accepts, and `robot` says
whether robot mode runs with it. `videoTransport` is `encoded_stream` (an H.264 or
VP8 stream) or `jpeg_frames` (single JPEG pictures). `maxCameraFps` is the most
camera pictures per second the provider takes in. `standby` covers hot and cold
standby and the always-on wake word. `engineReconnect` means the Audio Engine
replaces a lost connection itself. `silentContext` means the provider takes a
context note during the conversation without a turn. `audio.capabilities` carries
the same object as `live.providers`, and its `live.video.providers` lists the
providers with a video source (`["gemini-live","moss-live"]`).
The Audio Engine checks provider authorization and applies voice policy at session open.
ROM builds pre-grant `RECORD_AUDIO` and `POST_NOTIFICATIONS` to `org.agentos.audio`
(`fixed="false"`), and `audio.capabilities` reports `CAPTURE_VIDEO_OUTPUT` alongside
microphone permissions. Never pass API keys via `adb shell content call` on
shared logs; configure keys through Taku Audio settings (`org.agentos.audio/.AudioHomeActivity`).

### Live Talk camera and robot remote control

With MOSS-Live or Gemini Live, Live Talk can send the phone's back camera instead
of the screen and drive a MOZI robot through its HTTP gateway. `live.providers`
(above) says which provider supports the camera, the screen and robot mode. Taku
Audio's page and these commands build the same settings commands, so the
validation is the same.

```sh
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"selectLiveProvider","profileId":"gemini-live"}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"selectLiveProvider","profileId":"moss-live"}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"read"}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"configureLiveRobot","enabled":true,"endpoint":"http://192.168.1.20:8785","fps":4}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"configureLiveRobot","enabled":false}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"configureLiveRobot","fps":2}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"configureLiveRobot","endpoint":"http://192.168.1.20:8785"}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"configureLiveRobot","enabled":false,"endpoint":""}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"saveRobotToken","key":"ROBOT_GATEWAY_TOKEN"}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"removeRobotToken"}'
content call --uri content://org.agentos.audio.open-access --method robot --arg status
content call --uri content://org.agentos.audio.open-access --method robot --arg stop
content call --uri content://org.agentos.agent.home-assistant --method assistant/live-get
content call --uri content://org.agentos.agent.home-assistant --method assistant/live-set-video --arg '{"sessionId":"SESSION_ID","source":"camera"}'
content call --uri content://org.agentos.agent.home-assistant --method assistant/live-robot-stop
```

`live.robot` in the snapshot is `{enabled, endpoint, tokenConfigured, tokenMasked, fps}`,
by default `false`, `""`, `false`, null and 4. `configureLiveRobot` is a patch:
it takes any one, two or all three of `enabled`, `endpoint` and `fps`, and a
field left out keeps its saved value. Send only the field you are changing;
sending back the others from an earlier read can undo a change made on the Taku
Audio page in between. The merged value is validated as a whole and saved in one
step. A command with none of the three fields is `INVALID_ARGUMENT`:

| Field | Rule |
| --- | --- |
| `enabled` | JSON boolean. `true` returns `INVALID_ARGUMENT` while the address, sent or saved, is empty; so does clearing the address while robot control stays on. |
| `endpoint` | `http://` or `https://`, a host (DNS name, IPv4 address or bracketed IPv6 address) and an optional port (1–65535); at most 200 printable ASCII characters without spaces; `""` clears it. A path other than a single trailing `/`, a query, a fragment or a `user@` part is refused. Plain `http` only for loopback (`127.0.0.0/8`, `localhost`, `[::1]`), `10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`, link-local (`169.254.0.0/16`, `[fe80::…]`) and `.local` names; `https` for any host. Saved and returned in canonical form: scheme and host in lower case, the trailing `/` dropped. |
| `fps` | JSON integer 1–5: camera frames per second sent in robot mode. A provider sends at most its `maxCameraFps`. |

`saveRobotToken` takes the bearer token the gateway prints at startup: 1 through
256 printable ASCII characters (`0x21`–`0x7E`) without commas. It is not trimmed,
so a space or line break at either end returns `INVALID_ARGUMENT`. The token is
write-only. A read returns `tokenConfigured` and `tokenMasked`: `"•••• "` plus the
last four characters for a token longer than eight characters, `"••••"` alone
for a shorter one, null without a readable token. No command returns the token,
and it is kept out of snapshots, logs and error messages. It is stored in the
private root credential store beside the voice keys; the address, switch and
`fps` are stored with the other audio settings. Saving or removing the token
leaves those three unchanged. A refused command saves nothing.

Robot mode runs only when `enabled` is true, `endpoint` is nonempty,
`tokenConfigured` is true and the selected provider's `robot` capability
(`live.providers[live.profileId].robot`) is true: today `moss-live` and
`gemini-live`. `live.robot` belongs to the phone, not to a provider. Switching
between `moss-live` and `gemini-live` with `selectLiveProvider` keeps the
address, the token, `fps` and `enabled`, so nothing has to be entered again. A
changed setting reaches the Audio Engine through the same settings subscription
as the other voice settings and applies to the next Live Talk session. A running robot
session stops the robot and ends its robot mode when robot control is turned
off, a Live provider without the `robot` capability is selected, the address
changes, or the token is saved or removed.

With Gemini Live the camera sends at most 1 picture per second (`maxCameraFps`),
whatever `fps` says, a plain conversation opens without video, and standby and
the always-on wake word are not available (`UNSUPPORTED_PROFILE`). Gemini Live
video and robot control pass host tests against fakes and a scripted gateway.
They have not been run on a real phone or against the real Gemini provider; the
MOSS-Live path was run on a Pixel 9.

Method `robot` with `status` returns `{ok:true,result:{state,reason,endpoint,enabled}}`.
`state` is `off` (`reason` `ROBOT_DISABLED` or `ROBOT_NOT_CONFIGURED`) when robot
mode cannot run, else the link state `connecting`, `ready`, `moving`, `fallen`,
`stopped`, `unreachable` or `unauthorized`, with `reason` `""` or a code from the
table. `stop` sends the gateway's stop now (up to three tries, 250 ms apart) and
returns `{ok:true,result:{action:"stop",state}}` once the gateway confirmed it;
there `state` is the gateway's robot state object (`mozi_mode`, `is_moving`,
`fallen`, `active_motion`, `active_gesture`, `vision_only`, `nav_status`, as
sent) or null. An unconfirmed stop is `{ok:false,code,message}`. Agents have no
command that moves the robot: the gateway's motion routes, `gesture` included,
are called only by the Audio Engine for the model.

`assistant/live-robot-stop` is the same emergency stop through Taku Agent.
`sessionId` is optional. Success adds `result.robotStop` as `{ok:true,via,state}`:
`via` is `session` (the open Live Talk session sent the stop; `state` is null and
the outcome follows in `result.liveTalk.robot`) or `provider` (Taku Audio's
`robot stop` confirmed it; `state` is the gateway state object). A failure
carries the `robot stop` code or `ENGINE_UNAVAILABLE`. `assistant/live-get`
reports `result.liveTalk.robot` as `{state,reason,motion}` or null, plus
`robotMode`, `robotStopError` and `cameraEpoch`. `result.liveTalk.videoSources`
lists the sources the session's provider accepts, in the order `screen`,
`camera`; it is always present, and `[]` for a provider without video or before
the provider is known. `assistant/live-set-video`
accepts `source` `none`, `screen` or `camera`; `screen` and `camera` need an
awake, unlocked phone (`DEVICE_LOCKED`), and a source the provider does not
accept fails with `VIDEO_UNSUPPORTED`. See "Live Talk camera and robot remote
control" in [Taku open access](../taku-open-access/SKILL.md) for the state
table, the session fields and what to do after each code.

| Code | Meaning |
| --- | --- |
| `ROBOT_DISABLED` | `live.robot.enabled` is false, or the selected Live provider's `robot` capability is false (today `fal-grok`). |
| `ROBOT_NOT_CONFIGURED` | The gateway address is empty, or no token can be read (none saved, unreadable, or Voice AI is switched off). |
| `ROBOT_UNREACHABLE` | The gateway did not answer usably: connection failure, timeout, a 5xx reply, or a stop that is still unconfirmed. |
| `ROBOT_UNAUTHORIZED` | The gateway refused the token (401 or 403). The token it printed at startup has to be saved again. |
| `ROBOT_STOPPED` | A stop ended or pre-empted the motion, or the user's stop still holds until the user gives a new instruction. |
| `ROBOT_NOT_READY` | The robot cannot move now, for example fallen, disarmed or in emergency stop. |
| `ROBOT_REJECTED` | The gateway or the phone refused the request (other 4xx, or an argument out of range). |
| `CAMERA_UNAVAILABLE` | The camera cannot be opened, or a robot motion was refused because the camera picture is not being sent. |
| `ENGINE_UNAVAILABLE` | `assistant/live-robot-stop` only: Taku Audio did not answer. |
| `PERMISSION_DENIED` | The caller lacks the grant, or an app tried to save or remove the token or to change the address. |
| `INVALID_ARGUMENT` | A field is missing, extra, of the wrong type or out of range; nothing was saved. |

UID 0, 1000 and 2000 and platform-signed components call these directly. A
third-party app (UID 10000 or higher without the platform signature) needs a
`taku.control` grant from App Permission Center
(`content://org.agentos.assistant.permissions`, default `deny`) for `read`,
`robot` `status` / `stop` and for a `configureLiveRobot` that has no `endpoint`
or repeats the saved address, changing only `enabled` or `fps`. It always gets
`PERMISSION_DENIED` for `saveRobotToken`, `removeRobotToken` and a
`configureLiveRobot` whose `endpoint` sets, changes or clears the saved address,
because the address decides where the token is sent. `assistant/live-robot-stop` needs `taku.control`; `assistant/live-get`,
`assistant/live-set-video` and the other `assistant/live-*` actions need
`taku.root`.

Not available: reading the token back; the camera viewfinder (method `preview`
needs an `android.view.Surface` in its extras, which `content call` cannot pass,
and it is limited to trusted callers); the camera frames;
robot pose, obstacle or range data; and direct robot motion commands, which only
the Live Talk model issues.

You can select any provider before saving its key. The selection applies to
the next Live Talk open, including reconnect. Live Talk has no automatic provider
fallback. Grok uses the fal key shared by translation and cloud dictation.
`fal.model` applies to translation. Removing a key ends sessions that depend
on that key. Saving and removing keys preserve the Live Talk provider selection.

`dictation.assistant-entry` contains the saved desktop recognition preference and
its Engine-derived status. `primaryProfileId` is `zipformer` or `fal-whisper`.
`fallbackProfileId` must be present and is null or the other profile. `language`
is `system`, `zh-CN`, or `en-US`. A cloud primary or fallback requires an existing
readable fal Key. These commands make no online authentication or inference call.
Defaults are local Zipformer, system language, and no fallback. Reset removes
only this scope and preserves keys, reading and translation settings.

The view also returns `resolvedLanguage`, `isDefault`, `error`, and `backends`.
Backend rows report static availability, `unavailableReasons`, supported
languages, `processing`, `maxCaptureMs`, and `drainTimeoutMs`. A missing scope
uses defaults without saving or advancing the revision. Malformed settings
report `SETTINGS_UNREADABLE` instead of pretending to be defaults. An unsupported
system language reports `UNSUPPORTED_LANGUAGE`; the Taku Audio app locale does
not choose the recognition language.

The desktop hold gesture, desktop microphone, and Live Talk use this scope.
The full-chat microphone reads the saved language from this scope and uses local Zipformer.
An active recording keeps its selected settings. The next recording uses the
latest preference. Static fallback may select the saved alternate once before
capture for missing local models, unsupported backend language, or an absent
fal credential. It never bypasses voice policy, permissions or resource use,
and never replays a failed recording. A cloud fallback can upload audio even
when the primary is local. Read the actual session `profileId` and `processing`.

Whisper dictation sends audio to fal temporary storage and source transcription.
During capture it transcribes successive audio ranges and publishes replaceable
text previews. Stopping capture runs one full-recording transcription that
replaces the preview, including an empty final result. This uses fal Whisper's
file interface, so preview updates depend on completed provider requests.
Preview audio is processed once and the final request processes it again.
It does not translate, play speech, or require a configured text model. Its
capture limit is 60000 ms and finalization limit is 100000 ms. Local dictation
keeps its 5000 ms Engine finalization bound. These are resource limits, not
recognition latency or quality claims. The translation model picker remains
independent of the desktop recognition preference.

`audio.session.open` and `audio.capabilities` accept
`{"settingsScope":"assistant-entry"}` for DICTATION. Omitted purpose means
DICTATION. The scope cannot be combined with another purpose, explicit
`language`, or `profileId`. An unscoped request keeps its existing defaults.
Scoped open results, status and events expose `settingsRevision`,
`requestedProfileId`, actual `profileId`, `language`, `processing`, `fallbackUsed`,
`fallbackReason`, and the capture and drain limits. `drainDeadlineMonotonicMs`
uses the device's elapsed-realtime clock. Global capability defaults retain
their existing meaning; use the scoped backend rows or opened session facts.

`enabled` is the global system AI state and is read-only here. `audioEnabled` is
the voice policy switch backed by `taku_ai_audio_enabled` in Settings.Global.
Turning voice or global AI off revokes managed voice sessions and refuses new
ones. A globally paused system can retain `audioEnabled:true`. A direct
`settings put global taku_ai_*` takes effect at once while the assistant's Settings
observer runs. If its process is gone, new reads still see the value within two
seconds; running voice sessions (Live, wake listening) receive it when the broker
restarts the observer, within about a minute, or when another voice client connects.

Failures contain `{ok:false,code,message}`. Codes include `INVALID_ARGUMENT`,
`UNSUPPORTED_OPERATION`, `PROVIDER_NOT_CONFIGURED`, `SETTINGS_UNREADABLE`,
`SETTINGS_NOT_SAVED`, and `CONFIG_UNAVAILABLE`, plus `DEVICE_LOCKED`,
`PERMISSION_DENIED`, `FOREGROUND_REQUIRED` and `WAKE_NOT_ARMED` for always-on wake. A failed or interrupted save can have an unknown outcome.
Read the current state before trying a mutation again. Report the failure and
keep the last observed state separate from a confirmed save.

Keys stay in the existing private root credential store. Prefer Taku Audio's
password field for real keys. Never request a real key in conversation or put it
in task files, saved commands, logs, Intents, or Global Settings. `saveFalKey`
accepts one trimmed key of at most 4096 characters, with no whitespace, control
characters, or commas inside it. Only a masked summary can be returned. The
private engine credential getter, runtime read and subscription, translation
operations, and inference are not public settings actions.

The text translation scene remains `org.agentos.audio.text` in the `scenes`
object of `taku_system_ai_config`. An unbound scene reports that text translation
is not configured. A binding change during a session requires restarting that
session. This route is separate from the fal default model.

Check installation with `pm list packages org.agentos.audio`. The desktop
requires Audio Engine for recognition and reports an unavailable Engine instead
of accepting injected transcripts. Manual text entry remains available. Older
native assistant inputs retain their separate platform-recognizer behavior.
Audio features require the separate package and their corresponding resources.

TakuAgent and the native assistant must share the engine's signing certificate and
request `org.agentos.audio.USE_AUDIO` for direct service binding/Live foreground
promotion. Update TakuAgent together with the engine when installing this permission
change. Android rejects an unauthorized direct start/stop/bind with `SecurityException`;
App Permission Center consent does not grant this signature permission. Shell/root
continue through the existing DUMP-protected bootstrap and peer-UID-checked audio CLI.


ROM audio delivery can be inspected without starting recording:

```sh
pm path org.agentos.audio
cat /system_ext/etc/taku-audio/models/manifest.json
```

For protocol calls, prefer the host CLI: `node sdk/cli/taku.mjs call audio.capabilities --transport adb --serial SERIAL --params '{"purpose":"SPEAK","language":"en-US"}'`.
It uses the same engine state as Taku Audio's audio status page. The manifest lists bundled
file paths, sizes and hashes; resources are read-only, not a writable setting.
Local recognition/reading requires bundled models, while cloud translation
also requires user-configured credentials and a model scene. Availability
reasons are returned by `audio.capabilities`; installed APK alone does not
establish readiness. CLI recording/playback requires the visible
`org.agentos.audio/.AudioHostActivity` (`HOST_REQUIRED` otherwise); denied
microphone access reports `PERMISSION_DENIED`, and disabled/unavailable policy
reports `POLICY_DISABLED`. Do not replace model files through an Agent action;
model upgrades are sealed ROM/component releases. GUI reading preferences and
voice enablement use the shared Audio settings endpoint above.

### Live robot logs

Taku Audio → Live robot logs shows the in-memory Gemini robot log. Scroll up for earlier events or tap Latest.
Read and clear the same log from Android shell with the following commands.

```sh
R=content://org.agentos.audio.open-access
content call --uri "$R" --method robotTrace --arg read
content call --uri "$R" --method robotTrace --arg 16
content call --uri "$R" --method robotTrace --arg clear
```

Use the returned next ID instead of 16 until next equals last. Pages contain up to 16 rows with id,
timeMs (Unix milliseconds) and text. Clear removes all rows. IDs restart on process restart.
The oldest rows expire after 8192 rows or 2 million characters. The dropped count shows evictions.
Robot transcripts, model requests, tool data and receipts may be sensitive. No raw media, private
reasoning or authentication headers are collected. Do not share logs without checking the contents.
The caller needs trusted access or a taku.control grant (PERMISSION_DENIED otherwise).
Invalid cursors or nonempty extras return INVALID_ARGUMENT.

### Shared Gemini Live and Astra robot session

Gemini Live stays in the foreground. It talks to the user, conveys intent and can start a clear
first action immediately. Astra works in the background to break goals into steps, revise a motion
and ask Gemini for clarification. Both use the same Pixel executor. Either can stop a motion.
A conversational interruption alone does not cancel the task. Use the robot stop control for an
immediate halt. Treat a tool request as a proposal until the gateway acknowledges it, and check
the final receipt before reporting completion. The paired MCU runs the individual movements.

Gemini is the only voice. Background observations, motion calls and their receipts update private
context without requesting a new spoken turn. Astra can use report_progress(message, continue_goal)
for a meaningful milestone or verified outcome, and robot_ask_user for a clarification. Gemini
receives these when the channel is quiet. Private here means internal to the session. Provider
sharing still applies and the diagnostic log includes internal events.

For task tools, use operation=append to queue a step or operation=replace to revise the current plan.
A tactical robot_stop with continue_goal=true requests reassessment after a confirmed stop and a new
view. A user emergency stop takes precedence. robot_ask_user sends a question to Gemini for the user.
These are model tools within the Live session. They do not expose a new Android motion endpoint.
Astra receives a rolling window of up to 12 camera frames and up to 128,000 text characters within
2,048 observations. Older observations expire. A long session can outlive the original goal text.
Use Live robot logs to correlate the original tool call ID with its receipt and any replacement.

In Taku Audio → Robot remote control, save a separate OpenAI API key and enable **Plan with Astra**.
Use Gemini Live and a paired robot with the rear camera. Start a new Live session after changing
settings. The Audio Engine keeps the event stream on the phone and calls Google and OpenAI over
the network. Enabling this shares conversation text, robot tool traffic, telemetry and camera frames
with OpenAI. The board needs neither cloud key. The switch defaults to off. Saving or replacing a key
turns it off again. The saved key is encrypted with an app-specific Android Keystore key.

The same controls are available via the Audio provider. Import from stdin with tracing disabled,
then poll read until configured. Key import is asynchronous. Use remove first before a replacement
if you need a fresh false-to-true confirmation. Never put a key in a command argument.

```sh
V=content://org.agentos.audio.open-access
content call --uri "$V" --method astra --arg read
content write --uri "$V/astra/key" < "$PRIVATE_KEY_FILE"
content call --uri "$V" --method astra --arg read
content call --uri "$V" --method astra --arg enable
content call --uri "$V" --method astra --arg disable
content call --uri "$V" --method astra --arg remove
content call --uri "$V" --method robot --arg status
content call --uri "$V" --method robot --arg stop
```

Read returns only configured and enabled. These describe stored settings, not cloud connectivity.
Use an ASCII OpenAI key starting with sk- (16–1024 non-whitespace characters). Invalid imports
leave the old value intact. Root, system, shell and platform-signed components may change credentials
and sharing. Other apps need taku.control for read and cannot write. Errors include PERMISSION_DENIED,
ASTRA_NOT_CONFIGURED, INVALID_ARGUMENT, SETTINGS_NOT_SAVED and CONFIG_UNAVAILABLE.
Gemini receives live audio; Astra receives the available transcription. Neither provider exposes
its private reasoning. Use structured drive, turn, side_step, gesture, recovery, routine and stop
tools. The gateway does not need to parse natural language. Odometry is relative, can drift and does
not establish arrival. Sensors absent from the board cannot be inferred from simulator truth.
