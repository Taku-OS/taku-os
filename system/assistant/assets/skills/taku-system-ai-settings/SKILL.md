---
name: taku-system-ai-settings
description: Inspect and update Taku AI model routing and Taku Audio voice settings through their shared Android owners.
---

# Taku AI model settings

Settings in Taku Agent (`/system-ai`, the sidebar gear; the only settings screen) and Android content
calls use the same backend settings owners. Settings home has the Taku account card, then **Taku**
(`setSystemAi` master switch), **Intelligence** (Agent: the runtime that runs the assistant, its model and the feature models; Voice and Keyboard are Settings pages over Taku
Audio's and the keyboard's own settings owners, see `voice.md`; Memory opens the Memory app), **Access** (App access `/app-permissions`, assistant screenshots
`setAssistScreenshots`, Proactivity), **Activity** (Usage = `readLimits` and
`readAccount`, Workspaces `/workspaces`, Recent calls = `readSystemAi.usage`), **Appearance** (Theme =
`taku_chat_appearance`, which Settings itself follows) and **Developer** (Magpie
providers, gateway status, model groups and scenes, Jev, runtime bridges, Codex plugins, MCP, skills).
Open Connector and Plugins directly from the Taku Agent sidebar.
Turning Taku off greys the rows that depend on it; their values are kept.
Direct sections are `/system-ai?section=connection` (Agent), `account`, `usage`, `jev` (Developer),
`routing` (hand-edited model groups and scene bindings), `voice`, `voice-input`, `reading`,
`video-translation`, `call-translation`, `audio-status`, `keyboard`, `app-access`, `workspaces`, `live-provider` (the Live Talk picker), `voice-keys`
(optionally `&from=fal|gemini|moss|qwen|local`) and `chatgpt` (the ChatGPT account Skydive uses). A link
to a Settings that is already open replaces its pages with the link's. Agent › AI access lists `apps`
(`setApp`), with Photos in cards under Interactive cards (`settings --user 0 get|put secure
taku_card_image_fetch`, `0` off, `1` or unset on).

Agent › Runtime picks the runtime (`runtime/select`). Agent › Model groups models by connection.
With Codex, switch to ChatGPT if needed (`selectConnection` with `mode:"openai"` and `model:""`).
While ChatGPT is active, `composer/options/read` with `{"threadId":""}` returns the catalog and
`effective.model`, the checked model for new conversations. Match it to `models[].model` for the display name.
Selecting the row marked `isDefault` sends `setAssistantModel` with `model:""` to follow the runtime.
That row stays tappable while checked if `options.model` is non-null (a saved choice that equals the
default or fell back to it), so the saved choice can be cleared. Other rows send their model ID.
Agent › Model offers no choices until `runtime/list` returns and lists its `active` runtime. For Gemini use `accounts/agyUse` with `{"model":"<id>"}`.
For a Magpie model use `selectConnection` with `mode:"magpie"`.
Other runtimes use their own account or a Magpie model (`runtime/account/save`).
Account › Agent runtimes and Agent › Runtime open the same setup page for missing runtimes.
If `installed:false` and `download` is absent for a built-in runtime, this image cannot install
it. Explain that a compatible system image is required. A missing custom bridge opens its editor.
For installed built-ins without a connection, configure credentials or a Magpie model first.
Only switch on explicit selection with `runtime/select` and `{"id":"dsh"}` (or another installed ID).
Installation and account setup keep the current selection. For on-demand installs, check
`runtime/list` first. Wait for `download.costConfirmed`, show `remainingBytes` and recommend
Wi-Fi before using `runtime/install` (also resume or retry). Pause with `runtime/install/cancel`
and remove inactive downloads with `runtime/uninstall`. Only pass `id` (`dsh` or `claude`).
If `RUNTIME_COST_CHANGED` occurs, confirm the new size first. See the runtime section in
`taku-open-access/references/assistant.md` for states and errors.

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
| `readConnection` | None. | `{mode,model,models,running,message,version,defaultModel}` from the current broker. `defaultModel` is the model new conversations use (`""` follows the runtime default). Reconciles composer options with the selected connection. |
| `selectConnection` | `mode`, `model` | The selected connection. `openai` requires an empty model. `magpie` requires an ID from `readConnection.models`. The broker rejects switching while tasks run or remain queued. A group deleted meanwhile returns `GROUP_NOT_FOUND`. |
| `setAssistantModel` | `model`: a ChatGPT catalog id, or `""` for the runtime default | The connection with its new `defaultModel`. New conversations use this model unless they pick their own in the composer. Requires ChatGPT as the connection (`INVALID_CONNECTION` otherwise); an id the catalog does not list returns `MODEL_UNAVAILABLE`. |
| `readAccount` | None. | `{connected,type,planType,requiresOpenaiAuth}`. A service failure returns an error, not a disconnected account. |
| `readLimits` | None. | `limits` and `usage` arrays of `{key,label,value}`. Each array projects supported limit or usage fields. An unavailable request has `limitsError` or `usageError` instead. |
| `readJev` | None. | The existing Jev catalog with `models`, `selected`, and `enabled`. Runs the existing legacy credential and model migration before reading. `MAGPIE_UNAVAILABLE`: the model gateway did not answer; `KEY_NOT_SAVED`: the legacy key could not be moved to Magpie. `readJev`, `setJev` and `testJev` each give up after 10 seconds in all, hold up no other settings operation, and wait for one only as `setJev` says. `readSystemAi.jevEnabled` gives the switch without the model gateway. |
| `setJev` | Boolean `enabled` | `{enabled}`. Enabling keeps the selected scene model, which must still be in the decision catalog (`JEV_MODEL_UNAVAILABLE` otherwise; it is never replaced). A group saved moments ago is waited for within the 10 seconds while Magpie loads it. With none selected it binds `jev-latest`, else any listed Jev, that takes both text and images; `JEV_MODEL_REQUIRED` when no Jev that takes text is listed, `JEV_IMAGE_MODEL_REQUIRED` when none of them declares image input. Disabling needs no model gateway and answers at once, also while a `readJev`, `testJev` or enabling (`jev/connect` with a key too) is still waiting, and ends that enabling. `SETTINGS_CHANGED`: another model was chosen, Jev was switched off, or the group it was about to bind by default was deleted or given other members meanwhile; that change is kept and Jev stays as it was, so read again and retry. A default choice also waits for a connection switch under way, and returns `SETTINGS_CHANGED` if that outlasts the 10 seconds. Also fails with the `readJev` codes. |
| `testJev` | None. | `{connected:true}` after the existing synthetic text test completes. This consumes model quota and is not idempotent. It captures no screen. Jev must be on and keep its model until the answer: fails with `JEV_DISABLED`, `SETTINGS_CHANGED`, `JEV_MODEL_REQUIRED`, `JEV_MODEL_UNAVAILABLE`, `JEV_TEST_FAILED` (the model did not answer in time) or a `readJev` code. |
| `openFeature` | `feature` equal to `audio`, `ime`, or `memory` | Opens the owning app's existing settings entry. Returns an empty object after Android accepts the launch. |
| `setAssistScreenshots` | Boolean `enabled` | Updates Android `Settings.Secure` key `assist_screenshot_enabled` for the current user. `readSystemAi` returns `assistScreenshotsEnabled`. |

Choose Jev's model with `bindSystemAi` (`{"scene":"jev","group":"<id>"}`) or, for a decision model without a
group of its own such as `taku-credits/jev-latest`, `bindSystemAiModel`; both work while Jev is off, do not
switch it on, and return an undo receipt for `restoreSystemAi`. While Jev is on it always keeps a model: undoing
its first choice returns `SETTINGS_CHANGED`, and a first choice made then returns no receipt.
`bindSystemAiModel` reuses the group that has only this model or adds a `route-<scene>` group. A group or
model that is not available or cannot serve the scene returns `MODEL_UNAVAILABLE`, an unlisted model
`MODEL_NOT_FOUND`. A group deleted while its models are checked returns `GROUP_NOT_FOUND`, one given other
members `SETTINGS_CHANGED`; the previous binding is kept.

Operations run side by side. Changes to groups and scenes take turns with each other and with
`selectConnection`, so none overwrites another; readings do not wait for them. While the connection is being
switched, `readSystemAi.assistantMode` is the previous mode and `readConnection` answers once the switch ends.

```sh
content call --uri content://org.agentos.assistant.open-access --method bindSystemAiModel --arg '{"scene":"jev","model":"taku-credits/jev-latest"}'
```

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

Settings → Appearance → **Theme** chooses the chat assistant's background and the appearance of
Settings itself: **Dark** (the default, Figma 300:661: 92 % black over a moderate blur of what lies behind the chat) or **Light**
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

The built-in `taku-credits` provider is a secondary fallback channel for already-registered `taku.ai` users to spend Taku Credits (covering unified catalog Responses/Messages models, legacy Claude/OpenAI/Gemini models, and the `taku-credits/jev-latest` decision model via `/decide`). Configured BYOK providers and personal subscriptions (such as ChatGPT subscription) retain strictly higher priority. Signing in or out of Taku Credits never overwrites existing BYOK keys, ChatGPT connection mode, or Taku Audio voice settings.

Non-secret account status is mirrored in `Settings.Global` (updated by the same `TakuAuthManager` owner as the Taku Credits UI):

```sh
settings get global taku_account_state
```

`taku_account_state` contains sanitized JSON only (`authState`, `userUnlocked`, `providerId`, `providerRegistered`, `transientOffline`, `priorityHint`, `relayGeneration`, `email`, `creditsBalance`, `creditsUpdatedAt`, `creditsPools`). When `/payment/balance` reports dual pools, `creditsPools` carries `{monthly:{remaining, cap, resetsAt}, extraUsage:{remaining, nextExpiryAt}}`; otherwise it is `null`. Access tokens, refresh tokens, passwords, Keystore keys, and local relay tokens never enter Settings, command logs, or responses.

Settings is the only GUI for this account: the account card at the top of Settings home (the email
and balance, or **Not signed in**) opens **Account** (`/system-ai?section=taku` or `account`), whose
first group is the Taku account; Connectors' **Sign in** opens it directly (`&from=connectors`
returns there once signed in). The page signs in with Google, an
emailed code or a password, shows the balance, refreshes and signs out through the same native
`TakuAuthManager` authority as the methods below.

All account actions are available via `content://org.agentos.assistant.open-access` (with `taku.control` required for `taku_account/status`, `taku.root` required for mutating methods, and the primary Android user guard). Signing in (`login_password`, `login_email_code`, `login_oauth_start`) and signing out change whose Taku Credits the device spends, so, like `jev/connect`, they accept only trusted callers (root, system, shell, platform-signed) whatever the Permission Center grants; other apps get `PERMISSION_DENIED`.

```sh
content call --uri content://org.agentos.assistant.open-access --method taku_account/status
content call --uri content://org.agentos.assistant.open-access --method taku_account/login_password --arg '{"email":"user@example.com","password":"..."}'
content call --uri content://org.agentos.assistant.open-access --method taku_account/send_email_code --arg '{"email":"user@example.com"}'
content call --uri content://org.agentos.assistant.open-access --method taku_account/login_email_code --arg '{"email":"user@example.com","code":"123456"}'
content call --uri content://org.agentos.assistant.open-access --method taku_account/login_oauth_start --arg '{"launchBrowser":true}'
content call --uri content://org.agentos.assistant.open-access --method taku_account/cancel_oauth
content call --uri content://org.agentos.assistant.open-access --method taku_account/refresh
content call --uri content://org.agentos.assistant.open-access --method taku_account/logout
content call --uri content://org.agentos.assistant.open-access --method taku_account/clear_expired
```

Underscore aliases (`taku_account_status`, `taku_account_login_password`, `taku_account_send_email_code`, `taku_account_login_email_code`, `taku_account_login_oauth_start`, `taku_account_cancel_oauth`, `taku_account_refresh`, `taku_account_logout`, `taku_account_clear_expired`) are also accepted. Shell/root callers may alternatively supply `"passwordFile"` instead of `"password"` on `taku_account/login_password` to avoid exposing credentials in command arguments. Only a regular file of at most 4096 bytes is read (trailing newlines are dropped); a missing, unreadable, special (for example `/dev/zero`) or larger file returns `ERR_INVALID_ARGUMENT`. Because `org.agentos.assistant` runs as `system_app` (UID 1000), `/data/local/tmp` (`shell_data_file`) is denied by SELinux, so place `passwordFile` in an app-readable location (for example `/data/user/0/org.agentos.assistant/cache/` with matching label) or pass `"password"` directly. Unknown keys return `UNSUPPORTED_PARAMETER`.

| Method | Parameters | Response (`Bundle.result` `ok:true`) | Error codes |
| --- | --- | --- | --- |
| `taku_account/status` | None | Sanitized `TakuAccountState` JSON, with `relayGeneration`, `balanceRefresh:{state, error}` and `emailCode` | `PERMISSION_DENIED` |
| `taku_account/login_password` | `email`, `password` (or `passwordFile` for root/shell) | Verified `TakuAccountState` JSON (`signed_in`), returned once the session is saved: `providerRegistered` is `false` and `creditsBalance` `null` until each lands in the background; poll `status` | `PERMISSION_DENIED`, `ERR_USER_LOCKED`, `ERR_INVALID_ARGUMENT`, `ERR_INVALID_CREDENTIALS`, `ERR_TRANSIENT_OFFLINE` |
| `taku_account/send_email_code` | `email` | Returns at once: `TakuAccountState` with `emailCode:{email, state:"sending", error:null, resendAt}`. The account service emails a one-time code (6 to 10 digits) to an existing account and never creates one. Poll `status` until `emailCode.state` is `sent` or `failed` (with `error`). A repeat for the same address while it is `sending`, `verifying` or before `resendAt` (epoch ms, one minute after a sent or rate-limited code) sends nothing and returns the current state | `PERMISSION_DENIED`, `ERR_USER_LOCKED`, `ERR_INVALID_ARGUMENT`, `ERR_BUSY`; in `emailCode.error`: `ERR_ACCOUNT_NOT_FOUND`, `ERR_RATE_LIMITED`, `ERR_TRANSIENT_OFFLINE` |
| `taku_account/login_email_code` | `email`, `code` (spaces ignored) | Returns at once with `emailCode.state:"verifying"`. Poll `status`: success is `authState:"signed_in"` with `emailCode:null`; a failure leaves `signed_out` with `emailCode.state:"failed"` and `error`, keeping `resendAt`. A repeat while a check runs starts no second one | `PERMISSION_DENIED`, `ERR_USER_LOCKED`, `ERR_INVALID_ARGUMENT`, `ERR_BUSY` (a check for another address is running); in `emailCode.error`: `ERR_EMAIL_CODE_INVALID` (wrong or expired), `ERR_RATE_LIMITED`, `ERR_TRANSIENT_OFFLINE` |
| `taku_account/login_oauth_start` | Optional `redirectUri` (`redirect_uri`), optional boolean `launchBrowser` | `{authState:"oauth_pending", authorizeUrl, redirectUri, browserLaunched?}` | `PERMISSION_DENIED`, `ERR_USER_LOCKED`, `ERR_ALREADY_SIGNED_IN`, `ERR_INVALID_REDIRECT_URI`, `ERR_INVALID_ARGUMENT` |
| `taku_account/cancel_oauth` | None | `TakuAccountState`; a pending Google sign-in returns to `signed_out`, any other state is unchanged | `PERMISSION_DENIED`, `ERR_USER_LOCKED` |
| `taku_account/refresh` | None | Returns at once: `TakuAccountState` with `balanceRefresh:{state:"pending", error:null}` and the balance known so far. Keep its `relayGeneration` and poll `status` while that value is unchanged, until `balanceRefresh.state` is `idle` (done: `creditsBalance` and `creditsUpdatedAt` are new) or `failed` (with `error`; the last balance stays). Stop as soon as the session changes (see below). Repeats while one runs share a single follow-up request | `PERMISSION_DENIED`, `ERR_USER_LOCKED`, `ERR_NOT_SIGNED_IN`, `ERR_TOKEN_EXPIRED`; in `balanceRefresh.error`: `ERR_TRANSIENT_OFFLINE` |
| `taku_account/logout` | None | Cleared `TakuAccountState` (`signed_out`, `providerRegistered:false`) | `PERMISSION_DENIED`, `ERR_USER_LOCKED` |
| `taku_account/clear_expired` | None | `TakuAccountState`; `expired` returns to `signed_out` so a new sign-in can start, any other state is unchanged | `PERMISSION_DENIED`, `ERR_USER_LOCKED` |

Every method above can also return `USER_UNAVAILABLE` (the caller or the assistant is not running as the primary Android user) or `USER_LOCKED` (that user is not unlocked). The provider checks both after permissions and before the account code runs, so neither has the `ERR_` prefix; `ERR_USER_LOCKED` comes from the account code itself, when the saved session cannot be loaded yet. `status` reports that case as `authState:"locked_boot"` instead.

`relayGeneration` identifies the sign-in session: each sign-in gets a new value, even for the same account, a token refresh keeps it, and it is `null` without a session. While polling after `taku_account/refresh`, compare it on every `status` with the value the refresh returned, before reading `balanceRefresh`. If it differs, or `authState` is `signed_out` or `expired`, stop waiting: that refresh was discarded, and the `idle` and balance now shown belong to the new state, not to the account you refreshed.

`providerRegistered` reports whether the broker has confirmed the `taku-credits` provider for the current session. Every sign-in (Google, emailed code or password) returns before that, so it is `false` right after one, and stays so while the broker or Magpie is starting; the assistant retries the registration on the next `status` or token request, on unlock and each time the broker starts its observer service (about once a minute). The first `creditsBalance` is fetched separately at the same time, in the same background queue as `taku_account/refresh`, so `balanceRefresh` reports it too; if it fails, `creditsBalance` stays `null` until a refresh succeeds. `balanceRefresh` describes the current session only: when that session ends while a refresh is pending, the state returns to `idle` and `relayGeneration`, `authState` and `email` show what replaced it (`expired` when the account service revoked the session). A registration or balance still on its way when the user signs out or changes account never applies to the new state. A sign-out takes effect immediately even if the broker is down, and the provider is removed on the same retry. A stored session that can no longer be decrypted (for example after a Keystore reset) is deleted and reported as `expired`.

Limitations and upstream boundary:
- Google OAuth (`taku_account/login_oauth_start`) generates the PKCE authorization URL and optionally opens the system browser; completing third-party Google sign-in and consent remains interactive in the browser and redirects back to `taku://auth/callback`, which opens the Taku account page. That address is the only one auth.taku.ai returns to (any other, or this one with a query, lands on `https://taku.ai`), so it carries only `code`; PKCE ties the code to this sign-in. A return carrying `error` (the user backed out) is reported as `ERR_OAUTH_CANCELLED` but leaves the sign-in `oauth_pending`, since any page can open that link; `cancel_oauth` ends it. `send_email_code` needs no browser, but reading the code needs the user's mailbox. Code sends and checks run on one account worker, never on the caller's thread, so a slow account service delays only `emailCode`, not other calls. `emailCode` and `balanceRefresh` appear only in `status` and the replies above, never in the world-readable `taku_account_state` setting. A Google return that completes after `cancel_oauth`, or after a newer `login_oauth_start`, is discarded with `ERR_OAUTH_STATE_INVALID` and changes nothing. All other operations (`status`, `login_password`, `cancel_oauth`, `refresh`, `logout`, `clear_expired`) execute end-to-end without GUI interaction.
- On-device UI and Agent APIs are login-only (no signup or password reset flows); use an existing `taku.ai` account.

## Taku Audio settings

Taku Audio's settings are pages of Settings in Taku Agent (TAKU-581); Taku Audio has no launcher
entry or settings screen of its own. **Settings › Voice** (`/system-ai?section=voice`) holds the
voice switch, the microphone, the Live Talk provider and locked reads, "Hey Taku" (with Pause,
Resume and Stop), the default fal translation model and links to **Voice input** (`voice-input`),
**Video translation** (`video-translation`), **Call translation** (`call-translation`), **Local
reading** (`reading`) and **Audio status** (`audio-status`). The fal, Gemini API (Gemini Live),
MOSS and Qwen keys and the user's own model server are in **Settings › Account › Voice**. Opening a page starts no recording or inference.
`org.agentos.audio/.AudioHomeActivity` and the old page activities still open: they forward to the
matching Settings page. `org.agentos.audio/.AudioPermissionActivity` (signature only) asks for Taku
Audio's microphone and notification permissions over Settings.

Use the same root settings owner as the Audio GUI through standard device-local
content calls. No assistant permission or private socket access is needed.

Root, the system Agent, ADB shell and platform-signed callers use every command
directly. An ordinary app needs the App Permission Center grant `taku.control`
for the non-credential commands (reads, fal model selection, voice policy,
reading, dictation, `configureLiveTalk`, and switching "Hey Taku" off, tightening it,
pausing or stopping it); saving or removing any voice key, choosing the Live Talk provider or model server, and turning
"Hey Taku" on, allowing it while locked or resuming it, stay with those trusted callers
even with the grant (`PERMISSION_DENIED`). Public reads return only masked key status. The runtime
credential channel stays private.

```sh
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"read"}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"setAudioEnabled","enabled":false}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"configureReading","language":"en-US","voiceId":"en-US-local-0","speed":1.0}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"resetReading","language":"en-US"}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"configureDictation","scope":"assistant-entry","primaryProfileId":"zipformer","fallbackProfileId":null,"language":"system"}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"resetDictation","scope":"assistant-entry"}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"selectLiveProvider","profileId":"gemini-live"}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"configureLiveTalk","allowLockedReads":false}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"configureWake","enabled":true}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"configureWake","allowWhenLocked":false}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"configureWake","enabled":false,"allowWhenLocked":true}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"wakeControl","mode":"pause"}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"wakeControl","mode":"resume"}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"wakeControl","mode":"stop"}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"saveLiveKey","key":"GEMINI_API_KEY"}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"removeLiveKey"}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"saveMossKey","key":"MOSS_API_KEY"}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"removeMossKey"}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"removeFalKey"}'
```

Video and call translation (Settings › Voice › Video / Call translation) use the same `settings`
method. `readTranslation` returns `video` and `call` (`target`, `language`, `targetLanguage`,
`profileId`, `voiceId`, the video page's `speech` and `replace`, the call page's
`outgoingProfileId` and `outgoingVoiceId`, and the `voices` each can use), `languages`,
`profiles`, the launchable `apps`, `overlay {enabled, permitted}` and `session {active, status, page}`.
`configureTranslation` takes `page` (`video` or `call`) and any of that page's fields; a voice that
no longer fits its model and language returns to the default, Whisper turns speech off, and changes
are refused while a session runs (`SESSION_ACTIVE`). `startTranslation {page}` starts the session
with the saved page (errors `APP_NOT_SET`, `SAME_LANGUAGES`, `UNSUPPORTED_LANGUAGE` for on-phone
translation outside Chinese and English, `OVERLAY_PERMISSION_REQUIRED`, `TRANSLATION_NOT_STARTED`);
`stopTranslation {}` stops it; `setTranslationOverlay {enabled}` shows or hides the floating entry,
whose tap opens Settings › Voice › Video translation. Translation has one shared session and every
reply carries it with the saved pages, so all five actions are for trusted callers only (root, system,
shell, platform-signed); an ordinary app gets `PERMISSION_DENIED` for them even with a `taku.control` grant.

```sh
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"readTranslation"}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"configureTranslation","page":"video","target":"com.google.android.youtube","language":"en-US","targetLanguage":"zh-CN","profileId":"fal-grok"}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"startTranslation","page":"video"}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"stopTranslation"}'
```

The read also returns `localVoices` (`id`, `language`, `label`), the on-phone reading voices.
The gateway's `audioCapabilities` takes an optional `purpose` (`DICTATION`, `SPEAK`,
`MEDIA_TRANSLATE`, `CALL_TRANSLATE`) and `language`, as Settings › Voice › Audio status asks.

## Keyboard reply suggestions

Settings › Keyboard (`/system-ai?section=keyboard`) shows the Taku keyboard's AI reply suggestions
once the keyboard has its settings provider (the release after 0.4.0 code 10062; on an older
keyboard Settings says it needs an update and `manageSystemAi openFeature ime` opens the keyboard's
own page). The provider answers `content://org.agentos.inputmethod.ai-replies` `settings` for root,
system, shell and platform-signed callers (others get `PERMISSION_DENIED`):

```sh
content call --uri content://org.agentos.inputmethod.ai-replies --method settings --arg '{"action":"read"}'
content call --uri content://org.agentos.inputmethod.ai-replies --method settings --arg '{"action":"configure","enabled":true,"apps":["com.whatsapp"]}'
content call --uri content://org.agentos.inputmethod.ai-replies --method settings --arg '{"action":"configure","model":""}'
content call --uri content://org.agentos.inputmethod.ai-replies --method settings --arg '{"action":"setApp","package":"com.whatsapp","allowed":false}'
```

`read` returns `enabled`, `model` (`""` follows Agent › Feature models › Keyboard replies, the `ime.vision` scene),
`apps` (allowed packages; none by default), `candidates` (launchable apps), `models` (image models
from Taku's reply service) and `sceneGroup`. `configure` takes any of `enabled`, `model` and `apps`
(installed packages only, `APP_NOT_FOUND` otherwise; `apps` replaces the whole list) and replies with a
read. `setApp` takes `package` and `allowed` and turns that one app on or off against the latest saved
list, so it never undoes another caller's change to other apps; Settings uses it for each app switch.
Settings turns on the keyboard's AI access (`manageSystemAi setApp ime`) when suggestions are turned on
there, and turns suggestions back off if that fails.

Each `arg` is a JSON object with exactly the fields for its action.

| Action | Required fields besides `action` |
| --- | --- |
| `read` | None. |
| `saveFalKey` | `key`, one string containing a complete fal API Key. |
| `removeFalKey` | None. |
| `selectFalModel` | `model`, a string ID from the latest returned `fal.models`. |
| `selectLiveProvider` | `profileId`: `skydive`, `qwen-omni`, `moss-live`, `gemini-live`, `fal-grok` or `local`. |
| `configureLiveTalk` | `allowLockedReads`, a JSON boolean: whether Live Talk may read task status, results and this conversation's history to the voice provider while the phone is locked. A missing, non-boolean or extra field is `INVALID_ARGUMENT`. |
| `configureWake` | At least one of `enabled` and `allowWhenLocked`, each a JSON boolean, and nothing else: "Listen for 'Hey Taku'" and "Also when locked". A missing (both absent), non-boolean or extra field is `INVALID_ARGUMENT`. |
| `wakeControl` | `mode`: `pause`, `resume` or `stop`, the listening notification's buttons. |
| `saveLiveKey` | `key`, one string containing a Google Gemini API key. |
| `removeLiveKey` | None. Removes only the Gemini key. |
| `saveMossKey` | `key`, one string containing a MOSS-Live API key. |
| `removeMossKey` | None. Removes only the MOSS-Live key. |
| `saveQwenKey` | `key`, one string containing a Model Studio API key; optional `workspace`, the workspace ID it belongs to. |
| `removeQwenKey` | None. |
| `saveLocalEndpoint` | `endpoint` and `model` of the user's own model server: `https` or `wss` in their own network, `http` only for `localhost` and `127.0.0.1`. |
| `removeLocalEndpoint` | None. Removes the server and its key. |
| `saveLocalKey` | `key` for that server, if it asks for one, and `expectedEndpoint`, the address it is for as `live.local.endpoint` reads. Fails with `SERVER_CHANGED` if the server has another address by now. |
| `removeLocalKey` | None. |
| `setAudioEnabled` | `enabled`, a JSON boolean. |
| `configureReading` | `language`, `voiceId`, and `speed`. |
| `resetReading` | `language`. |
| `configureDictation` | `scope:"assistant-entry"`, `primaryProfileId`, `fallbackProfileId`, and `language`. |
| `resetDictation` | `scope:"assistant-entry"`. |

The shared root validator accepts `zh-CN` and `en-US`. It accepts `voiceId` as
the language followed by `-local-` and one to three digits. The GUI offers its
narrower shipped VoiceCatalog choices. Use a voice available on that page.
`speed` is a finite JSON number from 0.5 through 2.0. Reset removes only the
selected language's override. Missing fields, extra fields, unknown actions,
wrong JSON types, invalid voices, and invalid values fail before any write.
The API cannot select arbitrary operations, providers, files, or runtime sessions.

`Bundle.result` contains `{ok:true,result:Snapshot}` on success. The snapshot has
`enabled`, `audioEnabled`, `systemRevision`, `audioRevision`, `reading`, `fal`, `live`,
`dictation`, and `wake`.
`reading` maps language IDs to `{voiceId,speed}`. `fal` contains `configured`,
`masked`, `model`, `models` with `{id,name}` entries, `realtimeAvailable:false`, and
`error`, which is null, `KEY_UNREADABLE`, or `MODEL_UNREADABLE`. `masked` is null
when no readable key exists. Both key setters trim whitespace at the ends,
require 1 through 4096 characters, and reject internal whitespace, control
characters, and commas. Reading or saving settings makes no provider validation
call and does not require OpenRouter or a model catalog refresh. Key replacement
and removal retain the selected model. Model selection requires a readable fal key.

`live.profileId` is the selected Live Talk provider: `skydive` (ChatGPT, over an unofficial interface), `qwen-omni`
(Qwen Omni by Alibaba Cloud), `moss-live` (MOSS-Live by MOSI), `gemini-live` (Google Gemini Live), `fal-grok` (Grok Voice
via fal) or `local` (the user's own model server); `live.profiles` describes them all. A saved one this version does not
know stays selected and reports `live.error:"UNSUPPORTED_PROFILE"`. Until the user selects one, the provider follows the saved keys on every read: a MOSS key → `moss-live`, else a fal key → `fal-grok`, else a Gemini key → `gemini-live`, else `fal-grok` (Taku Audio then asks for a fal key). Saving or removing a key never stores a provider; only `selectLiveProvider` does. `live.gemini`, `live.moss`, `live.qwen` and `live.local.key` report
`configured`, `masked`, and `error` for their separate keys, `live.chatgptLiveSignedIn` the phone's ChatGPT login. `masked` is null without a readable key. `error` is null or `KEY_UNREADABLE`.
`live.configured` reports whether the selected provider has what it needs: a readable key, a login or a server.
`live.allowLockedReads` is a boolean and is `true` until `configureLiveTalk` saves
`false` (stored by the broker as `liveTalk.allowLockedReads` in `audio-settings.json`).
It is the Taku Audio page's "Read results while locked" toggle. An app granted
`taku.control` may only turn it off (`allowLockedReads:false`); turning it on, and
`selectLiveProvider` (which cloud hears the user's audio and can see a shared screen),
are refused with `PERMISSION_DENIED` unless the caller is trusted (UID 0/1000/2000 or
platform-signed). Credentials (`save*Key`, `remove*Key`) are trusted-only too. With it off, a
locked phone answers Live Talk's `status`/`history` reads only with
`UNLOCK_REQUIRED`; phone actions and screen sharing always need unlocking. The old
`LivePrivacy` helper, its `Settings.Secure` key `taku_live_privacy` and the
"share screen by default" option are gone: every Live Talk call starts without
screen sharing, only the user turns it on (`audio.live.video {source:"screen"}`,
refused with `SCREENSHOTS_OFF` while `assist_screenshot_enabled` is `0`; turn it
on with `setAssistScreenshots` `true`),
and the voice model can only turn it off.
The Audio Engine checks provider authorization and applies voice policy at session open.
`audio.capabilities` reports `CAPTURE_VIDEO_OUTPUT` alongside
microphone permissions. `saveFalKey`, `saveLiveKey` and `saveMossKey` work through
`content call` as shown, the same path the GUI uses. A key passed on a command line
can stay in shell history, `adb` logs or terminal scrollback: on a shared or
recorded machine, run the command from an `adb shell` session with history turned
off (for example `unset HISTFILE`), clear the history afterwards, or enter the key
in Settings › Account › Voice. The reply only
ever shows the masked key. In Settings › Account the user can tap a saved voice or OpenRouter
key and use the eye in the delete dialog to inspect it on the protected device screen.
Hiding it, leaving the dialog or losing window focus clears the display. No agent command,
settings response or accessibility label returns the full key. Never request it in chat.

You can select any provider before saving its key. The selection applies to
the next Live Talk open, including reconnect. Live Talk has no automatic provider
fallback. Grok uses the fal key shared by translation and cloud dictation.
`fal.model` applies to translation. Removing a key ends sessions that depend
on that key. Saving and removing keys preserve the Live Talk provider selection.

### Hey Taku

"Hey Taku" starts a Live Talk call by voice with the selected Live provider. The
phone recognises "Hey Taku" and "嘿 Taku" on the device (Silero VAD and a keyword
model; there is no wake-word choice) and sends nothing before it hears one. While
it listens, the Audio Engine runs a microphone foreground service with a
notification offering Pause/Resume and Stop. Anyone nearby can wake it, also when
locked if allowed; what a locked call may read follows `live.allowLockedReads`.

While Taku Audio is in the foreground, the wake switches and status refresh automatically
after `configureWake`, `wakeControl` and listener state changes. Read settings again to see
the resulting state after microphone startup.

`wake` in the snapshot is `{enabled, allowWhenLocked, state, blockedReason}`.
`enabled` ("Listen for 'Hey Taku'", default `false`) and `allowWhenLocked` ("Also when
locked", default `true`) are saved by the broker as `wake` in `audio-settings.json`;
`audioRevision` advances only when one of them changes, and a damaged saved value
reads as `false`. `state` is the engine's live runtime state:

| `state` | Meaning |
| --- | --- |
| `off` | Not listening. With `enabled:false` the setting is off. With `enabled:true` listening has not started in this boot yet: it starts when Taku Agent's home screen or the Taku Audio page is next shown, because Android grants a microphone foreground service only to a start from a visible app. Turning it on from the background therefore saves at once and starts listening at that point. |
| `listening` | The microphone is open for the keyword. |
| `paused` | Paused by Pause or `wakeControl` `pause` until `resume`. A reboot clears it. |
| `stopped` | Stopped by Stop, `wakeControl` `stop`, or a force stop of Taku Audio in this boot. It stays stopped until `configureWake` `{"enabled":true}` (also when `enabled` is already true) or a reboot; `resume` does not end it. The Taku Audio page shows the switch off. |
| `blocked` | On, but `blockedReason` keeps the microphone closed for now. |

`blockedReason` is null unless `state` is `blocked`, then one of: `permission`
(Taku Audio lacks microphone or notification permission; grant them in the Taku
Audio page or Android settings), `models_unavailable` (the on-device VAD or keyword
model is missing), `call` (a phone or VoIP call is ringing or active), `recording`
(another app is recording), `live` (a Taku audio session such as Live Talk or
dictation is running), `locked` (the phone is locked and `allowWhenLocked` is
false), or `unsupported` (System AI or the Taku Audio voice switch is off).
Listening resumes by itself once a `call`, `recording`, `live` or `locked` reason ends.

Root, the system Agent, ADB shell, platform-signed callers and the Taku Audio page
can turn it on (`"enabled":true`), allow it while locked (`"allowWhenLocked":true`)
and `resume`. An ordinary app with the `taku.control` grant may only send
`"enabled":false`, `"allowWhenLocked":false`, `pause` or `stop`; anything else is
`PERMISSION_DENIED`, and nothing is saved. Turning it on needs microphone and
notification permission (otherwise `state` is `blocked` with `permission`).
After a hit the engine plays its start cue and Taku Agent opens a Live call; its
new conversation is created at the user's first words. The words said after
"Hey Taku" are its first input, otherwise the assistant greets first. Pausing the
microphone before the call connects discards them, and the assistant greets after
resuming. After a reboot, listening resumes when Taku Agent's
home screen is first shown after unlocking.

`dictation.assistant-entry` contains the saved desktop recognition preference and
its Engine-derived status. `primaryProfileId` is `zipformer` or `fal-whisper`.
`fallbackProfileId` must be present and is null or the other profile. `language`
is `system`, `zh-CN`, or `en-US`. A cloud primary or fallback requires an existing
readable fal Key. These commands make no online authentication or inference call.
With no saved profile, the default is local Zipformer (even when a fal key is configured),
system language and no fallback. Cloud dictation is always a saved choice: after a fal key is
saved while this scope is default, Settings › Account › Voice asks whether recordings may go to
fal Whisper and saves `primaryProfileId:"fal-whisper"` only when the user confirms. Reset removes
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
text previews. Stopping capture cancels any in-flight preview and starts full-recording
transcription without waiting for preview retries. Each HTTP call has a 30-second limit,
including the read. A final transport failure may be retried once within the remaining
drain time. The final transcription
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
seconds; running voice sessions receive it when the broker
restarts the observer, within about a minute, or when another voice client connects.

Failures contain `{ok:false,code,message}`. Codes include `INVALID_ARGUMENT`,
`UNSUPPORTED_OPERATION`, `PERMISSION_DENIED` (an ungranted app, a credential change,
choosing the Live model or its local server, or turning on, allowing while locked or resuming "Hey Taku" from an app), `PROVIDER_NOT_CONFIGURED`, `SETTINGS_UNREADABLE`,
`SETTINGS_NOT_SAVED`, and `CONFIG_UNAVAILABLE`. A failed or interrupted save can have an unknown outcome.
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
