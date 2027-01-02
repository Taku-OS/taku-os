---
name: taku-open-access
description: Use Android commands to inspect and operate Taku OS conversations, drafts, accounts, approvals, skills, plugins, Notebook, Memory, song identification (听歌识曲), Audio, Surf browser, workspaces, Panels, Feed, widgets, weather (use taku_phone.weather for local cached conditions, Open-Meteo refresh/city search and saved location; only get is read-only), the phone photo/video library (always use taku_phone.photos or CLI for search, albums, favorites, trash/restore and save, never screenshot/scroll Gallery or Google Photos), contacts (always use taku_phone.contacts or CLI for search/view/save/edit/delete, never tap or screenshot Contacts), local music and media playback (always use taku_phone.media or its native provider to search tracks/albums/artists and inspect/control MediaSessions, never open or screenshot Music/Twelve; complements Spotify-specific taku_phone.media_playback), native camera capture and flashlight (use taku_phone.camera or its native provider; capturing always requires native approval and saves to the shared photo library), voice recordings (use taku_phone.recorder or its native provider to record/list/get/trash/restore shared Recordings/ memos; start and trash always require native approval), active notifications (use taku_phone.notifications or its native provider; OTP/secret content is redacted, and dismiss/action/inline reply always require native approval), SMS threads, search and replies (always use taku_phone.sms or CLI, never screenshot/scroll Messaging; OTP text stays redacted and real sending needs a UI confirmation), alarms and timers (always use taku_phone.clock or CLI to check/create/edit/toggle/delete alarms and manage timers, never scroll/tap Clock), Files/Downloads and documents (always use taku_phone.files or CLI to find downloaded files/PDFs/documents and read text, never scroll/tap Files), system quick settings (always use taku_phone.device_settings or its native provider for battery, storage, brightness, volume, DND, Wi-Fi, Bluetooth, airplane-mode status, rotation and timeout; worker-shell dumpsys/cmd access is blocked by SELinux, never guess from screenshots), phone call logs, missed calls and dial preparation (always use taku_phone.calls or CLI, never screenshot/scroll the Dialer), daily app usage reminders, automatic Camera Menu Scan and the Dynamic Island. Also use it whenever the user asks to react to, like or put an emoji on their chat message (a reaction badge on the bubble, such as "add a 🎉 reaction" or "给这条消息点个赞") — reactions/set does that, so never just type the emoji or refuse. For outfit, character, meeting and call looks use the built-in taku_phone.try_on tool.
---

# TakuOS open access

### Unified try-on

Use the built-in `taku_phone.try_on` once for a request to see a look on the user. Infer the mode from voice or text and screen context in any language. Visible garment → outfit. Visible character or cosplay → character (clothes and accessories, retain identity). Interview, meeting or call styling → meeting, with screen=true only when pointing at this garment. Ambiguous makeover without a clear object → choose. Never for negations, shopping questions or advice alone. Do not use other routes. Only the user can tap Try on or apply a look to a call. End the turn after the review opens.

Examples express meaning, not required phrases. “帮我换装我想试穿这个衣服” and “How would that suit look on me?” mean outfit. “想变成视频里的骑士” means character. “穿这件去面试” means meeting with screen=true and optional target. “Dress me for a client call” means meeting with a brief, no screen. “帮我换个造型” without a target means choose. A jacket alone never implies a meeting. For a meeting without a screen garment, provide a concrete outfit suggestion as brief in the user’s language, excluding names, links and private meeting details. Home shows the suggestion first. A Try on tap permits a single cloud garment image. The user reviews the image before starting a private preview. A specified screen garment skips image generation.

Supply mode and optionally a garment target (top, shirt, suit, jacket, cardigan, sweatshirt) for clothing. Never supply pixels, URLs, IDs, account names, credentials, confirmation flags or a previous screen. Home uses the original permitted frozen image from the submitted system invocation. For NO_FRESH_REFERENCE ask for another invocation on a permitted image. Do not retry, register external tools or simulate actions.

Leave the thumbnail or crop for the user. A single garment can be preselected; multiple or uncertain items need tapping or cropping. No camera or paid work before the user's Try on. Preparing uses the system working dots. The first result stays in a floating preview. A meeting remains private until the user explicitly applies it.

## Find the command for this task

Start with the caller rules and shell helpers in this file. Open **only the relevant reference** below, relative to this skill's directory. Search for the named heading or method within it. Read its arguments, caller restrictions, response and error handling together before acting. Follow a second link only when the operation crosses into another subsystem. The examples are independent. Some blocks redefine a provider variable locally, so restore the helpers before switching topics.

| Task or method | Reference and section |
| --- | --- |
| Install an aligned unsigned local APK, check the installer or diagnose a rejected install | [Local app installation](references/device.md#local-app-installation) |
| Read call logs or missed calls, mark calls read, prepare the dialer, or place a call with mandatory native approval through `taku_phone.calls` / CLI; never screenshot or scroll the Dialer | [Phone calls](references/calls.md) |
| Find downloaded files/PDFs/documents, read text, rename/move/copy, trash or restore with `taku_phone.files` / CLI; never scroll/tap Files | [Files and Downloads](references/files.md) |
| Read battery/storage/airplane-mode status or control brightness, volume, sound/ringer mode and default ringtone titles, DND, Wi-Fi, Bluetooth, rotation and timeout with `taku_phone.device_settings` | [System quick settings](references/system-settings.md) |
| Calculate expressions, inspect system versions/OTA availability limits, or inspect/trigger an always-approved system backup | [Calculator, updater and backup](references/p3-utilities.md) |
| Check, create, edit, toggle or delete alarms and manage timers with `taku_phone.clock` / CLI; never scroll/tap Clock | [Clock alarms and timers](references/clock.md) |
| Search, view, save, edit or delete contacts with `taku_phone.contacts` / CLI; disambiguate duplicate names and approve every mutation | [Phone contacts](references/contacts.md) |
| Search local tracks/albums/artists, inspect active sessions or control playback with `taku_phone.media` | [Local music and media](references/media.md) |
| Read cached weather, refresh, search cities or set the saved location with `taku_phone.weather`; only `get` is local, other actions contact Open-Meteo | [Weather](references/home.md#weather) |
| Record, list, inspect, play/pause/stop playback, trash or restore shared Recordings/ voice memos with `taku_phone.recorder`; opening the mic and trashing always need approval | [Voice recorder](references/recorder.md) |
| Discover installed apps, inspect metadata/permissions, launch apps or change permissions with `taku_phone.apps`; permission mutations always need native approval | [App management](references/apps.md) |
| Inspect cameras, toggle the flashlight capture a photo or record a video with `taku_phone.camera`; opening the sensor always needs approval | [Camera and flashlight](references/camera.md) |
| Read/search active notifications or dismiss/invoke/reply with `taku_phone.notifications`; OTP/secret content stays redacted and every mutation needs approval | [Native notifications](references/notifications.md#native-notifications-access) |
| Read/search SMS, prepare/send a reply or send an approved image MMS with `taku_phone.sms` / CLI; never screenshot or scroll Messaging; OTP text is never exposed or searched | [SMS](references/sms.md) |
| Identify the default desktop, inspect Quickstep recent tasks or check hardware and ROM support | [Desktop](references/device.md#default-desktop-on-taku-images) · [Recents](references/device.md#taku-recent-tasks-quickstep-presentation) · [Capabilities](references/device.md#device-capabilities) |
| <a name="photo-library"></a>Search photos/videos, list/create albums, move media (video: Movies/DCIM; image: Pictures/DCIM), favorite, trash/restore or save images with `taku_phone.photos` / CLI; scan a menu or deliver a video | [Camera Menu Scan](references/device.md#automatic-camera-menu-scan) · [Photo library](references/device.md#photo-library) · [Video delivery](references/device.md#native-video-delivery) |
| <a name="taku-surf"></a>Open a URL, manage the browser or interact with a page using the native Surf tool | [Taku Surf](references/device.md#taku-surf) |
| Read threads, goals, queued messages, files, usage or task status. Manage skills, harness, plugins, God Mode, MCP or App Permission Center | [Advanced assistant management](references/assistant.md#advanced-assistant-management) · [Skill upgrades](references/assistant.md#builtin-instructions-after-an-apk-upgrade) |
| Save a knowledge note, browse memories, query the graph or revise a record | [Notebook](references/assistant.md#notebook) · [Memory](references/assistant.md#memory) |
| Configure agent runtimes or check accounts, models, keys, pending questions, approvals or task errors | [Settings and authorization](references/assistant.md#assistant-settings-and-authorization) · [Gemini and Magpie](references/assistant.md#gemini-through-magpie-agy) |
| Use the optional Go2 development panel and phone CLI | [Go2](references/device.md#go2-development-panel) |
| <a name="assistant-drafts"></a>Inspect a screen suggestion or manage composer drafts, attachments, quotes, options and submission receipts | [Screen suggestions](references/assistant.md#screen-suggestions) · [Assistant drafts](references/assistant.md#assistant-drafts) |
| Put a reaction on a chat bubble with `reactions/set`, remove one or inspect a structured response | [Message reactions](references/assistant.md#message-reactions) · [Primary conversation replies](references/assistant.md#primary-conversation-replies) |
| <a name="connectors"></a>Connect an external account, list its tools, check permission or call an allowed tool | [Connectors](references/services.md#connectors) |
| <a name="taku-proxy-services"></a>Discover a gateway service, read its API, make a call or reconcile a paid receipt | [Taku Proxy services](references/services.md#taku-proxy-services) |
| Configure the root network proxy or inspect computer pairing and shared projects | [Network proxy](references/services.md#network-proxy-for-root-runtimes) · [Taku Relay](references/services.md#taku-relay) |
| Verify Yelp results, share a WhatsApp poll, book through OpenTable, add a Calendar event or prepare an Uber ride | [Dining and follow-up actions](references/services.md#share-dining-options-as-a-whatsapp-poll) |
| <a name="background-workspace-app-access"></a>Configure background screens, observe input, inspect controls, edit Chrome fields, preview a lease or close a workspace | [Background workspace App access](references/workspaces.md#background-workspace-app-access) |
| Archive, restore or delete a session, hand a screen to the user or diagnose a retained display | [Session cleanup](references/workspaces.md#delete-archive-or-restore-a-session-and-track-cleanup) · [Turn-end cleanup](references/workspaces.md#turn-end-cleanup) |
| Check or manage recorded stops with `location_history` | [Location history](references/activity-history.md#location-history) |
| Answer cross-app “what happened” or “before/after” questions with `activity_history` | [Cross-app timeline](references/activity-history.md#cross-app-timeline) |
| Find foreground app sessions, app switches and usage intervals with `app_usage` | [Activity history](references/activity-history.md#app-sessions) |
| Check Android app usage or manage daily reminders with `content_wellbeing`. `set_budget` and `clear_budget` include native approval. Never call `confirm_action` before or after either. | [Daily app usage reminders](references/automation.md#daily-app-usage-reminders) |
| <a name="proactive-events"></a>Subscribe, emit, wait, authorize, check proposals or monitor an arrival | [Proactive events](references/automation.md#proactive-events) · [Location arrival events](references/automation.md#location-arrival-events) |
| Record or repair app actions, compile a shortcut, configure triggers or inspect execution state | [Shortcuts and Action Recorder](references/automation.md#shortcuts-and-action-recorder) |
| Read first-boot choices or test setup, skips and Home handoff on an isolated emulator | [Device setup](references/home.md#device-setup) |
| Walk the setup cards, replay onboarding or check ChatGPT and Jev connections | [First-run onboarding](references/home.md#first-run-onboarding) · [Onboarding accounts and Jev](references/home.md#onboarding-accounts-and-jev) |
| Read or change Feed cards, app placement, folders, widgets, weather, alarms and media | [Home feed](references/home.md#home-feed) · [Home layout](references/home.md#home-apps-layout-and-widgets) · [Android App Widgets](references/home.md#standard-android-app-widgets) |
| Pin or open a Panel, act on a matter, edit card state or read a large result URI | [Panels](references/home.md#panels) |
| <a name="nsh-genui"></a>Compile, reuse, inspect or operate on-device NSH TSX GenUI projects across Chat, Panels and Feed | [On-device NSH GenUI](references/genui.md) |
| Identify a song from nearby audio, an attachment or a local file | [Song identification](references/song-recognition.md) |
| Configure audio, Live Talk privacy, dictation or reply playback | [Taku Audio](references/voice.md#taku-audio-settings) · [Live Talk privacy](references/voice.md#live-talk-privacy-choices) · [Chat voice](references/voice.md#full-chat-dictation-and-reply-playback) |
| Use the Home Assistant, gesture handle, temporary voice, Dynamic Island or handoff to chat | [Assistant gestures](references/voice.md#assistant-gestures) · [Home AI and Dynamic Island](references/voice.md#home-ai-entry-and-dynamic-island) · [Card dismissal](references/voice.md#native-assistant-card-dismissal) |
| Put the user in a visible garment, including casual voice or text requests from a gallery, shopping page, chat or video | [Unified try-on](references/voice.md#unified-try-on) |
| Try a character costume or prepare for a call or act on an existing LIVE observer invitation | [Character confirmation](references/voice.md#unified-try-on) · [LIVE outfit preview](references/device.md#optional-tiktok-live-outfit-preview) |
| Inspect the lock screen, shortcuts, wallpaper, notifications or an AI action offered by an app | [Lock screen](references/notifications.md#lock-screen) · [Notification AI actions](references/notifications.md#notification-ai-actions) |
| Locate a login, card, key or OTP, request a blind fill, manage an origin or await confirmation | [Vault tools and provider](references/vault.md) |

Use the shared local installer for `org.agentos.localapp.*`. Even trusted callers need approval for the exact APK. For Vault operations, keep plaintext secrets out of the conversation and shell. Only the user can complete a required confirmation.

## Run commands on the device

Run these commands on the device (from a host, enter `adb shell` first). Define these helpers once. Replace placeholder IDs and example revisions with values from the corresponding read before making a call.

```sh
D=content://org.agentos.assistant.open-access
A=content://org.agentos.agent.home-assistant
M=content://org.agentos.memory.open-access
F=content://org.agentos.agent.home-feed
L=content://org.agentos.agent.home-layout
V=content://org.agentos.audio.open-access
S=content://org.taku.surf.open-access
Q=content://org.agentos.assistant.permissions
taku_call() {
    if [ "$#" -eq 3 ]; then
        content call --uri "$1" --method "$2" --arg "$3"
    else
        content call --uri "$1" --method "$2"
    fi
}
```

Check the JSON in `Bundle.result` for `ok` before using `result`. Error shape varies by provider (`code,message` or `error`). If a mutation's reply is lost, read back state or the receipt before retrying. Root, system and ADB shell (UID 0/1000/2000) and trusted platform-signed components pass the ordinary app permission check. Operation-specific user, state and caller requirements still apply. Where App Permission Center policy applies, ordinary third-party apps use `$Q` (default `deny`). App callers may need the provider authorities in manifest `<queries>`. See [Taku system AI settings](../taku-system-ai-settings/SKILL.md) for permissions, model routing, usage and Jev settings, and [Taku Island](../taku-island/SKILL.md) for the SystemUI interface.

### Open-access permission boundary

On `$D`, third-party callers need an explicit `taku.root` grant for `manageAssistant`
(every inner `operation`, but for the trusted-only ones below), plugin installation/removal,
configuration writes/reloads, System AI mutations, and writes under `accounts/` and
`skills/`. This includes account login/cancel/refresh/key changes.
Answers to requests (`requests/respond`, `requests/submit`, `requests/cancel`), every
`composer/*` write (drafts, attachments, quotes, options including `permissionMode`,
`submit`, `restoreTask`) and every `events/*` call are for trusted callers only (root,
system, shell, platform-signed): a third-party app gets `PERMISSION_DENIED` whatever it
was granted, because an answer confirms, approves or chooses for the user, a composer
write is the user's message or a conversation's options, and the event bus acts as the user.
So is every `genui/*` call but `genui/capabilities`: cards and their source are the owner's, shared by the trusted callers.
So are the owner's conversations as a whole: `threads/list`, `thread/markRead`, `thread/pinToTop/set`
and every action of `sessions/removals`, directly or through `manageAssistant`.
All `capture/*`, `jev/*` and `account/login/*` operations (including reads) also require root:
capture can analyze screenshots and start tasks. `interrupt`, `cancelQueued` and
`readTaskDetail` are for trusted callers only, like answers to requests: they stop or read
any conversation's tasks, and no conversation belongs to a third-party app.
`taku.control` alone returns `PERMISSION_DENIED` before execution,
including in auto and yolo mode: `taku.root` always needs a manual grant for that app,
bound to its signing certificate (a reinstalled, differently signed app loses it).
`allowRootInYolo` is always `false`; setting it returns `ROOT_FOR_ALL_UNSUPPORTED`.

The family read exceptions remain `taku.control`: `requests/list`, `requests/read`, `genui/capabilities`,
`accounts/read`, `accounts/keys`, `composer/read`, `composer/receipt`,
`composer/options/read`, `skills/read`, `skills/community/catalog`,
`skills/community/detail`, `skills/community/check-update` and
`skills/credentials/status`. `readSystemAi` also remains a control read.
`requests/read` of a secret request, phone card, question or approval still returns
`SECURE_INPUT_REQUIRED` to a third-party app, whatever it was granted.

Home follows the same boundary. On `$A`, `taku.control` covers only `assistant/get`,
`system/open`, `assistant/hint`, `assistant/expand`, `assistant/collapse`,
`assistant/dismiss`, `assistant/close-input`, `assistant/open-conversation` and
`assistant/open` with `mode:"text"`. For a third-party app, `assistant/get` and the
other control methods return UI state only (`contentRedacted:true`): no draft, prompt,
reply, steps, suggestions, transcripts or task details. An app with `taku.root` adds
`"content":true` to the argument to get the full state; that call is checked as `taku.root`.
Every other `$A` method
(sending, retrying, replying, drafts, stop, `system/capture`, voice, Live Talk, chat voice,
speech, gestures, handoff, reset and any future method) needs `taku.root`. On the Home
feed, `feed/ask-taku` needs `taku.root`. On onboarding, `onboarding/cancel-sign-in` is
for trusted callers only, like `onboarding/connect`.
UID 0/1000/2000 retain direct access; the first-party GUI uses the signature-protected
`AgentGatewayProvider` for these operations. Workspace calls remain local-agent-only.

## Shared card access boundary

`panels/*`, `card-view/*`, `matter/*` and `reply/read` on Assistant open access,
all `feed/*` calls and `/events` streams on `org.agentos.agent.home-feed`, and
`navigation` on `org.agentos.agent.panel-navigation` are trusted-only. UID 0,
1000, 2000 and platform-signed components retain the existing commands and shared
GUI state. Ordinary third-party apps receive `PERMISSION_DENIED` even with
`taku.control` or `taku.root`: these resources have no per-UID ownership model.
The denial occurs before parsing the request or clearing Binder identity.

Home Assistant (`org.agentos.agent.home-assistant`) methods require UID 0/1000/2000 or platform-signature trust. Ordinary app scope grants do not authorize shared Home session reads or actions. Outfit and character confirmations require a visible user action. Both confirmation APIs return `USER_CONFIRMATION_REQUIRED`.
`assistant/live-wake` is the Hey Taku hand-off: only the platform-signed Taku Audio (`org.agentos.audio`) may call it, so every other caller, root and shell included, gets `PERMISSION_DENIED`. To start Live Talk yourself, use the Live Talk methods; to turn wake listening on or off, use Taku Audio's `configureWake` and `wakeControl` (taku-system-ai-settings skill).
