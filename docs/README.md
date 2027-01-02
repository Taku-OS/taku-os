# Taku OS documentation

These are the engineering docs for this repository. For user-facing installation guides, tutorials, and generated API references, visit [docs.taku.ai/os](https://docs.taku.ai/os/) ([简体中文](https://docs.taku.ai/zh/os/)).

## Start here

- [Set up Taku OS (for AI agents)](agent-setup.md): live-manifest setup runbook for coding agents and manual installs
- [Getting started](getting-started.md): prerequisites, building from source, and running verification checks
- [Your first change](first-change.md): a 10-minute phone-free SDK exercise
- [Developer loop](developer-loop.md): day-to-day extension and verification workflow
- [Development](development.md): checks, toolchains, and module dependencies
- [Project structure](project-structure.md): complete map of repository modules
- [Current status](current-status.md): verified capabilities and device/emulator coverage
- [Real-device cases](cases.md): published Pixel 9 demo videos and the code behind each step
- [Contributing first tasks](contributing-first-tasks.md): scoped starter tasks for new contributors

## Reference & contracts

- [Protocol](protocol.md): the 13-method developer SDK protocol and parameter schemas
- [Device capabilities](device-capabilities.md): structured `device.capabilities` probe and degraded-mode contract
- [Versioning](versioning.md): version numbers and release rules
- [Raw Android interfaces](raw-android-interfaces.en.md) ([pointer](raw-android-interfaces.md)): standard Android commands and system interfaces on device
- [Android API guide](android-api-guide.md): capability catalog and Android interface guide
- [System AI data contract](system-ai-data-contract.md): structured data contract for System AI consumers
- [Local socket security](local-socket-security.md): peer-UID and permission gating for on-device abstract sockets
- [Security hardening audit (2026-12-03)](security-hardening-audit-2026-12-03.md) & [hardening todo](security-hardening-todo-2026-12-03.md) (中文): Enforcing SELinux, non-root daemon, and `user/release-keys` verification audit and tracking checklist
- [Feed recommendation API](feed-recommendation-api.en.md) ([中文](feed-recommendation-api.md)): Feed ranking and recommendation contract
- [Standards](standards.md): repository quality, security, and documentation gates
- [Third-party materials](third-party-materials.md): upstream provenance and license boundaries

## Agents, runtime & extensions

- [Runtime updates](runtime/updates.md) covers device behavior and [local signed QA](runtime/qa-channel.md). See the [Pixel 9 verification report](runtime/pixel-qa-2026-12-29.md).
- [Daily runtime monitoring](runtime/monitor.md) covers [upstream checks](runtime/upstream.md), [trusted channel configuration](runtime/channel.md) and [release verification](runtime/release.md).
- [Agent module](agent-module.md): assistant session, runtime orchestration, and UI gateway
- [Agent harness](agent-harness.md): versioned context, receipts, and skill lifecycle
- [Agent open access](agent-open-access.md): OS-wide agent access contract and interface parity
- [Extensibility](extensibility.md): extension model and design boundaries
- [Plugins](plugins/README.md): system / God Mode plugin host, manifests, and examples (see also [Skill/MCP tutorial](https://docs.taku.ai/os/extensions/first-plugin/))
- [Proactive event bus](proactive-event-bus.md): conversation bindings, cadences, waits, cron, proposals, and first-party sources
- [Schedule decisions](schedule-decisions.md) covers confirmed plans, trusted session inputs and conflict updates
- [Proactivity trigger design](proactivity-trigger-design.md): screen hint triggers and observer model
- [Notebook reference interface](notebook-reference.md): exact-source recall, image grants, video samples, and Figma motion skill
- [Background workspaces](background-workspaces.en.md) ([中文](background-workspaces.md)): multi-display background execution and assistant workspace management
- [Dedicated screens status](dedicated-screens-status.md) & [UI fields](dedicated-screens-ui-fields.md): dedicated display surface state and schema

## Subsystems & UI specifications

- [Assistant composer](assistant-composer.md) & [entry voice spec](assistant-entry-voice-spec.md): voice bar, side-button entry, and composer interaction
- [Assistant recovery](assistant-recovery.md) & [session removals](session-removals.md): failure recovery, reconnect, and session lifecycle
- [Panel rebuild spec](panel-rebuild-spec.md): implemented Panel contract, cutover requirements, and acceptance evidence
- [Generative UI composition state spec](generative-ui-composition-state-spec.md): the retired component-catalog design of generated UI, kept for its state and data rules
- [Audio engine spec](audio-engine-spec.md) & [progress](audio-engine-progress.md): on-device speech, TTS, and `audio.*` sessions
- [Audio Live promotion security](audio-live-promotion-security.md): security review of the Live foreground-service entry point
- [Dynamic Island architecture](dynamic-island-architecture.md), [developer guide](dynamic-island-developer.md) ([中文](dynamic-island-developer.zh-CN.md)), [v2 spec](dynamic-island-v2-spec.md), [handoff](dynamic-island-handoff.md), [chat handoff spec](dynamic-island-chat-handoff-spec.md), [lock screen spec](dynamic-island-lock-screen-spec.md), and [progress](dynamic-island-progress.md)
- [Lock screen](lock-screen.md): lock screen integration and notification cards, with the [notifications developer guide](lock-screen-notifications-developer-guide.md) and [notification AI actions](notification-agent-actions.md)
- [Taku account integration spec](taku-account-integration-spec.md) (中文): account sign-in and credential integration

## Operations, releases & testing

- [Release manifests](releases/README.md): Pixel 9 (`tokay`) manifests and cloud builder release pipeline
- [Agent app releases](agent-app-releases.md): `agent-ui` release channels and historical stable registry
- [Pixel 9 test updates](pixel9-test-updates.md): device testing and OTA verification workflow
- [Build machines](build-machines.md): per-host CPU, memory, and Ninja/Soong machine profiles
- [Release variants](release-variants.md): `TAKU_BUILD_VARIANT` and `TAKU_RELEASE_HARDENED` switches and leak gates
- [L2 module sync](l2-module-sync.md): single-module platform rebuild and differential `adb sync`
- [L3 APK push](l3-apk-push.md): fast incremental APK iteration on device/emulator
- [Dev fastpath E2E record (2026-12-02)](dev-fastpath-e2e-2026-12-02.md): end-to-end L2/L3 verification record
- [Google services](google-services.md): optional GMS and Play Store integration notes
- [Acceptance](acceptance.md) & [scenario acceptance](scenario-acceptance.md): system acceptance definitions and scenario baselines
- [OpenTable reconnect verification](dining-booking-reconnect-verification.md)
- [Source migration](source-migration.md): upstream component migration notes
- [Ecosystem strategy](ecosystem-strategy.md): contributor tracks and public contract principles

## Project & archive

- [Architecture](../ARCHITECTURE.md) · [Philosophy](../PHILOSOPHY.md) · [Contributing](../CONTRIBUTING.md) · [Changelog](../CHANGELOG.md)
- [Pitfalls](pitfalls/README.md): common Android/mobile development pitfalls
- [Archived notes & pre-launch records](archive/README.md): dated milestone investigations and pre-launch checklists
- [OS versioning research](research/os-versioning-2026-10-25.md): historical research notes on ROM versioning strategy
- [Review & acceptance logs](reviews/HISTORICAL-LANGUAGE.md): historical verification records

- [PR #185 merged-main verification](reviews/gui-polish-pr185-2026-12-09/README.md): card access boundaries, isolated emulator evidence and APK pin

- [PR #192 merged-main verification](reviews/shortcut-engine-pr192-2026-12-09/README.md): Shortcut boundaries, component builds and isolated emulator checks

- [PR #193 merged-main verification](reviews/efficient-ci-pr193-2026-12-09/README.md): CI security review, restored negative tests, Feed regression and published APK pin

- [PR #139 merged-main review](reviews/live-tryon-pr139-2026-12-10/README.md): CR resolution, LIVE access boundaries, manual tests and isolated emulator evidence

- [PR #140 merged-main verification](reviews/character-tryon-pr140-2026-12-10/README.md): Character CR fixes, Home session ownership, device probes and APK pin

- [Surf and BScreen review](reviews/surf-bscreen-2026-12-11/README.md): favicon clear race fix, isolated Android probes and Surf screenshots
- [Composio Connector acceptance](reviews/composio-connector-2026-12-10/README.md): real Gmail OAuth, callback boundaries, final list-return regression and deployment limits
- [PR #170 merged-main review](reviews/calendar-pr170-2026-12-10/README.md): calendar account boundary, isolated emulator checks and APK pin
- [PR #177 TikTok 与输入法草稿复核](reviews/tiktok-pr177-2026-12-10/README.md)
- [PR #165 merged-main review](reviews/higgsfield-pr165-2026-12-10/README.md): media delivery ownership, manual checks and isolated emulator receipts
- [Boot animation emulator acceptance](reviews/boot-animation-2026-12-10/README.md): cloud build, real cold-boot screenshots and remaining setup-wizard issue.
