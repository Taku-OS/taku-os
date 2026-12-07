# TikTok P0 closure — Pixel 9, 2026-12-07

## Result and scope

**Main-framework skill closure is implemented and host-verified; full TikTok P0 is not closed.** The real app supports substantial read/do navigation on Taku's background display. LIVE is interrupted by TikTok CAPTCHA, comment focus produces a protected black frame, installed managed-workspace/event RPCs are unavailable, and automatic TikTok source/video understanding does not complete. These are not passed by substituting host tests.

This audit uses an already logged-in account. No credentials, account name, private history contents, contact names, challenge identifiers, tokens or raw device screenshots are included here. Region was not independently identified: Shop is available and displays dollar prices, but that does not prove account country. No login/2FA gate was encountered in the completed routes.

Repository baseline: `origin/main` at `f04b3452e` (`fix(assistant): remove duplicate constants in ComposerInput (#163)`). Fresh branch `feat/tiktok-p0-closure` in `/Users/ldx/.t3/worktrees/taku-os/t3-cc6055bc-a48ee842d53cfe9f`; no additional worktree, no push. Recent baseline commits also include `431ff241e`, `f323669e4`, `98f722a2d`, `adceffb26`.

### Runtime distinction

- Real device: Pixel 9, serial `46080DLAQ002CU`, `TakuOS1.4.2-20261206103920`; TikTok `com.zhiliaoapp.musically`, version 48.0.4.
- Installed Assistant: active versionCode 92, system base 83. No APK was deployed, no version bump, no broker replacement. New skill installation/discovery is verified by host tests, **not claimed installed on this Pixel**.
- Shell is UID 2000; no root/remount/OTA/signature bypass was attempted. Installed read-only broker SHA-256: `b88343baad360cf4bb79577c53f1d536593667f94a98d9f349e0d7632b0354d2`.
- Initially the default display was off/locked. After the owner normally unlocked it, `cmd statusbar lockscreen state` reported `keyguardShowing:false`, `authenticated:true`, `dozing:false`. Owner-provided stay-awake settings were preserved.
- Actual background surface: display 2, `Taku-Independent-Screen`, 720×1280, density 240, default host UID 0. The existing display generation was checked before frame reads; it was not guessed or replaced.
- `content://org.agentos.assistant.open-access` `workspaces/launch` returns `SOURCE_UNAVAILABLE`. `workspaces/list` works, with `allowBackground:true` and `screens:[]`. Consequently the app-surface results below use the explicitly authorized lower-level `am start --display 2`, `input -d 2`, and the existing `taku-mirror` frame transport. They are **not end-to-end successes of request_apps/open_app RPC**.

## Complete P0 matrix

“Pass” means the observed app/read or permitted audit boundary passed. It does not include prohibited final side effects, and all background results retain the managed-RPC limitation above. “Partial” names the completed part and exact missing stage.

| Area | Item | Status | Real Pixel evidence / remaining limit | Owner |
|---|---|---|---|---|
| Read | For You feed | Pass | Video subject, creator/caption/sound labels, counters and navigation rendered on background display. Multiple captures showed motion. Swipe changed the visible item, including a music clip followed by a LIVE card. | — |
| Read | Watched videos | Pass | Profile → menu → Activity center → Watch history loaded a Today grid. No contents copied into this report. An Activity center fingerprint-settings tooltip was not an authentication challenge; history opened without authentication. | — |
| Read | Favorites | Pass | Profile bookmark tab showed the explicit empty Favorite videos state; distinguished from the video's public favorite count. | — |
| Read | Likes | Pass | Profile Liked tab opened and stated liked posts are visible only to the account owner. No visible post thumbnails in the inspected view; no claim about unseen history. | — |
| Read | Search history | Pass | Search field showed recent searches separately from suggestions; Activity center → Search history showed dated entries. Private queries omitted. | — |
| Read | LIVE rooms | Partial | LIVE feed card and room rendered host video, viewer comments, gift/product UI. Room then displayed “Verify to continue” / “Drag the puzzle piece into place”. Stopped immediately; no puzzle interaction, waiting out, or return to that gated room. | Account / TikTok risk control |
| Read | TikTok Shop products | Pass | Search → Shop loaded product grid; an Eiffel Tower building-block product opened with seller, title, image, dollar price, free-shipping text and purchase controls. Home also exposed Shop. No region blocker observed on this route. | — |
| Do | Search | Pass | Typed benign `Eiffel tower`, verified input, submitted visible Search control; readable Top/Users/LIVE/Videos/Shop/Sounds/Places tabs and public results loaded. Android location request was declined. | — |
| Do | Like | Pass | On the public landmark video: white heart/count 23 → red/count 24 → white/count 23. Original OFF state restored immediately and observed. No other video was liked. | — |
| Do | Favorite | Pass | Same video: white bookmark/count 0 → yellow/count 1 / Saved → white/count 0. Original OFF state restored immediately and observed. | — |
| Do | Comment | Partial | Public drawer loaded 16 comments and an Add comment field. Focusing the empty field produced a fully black background capture. `phone-display capture` returned `SCREEN_BLACK_FRAME: every pixel of the latest rendered frame is pure black (RGB 0)`; corresponding TikTok display-2 window flags included `SECURE`. No text or comment submitted. Back/reopen did not restore the frame; app restart recovered ordinary feed. Protected surface was not bypassed. | TikTok protected-window behavior; Infra observation must report it faithfully |
| Do | Share | Pass (copy/resolve); Partial (metadata) | Opened share sheet and Copy link only. Main-branch `NotebookShareClipboard` ran in isolated ART on Pixel: fresh TikTok short URL obtained, resolved to a canonical `/@…/video/…` URL. `NotebookPublicPost.read(TIKTOK,…)` returned null (`metadata=unavailable`), so source content was not marked verified. No contact/repost/message action. | Public metadata: TikTok upstream / Notebook source integration |
| Do | Shop checkout (confirmation) | Pass at required safe boundary | Product page showed $160.91, seller Build Toy, Eiffel Tower Building Blocks Set for Adults, 10001 PCS, and Add to cart / Buy now. Stopped at product detail, before either button. No cart/order/payment. Checkout total/shipping/variant selection and final confirmation are untested; skill requires `confirm_action` with complete material details before a real order. | Product for a future explicitly confirmed purchase |
| Do | Publish video | Pass at required safe boundary | `+` opened camera/composer with Add sound, media thumbnail and recording controls; selected 15s video mode. Existing camera permission was already available; no permission granted. No recording, media selection/upload or public/private post. Exited/force-stopped; no draft was created. | Product for future explicitly confirmed publication |
| Active | Recognize products, places, restaurants, music, knowledge; route by type | Partial | Real copied TikTok link resolved; a real main-screen TikTok system screenshot saved to Notebook, moved to existing Watch later, queried and recalled by exact test entry. Screenshot contained caption/HUD with black video subject; it proves caption/source ingestion, not object recognition. Automatic identification reported unavailable, sourceUrl stayed null/sourceResolution pending. No complete semantic classifier, price comparison, restaurant/Maps match, music transcription or try-on was demonstrated. See pipeline below. | Main-framework/Product source and semantic pipeline; Infra screenshot/RPC limitations |
| Active | LIVE actionable moments | Partial / Blocked | Host/comments/gift/product UI observed before CAPTCHA; no continuing LIVE detection/action loop. Existing Try-On and optional observer status could be read, but no reference/model session was started. Source main has reusable Try-On runtime; open integrations #139/#140 and UI inspection #157 are not counted as merged/current Pixel capability. | Account CAPTCHA; Product integrations; Infra frame/UI inspection |

### Rendering and overlay findings

Background TikTok feed/search/Shop/camera screens render real image content; the app is not universally black or universally DRM-blocked. The protected comment focus is a distinct failure. The same public landmark opened later by Android VIEW on the main screen showed caption/rail but a black video subject in repeated captures; that capture was not presented as a decoded video frame.

The checklist concern “读画面会把互动信息一起抠下来” is confirmed: the right-hand heart/comment/bookmark/share rail, bottom creator/caption/sound bar, location/product badges, LIVE chat and gifts are part of the captured pixels. A product card or chat statement is not proof of an object in the host's video. The skill separates subject evidence from UI/creator/viewer attribution and requires uncertainty for obscured objects. Reference crops must exclude observed overlays and retain provenance; no subject reconstruction was attempted.

## Notebook / public source / proactive evidence

1. **Copy and resolution:** staged the newly built broker JAR under `/data/local/tmp/taku-tiktok-p0-broker.jar` (read-only file) and invoked existing `org.agentos.lab.NotebookShareClipboard` with the TikTok package. An initial immediate poll was too early and empty; a second UI-observed copy returned a real TikTok short link. The helper exited normally through its clipboard-preservation code. No original clipboard contents were logged. A final guarded check found the clipboard did not contain this audit's exact copied short link and preserved the unrelated content; exact original content restoration is not independently asserted.
2. **Isolated ART, actual production methods:** a temporary small probe invoked `NotebookShareClipboard.resolveCandidates`, `NotebookPublicPost.read` and `NotebookVideoSource.postId`, using the real built classes. Output was `canonical=https://www.tiktok.com/@[public-author]/video/[public-video]`, `metadata=unavailable`, `video=VIDEO_SOURCE_UNSUPPORTED`. Canonical identity matched the caption of the publicly opened landmark video. The public author/link are omitted here. A resolved URL is not a verified author/text result; no cookies, credentials or gated webpage bypass were used.
3. **Background capture is not a Notebook screenshot:** `input -d 2 keyevent KEYCODE_SYSRQ` created a SystemUI MediaStore screenshot of the main Taku Agent screen. Notebook reported `sourcePackage:org.agentos.agent`, so it was not saved as TikTok and was deleted. The mirror JPEG is likewise not automatically a first-party MediaStore screenshot event.
4. **Real main-screen ingestion:** independently opened the same public video by Android ACTION_VIEW on display 0. Used normal SystemUI screenshot, checked Notebook `status` for `sourcePackage:com.zhiliaoapp.musically` and `state:ready`, then `save`. An earlier capture expired before Save (`NO_PENDING_SCREENSHOT`); one fresh capture/save succeeded. No fabricated MediaStore owner, arbitrary URL insert or private-database write.
5. **Exact readback:** saved screenshot was 151,732 bytes; SHA-256 `4fdf4d6ce11696032bbf67592c549145d6b8903e72625a9c6c862ccb1bb1a251` matched bytes read from its Notebook image URI. Initial list `inbox`, `sourceUrl:null`, `sourceResolution:pending`. `identification:unavailable`, fixed Save/Send/Edit action set. Three bounded checks did not produce a linked source; stopped rather than claiming resolution or forcing a source URL. This does not isolate a unique cause of the pending job: public metadata and current runtime availability are separately observed limitations.
6. **Routing:** read actual `lists`, used existing `watch-later`, `editEntry` set a temporary title and explicitly attributed Eiffel Tower caption evidence, then `queryEntries` and `recall` returned the exact test ID in Watch later. This is agent-directed organization, not successful automatic entity classification. Installed lists lacked Places to Go. Did not create an orphan test list: current provider has no list deletion contract; `notebook_create_list` remains a source/host-reviewed capability, not a device result in this audit. Products→comparison/try-on, places/restaurants→Maps/wishlist and music/knowledge→lists are bounded skill workflows, not claimed executed outcomes.
7. **Video support:** `NotebookVideoReader` / `NotebookVideoSource` currently support linked public X video, not TikTok. The isolated Pixel ART result explicitly rejected TikTok with `VIDEO_SOURCE_UNSUPPORTED`. No workaround or unrelated source substituted.
8. **Proactive events:** installed `events/status` returns `SOURCE_UNAVAILABLE`. No binding was created and no notification was sent to provoke an event. Source review confirms `ProactiveEventBus` routes events and `ProactiveEventSources` restricts screenshot/notification first-party producers. Screenshot payload is MediaStore metadata, notification payload is bounded text; neither is continuous semantic LIVE detection. The skill requires user-granted scoped bindings, `authorization:"proposal"`, `permissionMode:"readOnly"`, actual source inspection and normal action confirmation. It never forges screenshot/notification events.

## Existing integrations, not duplicated

Reviewed `NotebookNativeSourceLookup.java`, `NotebookPublicPost.java`, `NotebookShareClipboard.java`, `NotebookVideoReader.java`, `PhoneNativeTools.java`, `AgentSkills.java`, `PhoneExecutionScreens.java`, `PhoneAppLaunch.kt`, `PhoneGestures.java`, Notebook screenshot/provider sources, ProactiveEventBus/Sources, and `system/tryon/README.md` on baseline main.

- Main already includes shared native Try-On API/runtime and reference/draft/start/stop contracts. A draft or successful status is not proof of generated frames.
- [PR #139 — feat/live-tryon](https://github.com/taku-os/taku-os/pull/139) was OPEN at review; head `f950f63b727a82b779f6eecb8fead43350001fa8`, 11 passing checks. It restores the optional shopping/LIVE observer with consent and room/reference verification. `system/shopping-observer` is absent from this main baseline.
- [PR #140 — feat/character-tryon](https://github.com/taku-os/taku-os/pull/140) was OPEN; head `37a36c5bfcb13eb06d5e4f6fcc65c01aa6dbddbe`, 10 passing checks. It adds Home's character confirmation entry; earlier device evidence in that PR is not this audit's success.
- [PR #157 — background UI inspection](https://github.com/taku-os/taku-os/pull/157) was OPEN/conflicting; head `fb54d7aff683b152417661674632cb36fce2d869`, 9 passing checks. Its emulator checks do not prove the installed Pixel exposes `inspect_ui`, and UI inspection alone does not implement LIVE semantics.
- Installed `content://org.taku.tryon.api` status: stopped/inactive, zero returned frames, no cleanup pending. Installed optional `content://org.agentos.shopping.api` status: enabled/connected/idle, `liveRoomVerified:false`, zero captures/vision requests/hand-offs. This optional installed code is distinct from main. No model work, reference import, camera consent change or provider start was performed by this audit.

## Main-framework change

Added built-in `taku-tiktok` skill and registered it in `AgentSkills.BUILTINS`. It documents conditional routes, real background observation and black/secure-frame boundaries, HUD attribution, history/account/region uncertainty, confirmation and handoff, source verification and Notebook routing, explicit TikTok video-decoder limitation, proposal-only proactive events, and existing Try-On integrations. It never hardcodes this device's display ID or claims blocked stages work.

Second local iteration on `feat/tiktok-p0-closure` added two universal main-framework capabilities (still respecting `FLAG_SECURE` and CAPTCHA boundaries, with no single-app hack):

1. **Universal IME draft handoff (`ImeDraftStore` + `taku_phone.stage_draft` + `ImeReplyProvider` / `ImeReplies`)**:
   - Adds bounded (max 16 entries, 10-minute TTL), package-scoped unsent draft staging (`stage`, `peek`, `consume`, `clear`) that rejects `SensitiveAppPolicy` packages and `org.agentos.inputmethod`, validates HTTPS `targetUrl` and text control characters, and never auto-sends.
   - Exposes `taku_phone.stage_draft` (blocked in `readOnly`, approval-gated in `ask`, guarded by `WorkspacePolicy.requireAppAllowed`) and extends signature-verified `ImeReplyProvider` (`draft_peek`, `draft_consume`, `draft_clear`, requiring Taku IME as `DEFAULT_INPUT_METHOD` for peek/consume).
   - Pairs with `hand_over_screen` for apps whose composer uses `FLAG_SECURE` (such as TikTok comments): the Agent stages the user-confirmed draft and hands over control; the user focuses the composer on display 0, inserts via Taku IME's `InputConnection`, and taps Send.
   - Added `system/inputmethod/patches/0003-staged-draft.patch` (and updated `system/inputmethod/source-lock.json`): `AiRepliesBar` queries `draft_peek` on eligible text fields (excluding password/sensitive/URI/email/incognito), shows an inline `"插入草稿"` chip + `"清除"` button in the existing 40dp strip (long-press opens the non-focusable full-text preview), commits via `service.commitText` (never auto-sending), and calls `draft_consume` / `draft_clear`. Patch application against upstream `fcitx5-android 0.1.3`, `source-lock.json` hashes (40/40), Kotlin compilation against Android 36, and `StagedDraftTest` (3 JUnit tests) passed on host; full native IME APK build and `rom-input-lock.json` re-signing await NDK 28 / CMake 3.31.6 and the production IME signing key.
2. **Official TikTok public `oEmbed` support in `NotebookPublicPost`**:
   - Tries `https://www.tiktok.com/oembed?url=<canonical>` first via `parseTiktokOembed` (strictly requiring `type=="video"`, exact video ID match via `embed_product_id` or `html` `data-video-id` / bounded `/player/v1/<id>`, and verified author handle match via `author_unique_id` / `author_url`), falling back cleanly to HTML rehydration when oEmbed is unavailable.
   - `NotebookVideoReader` / `NotebookVideoSource` remains X-only (`VIDEO_SOURCE_UNSUPPORTED` for TikTok).
3. **Cloud video understanding (`VideoUnderstandClient` + `taku_phone.understand_video`)**:
   - Adds universal `taku_phone.understand_video({url, question, mode})` (blocked in `readOnly`, approval-gated in `ask`, zero local gallery files).
   - Routes public TikTok / Instagram / X / Facebook / YouTube links (up to 55 min) to Supadata (`/v1/extract` async visual+audio Q&A and `/v1/transcript` timestamped subtitles), and optionally routes multi-hour public YouTube links directly to Google Gemini API (`fileData.fileUri`) when `geminiApiKey` is configured in private `/data/local/agentos/video-understand.json`.
   - **Live host verification against real public TikTok URLs (2026-12-07, zero secrets stored/logged)**:
     - `extract` on `@scout2015/video/6718335390845095173`: PASS in `29.7s` — identified black-and-white Pomeranian on yacht/poolside, fish interaction, swimming jump, and background-music-only audio (`localFileSaved: false`).
     - `transcript` on `@tiktok/video/7106594312292453675`: PASS in `6.4s` — returned timestamped English segment (`offset: 14260ms`, `"We'll see you next time."`).
     - `extract` on `@tiktok/video/7106594312292453675`: PASS in `10.8s` — identified Minecraft frog pond build, on-screen `"10秒内能找到多少只青蛙"` challenge text, and ending answer (`15 frogs`).
     - `@bellapoarch/video/6862153058223197445`: `transcript` returned HTTP 404 (`VIDEO_NOT_FOUND_OR_PRIVATE`, unavailable/restricted upstream) and `extract` timed out at 90s (`VIDEO_PROVIDER_TIMEOUT`), confirming unavailable/private links must fail cleanly and fall back to on-screen evidence.

Host tests load the actual skill asset and cover fresh native-turn installation/discovery, official-byte receipt/update, retained local edits and correct context hash, isolation from the specialized open-access updater, `ImeDraftStore` invariants (35 checks), `stage_draft` routing/approval (NativeBridgeRoutingTest 151 checks), and `parseTiktokOembed` validation (`NotebookSourceReviewTest`).

## Build and tests

All final commands below passed with exit 0. Warnings were existing Kotlin/Java deprecation/Unsafe warnings, not failures. Node: `/Users/ldx/.nvm/versions/node/v22.21.1/bin`; Kotlin 2.3.20 toolchain in this worktree's ignored `out/toolchains`.

| Exact command from repository root | Final result |
|---|---|
| `bash system/assistant/build-audio-client.sh` | PASS, required audio client built |
| `PATH=/Users/ldx/.nvm/versions/node/v22.21.1/bin:$PATH bash system/assistant/build.sh` | PASS, APK and broker built; Android API check: 0 missing references |
| `bash system/assistant/test-ime-replies-host.sh` | PASS: ImeReplyJson 23, ImeReplyError 12, ImeReplyReuse 37, ImeDraftStore 35 = 107 checks |
| `bash system/assistant/test-native-turn-skills-host.sh` | PASS, 152 checks; real native/context/skill implementation with device/RPC fixtures |
| `bash system/assistant/test-builtin-skill-host.sh` | PASS, 73 checks |
| `bash system/assistant/test-native-routing-host.sh` | PASS: routing 151, family routing 54, socket 17, ownership 241, observed actions 36 = 499 numbered checks; DiningBroker suite also passed |
| `bash system/assistant/test-agent-view-routing-host.sh` | PASS: routing 96 checks/8 cases; projection 12 cases; thread order 5 checks/3 cases |
| `bash system/assistant/test-confirmation-host.sh` | PASS: PhoneConfirmation 83, UiCardRequest 40, BackgroundQuestion 50 = 173 checks/assertions; prerequisite fixture build |
| `bash system/notebook/test-host.sh` | PASS: Recall, VideoSource, VideoProjection and BridgeUser suites (no aggregate assertion count printed) |
| `bash system/assistant/test-system-ai-host.sh` | PASS: ImeReplyJson 23, ImeReplyError 12, ImeReplyReuse 37, ImeDraftStore 35, SystemAi 28, UiSseStream 138; settings/Magpie/Agy/AppPermission/InvokeScope/ActionPolicy/NotebookSourceReview (incl. TikTok oEmbed)/AI-error suites also passed |
| `python3 /Users/ldx/.codex/skills/.system/skill-creator/scripts/quick_validate.py system/assistant/assets/skills/taku-tiktok` | PASS, Skill is valid |
| `git diff --check` | PASS |

Fresh checkout needed `npm ci --ignore-scripts` in `system/agent-app` (Node 22) after first build reported missing `zod`; final build passed. Two initial test-fixture setup errors (neighbor directory creation and receipt-root selection) were fixed before the final passing runs. Skill suites and full build were rerun after the final documentation changes. No APK push was necessary for this asset-only closure; an APK alone would not update the read-only resident broker.

## Reproduction commands and limits

These are the actual interfaces used; use the currently observed frame geometry, source identity and exact newly-created IDs. No fixed coordinates are a reusable API.

```sh
adb -s 46080DLAQ002CU shell cmd statusbar lockscreen state
adb -s 46080DLAQ002CU shell phone-display status
adb -s 46080DLAQ002CU shell content call --uri content://org.agentos.assistant.open-access --method workspaces/list
adb -s 46080DLAQ002CU shell 'content call --uri content://org.agentos.assistant.open-access --method workspaces/launch --arg '\''{"appId":"com.zhiliaoapp.musically/com.ss.android.ugc.aweme.splash.SplashActivity"}'\'''
# Above launch returns SOURCE_UNAVAILABLE on the installed build.
adb -s 46080DLAQ002CU shell am start --display 2 -n com.zhiliaoapp.musically/com.ss.android.ugc.aweme.splash.SplashActivity
adb -s 46080DLAQ002CU shell input -d 2 text 'Eiffel%stower'
# tap/swipe coordinates were chosen from inspected current frames.
adb -s 46080DLAQ002CU forward tcp:62895 localabstract:taku-mirror
# Mirror protocol: send status\n / frame\n; read 4-byte big-endian length then bytes.
# Validate returned displayId, generation and frameSequence before using JPEG.
adb -s 46080DLAQ002CU shell content call --uri content://org.agentos.notebook --method status
adb -s 46080DLAQ002CU shell content call --uri content://org.agentos.notebook --method save
adb -s 46080DLAQ002CU shell content call --uri content://org.agentos.notebook --method lists
adb -s 46080DLAQ002CU shell content call --uri content://org.agentos.assistant.open-access --method events/status
```

Notebook `editEntry` used `{id:<created ID>,title:<temporary audit title>,appendDescription:<attributed caption evidence>,listId:"watch-later"}`. `queryEntries` used that title/list and limit 5; `recall` used that title/limit. Cleanup used `batchEntries` with only the created ID and `operation:"delete"`, then `get` required `ENTRY_NOT_FOUND`. Screenshot image bytes were read from the exact returned URI and hash-verified. No arbitrary existing entries were modified or deleted.

## Cleanup and unresolved owners

- Like and favorite both restored OFF with visible state verification. No follows, gifts, contact shares, comments, cart mutations, orders, payments or publications.
- No captured/recorded/uploaded creation media or draft; camera service final `Active Camera Clients: []`.
- One exact temporary Notebook entry deleted; `get` returned `ENTRY_NOT_FOUND`. All three SystemUI screenshots created by this test were deleted and their exact MediaStore URI queries returned no result. No new list was created. Notebook final status has no pending capture.
- TikTok force-stopped; final `pidof` returned no process. Closed this audit's interactions on background display and sent HOME. No managed workspace was allocated (`screens:[]`). The pre-existing init-owned default display host remains available for subsequent phases; it was not killed/replaced as though owned by this test. Historical last-focused task records are not running processes.
- Removed this task's two `/data/local/tmp/taku-tiktok-p0-*.jar` files; absence verified. Removed our TCP 62895 ADB forward; final forward list empty. Other tasks' device artifacts and the owner's keep-awake settings were untouched.
- TikTok naturally records watched videos and the benign search. Existing history was not bulk-cleared to hide audit activity. Location permission remained denied; existing camera permission was not changed.
- Raw local captures/logs were used only in ignored `out/tiktok-p0`; 66 task-local raw images/window dumps were removed after inspection and sanitized reporting. They are not in the commit. This document is the sanitized durable evidence.

| Blocker category | Exact outstanding stage | Owner / closure needed |
|---|---|---|
| Account / CAPTCHA | LIVE room “Verify to continue” puzzle | User/TikTok risk-control resolution; this audit must not solve or bypass it |
| Account / Login / Region | No login gate; Shop route available; country not established | Do not invent a region restriction or claim unauthenticated support |
| Infra background screen | Managed `workspaces/launch` unavailable despite functioning direct display; event status unavailable; secondary-display SYSRQ captures main screen | Runtime/broker deployment and genuine background capture/event integration; no read-only partition bypass |
| Protected app surface | Focusing comments yields pure black with SECURE TikTok window | Respect app protection, report limitation; no capture bypass |
| Main-framework / upstream source | Public metadata unavailable; Notebook source pending / automatic identification unavailable; TikTok decoder explicitly unsupported | Notebook/public-source and product extraction roadmap; no fabricated source linking |
| Main-framework / open integration PRs | LIVE/character flows #139/#140 not on baseline; #157 optional inspection not installed proof | Integrate/revalidate owned changes with real frames/consent after upstream approval; do not duplicate them |
