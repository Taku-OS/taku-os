# Changelog

Versioned, user-facing records following Keep a Changelog conventions. Source-project package versions (`0.1.0`) and individual component versions are distinct from TakuOS ROM release versions (`1.4.x`).

## Unreleased

### Fixed
- Keep background-screen rendering and Assistant resource loading working under enforcing SELinux, including Assistant APK updates installed on an existing device.
- Read background-app accessibility results in an isolated helper, preserving the broker's third-party access boundary and keeping credentials outside the callback process.

### Added
- Add an x86_64 Windows emulator build target, export script, and cloud build driver (`emulator-x86_64-202612030738` preview).
- Add a durable proactive event bus to the task service and wire the five P0 proactive event sources with CI gating. Conversations can subscribe to event sources with immediate, batched, or silent delivery, one-shot waits, and cron schedules; due events become queued tasks, while Agent-created bindings ask before each run. Events arrive as bounded, untrusted Harness context and can be managed via `events/*` or the Agent `events` tool.
- Add five Android device proactive event sources to the event bus: `screenshot` and `file_download` (MediaStore metadata only, Taku's own and sensitive-app files skipped), `sms` (verification codes and other one-time codes are always dropped before the bus; bills, deliveries, travel and notices pass, personal messages only from allow-listed senders), `device_context` (charging, Bluetooth audio, car and driving transitions with a 10 s settle window and 60 s cooldown) and `missed_call` (contacts by default, unknown numbers only when allow-listed). All are private: only the user can bind them.
- Add sender selectors (`allowSenders`, `allowPatterns`, `denySenders`, `denyPatterns`) to `notification`, `sms` and `missed_call` bindings, so chat notifications can wake a conversation for chosen people or groups only; existing bindings are unchanged.
- Add server-side snooze for event proposals (`events/snooze` with `delayMinutes` or `snoozeUntil`): the snooze time is persisted, survives restarts, and the proposal asks again with a fresh notification when it is due.
- Add Proactivity to Taku Agent's settings. See what can wake Taku without a message from you (notifications, arrivals, calendar, finished tasks, Memory nudges and schedules), switch each source on or off, set quiet hours, and choose per subscription whether it asks first, delivers right away, as a digest or silently, and whether a wake may change anything. The four private sources ask for your permission the first time. What the event bus proposes now appears as a card in the conversation with Confirm, Dismiss and Later, and a turn an event started is marked in the stream instead of looking like your own message.

### Fixed
- Keep model connection switches and composer send reservation in one synchronization boundary; after a lost switch response, reconcile the connection before accepting another send.
- Pass menu-scan context as photo attachment metadata instead of text framing, and restore a failed spoken menu request into the shared editable input draft after a busy rejection or expired photo without overwriting existing drafts.
- Keep bundled white Feed glyphs visible on light cards, including the Feed Lab illustration and header sparkle.
- Drop deleted Magpie routing groups from composer choices and sends even when cached by the runtime, falling back to the current assistant route.

## [1.4.4] - 2026-12-02

*Tag: `v1.4.4-20261202140001` · Pixel 9 (`tokay`) Android 17 / API 37 developer preview*

### Security
- Harden local services and app permission boundaries across Taku system providers, local sockets, and the central App Permission Center (`content://org.agentos.assistant.permissions`, default `deny`).

### Added
- Add **Taku Surf** (`org.taku.surf`) browser and `TakuSurfBrowserOverlay` default-browser support to development images, featuring a full-width address bar, bottom navigation bar, persistent tabs, custom User-Agent settings page, Home web-app installation, and shared Agent controls (`sessions/closeAll`, tab count, and current-page indicator).
- Add WhatsApp group dining flow (`dining/poll/*`) with poll watch, booking decisions, calendar/ride continuations, and verified reservation receipts.
- Add system camera menu scanning with voice-driven ordering app generation.
- Port Taku Account login and Taku Credits fallback into System AI.
- Add Notebook video reading, live background presentation, and the Figma motion skill.
- Add screen-owner focus check for extensions.

- When a background app needs you to log in or enter a code, Taku keeps that screen open and shows it as a card in the conversation, so you can open it and finish there instead of only being told to go to the app.
- Keep background screens working while the phone is locked: the lock screen no longer stops the apps on them, so a task continues after the power key instead of seeing only black frames.
- Keep each background screen awake while it exists. It no longer turns off after the screen-off timeout while the Agent is working, so observing an app it just opened no longer keeps failing with `SCREEN_OFF`.
- Reorganize Taku BScreen into active workspaces, settings, and app permissions. Adjust the workspace limit directly with minus and plus buttons.
- Keep the Taku Home BScreen handle visible while its preview cards open and collapse.
- Keep ready BScreen workspaces and their Home previews after a read-only follow-up. BScreen defaults to asking Jev before automatically closing eligible workspaces. It preserves saved choices and uses a model only when Taku AI Jev is enabled and a route is configured.
- Put the expand action over the live floating preview and show a green dot for Ready in the full-screen preview.
- Use **Open With BScreen** in the Taku Home app menu or `workspaces/launch` to launch an app on a background screen.
- Add `taku_phone.inspect_ui` and `workspaces/inspectUi` for on-demand reading of visible Android controls on an Agent-controlled BScreen.
- Close an individual BScreen from its Home preview. The expanded sidebar blurs Home behind the preview cards.
- Home marks apps open on a BScreen. Tap a marked icon to confirm takeover of its screen.
- Clear a Home BScreen badge when the app has closed and only an Android permission prompt, resolver, or chooser remains. Apps still open behind another app on the same BScreen keep their badges.
- In the live viewer, **Stop** releases a BScreen after takeover. Home updates the count after the screen closes.
- Fade the Home backdrop blur in and out with the BScreen preview cards. The cards and their controls stay sharp (#27).
- Match the BScreen instruction editor to the Agent chat composer in light and dark appearances (#28).
- Keep BScreen instruction drafts when model preflight fails and show the connection problem in the viewer (#35).
- Close long-running BScreen workspaces from Home after sustained rendering. Frame capture releases its graphics fences, and the display host can stop without creating a file (#29).
### Fixed
- Scope power-key screenshots to their overlay's own message and reject unknown screenshot invocation triggers.
- Address Notebook migration, source lookup, clipboard, and performance issues.
- Verify `TakuSurfBrowserOverlay.apk` directly under `system_ext/overlay` during image artifact checks.

## [1.4.3] - 2026-11-28

*Tag: `v1.4.3-20261128133432` · Pixel 9 (`tokay`) Android 17 / API 37 developer preview*

### Added
- Add **Taku Notebook** social-media screenshot collection, system arrival reminders, and ROM preinstallation.
- Extract shared Taku core product configuration (`image/taku-core.mk`) and add Pixel 9 `tokay` mixed-build tooling with LineageOS `releasetools`.
- Pin TakuAgent `0.5.5` (`versionCode 17`).

### Fixed
- Verify BScreen launcher integration, retain background tasks across handoffs, and fix screen-power handling for background workspaces.
- Address nine voice, overlay, recording, and app-install issues in the assistant runtime.
- Validate Expo dependencies against the locked SDK in CI.

## [1.4.2] - 2026-11-26

*Tag: `v1.4.2-20261126133249` · Pixel 9 (`tokay`) Android 17 / API 37 developer preview*

### Added
- Introduce **Single Chat** in TakuAgent (`0.5.2`–`0.5.4`, `versionCode 14`–`16`) with persistent **TAKU**, **Tasks**, live task status capsules, navigation drawer, sidebar panels, plugins entry, and live model thinking stream in chat.
- Integrate **Taku Lock Screen** (`system/lockscreen/`) into SystemUI, rebased onto Dynamic Island.
- Support third-party live activities in **Dynamic Island** (`system/island/`) with per-UID caller isolation, native heads-up fallback when all 128 slots are full, and screen-unlock reveal recovery.
- Add **Dynamic Island chat handoff** (`docs/dynamic-island-chat-handoff-spec.md`): turns left running when leaving chat hand off silently and reveal their expanded island card upon completion, question, or failure, with `assistant/handoff` and `assistant/reclaim` Agent methods.
- Integrate the Codex–Magpie Gemini runtime, one-shot invocation screenshots on first message, and friendly labels for MCP tools.
- Enable taking over any app at any time on a dedicated background screen, and mute framework audio playback on dedicated displays.
- Add optional persistent kernel prebuilt cache and build stage timing baseline (`timing-baseline.json`), plus local socket policy tests and standalone APK rollback support.

### Security
- Harden God Mode plugin installation/RPC boundaries and enforce caller authorization on SystemUI Dynamic Island and Launcher3 Recents providers.

### Fixed
- Fix tapping an expanded Taku Dynamic Island card opening Taku Home instead of the target conversation.
- Fix **New chat** on Taku Home landing in the current conversation or dropping taps during an active send.
- Fix long-pressing the assistant entry briefly surfacing the previous finished reply; holds now start from a clean card (`assistant/get` reports `turn: null`).
- Fix in-app Action Button assistant invocation, disable edge glow during Agent Chat output, soften Live mode glow, and pin sent messages with recent-conversation ordering.
- Reorganize Taku BScreen into active workspaces, settings, and app permissions, with Home preview blur fade, close-from-preview, **Open With BScreen**, live viewer **Stop**, draft retention on preflight failure, and graphics fence release on long-running workspaces.

## [1.4.1] - 2026-11-23

*Tag: `v1.4.1-20261123123146` · Pixel 9 (`tokay`) Android 17 / API 37 developer preview*

### Added
- Add first-run **Taku Home onboarding** (intro, user name, AI connection step with ChatGPT one-tap/device-code sign-in, TypeSafe/OpenRouter Jev key setup, and Fal audio key setup, followed by **You're all set** over the Feed), backed by `Settings.Secure` `taku_onboarding_step`, `content://org.agentos.agent.home-onboarding`, `account/status`, `account/login/*`, and `jev/*`, plus opt-in device-local replay (`taku_onboarding_test_mode=1`).
- Package ONNX Runtime JNI directly in the ROM `TakuMemory` APK with safe keyword-only fallback when native linking fails.
- Speed up **Taku Memory 0.16.0** recall (~159 ms → ~55 ms at 50k memories in host benchmarks) with identical rankings via parallel vector/keyword search, 64-query vector caching, covering SQL indexes, and throttled pruning ([acceptance](docs/reviews/taku-memory-0.16.0-2026-11-20/README.md)).
- Pin TakuAgent `0.5.1` (`versionCode 13`).

### Fixed
- Preserve independent display power groups on Android 17 so background workspaces stay awake while the Agent works and keep running while the phone is locked instead of returning `SCREEN_OFF` or black frames.
- Fix TypeSafe Jev onboarding endpoints, ChatGPT sign-in cancellation rollback, Jev `JEV_NOT_CONFIGURED` scene-binding lookup, onboarding polling backoff, and SystemUI sign-in capsule styling.
- Render agent reference links as short, safe links and hide raw `release_apps` tool names and JSON output from chat UI.

## [1.4.0] - 2026-11-18

*Tag: `v1.4.0-20261118070714` · First public Android 17 / Pixel 9 (`tokay`) developer preview & ARM64 emulator image*

### Added
- Publish the Android 17 / API 37 Pixel 9 (`tokay`) developer preview OTA, matching Recovery images, and distributable ARM64 emulator image.
- Add **Taku Audio** (`org.agentos.audio`) launcher entry and shared Android settings (`content://org.agentos.audio.open-access`) for fal keys, default voice model, desktop dictation backends (Zipformer and fal Whisper), video/call translation, local reading, and audio status.
- Share Audio Engine between AssistantEntry and the desktop composer with real microphone PCM RMS waveforms, incremental fal Whisper dictation previews, and bounded capture/finalization.
- Remove the 100-card Feed limit with unified SQLite storage, durable `/events` history catch-up and live listening, `feed/generate` natural-language card creation, and HTTP/HTTPS/LAN image support in Chat GenUI and Feed cards.
- Stream main-model `@taku.reply/1` components and typed data directly into chat cards with native validation, progressive assembly, `reply/read` Agent access, and the unified 37-component `taku-chat-feed-1` catalog shared with Home Feed.
- Migrate GenUI native contracts, stream parsing, Matter state/sources, gateway, and audio sessions to Kotlin while preserving Java call interfaces, JSON protocols, and persistence formats.
- Advance **Taku Memory** through `0.8.0`–`0.15.1`: English privacy rules, quantized embeddings (37 MB APK), selectable consolidation models with lower token cost, proactive bedtime/notification reminders with deadlines/stakes/attendance conflict checks, "Hand to Agent" read-only tasks, experimental Home Feed cards and `feed/generate` descriptions, card lifecycle/reaction read-back (`nudges`), and synchronized notification/hint/card state ([0.15.1](docs/reviews/taku-memory-0.15.1-2026-11-10/README.md), [0.15.0](docs/reviews/taku-memory-0.15.0-2026-11-09/README.md), [0.14.1](docs/reviews/taku-memory-0.14.1-2026-11-09/README.md), [0.14.0](docs/reviews/taku-memory-0.14.0-2026-11-07/README.md), [0.13.0](docs/reviews/taku-memory-0.13.0-2026-11-05/README.md), [0.12.0](docs/reviews/taku-memory-0.12.0-2026-11-05/README.md), [0.11.0](docs/reviews/taku-memory-0.11.0-2026-11-04/README.md), [0.10.0](docs/reviews/taku-memory-0.10.0-2026-11-03/README.md), [0.8.2](docs/reviews/taku-memory-0.8.2-2026-11-03/README.md), [0.8.1](docs/reviews/taku-memory-0.8.1-2026-11-02/README.md), [0.8.0](docs/reviews/taku-memory-0.8-2026-10-29/README.md)).

### Fixed
- Fix Taku Memory `org.agentos.agent` self-recording exclusion, `nudges` open-access allowlisting, UTF-16 emoji truncation on Feed pins, AI-generated card expiry maintenance, and same-kind card ordering.
- Fix GenUI lock ordering, on-demand reclamation of temporary Matter projections, `notSent` retry IDs, numeric decimal precision on Hermes, and SVG/media error handling.

## [Pre-1.4.0 / Early Development]

### Milestones (2026-10-10 – 2026-11-02)
- **Generative UI V2 & local component gallery**: Moved to V2 typed content, stable IDs, Zustand shared state, native Matter subscriptions, intent-sized weather cards (`full_size` / `medium_size` / `small_size`), progressive field assembly, and the [local component gallery](system/agent-app/README.md#local-component-gallery) (`npm run gallery` in `system/agent-app`) ([V2 acceptance](docs/reviews/generative-ui-v2-2026-11-02/README.md)).
- **Taku Memory 0.1.0–0.7.0**: Shipped standalone Memory APK (`org.agentos.memory`) with accessibility/notification capture, on-device `bge-small-zh` vector + graph hybrid retrieval, nightly consolidation into board and user cards, durable batch analysis queues, bilingual UI, and on-demand `memory_search` / `memory_get` tools ([0.7.0](docs/reviews/taku-memory-0.7-2026-10-28/README.md), [0.5.0](docs/reviews/taku-memory-0.5-2026-10-28/README.md), [0.2.0](docs/reviews/taku-memory-batches-2026-10-22/README.md), [0.1.0](docs/reviews/taku-memory-2026-10-22/README.md)).
- **TakuOS versioning & branding**: Established [TakuOS versioning and releases](docs/versioning.md), three-part product versions (`TakuOS 1.0.1` / `1.1.0` / `1.2.0`), numeric ordering, downgrade prevention, and Google system services integration ([versioning verification](docs/reviews/versioning-2026-10-26/README.md)).
- **System Surfaces SDK 0.2**: Exposed `showHint`, `showChoice`, and `showResult` over protocol v2 with cross-app capsules, expanded cards, and standalone Android SDK JAR ([API](system/surfaces/API.md), [acceptance](docs/reviews/system-surfaces-alignment-2026-10-21/README.md)).
- **Assistant v51–v56 & on-device Magpie**: Added on-phone Magpie routing for Codex App Server, CommonMark/GFM Markdown rendering, collapsed worklogs, keyboard dismissal, and draft recovery ([v55/v56](docs/reviews/magpie-runtime-2026-10-19/README.md), [v54](docs/reviews/markdown-rendering-2026-10-19/README.md), [v53](docs/reviews/conversation-worklog-2026-10-19/README.md), [v52](docs/reviews/composer-keyboard-2026-10-19/README.md), [v51](docs/reviews/native-conversation-2026-10-18/README.md)).
- **Harness, Skills & on-phone app generation**: Validated versioned Harness context, receipts, pinned-commit community skills, and on-phone pure-Java app compilation/installation on emulator ([Harness](docs/agent-harness.md), [native apps](docs/archive/agent-system-app-acceptance-2026-10-15.md)).
- **Foundation & initial Pixel 9 candidate**: Consolidated system-component sources in this repository, built and flashed the initial 2026-10-11 Pixel 9 Android 16 candidate, validated standalone networking and cold-boot recovery on 2026-10-15, and established the zero-dependency capability SDK/CLI (`package.json` `0.1.0`) and [current engineering status](docs/current-status.md).
