# Agent open access

This design follows the requirement in [AGENTS.md](../AGENTS.md). On the device,
`content://org.agentos.assistant.open-access` forwards to the native RPC or the
Skills manager the GUI uses. `content://org.agentos.memory.open-access` reaches
the same Memory store and management operations. Arguments are JSON passed in
`content call --arg`, and the returned Bundle's `result` is JSON with an `ok`
field. The full commands ship with the assistant in the
[skill documentation](../system/assistant/assets/skills/taku-open-access/SKILL.md).
Trusted device-local callers can read and change owner data. A third-party scope
grant is not resource ownership: the shared Panel, Matter, card-view and reply
interfaces are trusted-only, even with `taku.root`. The same applies to Home Feed
calls/event streams and Panel navigation. They return `PERMISSION_DENIED` before
parsing or dispatch for ordinary third-party UIDs. Trusted callers are UID 0, 1000,
2000 and platform-signed components; the signed GUI gateway remains unchanged.

There is no persistent Case data model or cost ledger, so Case lists and
monetary totals cannot be returned from an authoritative GUI source. Token usage
is whatever the native App Server and Memory actually return, and a missing cost
is not zero. Unimplemented features and upstream errors are returned as they are.

New features must expose the same commands and state as the GUI. The installer
refreshes an existing `taku-open-access` skill when its contents match the
last verified official digest. It preserves local edits and files without a
trusted baseline. The installed skill details report why it kept a file.
See [current status](current-status.md) for what has been verified.

## Caller trust boundary and App Permission Center

Agent and developer CLI callers (`UID 0` root, `UID 1000` system, `UID 2000` ADB
shell, and platform-signed first-party Taku components) pass through directly to
these interfaces. Ordinary third-party Android applications (`UID >= 10000`
without the platform signing certificate) are governed by the central **App
Permission Center** (`content://org.agentos.assistant.permissions`, persisted at
`/data/local/agentos/ai/app-permissions.json`, UI in `Taku AI -> App
Permissions`):

- **`deny` (default)**: rejects all ungranted third-party app access across
  `memory.read`, `memory.write`, `taku.control`, `taku.root`, and
  `taku.agent.invoke` ([notification AI actions](notification-agent-actions.md)) (including the
  `\0taku-godmode` and `\0taku-agent-native` local sockets). Its only per-app exception is
  `taku.agent.invoke` from the user's own manual grant for that app (the lock-screen consent alert's
  Allow or the App Permissions switch); Allow never changes the mode, other stored grants stay
  inactive, and CLI callers cannot grant that exception (`DENY_MODE_LOCKED`).
- **`manual`**: requires explicit user toggles in the App Permissions UI per
  `(packageName, certSha256)`; CLI callers cannot escalate out of `manual` mode
  or modify per-app grants (`MANUAL_MODE_LOCKED`).
- **`auto`**: evaluates non-root requests (`memory.read`, `taku.control`) via
  deterministic package checks and bounded model review cached per APK
  fingerprint; `memory.write`, `taku.root` and `taku.agent.invoke` remain manual-only.
- **`yolo`**: grants `memory.read`, `memory.write`, `taku.control`, and `taku.agent.invoke` to
  installed apps, while `taku.root` always needs a manual grant for the specific
  app, bound to its signing certificate. An app without a single signing
  certificate (multiple or rotated signers) can't hold `taku.root`; `check`,
  the broker socket and God Mode all apply this rule. The former "Root for all apps" switch
  (`allowRootInYolo`) is retired: the snapshot always reports `false`, and
  `setMode` with `allowRootInYolo:true` returns `ROOT_FOR_ALL_UNSUPPORTED`.
  Memory and its saved library answer `DEVICE_LOCKED` while the phone is locked. `lockStatus`, an empty `context`,
  `explicitRevokeAll` and a Memory `configure` that only turns off its switches (`enabled`, `takuChats`, `analysisEnabled`, `queryEnabled`, `proactive`, `nudges`, `feedCards`, `feedDescribe`, `agentBoard`, `agentProfile`) still work.
  Global settings mutations (`Memory` `configure`, `SystemAi` `configure`, Fal
  and Gemini Live key changes) remain restricted to the trusted system/Agent/GUI
  plane in every mode.

When authorized under an active mode or grant, the following surfaces are exposed:

| Interface | Read/write surface available to any device-local caller |
| --- | --- |
| `org.agentos.audio.open-access` / `settings` | Reads masked credential and configuration state. Can select the Live Talk provider and turn Live Talk's locked reads on or off (`configureLiveTalk`; key saves and removals are for trusted system callers only). Until a provider is selected, the default follows the saved keys (MOSS, then fal, then Gemini; `fal-grok` with none). Can choose translation models and change audio and dictation policy with the same validation as the GUI. "Hey Taku" (`configureWake`, `wakeControl`, snapshot `wake`): an app with a `taku.control` grant may only turn listening off, set `allowWhenLocked:false`, pause or stop it; turning it on, allowing it while locked and resuming need a trusted caller or the Taku Audio page (`PERMISSION_DENIED` otherwise), because they open the microphone. Only the Audio Engine can retrieve the full keys. A caller can disrupt these features or change which provider or account handles future audio. |
| `org.agentos.agent.home-feed` | Reads cards and event history, including form `values`, and invokes card management and actions. For dining receipts, `feed/action` with `actionId:"confirm-dining-share"` prompts for the same user attestation as the reservation card. Feed events expose the request and GUI decision. Event values are not anonymized. |
| `org.agentos.agent.home-layout` | Reads rendered widget text and invokes enabled widget controls; the receiving widget's PendingIntent may have real effects. |
| `org.agentos.agent.home-assistant` and `AssistantOverlayActivity` | Opens UI, starts/stops voice, reads transcripts and manages the same session as the GUI. Gesture IDs order pointer events; they are not credentials. Recording continues to depend on Audio Engine availability and Android microphone policy. |
| `org.agentos.agent.home-onboarding` | Reads first-run progress (`Settings.Secure` `taku_onboarding_step`), AI availability and whether a name is set; performs the card's own steps (set up, save or skip the name, saving the name to Memory) and can reset onboarding to the intro. The per-user `taku_onboarding_test_mode=1` switch replays intro/name even with existing AI/name, preserving accounts, keys and layout; Continue still requires real AI. It cannot mark onboarding completed: only confirmed available AI (ChatGPT, or Magpie with a model) does. |
| `org.agentos.assistant.open-access` / `account/login/start`, `account/login/cancel` | Starts or cancels ChatGPT sign-in and returns the official sign-in URL or device code the account page shows; `open:true` also opens the browser, as Home's ChatGPT chip does. May switch the assistant from Magpie to ChatGPT mode first. |
| `org.agentos.assistant.open-access` / `jev/status`, `jev/enable`, `jev/connect` | Reads Jev's switch and decision model; `jev/enable` switches Jev on with a Jev model Magpie already serves; `jev/connect` adds a TypeSafe or OpenRouter key as a Magpie provider, binds its Jev model and switches Jev on — the same operations as the onboarding Jev chip. |
| `org.agentos.assistant.open-access` / `dining/poll/send-*`, `dining/poll/send` | Requires `taku.root`. Uses the same candidate reply and WhatsApp poll journal as the native share UI. The journal contains the group, question, options and task identity. Preparing or sending requires the active execution task bound to that intent. `send-status` can read the journal during WhatsApp automation. |
| `org.agentos.assistant.open-access` / `dining/poll/state`, `dining/poll/watch`, booking decision and receipt methods | Requires `taku.root`. Reads the exact sent poll's watch and the booking offer, form, task and verified receipt. The native watch supplies actual vote counts. A durable `bookingRecovery` record reports the same reconnect outcome as the GUI. Booking actions require the current offer key and the same native validation as the GUI. |
| `org.agentos.assistant.open-access` / `dining/poll/calendar-*`, `dining/poll/ride-*` | Requires `taku.root`. Reads the Calendar and ride continuations for a verified reservation. The same offer keys and native forms govern GUI and Agent actions. The ride task hands its existing Uber screen to the user for the final decision. |
| `org.agentos.assistant.open-access` / `account/status` | Reads whether ChatGPT is signed in, whether AI is available (ChatGPT or Magpie), the plan type and the account phase. The sign-in URL and one-time code are never included. |
| `org.taku.widgets.data` | Reads media/alarm metadata, invokes media transport and launches the corresponding calendar/alarm/music UI. Third-party callers need `taku.control`. |
| `WidgetActionActivity` (no grant needed) | Opens the clock, alarms, calendar or music app and sends play/pause, next or previous. Any app can already do this through public intents and `AudioManager.dispatchMediaKeyEvent`, and the Agent's `am start` path depends on it, so it stays exported. |
| `org.taku.weather.data` | Reads cached city/weather, changes location and requests forecast/geocoding. Third-party callers need `taku.control`. The shared request limits bound ordinary repeated traffic, not malicious process restarts. |

`Binder.clearCallingIdentity()` makes provider work run in its component's identity;
it does not establish trust in the original caller. The audio broker's engine UID
check authenticates the engine-to-broker transport, not the app using the open
settings facade. Likewise, the Assistant launcher's signature check protects that
launcher path only. Neither should be claimed as authorization for these public APIs.
Platform signing grants requested signature permissions; Clock still uses its own
app UID rather than sharing the platform UID.

These are concrete privacy, configuration-integrity and side-effect risks if an
untrusted app is installed. Removing those risks by allowing only signed callers
would change the product access contract. Documenting the choice does not resolve
a security check that requires caller isolation; acceptance must be reconciled
with the repository's security policy.
The release package list currently includes Clock/Weather under
`PRODUCT_PACKAGES_DEBUG`; that packaging fact is not an access-control guarantee
for installed APKs or other build variants.

## SystemUI, recent tasks, and assistant capture

`content://com.android.systemui.island` and `content://com.android.launcher3.taku.recents`
are exported Agent interfaces. Both authorize the original Binder caller before passing its
request to the owning system service, which applies the same validation as the GUI.

- Recent tasks are restricted to root, system, ADB shell and platform-signed callers.
  Other callers receive a `SecurityException`.
- Trusted callers have direct Island access. Ordinary apps can query publication eligibility for
  their own package and need an App Permission Center `taku.control` grant to read or operate
  activities, and then only those their own UID published (another app's activity returns
  `not_found`; no cross-app actions or `RemoteInput` replies; `collapse` only folds their own
  expanded card). Only trusted callers can use `next` or change settings or the publisher
  allow-list. Denied
  Island operations return `permission_denied`. The publisher allow-list governs notification
  rendering separately.

Use `content call --uri content://com.android.systemui.island --method state` (Bundle `json`),
`--method setEnabled --arg 0`, `--method setAllowed --arg PACKAGE_A,PACKAGE_B`,
and the full [preinstalled island command reference](../system/assistant/assets/skills/taku-island/SKILL.md).
The recent-task provider returns Bundle `result` and offers `list`, `show`, `home`,
`open` and `remove`. Pass a task ID from `list` in `--arg` for `open` or `remove`.
`setAllowed` replaces the whole list; preserve existing entries when adding a package. Unsupported task IDs and malformed
arguments fail instead of being treated as a successful GUI operation.

`content://org.agentos.agent.home-assistant` exposes voice and `system/capture` on the same
basis. Capture invokes Android's selected assistant, and the native gateway accepts the
returned image only with a live `JevTestTrigger` token (`CAPTURE_EXPIRED` otherwise).
This invocation is not caller isolation and must not be described as such. Voice requires
an awake, unlocked device (`DEVICE_LOCKED`), the Audio Engine's enabled preference and microphone
permission. Screen-off cancels voice; a listening surface hidden behind another app releases capture,
while rotation and the Keep talking handoff retain it. No caller-UID restriction is added for Agents.

The legacy `CodexHomeActivity` remains an explicit advanced-panel entry, not a HOME or
ASSIST candidate. Frontend launchers validate the destination certificate. `taku_home_prop`
is a public HOME-package selector, so its SELinux read access is deliberately shared;
this does not grant property writes. `WITH_ADB_INSECURE` appears only in the emulator product
makefile, never the physical-device product; `image/release_variant.py scan` enforces this
([release variants](release-variants.md)).

Assistant `jev/*` and `account/login/*` methods (including reads and future methods)
require `taku.root` from ordinary apps before argument parsing. `taku.control` alone
returns `PERMISSION_DENIED`; local agent/root/system/shell and the signed gateway
retain access. `account/login/start` and `jev/connect` also retain their trusted-caller
credential restriction. `account/status` remains a redacted `taku.control` read.

## Connectors

Connectors link the signed-in Taku account to outside apps (Gmail, Slack, Notion, Google Calendar and others) through the Composio gateway in Taku Workers. The Connector page, the open-access `connectors/*` methods and the model's `taku_connectors` tools all go through one broker class (`Connectors`), so they read and change the same state. No Composio key is stored on the device: each request carries the account's short-lived access token.

Every `connectors/*` method serves trusted callers only (root, system, shell, platform-signed). They reach the phone owner's mail, files and calendar in other services, so no grant of the Permission Center extends to them: a third-party app gets `PERMISSION_DENIED`.

| Method | Notes |
| --- | --- |
| `connectors/list` | Every app and its state: `connected`, `authorizing`, `available` |
| `connectors/connect`, `connectors/disconnect` | Changes which outside accounts the Agent can act in |
| `connectors/detail` | One app's tool permissions and, once connected, its tools |
| `connectors/permit` | Sets whether an app's read, write or high-risk tools run unasked, ask first or are blocked |
| `connectors/triggers`, `connectors/trigger` | Lists what a connected app can report when something happens there, and switches one trigger on or off. Its events reach conversations only through a `connector` binding on the proactive event bus, which only the user surface can create |
| `connectors/reminders` | Switches an app's automatic reminders: its default triggers, polling, and the Feed agent's cards for it |
| `connectors/feed` | Automatic reminders as a whole: each app's switch and source, today's filtered event counts, the Feed agent's conversation and budget, tracked items, cards (score, `createdAt`, `expiresAt`) and what the user did with them |
| `connectors/tools`, `connectors/execute` | Runs a tool whose permission is `allow`. No caller can confirm for the user: a tool that asks runs only from a conversation, where the broker shows the confirmation card |

The card is answered by trusted callers only as well (`requests/read` and `requests/respond` give a third-party app `SECURE_INPUT_REQUIRED`), and its confirmation holds for the Taku account and the connection it was shown for. A conversation in ask mode shows the card for every change, whatever the app's permission. A read-only conversation that has run a connector tool can no longer use `fetch_card_image`, which contacts a web address of the model's choosing.

Commands, parameters and error codes are in the preinstalled `taku-open-access` skill ([Connectors](../system/assistant/assets/skills/taku-open-access/SKILL.md#connectors)). Host regression: `bash system/assistant/test-connectors-host.sh`.

## Taku Proxy services

`TakuServices` in `taku_broker` calls `https://worker.taku.ai/service/*` (starting with Hyper3D Rodin v2 and covering any other service registered in Taku Proxy) using the phone owner's short-lived Supabase access token over the UID-restricted `taku-account-token` socket. No vendor API key or Taku JWT ever crosses the SELinux boundary into `taku_agent_worker`.

Gateway calls use the broker's `/data/local/agentos/network-proxy` setting, which accepts only `127.0.0.1`, `[::1]` or `localhost`. For every HTTPS artifact URL and redirect hop, the broker validates the hop host's addresses before connecting. Without a proxy, it resolves the host with system DNS and connects to the pinned public results. With the loopback HTTP proxy, system DNS may return FlClash's synthetic `198.18.0.0/15` answers, so the broker sends a DNS-over-HTTPS A query to `https://1.1.1.1/dns-query` through the proxy, requires every answer to be public, and sends `CONNECT <validated IPv4>:443`; TLS still sends and verifies the artifact host name. The broker guarantees only that the address it sends in `CONNECT` is a public IP validated through DoH. The loopback proxy is a trusted component: if its configuration rewrites destinations (for example sniffing with `override-destination`), binding to that address is up to the proxy configuration and outside this guarantee. A host without a public IPv4 answer fails with `DOWNLOAD_BLOCKED`; a proxy refusal or a network failure reaching the resolver or file server fails with `DOWNLOAD_FAILED`; running out of `deadlineMs` fails with `TIMEOUT`. The fixed Taku gateway host is still tunnelled by name.

Every `taku_service/*` open-access method serves external root/shell CLI callers only (UID 0 / 2000); on-device Agent processes (UID 1000) receive `PERMISSION_DENIED` on OpenAccess and direct socket calls so they must go through their conversation's `taku_service` dynamic tools (`readOnly` refuses all `taku_service.call` and `taku_service.read_docs`, and refuses `taku_service.list_services` after connected-app use; `ask` confirms every `taku_service.call` including free endpoints), and third-party apps receive `PERMISSION_DENIED` regardless of App Permission Center grants. Both OpenAccess `taku_service/*` calls and confirmation cards created by `taku_service.call` require a one-time voucher minted inside `org.agentos.assistant` (`taku_system_app`) and verified by `taku_broker` over the SELinux-protected `taku-account-token` socket; `requests/read`, `requests/submit`, and `requests/respond` over OpenAccess return `UI_CONFIRMATION_REQUIRED` to system/shell callers and `SECURE_INPUT_REQUIRED` to third-party apps. Threads created before this update retain their persisted dynamic tool list; start a new conversation if `taku_service` is absent.

| Method | Notes |
| --- | --- |
| `taku_service/catalog` | Searches `/service/catalog/v1` (optional `query`, `limit`); normalizes endpoint paths relative to the service; free, no sign-in required |
| `taku_service/docs` | Reads `/service/docs.md` or `/service/docs/<service>.md`; free |
| `taku_service/receipts` | Lists durable broker-local paid call receipts for the signed-in account (optional `requestId` filter) to reconcile `OUTCOME_UNKNOWN` or `PAID_SAVE_FAILED`; free, local only |
| `taku_service/call` | Invokes a service endpoint with JSON (`body`, max 32 KiB UTF-8) or broker-staged streaming multipart (`fields` + `files` under symlink-free `/data/local/agentos/work` or `/data/local/agentos/tmp`) and optional HTTPS `saveDir` artifact/binary download (broker-staged in private `0700` storage first — all artifacts staged before publish on free batch downloads — then published via non-overwriting `CREATE_NEW \| NOFOLLOW_LINKS` with zero temp files or unlinks inside shared `saveDir`, all URL query strings stripped). Free endpoints enforce strict schemas (`hyper3d` `/status` JSON-only; `/download` requires `saveDir`). Billable endpoints return `CONFIRMATION_REQUIRED` over open access and execute only through a conversation's `taku_service.call` confirmation card showing all arguments and full SHA-256 staged file hashes (`TOO_LARGE_TO_CONFIRM` otherwise) |

Commands, parameters and error codes are in the preinstalled `taku-open-access` skill ([Taku Proxy services](../system/assistant/assets/skills/taku-open-access/SKILL.md#taku-proxy-services)) and [taku-hyper3d](../system/assistant/assets/skills/taku-hyper3d/SKILL.md). Host regression: `bash system/assistant/test-taku-services-host.sh`.

## Taku Relay

The owner’s Relay account and computer bindings are shared with My projects.
Use `content call --uri content://org.agentos.assistant.open-access --method <method> --arg '<json>'`.
Use an empty object for methods without arguments. A pairing approval binds a computer
to the account. Access to shared projects still requires the computer’s existing Steward pairing.

| Method | Arguments | Scope | Result |
| --- | --- | --- | --- |
| `taku_relay/status` | None | `taku.control` | `signedIn`, `environment` |
| `taku_relay/regions` | None | `taku.control` | Available Relay regions |
| `taku_relay/quota` | None | `taku.control` | `used`, `limit`, `effectivePlan`, `overLimit`, `upgradeRequired` |
| `taku_relay/machines` | None | `taku.control` | Machines, targets, status, online state and quota |
| `taku_relay/pairing/inspect` | `code`, format `XXXX-XXXX` | `taku.root` | Computer name, fingerprint and quota to review |
| `taku_relay/pairing/approve` | `code`, optional `displayName`, `relayRegion` | `taku.root` | The bound machine |
| `taku_relay/pairing/deny` | `code` | `taku.root` | `status: "denied"` |
| `taku_relay/machines/update` | `machineId`, at least one of `displayName`, `relayRegion` | `taku.root` | The updated machine |
| `taku_relay/machines/revoke` | `machineId` | `taku.root` | `revoked` and independently `kicked` |
| `taku_relay/client-keys` | None | `taku.control` | Public key IDs, fingerprints and status |
| `taku_relay/client-keys/revoke` | `clientKeyId` | `taku.root` | `revoked` |

`taku_relay/status` answers at once. Every other method contacts the Relay service on a bounded
worker and returns `{"pending":true,"operationId":"..."}` in `result`; invalid arguments and a
signed-out account still fail in the first call. From the same UID and Android user, replace `ID`
below with that value and poll until the final result or error:

```sh
content call --user "$(am get-current-user)" --uri content://org.agentos.assistant.open-access --method operation/status --arg '{"operationId":"ID"}'
```

Polling needs `taku.control` or `taku.root`. At most two requests per UID and four in total can be
in flight; excess work returns `OPERATION_BUSY`. A submitted request can't be cancelled
(`OPERATION_NOT_CANCELLABLE`). Up to 16 completed results are kept for up to two minutes in memory;
a missing, expired or foreign ticket returns `OPERATION_NOT_FOUND`. If the account signs out or is
replaced before its result is read, the poll returns `ERR_SESSION_REPLACED`.

Machine and client key IDs are UUIDs. Review the name, fingerprint and quota with the user
before approving. Errors include `ERR_NOT_SIGNED_IN`, `ERR_RELAY_SIGN_IN`, `ERR_SESSION_REPLACED`,
`ERR_INVALID_REQUEST`, `PAIRING_NOT_FOUND`, `MACHINE_LIMIT_REACHED`, `MACHINE_NOT_FOUND`,
`MACHINE_OFFLINE`, `MACHINE_REVOKED`, `MACHINE_SUSPENDED` and `RATE_LIMITED`. Worker errors
can include `details.retryAfter` in seconds or the quota fields on a limit rejection.
A binding is removed when `revoked` is true. A false `kicked` means the edge has yet to confirm
disconnection. After an ambiguous write failure, read the current state before retrying.
The Assistant retains the Taku account credential. Key registration and session bootstrap are
available only through the signature-checked native gateway.
