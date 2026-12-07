# Higgsfield P0 closure — 2026-12-07

Implementation is ready for main-framework review. **The persistent Pixel broker/event-to-Proposal chain is not closed:** the installed system broker predates these operations and its partition is read-only. APK delivery, official MCP generation, gallery delivery, notification, dedupe, and an isolated execution of the new native dispatch were verified on the real Pixel. No system partition, boot configuration, signing identity, or resident broker process was replaced.

## Scope and base

- Worktree: `/Users/ldx/.t3/worktrees/taku-os/t3-157c010e-53a833bdf5338f62`
- Branch: `feat/higgsfield-p0-closure`; started with `git checkout -B feat/higgsfield-p0-closure origin/main` from a clean worktree.
- Base: `f04b3452e`. The initial five commits included Higgsfield `98f722a2d` (#149). Event-source history on the same main includes `6be35526f` (#155) and `0f804f2d9` (#143).
- No other worktree was accessed; no push, remount, OTA, reboot, or app-data reset was performed.

## Main-framework changes

- `taku_phone.save_video` delegates to the permission-checked Android provider `content://org.agentos.assistant.media-delivery`, method `save`, with `{url,stableId,maxBytes?}`. Root/system/shell/platform-signed callers pass the ordinary permission check; other apps need App Permission Center `taku.control`. Native conversation read-only/ask gates remain in force.
- HTTPS-only MP4, maximum 256 MiB, stable SHA-256 filename, bounded streaming, three total attempts for transient HTTP 408/429/5xx, network and truncation failures. Other HTTP errors, invalid media and size limits fail fast. Errors do not expose URLs/bodies. Temporary transfer files are synced and atomically renamed; MediaStore publication uses an owned `IS_PENDING` row. Interrupted publication/repeated stable IDs reuse that row. Verified gallery URI/path/bytes, scan status and actual notification-enabled status are returned.
- Completion notifications reuse `TaskNotificationReceiver` and `codex_tasks`, with a stable notification tag and a video-view intent.
- `album_photo` is a private, Assistant-only first-party source, with `camera`/`album` keys, bounded metadata, `photo:<mediaId>` dedupe, separate `album_photos` watermark, pending-row hold/expiry, screenshot exclusion, Taku self-loop exclusion and SensitiveAppPolicy. Image queries explicitly include pending rows so a later finished row cannot skip one still being written.
- The event bus itself remains payload-agnostic. The task materializer displays the owner's existing binding label on Proposal messages/notifications; this can carry a quoted estimate/cap. Confirmation still controls `ready`; model relevance/pricing decisions remain in the skill.
- Skills document Projects via background Chrome, direct `job_status.results.rawUrl` delivery, durable job IDs, one-shot timer waits, read-only wake limitations, bounded safe retries, and Proposal-before-spend subscriptions. A live upstream ref-only submission issue is avoided by sending the exact complete quoted parameters, including explicit model.
- APK version was temporarily bumped to 91 during Pixel 9 deployment (Pixel had test build 90, so normal deployment rejected main's version 81 while preserving Android upgrade/signature checks), then aligned back to sequential `versionCode=82` (`20261207-assistant`) for the `main` PR.

## Host validation

All final commands below passed. There are **1,420 explicitly counted checks/assertions**, plus additional case-based suites; case counts overlap assertion counts and are not added again.

| Command | Result |
| --- | --- |
| `bash system/assistant/build.sh` | APK and broker built; Android API checker: 0 missing references |
| `bash system/assistant/test-media-delivery-host.sh` | MediaDownloadTest: 59 checks |
| `bash system/assistant/test-proactive-events-host.sh` | Bus 121; Events 67; Sources 123; NativeSources 217; CalendarWindow 20 — 548 checks |
| `bash system/assistant/test-native-turn-skills-host.sh` | 137 checks, real native/context/skill loading with RPC fixture |
| `bash system/assistant/test-builtin-skill-host.sh` | 69 checks |
| `bash system/assistant/test-native-routing-host.sh` | Routing 151; FamilyRouting 54; Socket 17; ownership 241; observed action 36 / 3 cases; new media tool contract 7; DiningBroker suite passed |
| `bash system/assistant/test-agent-view-routing-host.sh` | Routing 96 / 8 cases; Projection 12 cases; ThreadListOrder 5 / 3 cases |
| `git diff --check` | Passed |

The fresh worktree needed the repository-supported Kotlin 2.3.20 toolchain and existing Node dependencies. `npm ci` was run through the installed Node 22.21.1 executable, preserving the lockfile. `bash system/assistant/build-audio-client.sh` produced the required audio client before the full assistant build; an unnecessary full audio-engine preparation initially encountered the host Python's missing `hashlib.file_digest`. No unrelated audio-engine code was changed. Initial compile/test failures (Android JSONObject API compatibility, registry count and a test namespace lookup) were fixed and the affected suites rerun.

## Pixel 9 verification

Device `46080DLAQ002CU`, model Pixel 9, build `TakuOS1.4.2-20261206103920`.

| Area | Observed evidence | Status |
| --- | --- | --- |
| Official MCP read | `mcpServerStatus/list` exposed the authorized `higgsfield` server and 10 live tools, with no `list_projects`. `show_generations(type:video,only_completed:false,size:5)` returned five real completed records. | Pass |
| Project list | Background Chrome display 2 loaded `/asset/all`, then visible Projects → All. Three existing projects were visible; switching the category from Cinema studio to All exposed all three. No project mutation occurred; the extra tab opened while restoring Assets was closed afterwards. | Pass |
| Synthetic upload | A 512×512 PNG (2,840 bytes) was transferred from Pixel via HTTPS PUT, HTTP 200, then accepted by `media_confirm`. | Pass |
| Quote | `grok_video_v15_lite`, 1 second, 480p, 1:1, one start-image reference, count 1, credit-funded: `credits_exact:1`. | Pass |
| First submission issue | Ref-only `generate_video` was explicitly rejected with `Requires plus plan or higher`; response adjustments showed the server substituted `auto` → `seedance_2_5`, 1 → 4 seconds. No job ID was issued. This was not a transport timeout or a blind retry of an existing job. | Upstream issue mitigated in skill |
| Correct submission | Re-quoted the identical intended model/settings for 1 credit and submitted the full explicit params. Only one actual generation job was created: `0145b3f7-d9b8-4704-ba03-5528c4ba38e2`. No further generation attempts. | Pass |
| Job status/charge | Official `job_status`: `in_progress` then `completed`, correct `grok_video_v15_lite`; `payment.source:credits`, `payment.credits:1`; result has `rawUrl`. | Pass |
| Native Android gallery delivery | Provider returned `content://media/external_primary/video/media/1283`, 99,703 bytes, path under `Movies/Taku/`, `scanned:true`, `notificationPosted:true`. MediaStore readback: `is_pending=0`, duration 1,042 ms. | Pass |
| Rerun dedupe | Identical stable ID returned the same URI 1283 with `reused:true`, same path and bytes, without another gallery row. | Pass |
| Notification | `dumpsys notification` showed one Assistant notification tagged by the stable media filename on `codex_tasks`, `ONLY_ALERT_ONCE|AUTO_CANCEL`; the real notification shade showed “Video saved to gallery”. | Pass |
| Input validation | On-device HTTP URL rejected as `MEDIA_HTTPS_URL_REQUIRED`; oversized limit rejected as `MEDIA_SIZE_LIMIT_INVALID`. The isolated native test also checks a malformed string limit is rejected. Transient HTTP/network/truncation retry branches are covered by host tests, not induced against the paid service. | Pass, with stated test scope |
| New native dispatcher/bridge | `TAKU_SERIAL=46080DLAQ002CU bash system/assistant/test-media-delivery-device.sh /tmp/higgsfield-delivery-args.json` stages the compiled production broker plus a small Java acceptance entry point into `/data/local/tmp`, runs isolated ART, calls actual `PhoneNativeTools.execute` twice, and verifies tool/source registration plus gallery dedupe. It does not start or replace TaskBroker. Receipt URI 1284 (the earlier test output had deliberately been deleted), same 99,703 bytes; repeat reused it. | Pass in isolated ART; persistent registration blocked |
| Photo observer | Initialized the installed JobScheduler source, added a temporary PNG under `DCIM/Camera`, scanned it into MediaStore as image 1281, `is_pending=0`. The updated APK emitted the real `album_photo` native operation. Logcat: `album_photo event not published: Unsupported native operation`. | APK source pass; installed broker rejects operation |
| Pending watermark on final APK | Created two real MediaStore images (1285 and 1286), kept the earlier one pending while the later one was complete: zero publication attempts. After completing the earlier row: exactly two publication attempts, each rejected only by the old broker. Both rows and files were subsequently removed. | Pass for pending/watermark behavior |
| Photo → Proposal → confirmation | Host tests prove private grants, producer identity, dedupe/filtering/clipping, a Proposal without `ready`, the visible estimated-credit label, and confirmation creating `ready` in ask mode. Pixel `events/status` cannot reach the old broker (`SOURCE_UNAVAILABLE`); no test binding was created and no device Proposal/spend occurred. | Device blocked |
| Built-in skills | Both SKILL.md assets in the deployed APK exactly match source; real host skill-loading/update tests pass. Pixel `manageAssistant skills/read` returns `SOURCE_UNAVAILABLE` with the old broker. | APK assets pass; live catalog refresh blocked |
| Playback | MediaStore successfully extracted the video duration. Separate interactive playback was not claimed or used as acceptance evidence. | Metadata verified only |

## Deployment constraint and cleanup

`/system_ext/framework/agentos-task-broker.jar` is on `/dev/block/dm-21`, mounted `ro`. ADB is UID 2000, `ro.debuggable=0`, and `su` is absent. The resident `taku_broker` remained running. Its unchanged SHA-256 is `b88343baad360cf4bb79577c53f1d536593667f94a98d9f349e0d7632b0354d2`. Read-only inspection, version/capability probes and the actual photo publication rejection establish the blocker. Installing the rebuilt persistent broker needs an authorized system-image/OTA workflow; no remount/root/signing bypass was attempted.

Deployment used `python3 scripts/push-l3-apk.py assistant --serial 46080DLAQ002CU --backup-dir ...`, including full installed APK signature comparison, backup, `adb install -r`, and installed APK byte-for-byte readback. The signing certificate SHA-256 remained `c8a2e9bccf597c2fb6dc66bee293fc13f2fc47ec77bc6b2b0d52c11f51192ab8`. ADB's incremental installation was unavailable; its streamed fallback succeeded. Original version-90 APK/data-preserving rollback material is in ignored `out/higgsfield-device-backup/`.

Cleanup verification is recorded after the final acceptance run below. The intentionally generated remote Higgsfield result remains in the authorized account; local test files are removed. Signed URLs, upload URLs, authorization tokens, raw account catalogs and device screenshots are not committed.

Final cleanup: no test images remain even with `includePending=1`; video rows 1283/1284 are absent; test notification is absent; empty test Movies/Taku directory, temporary input/XML, and all staged device acceptance JARs/private args are removed. The temporary conversation deletion receipt reports `completed:true,targetReached:true`. No binding was created. The extra Chrome restore tab was closed (tab count returned from 71 to the initially observed 70); the background Chrome activity was dismissed and the main notification shade is collapsed.

Final artifacts (local and APK readback-verified):

- AgentOSAssistant.apk: `5237cf65fbbc609ef34c8f4882d883415f0c668c7ef0a04ec030735acdcd2ab7`
- task-broker.jar: `eeed0a24a77209824507e53839139d531f996b5d61286076429febf8f03869f7`
- taku-higgsfield APK/source body: `f520b82cec7d3845b5aa448703ca89765a1b0f709e0cd60acb8001991360e022`
- taku-open-access APK/source body: `34ea80eebcfb30ca1762a66762651b4ea30f62ae4a19a1b75a498cce17d20ffb`

## Changed files

- `docs/proactive-event-bus.md`
- `evidence/p0-closure-2026-12-07/higgsfield.md`
- `system/assistant/AndroidManifest.xml`
- `system/assistant/assets/skills/taku-higgsfield/SKILL.md`
- `system/assistant/assets/skills/taku-open-access/SKILL.md`
- `system/assistant/broker/org/agentos/lab/MediaDeliveryBridge.java`
- `system/assistant/broker/org/agentos/lab/NativeBridge.java`
- `system/assistant/broker/org/agentos/lab/PhoneNativeTools.java`
- `system/assistant/broker/org/agentos/lab/ProactiveEventJobs.java`
- `system/assistant/broker/org/agentos/lab/ProactiveEventSources.java`
- `system/assistant/broker/org/agentos/lab/ProactiveEvents.java`
- `system/assistant/src/org/agentos/assistant/MediaDeliveryProvider.java`
- `system/assistant/src/org/agentos/assistant/MediaDownload.java`
- `system/assistant/src/org/agentos/assistant/MediaEventSourceJob.java`
- `system/assistant/src/org/agentos/assistant/MediaImageRows.java`
- `system/assistant/src/org/agentos/assistant/TaskNotificationReceiver.kt`
- `system/assistant/test-media-delivery-device.sh`
- `system/assistant/test-media-delivery-host.sh`
- `system/assistant/test-native-routing-host.sh`
- `system/assistant/tests/media-delivery/org/agentos/assistant/MediaDownloadTest.java`
- `system/assistant/tests/media-delivery/org/agentos/lab/MediaDeliveryDeviceTest.java`
- `system/assistant/tests/native-routing/org/agentos/lab/MediaDeliveryToolTest.java`
- `system/assistant/tests/native-routing/org/agentos/lab/NativeBridgeRoutingTest.java`
- `system/assistant/tests/org/agentos/lab/ProactiveEventSourcesTest.java`
- `system/assistant/tests/org/agentos/lab/ProactiveNativeSourcesTest.java`
