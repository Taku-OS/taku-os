# Web cards · feasibility and delivery plan

21 December 2026 · accepted plan and implementation record · branch `feat/live-cards`. Section 1 describes the implemented interfaces. The implementation record after section 8 tracks actual tests, limits and changes to the original design.

**Decision for 23 December.** Aim for an opt-in, instrumented demonstration of two genuine sources on the existing Home, with the current hydration build immediately available. The sensor and rendering primitives work. A general, secure authoring and automation system is weeks of work. Do not put unreviewed generated script or an untested Assistant update on the owner's phone to meet the date.

## 1 · Architecture on one page

**One portable file.** A UTF-8 JSON document, with native HTML, CSS and an optional ES module as strings. No executable expressions in the manifest. Example of a complete card needing no script (abridged styling).

```json
{
  "format":"taku-web-1","title":"电池",
  "needs":{"battery":{"source":"device.battery","args":{}}},
  "actions":{},"initial":{},"regions":{},"unmet":[],
  "html":"<output name=battery data-field=/percent>等待读取</output>% <output name=battery data-field=/celsius>等待读取</output>°C",
  "css":"output{font-size:clamp(40px,12vw,96px)}",
  "script":null
}
```

**Fast lists.** Optional `presentation` is a separate presentation-only ES module for DOM and Intl formatting, sorting and iteration over declared observations. Its default export receives (observations, root). Only the behavior module receives the attach argument. Authored modules share a JS realm, so the host independently authorizes every effect. Compare usage-list first true pixels, correctness and cost with Helium-only rendering. Script-free documents remain supported.

**Flow.** Live tool or Agent → Home `LiveCards` → fast model → validated skeleton → FeedRepository → isolated WebView surface inside the existing Feed item or page. Home supplies a fixed bootstrap, time, state and observations. Gemini Helium low returns `{script,unmet}`. Home checks the captured request ID and base revision. Load the verified module into that document, then release queued events. A combined response uses the same file and gates. Host chrome owns status, permissions, and provenance. Live and Agent expose undo. Assistant owns the directory and enforcement. A separate unprivileged APK owns the WebViews. Nothing in a page gets a provider URI, Android object, key or callable intent.

**One JS object.** The behavior receives `window.taku` as its attach argument. Requests such as `{id:"7",method:"state.get",params:{}}` receive `{id:"7",ok:true,result:…}` or `{id:"7",ok:false,code:"DENIED"}`. Events include `{event:"observation",name:"today",value:…}`. IDs correlate messages on a private Android WebMessagePort. The native connection identifies the card and revision.

| JS | Method and params → result |
|---|---|
| `taku.data.read(name)` | Promise of the most recent declared observation, initially pending. Home opens declared needs on visible mount |
| `taku.data.watch(name,fn)` | Local subscribers receive observations including the latest value. Await the returned unsubscribe function. Only the declared need controls the source rate. Home closes leases when hidden |
| `taku.state.get()`, `taku.state.set(values,version)` | `state.get {}` → `{values,version}`, `state.set {values,version}` merges top-level keys atomically → same shape or `CONFLICT`. `{event:"state",values,version}` via `taku.state.watch(fn)` |
| `taku.time.schedule(key,at)`, `taku.time.cancel(key)` | `time.schedule {key,at}` and `time.cancel {key}` → `{key,at}` with null on cancel. `{event:"due",key,at}` via `taku.time.onDue(fn)` on visible delivery or resume. Persist deadlines, no wakeup or notification implied |
| `taku.actions.on(name,fn)`, `taku.actions.invoke(name,values)` | Local handler registration for `script` only. `actions.invoke {name,values}` → `{eventId,status,version?}` for script only. Host delivers `{event:"action",eventId,name,values,at}`, handler completion sends `{event:"complete",eventId,ok}`. Completion is never proof of an external effect |

**Directory.** `sources/list {}` → `{sources:[{id,title,label,disclosure,scoped,argsSchema,valueSchema,examples,modes,defaultHz,maxHz,permission,provider,available,ttlMs}]}`. `sources/read {source,args}` → `{status,value,observedAt,source}` inside the existing gateway result. `sources/watch` and `sources/stream` add `hz?` and return `{lease,streamUri}` with newline-separated `{seq,observation}`. `sources/close {lease}` releases it. Same registry behind Assistant open-access. `source` in an observation is `{id,provider,scope,receipt?}`, assigned by Assistant. `observedAt` is Unix ms of observation or null. `status` is `ok|stale|empty|needsConsent|denied|unavailable|error`. Only ok or explicitly dated stale data have values.

**Effects and edits.** Manifest capability determines host policy via a fixed registry. Own state uses named inputs and `script`, navigation includes `open-app` and `open-url`, delegation uses `assistant`, the supported WhatsApp text handoff requires native confirmation and payment is blocked. One dispatcher for touch, Live and `feed/action`. One tool `panel {verb,id?,base?,request?,placement?,actionId?,requestId?}` with `create|edit|remove|place|undo|action` → `{id,revision,status,changed,reason,unmet,requestId}`. `changed` is a list of observed differences. `accepted` is asynchronous. Only a verified change earns `applied`. `unchanged|blocked|failed` explain why in Chinese.

**Persistence.** Keep ID, placement, pins and removal semantics in FeedRepository. FeedStore keeps the current document and bounded history in live_cards, mutable values in card_states.json and pending actions, receipts and deadlines in card_states.runtime. Home keeps the per-card read ledger in memory. Assistant retains the last permitted observation and grants per user and scope. Existing `taku-feed-1` cards keep their renderer, logic and data. No mass regeneration, resurrection or deletion.

## 2 · Use what is here first

Paths below are relative to the repo root. H means `system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/`, A means `system/assistant/src/org/agentos/assistant/`, B means `system/assistant/broker/org/agentos/lab/` and W means `system/web-preview/src/org/agentos/webpreview/`.

### Integration order

1. Fetch and pin main again before implementation. `git merge-tree --write-tree HEAD origin/main` at `fb90e0c621579ea940dfb988ba32929ae0552b2d` found **one conflicted file**, `image/runtime-assets.lock.json`, with multiple hunks for the TakuAgent APK and inputs. 163 commits unique to HEAD, 68 to main. No merge performed. Merge on a safety branch after tagging the installable baseline and archiving actual APKs and signers. Preserve unrelated assets from both sides. Regenerate the Agent entry from a reproducible merged build with `image/agent_ui.py` and validate the lock. Never pair one side's publication URL with the other's digest. Keep local publication separate from release.
2. Review auto-merges of `H/assistant/AssistantSession.kt`, LiveTalk, open-access skills and `image/runtime/start`, then run both parents' relevant tests. Main generalizes `B/{PhoneNativeTools.java,ContentSignals.java,AppUsageReader.java,AppUsageProbe.java,AppUsageWindow.java}` from Instagram to **one arbitrary allowed package per query**. Preserve its policy, current-user filter, time boundaries and coverage tests. It does not aggregate all apps. SourceAdapter and the gateway already exist on this branch. Diff their contracts again after merge.
3. Keep `H/cards/LiveCards.kt` for revision cancellation, model routing and delivery, `CardModel.kt` for OpenRouter and system fallback, `H/feed/{FeedRepository,FeedStore,LiveCard,HomeFeedProvider,FeedActions}.kt` for shared storage and effects. Keep old `Hydration.kt`, `CardBehaviour.kt` and catalog validation confined to legacy content. No translation of arbitrary JS into card expressions. Add one native surface path in the existing page and Feed renderers. No second feed or web app router.
4. Recover `228cd25b^:system/taku-live/src/main/java/org/agentos/live/panel/{DraftShell,DraftHtml,DraftPanel,DraftWriter}.kt` via `git show`. Reuse the fragment admission tests, readiness handshake, viewport sizing and element geometry ideas. Drop the old second document, static nonce, permissive styles and coordinate-driven actions. Share the existing `W/WebPage.java` local resource and WebView denial policy, `ProjectStore.java` digest and revision conventions, and `PreviewSession.java` private-display test approach. Leave ordinary Taku Web projects bridge-free.
5. Bundle `system/design-system/generated/tokens.css` locally as the first stylesheet. Use `--taku-*`, `prefers-color-scheme` and host `data-taku-theme` per the design-system README. Provide the same hierarchy, contrast, focal point, one title and state-dependent copy guidance to both models. CSS sizing is unrestricted inside a clipped card. Test large fonts and both themes.

### Why plain platform bindings

[Alpine CSP](https://alpinejs.dev/advanced/csp) is familiar and avoids the ordinary evaluator, but its directives still express executable behavior at skeleton time. [petite-vue](https://github.com/vuejs/petite-vue) evaluates expressions with `new Function`. Either would require an additional admission language or a weaker CSP. Custom `data-*` expressions would rebuild the old catalog. Choose form elements, `output`, `template`, CSS and ordinary DOM events. Revisit a bundled library only if repeated hydrated code demonstrably costs quality or latency.

- `input/select/textarea[name]` bind to exact flat state keys. Checkboxes store booleans. Give each independently editable input a distinct name. Inputs are immediately editable. `output[name]` binds to a declared need or state key in a disjoint namespace. `data-field` on each output is a JSON Pointer into its observation value. Multiple outputs can share a name and lease. Render strings via textContent. Use native `time` and Intl for local formatting. `button[type=button][name]` identifies a declared action. The bootstrap delegates input/change/click once. `template` is inert until JS uses it. No loops, pipes or conditions invented for the skeleton.
- A complete host capability works immediately. A script action shows pending material and queues a bounded FIFO of event ID, revision, name, values snapshot and time. Persist host edits before delivery. Dedupe request IDs. Replay once in order after matching registration, preserve event time for timers, cancel visibly on supersession, removal or expiry. Never replay a payment, send or stale launch as a fresh gesture. Unknown side-effect outcome requires reconciliation. Offscreen Agent script actions can mount the saved revision for one bounded operation with watches off.
- Start validation and prewarming at request, source resolution as soon as a complete manifest passes, and hydration immediately on accepted skeleton. Coalesce rapid edits for at most 250 ms, bypass on touch, done or session end. Cancel old jobs and compare digest on every callback. Ask Helium for one small attachment with the touched action first. Avoid parsing partial JS. Only introduce separately complete modules if traces show a material win.
- Serve the accepted attachment at a fixed one-use local path in the same document. Verify DOM IDs, ordered controls, labels, focus, input values and geometry before and after idle attachment in a disposable twin. During real attachment withhold effects and keep the last frame until checked. For a script action the manifest entry is `{"label":"开始","capability":"script","args":{}}`. The module exports `default async function attach(taku)` and registers each handler via `taku.actions.on("start", async ({eventId,values,at}) => { … })`. The bootstrap awaits attach, checks the registered names against the manifest and sends `actions.ready {names}` → `{accepted:true}` before host replay. No replacement root or structural patch during hydration. A necessary extra element requires an explicit edited revision. Legitimate later updates can use real DOM APIs. JS can still mutate the page later. A failed live attach discards the contaminated document and restores the last safe skeleton and host state behind its snapshot. Native status shows `正在生成 / 正在连接功能 / 可用 / 未连接：原因` and partial data separately. Keep the previous working revision visible during edits. A failed creation yields an explicit tool error, never a title-only card.

## 3 · One source directory and two native region types

Extend `A/SourceAdapters.kt` and `SourceAdapter.kt` in Assistant. Retain `read(resource:JSONObject):JSONObject` and `watch(resource:JSONObject,invalidated:Runnable):AutoCloseable`, normalize existing payloads at the directory boundary so current consumers keep their contracts. Watch invalidation causes a coalesced read. Stream-capable adapters additionally take a rate and a sample consumer returning a closeable. One sensor listener per type and user, latest sample per subscriber, sequence gaps allowed. Never issue a provider call per frame.

Home uses `H/assistant/AgentGateway.kt` → `A/AgentGatewayProvider.kt` and `AgentGatewayProtocol.kt` with `org.agentos.permission.AGENT_CLIENT` and sole-package check. Pass a native card context with revision, declared resource and visibility lease outside JS. Extend the existing `events/<token>` FD model with its own bounded source lease and reader capacity, so streaming cannot starve chat. Send newline-delimited UTF-8 `{seq,observation}` records, monotonic sensor ns in value and wall clock in observedAt. Close on hidden, lock, revoke, disconnect or lease expiry. No unbounded buffers. Direct Agent subscriptions require an active reader and expiry. Persist the final sample on close or a throttled checkpoint, never 60 writes/s. Shared caches key on Android user, account, resource and scope. Recheck permission before *every* delivery including cached reads. Revocation purges dependent snapshots and data.

### Feasibility by source

All rows execute in Assistant unless specified. Pixel permission evidence describes the current UID, which is shared system UID. Explicit manifest declarations, app-ops, foreground rules and actual provider access must be verified independently. A grant is never consent for a card. A missing field is unavailable, never a guessed zero.

| Resource and feasibility | Mechanism and access | Reuse and remaining work |
|---|---|---|
| `device.display`, `device.theme` · yes for settings | Settings.System screen brightness and mode with ContentObserver, Configuration.uiMode, UiModeManager and configuration changes. Read public fields without special grants. Effective panel brightness can differ under auto or HDR | `A/DeviceContextEventSource.java` and `DeviceEventSources.java` give observation plumbing. Add typed keys, units and range. Label configured brightness. Changes require a distinct approved capability and Settings.System.canWrite or an OS settings page |
| `device.audio` · yes for volume and ringer, DND conditional | AudioManager stream min/max/current, ringer mode and change broadcast, NotificationManager.currentInterruptionFilter. Foreground refresh if no public volume callback. Policy details and changes require policy access. MODIFY_AUDIO_SETTINGS alone is insufficient | New adapter. Report unknown filter. No hidden setting names, no audible probes. Respect [current DND behavior](https://developer.android.com/reference/android/app/NotificationManager) |
| `device.battery`, `device.power` · yes | Sticky ACTION_BATTERY_CHANGED, BatteryManager properties, PowerManager saver and thermal callbacks. No special permission for standard values | Reuse device context events, add unplug, charging and unsupported-property handling |
| `device.network`, `device.storage` · yes within scope | ConnectivityManager default NetworkCallback and NetworkCapabilities with ACCESS_NETWORK_STATE. StatFs available/total bytes on named accessible volumes | Add adapters. No SSID or other apps' private files by implication. Add locale, time zone, display metrics, memory and uptime via Configuration, DisplayMetrics, ActivityManager.MemoryInfo and SystemClock. Enumerate public fields with units and availability instead of exposing raw Settings or system properties |
| `sensor.heading` · hardware yes, direction accuracy untested | SensorManager TYPE_ROTATION_VECTOR, remapCoordinateSystem for display rotation, getOrientation and normalize magnetic azimuth. Geomagnetic vector fallback, then accel + magnetic field where available. No game vector for north. No special permission at 30–60 Hz | New adapter. Include accuracy and timestamp, flag unreliable/calibration state. True north needs location, time and GeomagneticField under separate consent. Test flat, upright, rotation and interference |
| `sensor.acceleration`, `sensor.gyro`, `sensor.pressure`, `sensor.light` · hardware yes | TYPE_ACCELEROMETER (m/s² including gravity), GYROSCOPE (rad/s), PRESSURE (hPa), LIGHT (lux). [Android sensor limits](https://developer.android.com/develop/sensors-and-location/sensors/sensors_overview) permit requested motion rates below 200 Hz without HIGH_SAMPLING_RATE_SENSORS | Add rate negotiation, actual Hz and accuracy. Light and pressure may only update on change. Check Assistant background delivery on target. If restricted, run the native listener in visible Home under Assistant's directory lease and permission policy, no second public directory |
| `sensor.steps` · conditional | TYPE_STEP_COUNTER requires ACTIVITY_RECOGNITION and user grant. Cumulative since reboot while active | Add declaration and grant flow. No claim about today's total without a reliable baseline or history. Never keep an invisible card sampling to fill gaps |
| `location.current` · conditional | LocationManager.getCurrentLocation with cancellation, last known timestamp and accuracy, visible updates only. Coarse/fine runtime permission, enabled provider, foreground app-op | Reuse `B/LocationBridge.java` and `PhoneLocationProbe.java` result handling. Prefer approximate, stop on loss of visibility, no background permission inferred from Home visibility. If Assistant cannot get a fix, disclose the limitation |
| `calendar.events`, `weather.current` · yes with configured data | CalendarContract.Instances bounded date window with READ_CALENDAR and observer. Existing weather fetch and cache in Assistant, explicit city or separately authorized location | Wrap `A/{CalendarEventSource.java,CalendarProvider.java,PublicSourceAdapter.kt}`. Keep weather's existing refresh cadence and actual observation time. No WebView internet |
| `media.nowPlaying`, `music.library` · session yes, library conditional | MediaSessionManager.getActiveSessions and controller callbacks require MEDIA_CONTENT_CONTROL or approved notification listener. MediaStore.Audio needs READ_MEDIA_AUDIO or selected accessible media | `B/MediaPlaybackProbe.java`, `system/desktop-widgets/music/src/org/taku/musicwidgets/Sessions.java` and `H/widgets/MusicWidgetClient.kt`. Reuse signed music provider controls only where supported. Separate local library adapter. No universal streaming service history |
| `memory.query`, `notebook.entries` · conditional on provider and account | Verified provider calls to `org.agentos.memory` and `org.agentos.notebook` with scoped query, limits and provider authorization | Reuse `A/SourceAdapters.kt` memory observer and `system/notebook/src/org/agentos/notebook/NotebookProvider.java`. Add notebook projection and invalidation or explicit refresh. No cross-account retrieval |
| `journal.segments` · archive interface documented, not tested | Trusted Assistant caller to `org.agentos.audio.open-access`, `recording/list` metadata and separately consented `recording/read` for a chosen saved segment. Transcript can be absent | `system/assistant/assets/skills/taku-open-access/SKILL.md` documents these. `A/AudioSourceAdapter.kt` covers audio sessions. Keep archive distinct. No start, capture, transcription, changes to that package or device probes |
| `photos.recent` · conditional | MediaStore.Images with READ_MEDIA_IMAGES or selected set and observer | `A/PhotoLibraryProvider.java` and gateway media handling. Supply bounded local thumbnails through revision-scoped opaque handles. Strip metadata. No paths or arbitrary URI grants |
| `apps.installed` · yes for visible packages | PackageManager and LauncherApps, QUERY_ALL_PACKAGES where authorized, package-change callbacks | Reuse `H/apps/` presentation, gateway app icons and `H/feed/FeedActions.kt` launcher resolution. New user-filtered inventory with installed vs launchable distinguished. Resolve Meituan from installed targets |
| `usage.apps` · feasible, accuracy qualified | [UsageStatsManager.queryEvents](https://developer.android.com/reference/android/app/usage/UsageStatsManager), PACKAGE_USAGE_STATS plus allowed app-op and unlocked current user. Query once including lookback, partition by package, union activity intervals per package across displays, preserve coverage | Share main's `B/AppUsageWindow.java` logic and `AppUsageProbe.java` event treatment inside Assistant APK, enforce WorkspacePolicy restrictions before exposing any package. No 100 subprocesses. The existing package-private window class needs a shared build source or public facade with test vectors. Bound to 31 days or actual retained history. Return `foregroundMs`, rounded minutes, window, coverage, gap flags and last evidence per package. Intersect with allowed inventory for all apps. Missing events do not prove zero. Across apps overlap can exceed elapsed time. Refresh on resume, date change and at most once/min while visible |
| `shortcut.result` · feasible only for an approved working extraction | Assistant invokes existing TaskBroker-backed Shortcuts. Action Recorder operates under its existing permissions and approvals. No accessibility, app credentials or direct automation in a card | `A/ShortcutCommands.kt`, `B/{ShortcutEngine,ShortcutStore}.kt`, `system/action-recorder/src/org/taku/actionrecorder/ShortcutClient.kt` and `taku-open-access/references/automation.md`. New typed result reader and provenance below |

**Periodic third-party reads.** Bind an owner-approved, read-only shortcut ID, version, target package, output schema and cadence. Reuse `shortcuts/triggers/save` interval or daily and `kvSet` with shortcut scope, read via `shortcuts/kv/get {scope:"shortcut",shortcutId,key}`. The scheduler can run independently only by explicit opt-in. Visibility controls subscriptions. Prefer 30–60 min, share runs, single flight, bounded retries and backoff. Skip when locked, busy, low battery or when foreground automation would disrupt the owner. No forced unlock. Honor existing trigger limits (interval 1–1440 min) and cooldowns. Monitor duration, screen time, failures and paid fallback. A KV value alone is writable and proves nothing. Require a successful matching run receipt, observed target, timestamp and validated extraction, otherwise mark unverified or stale. Assistant may propose a repair or perform an authorized read with evidence and a cost ceiling. Changed authority or procedure needs review. No periodic blind model calls. Show e.g. “19:40 从美团读取 · 快捷指令”, with failure age on the last good result.

### Native regions

Use autonomous custom elements `<taku-widget id="clock"></taku-widget>` and `<taku-workspace id="work"></taku-workspace>`. Manifest `regions` maps each ID to `{kind:"widget",provider}` or `{kind:"workspace",workspaceId}`. Host resolves real IDs, adds native origin label and reserves hit bounds. Fixed aspect or CSS block size. ResizeObserver, viewport changes and a post-layout bounding rect give coordinates relative to the viewport, scaled by actual viewport-to-surface ratio. Clamp to visible content, reject transforms, overlap, invisible or occluded slots and stale revisions. A single native parent scrolls both layers. No nested document scroll in v1. Hide the slot during unsettled resize. Test pager transforms, recycling, keyboard, insets, font scale, split screen, touch cancellation and accessibility focus.

- **Widgets work from this Home already.** `H/widgets/HomeWidgetHost.kt` owns AppWidgetHost 4102. Reuse its [Android host lifecycle](https://developer.android.com/develop/ui/views/appwidgets/host), bind/configure flows, size options and content inspection. Split grid placement from ownership. Persist `(user,card,slot) → appWidgetId`, one parent per host view, detach cleanly and free IDs after undo retention. No arbitrary widget duplication. Trusted native interaction can include RemoteViews buttons and lists. A foreign PendingIntent is opaque, so default to view-only with host “open provider” action. Enable direct interaction only for vetted providers whose effects can meet the policy. Block descendants, accessibility actions and programmatic clicks in read-only mode. Use a snapshot if that cannot be guaranteed.
- **App previews are limited.** `H/ui/HomeWorkspacePreviews.kt` currently reads a bitmap per allocation on opening through `AgentGateway.readWorkspacePreview`. `A/ChatWorkspacePreview.java` and `ChatWorkspacePreviewProtocol.java` have a bounded preview loop for a specific workspace. Authorize that exact existing workspace, refresh a visible native image at 1–2 fps, stop on hide and respect secure windows. Tap opens the workspace through native navigation. No touch injection, raw pixels to JS, arbitrary third-party Activity reparenting or guaranteed video. Interactive embedding of arbitrary apps is outside this app-only plan.

## 4 · Experiments and limits of the evidence

Disposable files outside this worktree at `~/Repo/live-cards-backup/web-spikes/`. Independent API 36 AOSP arm64 AVD, 1080 × 2424, 420 dpi, four virtual CPUs, 4 GiB, host GPU, audio disabled. Twelve host CPUs, load averages 1.99/1.83/1.73 before memory sweep and 1.92/1.82/1.73 after. Emulator shut down. No Pixel writes, app launches, installation, interaction, Live or audio operations. No model calls in this phase.

**Real Home hosting.** Installed the current TakuAgent APK and an Assistant fixture only on that AVD. `content call --uri content://org.agentos.agent.home-layout --method widgets/providers --arg '{}'` found DeskClock. `widgets/add` with `{"provider":"com.android.deskclock/com.android.alarmclock.AnalogAppWidgetProvider","page":0,"index":0,"spanX":2,"spanY":2}` returned added, ID 3. `widgets/content {"appWidgetId":3}` reported an android.widget.AnalogClock with a clickable child. Removed that test ID with `widgets/remove`. This proves binding and inflation from the real host. Combined card-slot ownership, vendor configuration and PendingIntent behavior remain to test.

**Sensor path.** `Trial.java` used the AVD's SensorManager accelerometer requested every 10 ms. Sent timestamp and three numbers to a local HTTPS document via WebMessagePort. A requestAnimationFrame callback echoed the latest sample. `client/Host.java` and `renderer/Guest.java` then repeated across ordinary UIDs 10153 and 10152 via Messenger, [SurfaceControlViewHost](https://developer.android.com/reference/android/view/SurfaceControlViewHost) and [SurfaceView](https://developer.android.com/reference/android/view/SurfaceView), updating visible text. Each sending window was ten seconds.

| Run | Sensor callbacks | Sent | Distinct frame echoes | Median / p95 ms |
|---|---:|---:|---:|---:|
| Same app, 30 Hz | 998 | 299 | 299 | 12 / 33 |
| Same app, 60 Hz | 1000 | 599 | 592 | 5 / 33 |
| Separate UID, 30 Hz | 1015 | 300 | 299 | 12 / 31 |
| Separate UID, 60 Hz | 1015 | 600 | 415 | 5 / 32 |

Callbacks include a short drain in the two-process run. Lag is native send to receipt of a surviving JS frame echo. It excludes acquisition, Assistant FD, full envelope, final presentation and dropped samples. Lower survivor median at 60 Hz reflects latest-value coalescing. **30 Hz looks practical. 60 rendered updates/s is unproven.** Profile a real rotation-vector transform with the full path before promising it. This harness used a toy service and local interception, without production authentication.

**Overlay.** A red placeholder in the cross-UID document reported CSS rect `[12,101.90,388.19,70]` at DPR 2.625. The native sibling's top was `420 + round(101.90 × 2.625) = 688` physical px. Smooth outer ScrollView motion to offsets 320 and 500 gave zero integer relative Y drift across 98 callbacks over both runs. Screenshot `crossmini.png` shows teal over the red slot. See `before.png`, `after.png` and `surface.log`. Same-process fixture also recorded zero drift over 140 callbacks. This checks common-parent geometry and visual placement, not compositor alignment on every frame. The real Feed's recycling, clipping, gesture arbitration across a remote surface, IME and accessibility are the first integration risks. Run the combined widget-in-slot experiment there before shipping.

**Memory and start.** `build`, `run`, `mem` and `timings` describe a cold test Activity process per row, warm system WebView provider, separate local origins in one vertical stack, including attached offscreen views. PSS from dumpsys meminfo after ~4 s. One shared Chromium sandbox process observed. Milliseconds from Activity creation to construction and final visual-state callback, which signals drawable content, not proof of physical presentation.

| Views | Host PSS KiB | Chromium PSS KiB | Construct ms | All drawable ms |
|---:|---:|---:|---:|---:|
| 0 | 13,381 | — | 4 | — |
| 1 | 73,547 | 74,719 | 67 | 125 |
| 3 | 75,313 | 75,973 | 68 | 177 |
| 6 | 77,441 | 78,549 | 80 | 177 |
| 1 repeat | 72,942 | 74,643 | 54 | 123 |

Initial separate single-view run took 171 ms. Increment for the first view was ~132 MiB combined, then ~7.5 MiB for five more tiny documents in this sample. Cross-UID Activity start to first DOM rect was 219 ms then 91 ms. These figures cannot predict six real cards with images, canvas or separate renderer lifetimes. Do not sum them into a Pixel estimate.

**Pixel read-only inventory.** API 37, com.android.webview 155.0.8059.39. Home appId 10291, ordinary UID with platform signer, INTERNET and BIND_APPWIDGET. Assistant UID 1000. Package inspection showed PACKAGE_USAGE_STATS, ACCESS_NETWORK_STATE, WRITE_SETTINGS, MODIFY_AUDIO_SETTINGS, QUERY_ALL_PACKAGES, MEDIA_CONTENT_CONTROL, READ_CALENDAR, ACCESS_FINE_LOCATION and READ_MEDIA_IMAGES. No confirmed ACTIVITY_RECOGNITION or notification policy access. Sensor service listed ICM45631 accel and gyro, MMC5616 magnetometer, Google rotation vector (11), geomagnetic (20), game (15), ICP20100 pressure, TMD3733 light and Google step counter. Home's existing snapshot was PSS 319,026 KiB, RSS 497,272 KiB, SwapPSS 40,051 KiB. The current pager has no controlled multi-WebView load. Creating one or calling AndroidX in the Pixel process requires a later test build.

AVD WebView 133.0.6943.137 with AndroidX WebKit 1.14.0 reported WEB_MESSAGE_LISTENER, DOCUMENT_START_SCRIPT, WEB_MESSAGE_PORT_POST_MESSAGE and VISUAL_STATE_CALLBACK supported. Gate actual features with [WebViewFeature](https://developer.android.com/reference/androidx/webkit/WebViewFeature) on each target, including MUTE_AUDIO which was not probed. Version alone is insufficient.

## 5 · Authority, privacy and failure containment

1. **Process boundary.** Home has internet and a trusted signer. A `:cards` process inherits both. Use a permissionless, non-platform-signed ordinary UID rendering APK with backup and cleartext disabled. Borrow W's policy, no preview CLI, providers, project store, shared files or runtime grants. Explicit bound service protected by AGENT_CLIENT with sole Home UID and signer checks on every binding/session. Home verifies exact renderer package and pinned signing history. Pass a per-document Binder endpoint and surface token. Bind callbacks to actual UID, endpoint, Android user, card ID, digest and visibility epoch. Invalidate both ends on navigation, renderer death, hide or replacement. Never trust a page-supplied identity.
2. **Document boundary.** Use [WebViewAssetLoader](https://developer.android.com/develop/ui/views/layout/webapps/load-local-content) with synthetic per-document HTTPS host under `.invalid` and exact paths. Unknown requests return a local error, never network fallback. No file/content access, mixed content, cookies, DOM persistence, debugging, workers, frames, forms submission, downloads, windows, external navigation, geolocation, camera, microphone, clipboard grants or chooser. Disable autofill and long-press link handling. Deny WebChromeClient permission and dialog requests. Use [WebViewCompat.setAudioMuted](https://developer.android.com/reference/androidx/webkit/WebViewCompat) before loading and fail closed for script if unavailable. Deny browser sensor permissions via Permissions-Policy and test raw DeviceMotion, WebRTC, speech, clipboard, external intents and service worker behavior on the exact provider. CSP alone cannot guarantee isolation. Block rollout where ambient native capabilities remain accessible.
3. **Admission.** Parse the fragment with a maintained HTML parser into an inert document before insertion. Permit ordinary semantic and form content with host-controlled URLs, exclude handlers, scripts, base, meta, foreign executable content and nested browsing contexts. Serve a response CSP such as `default-src 'none'; script-src 'nonce-<random>'; style-src 'self' 'unsafe-inline'; img-src 'self'; font-src 'self'; connect-src 'none'; media-src 'none'; frame-src 'none'; worker-src 'none'; object-src 'none'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'`. Allow inline CSS for dynamic styling. Add the existing response-header sandbox with only allow-scripts and allow-same-origin. No eval or inline script permission. Host bootstrap and approved attachment only, fresh nonce per document. Once hydrated, treat all JS as hostile even under CSP.
4. **Bridge.** Prefer an exact-target-origin transferred port at main-document readiness, captured by the bootstrap before author script. An origin-restricted [addWebMessageListener](https://developer.android.com/reference/androidx/webkit/WebViewCompat) with main-frame and source checks is an alternative for bootstrap negotiation. Use one channel, no wildcard or [addJavascriptInterface](https://developer.android.com/privacy-and-security/risks/insecure-webview-native-bridges). Validate method, declared alias, typed bounded parameters, revision, grants, rate and operation on the native side even if the port leaks. Initial caps 64 KiB/message, 32 queued actions, 256 KiB state, stream backpressure independent of command quota. Terminate hung sessions, reclaim surfaces on renderer loss and show safe snapshot with retry.
5. **Consent.** Assistant stores per-user, per-source consent shared by cards as a deliberate simplification. Sensitive sources each ask once, naming the provider and what leaves the phone. Keep each card’s declarations and read ledger separate. First use shows a native sheet with provider and recipients. Denial yields a real observation status. An existing grant never authorizes sending observations to a model. Bind each execution to its current digest. Never send private values, state or unredacted screenshots to the author or reviewer model by default. Use schema and fixture values in generation. Purge derived caches on revocation and distinguish persisted user input from sensitive derived state. Revocation cannot undo an already disclosed fact.
6. **Effects.** Fixed arguments for navigation, resolved package and visible native target. Only safe HTTPS destinations with approved scheme, host and path. Reject arbitrary script-supplied URLs, query strings, extras, redirects into intents or data-bearing substitutions. JS invocation has no trusted user activation. Require native confirmation for a script-originated external effect unless bound to a genuine host-verified control activation. For immediate one-tap app launch, use a host-owned hit region over the declared button with native target label and accessible action, shared with the Agent dispatcher. Delegation shows a native request with data recipients, goes through existing approvals and cannot downgrade a commit. Payments, messages and other consequential writes require a fresh OS-owned exact-target, amount/content and expiry confirmation even for Agent requests. Refuse unsupported commit paths. Never accept an author-supplied risk class.
7. **Residual risks.** A card can lie in text or canvas, imitate an OS sheet, solicit secrets, spin, exploit a renderer bug or encode private data in interactions. Restrict trusted UI to outside the surface, prevent overlap, use native labels and kill controls, cap CPU/memory, treat page output as untrusted data throughout. A shared renderer APK is a common fault domain. Origins isolate normal documents, not a native compromise. No general guarantee of truth for arbitrary HTML. For sensitive verified facts, offer a host-rendered detail view of the actual observation.

**Truth contract.** Native footer generated exclusively from the read ledger, including provider, observed time, stale state and all contributing resources. Reading a source does not prove every printed claim follows from it. Require `unmet:[{request,reason}]` even if empty, union with actual denials, unsupported capabilities and missing bindings. Show this to Live and the owner. Never substitute model constants for unavailable data. For disputed content, withhold publication and keep the previous good view.

## 6 · One operation path, migration and Agent parity

`system/taku-live/src/main/java/org/agentos/live/skydive/{SkydiveCommands,SkydivePrompts,AndroidSkydiveSession}.kt` → `H/assistant/TakuLivePanels.kt` → the same operation as `HomeFeedProvider`. Include selected ID and base revision in tool context. The model chooses an explicit verb. Never classify deletion as a text edit. Ambiguous target returns `AMBIGUOUS_TARGET` with candidates, stale base returns `CONFLICT`. Creation needs request, edit needs ID, base and request, place needs ID, base and `feed|page`, remove and undo need ID and base. Default to Feed unless a page is requested. Close only leaves the view. Explicit removal soft-hides and cancels work. Undo restores previous content or placement/removal without replaying effects or discarding newer compatible input.

Return an initial receipt and a completion event on the existing Feed event stream correlated by requestId. For example `{"id":"live.example","revision":"r9","requestId":"x","status":"unchanged","changed":[],"reason":"时钟字号仍为 32px，已保留原版","unmet":[{"request":"放大时钟","reason":"尺寸未变"}]}`. Live can say “已提交” while pending. “已完成” requires actual satisfaction. Voice invoking a named action uses `feed/action` directly. `done` remains an acceleration signal. Keep legacy verbs as thin compatibility routes.

**Storage and fallback.** Add side tables created idempotently on open, with no incompatible database version bump or unknown JSON in `live_cards`. Do not pass web JSON to the existing catalog parser. One transaction for web revision head, host state version, placement, event cursor and undo record. Keep legacy rows, ordering, removal set and pins intact. Use the same FeedRepository list and ordering logic, including independent live pager visibility. An explicit conversion stages a web successor for the same logical ID, maps compatible inputs with a preview, then switches only on success. Preserve the prior row, arbitrate a single active renderer and suspend old timers/tasks during conversion. Do not enable conversion until downgrade tests cover duplicate effects. Existing owner cards, including `live.9009356e`, `live.714229db` and `live.b5cb2f47` if present, remain exactly as found, including any subsequent removals. Do not infer current placement from old logs. On rollback disable web rendering and subscriptions, preserve web rows for a later upgrade. Test old-reader behavior, orphan pins, reset and re-upgrade on copied emulator fixtures.

**Proposed standard interfaces.** Publish schema, defaults, errors, limits and actual supported sources in `system/assistant/assets/skills/taku-open-access/references/{home,device,automation,voice}.md` and its SKILL index, `system/assistant/agent-gateway.md` and module `CONTRACT.md` in the implementation change. These examples are future commands.

```sh
F=content://org.agentos.agent.home-feed
D=content://org.agentos.assistant.open-access
content call --uri "$D" --method sources/list --arg '{}'
content call --uri "$D" --method sources/read --arg '{"source":"usage.apps","args":{"window":"today"}}'
content call --uri "$D" --method sources/stream --arg '{"source":"sensor.heading","args":{},"hz":30}'
# content read --uri "$streamUri" using the returned caller-bound URI
content call --uri "$F" --method feed/panel --arg '{"verb":"create","requestId":"a1","request":"做一个指南针","placement":"page"}'
content call --uri "$F" --method feed/get --arg '{"id":"live.example"}'
content call --uri "$F" --method feed/action --arg '{"id":"live.example","actionId":"open","values":{},"requestId":"a2"}'
content call --uri "$F" --method feed/panel --arg '{"verb":"remove","id":"live.example","base":"r9","requestId":"a3"}'
```

- Extend `feed/describe` with both formats, verbs, actions, native capabilities and schemas. `feed/get` returns current revision, status, unmet, actual provenance, pending actions and regions. `feed/state` and `feed/input` read/write host values. `feed/write` accepts a web file or a revision-bound attachment. `feed/review` runs the same gate without publication. Include `feed/revisions {id}`, `feed/restoreRevision {id,base,revision}`, `feed/retry {id,base}`, `feed/region {id,slot,operation,args}` for inspect, bind, configure, open and unbind, `feed/webMode {enabled?}` for the rollout switch, and action IDs for every exposed operation including timers. Expose inspectable event outcomes and errors without bearer tokens. Any operation requiring a provider UI returns a pending receipt and launches its trusted flow.
- `sources/grants {}` and `sources/consent {source,operation}` with request, grant, deny or revoke use the same native policy store. Trusted callers have direct access to management. Owner-only Android grants and commit approvals return `CONFIRMATION_REQUIRED`, never a synthetic success. `sources/watch` and `sources/close` use the same lease semantics via open-access. Document missing upstream fields, `UNAVAILABLE`, `BUSY`, `DENIED`, `NO_CHANGE`, `STALE_REVISION` and unknown effect outcomes.
- Retain the Home trusted caller check and gateway restriction. Expose corresponding permission-governed operations to ordinary apps through `A/AgentOpenAccessProvider.java`, `AgentOpenAccessPolicy.java` and `AppPermissionCatalog.java` with `content://org.agentos.assistant.permissions`, default deny. Authenticate before clearing Binder identity and carry the original authorization scope. Root, system, shell and platform-signed callers get direct access per repo contract. No renderer exception. On the isolated AVD round-trip every operation and setting from shell and GUI, compare authoritative snapshots, then test untrusted denial, explicit grant, revocation and cross-user isolation.

## 7 · Performance budgets and acceptance

Start with one focused live surface on the pager, snapshots for neighbors, up to two visible Feed surfaces and a third transient staging slot. Prefetch only when needed. Suspend scripts, close sensor leases and stop native previews when hidden or locked. Destroy idle documents instead of keeping timers alive. Recreate from host state and latest permitted observations. Reclaim on trim, replace failed renderers behind a snapshot and never reuse a JS context across cards. Track cost of snapshots and surface buffers too.

| Milestone from receipt of complete Live tool arguments or Agent request | Warm median target | How to measure |
|---|---:|---|
| True first pixels | 1–2 s | Issue fast request and renderer bind in parallel. Budget 1.3 s for short HTML/CSS, 200 ms admission and binding, 300 ms observation and presentation. Count a real requested value or working requested interface. Log loading UI separately |
| First working control | ≤2 s for form, local action or approved navigation | Timestamp first successful native state change or authorized launch after a synthetic early press. Queued alone does not count. Record first script action separately |
| First script effect and complete hydration | 5–8 s for one small Helium attachment | First executed handler, all registrations, replay drain, visible result and verified effect. Report reviewer completion separately and include any blocking validation in user-visible time |
| First-use permission | separate distribution | Include wall-clock owner wait in end-to-end results and break it out. Never promise a private reading before consent |

The previous layout experiment gives a starting point only. The previous 36-request run (18 prompts twice, see `~/Repo/live-cards-backup/hydration/MEASUREMENTS.md`) had 35/36 first valid layouts, ~0.79 s median layout inference and ~4.09 s Helium inference. One earlier Pixel run had ~2.08 s layout inference, 1.5 s debounce and ~12–13 s to working/ready. Web output length, validation and separate surfaces can erase the gain. Plan to keep the earlier benchmark spend ceiling, meter actual usage and halt before its limit. Use the current fast `openai/gpt-oss-120b` first, bounded fragment size and schema excerpts only. Compare to a combined call on identical cases before changing routes. No new paid measurements here.

Record monotonic timestamps for request, model first byte and completion, admission, first usable DOM, first observation, visual callback, actual presented frame, early touch, receipt, handler registration, first effect and completion. Verify via synchronized frame capture, PixelCopy and Perfetto rather than tool success alone. Compare the same 36 requests plus regressions, cold and warm, Feed and page, cached and fresh. Report p50/p95, timeouts, invalid/no-op/repair rates, permission stalls, first-attempt validity and dollars per successful card including retries. Target ≥35/36 first-pass safe usable skeletons and zero invented facts or unauthorized effects. Separately profile real pager swipes at 0/1/3/6 cards, dropped frames, total process-tree PSS, thermal, CPU and battery over matched 15-minute idle/visible/hidden runs at 0/10/30/60 Hz. Verify listener count drops to zero and no hidden wakeups. No battery-life claim from the spike.

### Render, inspect, fix

Use the preview project's private display and PixelCopy strategy with the production renderer and a fake capability sink. Exercise the current viewport, theme, font scale and realistic fixture envelopes including unavailable, stale and denied. Capture accessibility tree, computed boxes and text, screenshot, source ledger, input and effect trace. Compare baseline and candidate with identical time and data, freeze incidental animation. Check the requested semantic delta, not a changed digest or noisy screenshot. A reviewer gets the request, redacted evidence and explicit unmet list, flags literal factual claims and design issues, and can request one bounded correction with concrete evidence. Prefer comparison and existing browser tools over a CSS rule engine. Keep permission and structural checks deterministic. An asynchronous review cannot certify pixels already displayed. Gate unreviewed sensitive or factual content before publication and measure that cost.

| Seed | Passing evidence |
|---|---|
| “一键打开美团” | Exactly one resolved external launch or honest missing-app/approval error. A toggled boolean fails |
| “今天每个应用用了多久” | Supplied events produce expected totals, missing history is qualified, changing the fixture changes the values. No model numbers |
| “把钟再放大” repeated seven times | Glyph and computed size grow without clipping, or explicit physical limit and unchanged response. No 32px catalog ceiling |
| “删除这个面板”, then undo and close | Correct ID hidden, restored with state, close leaves data intact. Ambiguous target changes nothing |
| Compass, timer, bill split and checklist | Magnetic direction follows samples, early taps replay once, pause label changes, typed values and focus survive attachment |
| Adversarial lifecycle | Stale response, permission loss, script crash, forged action, navigation, invisible widget and duplicate replay cannot erase the current card or produce an unauthorized effect |

## 8 · Delivery, estimates and rollback

**App-only target, three packages.** No ROM flash expected for the proposed scope.

| APK package | Changes and installation constraint |
|---|---|
| `org.agentos.agent` | Home, Feed renderer host, Live tool integration compiled into Agent, authoring and action dispatch. Same signing key, compatible version, preserve app data |
| `org.agentos.assistant` | Directory, access control, gateway FD, usage computation, preinstalled skill assets. Platform-signed system UID update. Coordinate a safe window for process restart, verify service recovery, current permissions and existing broker compatibility |
| `org.taku.cardrenderer` (new proposed name) | Standalone signed permissionless ordinary-UID APK hosting only the rendering service. Pin signer in Home. Test install policy on this ROM first |

The Pixel has `org.agentos.webpreview` under `/system_ext/app/TakuWebPreview`. Its public signer SHA-256 starts `a40da80a`. The available rom-1217 and rom-1218 builds both start `7519c835`. `system/web-preview/build.sh` creates a local development key. Those builds cannot simply replace the Pixel package. Reuse the source in a small separate target with AndroidX WebKit support. Leave TakuWebPreview, audio, notebook, widgets, Action Recorder and the system WebView unchanged. No standalone Live APK. Do not rely on replacing `/system_ext/framework/agentos-task-broker.jar` with an Assistant update. A new built-in broker command, privileged allowlist, framework/SELinux change, preloaded renderer or changed immutable CLI would require image integration. Defer those. If the current broker, signature or system policy blocks a capability, report it unavailable. Never bypass it.

**Fallback drill before the phone.** Save installed APKs and splits, signer, version and relevant Feed backup under a timestamped directory. Preserve the current branch tip and actual hydration APK independently of the merged lock. Rehearse same-signer, version-compatible updates and rollback on an AVD with existing cards, including Assistant storage compatibility. If Android will refuse downgrade, prepare a higher-version fallback built from the baseline before installing anything. Install dormant renderer first, compatible Assistant then Home, feature off until handshake and health checks. Verify accessibility binding, prior cards, Agent read/write, gateway and device permissions. First rollback is `feed/webMode {"enabled":false}`, then restore compatible baseline Home and Assistant overlays if necessary, leaving the unused renderer inert. No data clear, uninstall, reboot or changing routing. This phase installed nothing on the Pixel.

### Sequence and cut line

Estimates are focused engineering days for one developer, including tests, assuming working signing material. Some integration can overlap. No implementation has started.

| Order | Increment and exit condition | Days |
|---|---|---:|
| 0 | Merge, regenerate lock, baseline APK and rollback rehearsal, permission and gateway smoke tests | 0.5–1 |
| 1 | One opt-in page, isolated remote surface, fixed bootstrap and source directory. Test real scrolling, immediate input and magnetic heading through the gateway. Use a reviewed HTML file to isolate runtime issues | 1–2 |
| 2 | Single-package then all-app usage with coverage, consent and native provenance. Agent parity and real event fixture. Demonstrate both sources without third-party automation | 1–2 |
| 3 | Fast authoring, Helium attachment, event replay, script isolation, revision checks, native navigation and explicit verbs in Live and Agent | 3–5 |
| 4 | Feed recycling, rollback, comparison/reviewer, design gallery, malicious fixtures and timing suite | 2–4 |
| 5 | Remaining sensors, system sources, installed apps and location, then calendar, weather, media, memory, notebook, journal and photos with scopes | 4–8 |
| 6 | Native widget slots and workspace refresh, accessibility and interaction policy | 3–5 |
| 7 | Scheduled third-party reads, evidence, assistant repair, delegation and native commit approvals | 4–8 |
| 8 | Pixel performance, battery and failure recovery, compatibility matrix and release hardening | 2–4 |

**By 23 December** there is roughly one full working day before demo day, depending on review time. Realistic commitment is the fallback build plus an isolated emulator demonstration of one reviewed compass card if the surface and gateway integration go smoothly. Stretch to a real single-package usage card and a supervised Pixel install only after consent, rollback and security checks pass. A pre-reviewed test file proves the runtime, not voice authoring. No archetypes in the product. Two fully model-authored production cards on the phone by then are not a defensible promise. Cut live workspace refresh, widget interaction, automation, commits, conversion and source breadth before cutting truth, isolation or fallback.

### Design judgments and owner decisions

- Keep HTML and the single bridge. The native host can prove reads and effects, never the truth of every arbitrary rendered claim. A visible source ledger plus review reduces the risk. Stronger assurance requires native rendering of the disputed value.
- A mandatory second model for every card would slow simple controls. Complete declarative cards should finish without script. Default to 30 Hz and view-only foreign widgets. Home already hosts widgets. Existing workspace previews are snapshots.
- Owner decisions on 21 December give the compass priority, followed by all-app usage. Use fixtures only for remote evaluation. No direct widget interaction or scheduled third-party reads by default. A read-only Meituan shortcut may be prepared for owner approval. Interactive arbitrary-app embedding needs system image work and is deferred.

## Implementation record

### 0 · Baseline

Merged main at `fb90e0c6` on `safety/web-cards-merge`. Baseline `safety/web-cards-baseline` preserves the pre-merge source. The installed hydration APK matches the archive (SHA-256 prefix `a548e281`). Main moves versionCode from 80 to 84, so the fallback keeps the hydration APK code and resources and changes the manifest versionCode to 84 with the same platform signer. The system Assistant is version 83, minSdk 37. The available isolated API 36 AVD uses a copy with only minSdk lowered for the rehearsal. The Pixel rollback must use the untouched Assistant APK. The AVD lacks the phone’s system broker and cannot establish service continuity on the Pixel.

The API 36 drill installed both merged APKs over the baselines and restored both with data retained. The counter fixture’s `feed/get` was byte-identical throughout and `panels/describe` returned `taku.panels/1`. Pin/check passed for local Agent version 84 (`d075096e`). Fallback archives and one-command rollback are under `~/Repo/live-cards-backup/web-spikes/base/` on the build host. Use `rollback` for Home, `rollback --assistant` for both after checking device idleness and coordinating system UID updates.

### Directory bring-up

Main already compiles AppUsageProbe and AppUsageWindow into Assistant. Added a single-pass today query in that same Java package. The result is `value.apps[]` with label, package, foregroundMs, coverage and missingPauseStart. Apps without positive evidence are omitted. On the AVD both sources returned needsConsent after revoke. After grant, the Agent received actual UsageEvents and rotation vector samples through a caller-bound source-events pipe. Separate source-events paths keep session tokens disjoint.

### 1–2 · First native surface

Build `bash system/card-renderer/build.sh` before Home to pin its local non-platform signing certificate. The SDK-only build includes the Pair dependency required by WebViewAssetLoader. A missing pin disables rendering. One outer native parent owns the surface and footer. Home persists web rows in a new table, projects them alongside the existing cards and hides them with web mode off. The AVD showed a compass turning from 0° to 300° under a changed magnetic field (Agent reading 298.9° while settling), then three usage rows and a 115 ms first usage callback from mount. Turning web mode off restored the byte-identical legacy counter. This uses reviewed presentation files. Timings exclude authorship.

### 3 · Authoring decisions and measured list path

Use the optional fast presentation module for lists. On 21 December three trials per path used the same Chinese usage request and published schema only. GPT-OSS 120B low produced markup and optionally presentation. The two-call condition requested the module separately from Gemini Helium low. The initial output limit was 1,600 tokens and increased to 3,000 after the first missing module. No device data was sent. Replayed the resulting files in production Home on API 36 and inspected the five rendered screenshots against the local rows. Small exploratory sample, no claim about tail latency.

| Path | Returned and rendered | Showed positive time for short sessions | Model + mount to first list, ms | Mean cost per attempt |
|---|---:|---:|---|---:|
| Fast presentation | 3/3 | 2/3 | 2773, 1097, 1445 | $0.00057 |
| Helium presentation | 2/3 | 2/3 | missing, 6047, 7326 | $0.00805 |

These are sums of separate measurements, excluding queueing, IPC before mount and display scanout. The two fast results preserving seconds had a median sum of 2109 ms. One fast list rounded a positive short duration to zero minutes. Require sub-minute units and include a short session in review. Require the native usage ledger to indicate observed coverage regardless of authored copy. Total reported round cost $0.025905. Files are in `~/Repo/live-cards-backup/web-spikes/round1/`.

External navigation and assistant handoffs use native controls outside the scriptable document. A script may invoke only its own declared local actions. Host delegates can prepare a draft. Payment and send stay blocked unless the system has a secure confirmation handler. The renderer serves an attachment at a fixed same-origin URL for dynamic import. CSP permits only the controlled local module paths and the bootstrap. No arbitrary URL loader is exposed.

### 4 · Review gate

`feed/review {skeleton}` runs a disposable 340 CSS-pixel WebView in the renderer with the same bootstrap and synthetic observations only. It returns DOM text and computed geometry before publication. The preview has no Home action dispatcher. Script attachment is exercised with local fixture state. Self-contained probes checked a forbidden script, overflow and a fabricated usage duration on API 36. The usage fixture includes a two-second session. A failed gate keeps the old revision. A failed author layout can request one correction. The first implementation compares computed layout, text and declared behavior for edits. It cannot certify arbitrary canvas text or guarantee semantic truth. Screenshot comparison remains a verification step on the AVD rather than a remote model call.

Run `python3 system/agent-app/modules/taku-home/scripts/verify-web-cards.py --serial emulator-PORT --output /tmp/web-check` against the three installed APKs. AVD screenshots confirmed the queued counter advanced 0 → 2 after attachment, preserving the input and suppressing a duplicate request ID. Removal, placement and undo preserved state.

### 5 · Source coverage

The directory now publishes field names, mode, TTL and argument schemas. Existing SourceAdapter adapters handle reads and invalidation. Android data stays in Assistant, with merged sensor samples on the FD path. Each reader currently owns a listener. Android multiplexes the underlying sensor. Step recognition needs ACTIVITY_RECOGNITION, and device permissions remain independent of source grants. The native footer exposes the provider, consent decision and revocation. A shared durable per-source decision replaces per-card permission prompts. Watch updates use content observers for brightness and memory and bounded refresh for other sources.

AVD probes returned acceleration, gyro, pressure, light, display, theme, audio parameters, battery, power, connectivity, storage, system, calendar, media sessions, music and photo metadata, installed apps and usage. The test image has no notebook provider, location fix or step permission. Missing measures stay unavailable. Location is currently last-known with age. Music and photo lists are bounded metadata. Weather currently accepts explicit coordinates only. No archive requests were made to the recording service. These limitations apply until the respective upstream integrations are exercised.

### 6 · Native slots

On API 36, the production web page hosted DeskClock's AnalogAppWidgetProvider via slot clock. Agent bind returned ID 4, inspect agreed with the screenshot and unbind released it. The red test placeholder revealed a one-pixel rounding gap. Slot bounds now round outward. HomeWidgetHost 4102 tracks these IDs separately from grid slots so grid reconciliation cannot steal a region. Native labels own opening, binding and unbinding, and a native interception parent blocks foreign widget controls. Initial configuration-required providers return an explicit limitation. A workspace slot resolves an exact allocation, refreshes only while mounted and opens through the existing Home workspace path. No live broker workspace was available on this standalone AVD.

### 7 · Evidence for external reads

Use the existing trigger manager and broker. The source reads receipts without running a shortcut. A successful read requires the same app, read effect, revision, output and capture inside a successful run. KV, if present, must agree. Permission for a changed shortcut scope requires a fresh decision. The 26 shortcut host tests passed. On API 36 the approved fixture correctly returned unavailable without a broker and a different revision requested consent. No real third-party read, scheduled run or automatic assistant call was authorized. Missing evidence must stay visible. An assistant may draft repair instructions for owner review. Do not silently promote its text to an observation.

### Fixture feedback · automatic calculations

The first full prompt run exposed calculations and clocks with no buttons. `behavior:true` explicitly requests an attachment for those. `taku.state.watch(fn)` observes host changes, including edits through feed/input, and `taku.time.onDue(fn)` observes visible deadlines. Both return unsubscribe functions. A named scalar output must have a field path or presentation module. A hidden external action button has its own native equivalent. The fixture implementation now supplies state.watch too. Replayed the early-press test successfully after the change.

### Confirmation and replay

The supported send request carries a fixed text and package. Home opens its non-exported confirmation activity, shows both outside the page and rechecks revision and event on approval. A handoff to the named app never proves delivery. A payment has no approved commit endpoint here and remains blocked. Agent and touch use the same dispatcher. Retain the last 64 completed event IDs per row to suppress duplicates across remounts. The preview permits form grouping while CSP and preventDefault block submission.

### Publication receipts and layout probes

A superseded author cannot commit after preview. Disabling web mode invalidates all pending author receipts. Agent `feed/get.request` reports layout, publish and submit elapsed ms, fields changed, unmet and status. Live receives terminal display or permission results from the same host. A submission that has not mounted has no applied display receipt. A failed layout or no-op gets one correction. Table captions are accepted. A list experiment with the explicit presentation field produced three modules, two valid in review. The other used an undeclared alias, correctly rejected. Model durations were 1884, 679 (rejected), and 609 ms for $0.002101 total. Do not count the rejected one as a successful list.

### Package-scoped usage

The single-package example uses the same filtered today query as the list. API 36 returned exactly one matching row and a consistent elapsed time. An unknown package returned no value. The directory supports a fractional minutes field as well as milliseconds.

### API 36 review round · 21 December

The complete prompt with an explicit presentation key was exercised on the original 18 public fixtures twice plus four regression prompts. Replayed through feed/review in the production renderer after adopting border-box sizing, inert form grouping, table captions and standard input buttons. 36/36 first documents passed admission, as did 34/34 attachments. Two seating charts needed no logic. These are admission results only. The reviewer runs attach against fixtures and checks control identity. It cannot establish every requested effect. One additional clock attachment timed out. The combined speed targets are still unverified.

| Measured remote work | median | p95 |
|---|---:|---:|
| Layout, 36 | 859 ms | 1359 ms |
| Behavior, 34 | 4217 ms | 12619 ms |
| Sum per request, 36 | 4968 ms | 13455 ms |

Mean reported cost $0.00739 per original request. The last round including the four extra prompts reported $0.26904. All six web experiments together reported about $0.7862. Timeouts can incur charges without a usage response. No private data went into these measurements. Budget for mounting, validation, real data and permissions is additional. Results under `~/Repo/live-cards-backup/web-spikes/round6`.

A generated compass displayed too many decimal places. Scalar outputs now use Intl with at most two fractional digits. Native-action-only documents no longer reserve an empty full WebView above their buttons. Numeric formatting beyond the default belongs in presentation. A generated Meituan request reached the real launch path and reported APP_NOT_INSTALLED on the AVD.

### Repeated edits and native teardown

An edit test initially passed on preview geometry alone while the third replacement had no Android surface. The emulator window hierarchy had the new View, SurfaceFlinger only had the offscreen neighbor. Use attachment-based SurfaceView lifetime and request pre-draw on an idle pager. Replayed 32, 48, 64, 80, 96, 112 px and inspected the final screenshot. All mounted in 64–85 ms. The 128 and 144 px attempts exceeded 340 px width, returned a reason and preserved the visible 112 px clock. Added a mounted-ready assertion. The emulator log also showed an earlier crash during widget detach. Cancel region work immediately and defer child removal outside ViewGroup traversal. Repeated widget ID 5 bind, inspect, unbind and removal.

### Pager measurements and gallery

Isolated API 36, production app, warm cache. Summed PSS in KiB of Agent, renderer and visible Chromium child at 0/1/3/6 compass pages was 191331 / 265644 / 267646 / 275993. After four swipes it was 269722. With mode off it was 196121. One child process with the pager active, none with mode off. The sensor registration section showed one active CardSources listener while visible and zero after switching off. The historical registration log includes previous mounts and must be excluded. Process sharing, caches and graphics mean these are directional measurements. They exclude Assistant and do not establish Pixel memory cost.

The nine AVD cases at `~/Repo/live-cards-backup/design-rules-review/web/` use replay of the saved model files. The list's mount-to-data callback was 133 ms and the compass's was 199 ms. These are callback timings, not actual screen presentation. The gallery includes the pending and active states for the script cases.

### Permission changes on one-shot reads

A one-shot battery read on the second isolated emulator failed to refresh when the Agent granted permission. Assistant now notifies the per-source grants URI on change. Affected mounted views release their renderer session, close leases and reload under the new permission. Retest with the same file showed needsConsent → 100% with Android BatteryManager and time → 暂无数据 with the consent footer. Agent ledger agreed and last returned null after revoke. Expired lease tasks are removed when closed early.

### Fixed local actions

The set-state capability merges the declared args.values without hydration. Verified a script-free Clear control on the second AVD through feed/action, feed/get and a screenshot. Placement undo retains subsequent state and replay IDs. Limit stored rows to 768 KiB including prior versions and omit prior documents from feed/get. canUndo exposes availability.

### Native navigation and share validation

The existing Feed ShareText contract limits handoff to com.whatsapp. An invalid package in an emulator fixture caused an exception when the confirmation appeared. Validate against that same constructor before admission and dispatch and handle invalid older rows inside the activity. The valid test displayed the package and exact text, and Back recorded declined without handing anything off. Pay stayed blocked. A separate open-app test reached Android Settings once and a duplicate request did not launch it again. Web placement uses Home's existing intent route to either the Feed or a page.

### Observation and visual checks

Preview and live delivery now use the same observation binder. The review exercises changed heading, battery and usage fixtures, verifies that the list changes and clears on denial and accepts a single-package scalar. All 74 layout/attachment submissions across the 36 requests and four additional probes that returned files passed the revised preview. For the first successful observation and attachment, Android now waits for WebView.postVisualStateCallback. The second emulator reported 136 ms from mount for usage and 215 ms for heading. This guarantees drawing readiness, not scanout. Per-sample frame receipts are unnecessary. The renderer caps outgoing messages at 160 per second and 65,536 characters each.

### Clock and bindings

Added device.time via the same read/watch directory. A digital clock now needs only a named output, field /time or /hourMinute and a visible subscription. A generated test produced a real ticking clock at 22:39:06 and 22:39:09 on API 36. Layout inference 576 ms, mount to visual callback 164 ms, measured separately. A shorter prompt lost both native launch declarations. Keep concrete example bindings and action declarations. In the next 16 extra layout cases, 15 passed and one usage presentation had invalid JS. Both launch cases declared open-app. Rounds 7–9 reported $0.00520, $0.01034 and $0.01260, with one request failure lacking a usage record. Display receipts now distinguish changed text and layout from changed code, so Live can report an unchanged appearance.

### Real input and embedded window focus

On the second API 36 emulator, the Home window consumed taps above the embedded surface. A successful Agent action did not prove touch worked. Home now sends the original MotionEvent through its existing authenticated connection including pager cancellation. On down it renews embedded focus. An embedded keyboard can take window focus without pausing Home, so visibility uses resumed lifecycle, window visibility and clipped bounds. Mount timing stops at the first status. The source footer retains unavailable status when behavior attaches.

An actual early Start tap gave one pending event, replayed to running, then Pause froze the countdown at 24:57. A bill input accepted 144 before attachment and another 8 without a second tap, showing 362 per person. The regression script uses Android taps and keyboard input before and after attachment, together with deduplicated Agent actions. Its color targets belong only to the isolated fixture.

### Voice target selection

A previously shaped card can be off screen. For web Feed cards the target must be the sole visible web card or one explicitly selected using a long press on the native footer or feed/select. A visible page takes precedence. Selection expires on unmount. AVD long press on the bill footer set feed/get selected=true, Agent clearing it returned false. The two-card ambiguity and expiry test passed. Section 1 now describes the actual local subscriptions, handler events and revision checks.

### Display timing and deadline parity

WebView ready, attached and first observation frames now wait for Android drawing readiness. Request receipts include mountedMs, firstContentMs and readyMs from acceptance. The first content measurement waits for an observation for cards with needs. Applied requires every declared source to have a frame and any script to have attached. Blocked can progress after consent. Native-only launch buttons report mount instead. These fields do not certify a factual claim or count physical display frames.

feed/timer and the JS schedule/cancel methods use the same host deadline store. The host consumes the exact key, revision and time to prevent an older callback clearing a new deadline. On API 36 an Agent scheduled and canceled one key then delivered a second, the WebView showed Finished, feed/get state agreed and no deadlines remained. Home tests reported 950 passes and one skip. The touch, clock and fallback checks also passed after this change.

### Renderer recovery and heading rate

On API 36 the renderer was reinstalled with a visible compass. The new process restored the note, reported a newer sensor observation, and reached ready in 290 ms from remount (180 ms for the original mount). This is an emulator measurement. Home closes subscriptions on renderer loss and retries once after one second while visible. On another failure the footer tells the owner to reopen the card. Default Home heading requests now use 10 Hz because renderer CPU fell from about 31% of one emulator core at 30 Hz and 44% at 60 Hz to about 14% at 10 Hz. Explicit rates still work. The figures include animation and emulator rendering overhead.

### Native region geometry on scroll

API 36 Feed swipe with DeskClock revealed a remaining two-pixel red test border at the right edge. innerWidth rounds the viewport to whole CSS pixels. Pass devicePixelRatio for the native conversion, retain the previous width-based calculation for older renderers and clip to the surface. The repeated swipe kept widget ID 5 read-only and attached. Full-resolution horizontal and vertical scans through the clock showed no red seam, and unbind returned bound=false.

### Admission with missing observations and a compass design check

A generated dial showed a north reading for missing sensor data. Preview now invokes the same presentation callback on pending, denied, changing and revoked fixtures, checking for numeric text introduced while no data is available. The live module also runs on pending, so an initially empty list can paint a waiting message. This check can reject a harmless change in numeric labels and cannot certify arbitrary HTML, canvas or later script output. The clock and replay suite includes a regression that rejects a missing observation rendered as zero. No repair code or host compass layout was added. The prompt explains north orientation, an uncompressed dial, missing values, minute and second formatting, and how much height the WebView actually has. Early designs had a vertically compressed dial and a line pointing down at zero. Some generated files still round a heading near north to 360°.

### On-device replay · dedicated API 36 AVD

An isolated instrumentation APK called the real Feed provider with the saved files and polled every 24 ms. The 36-request round from earlier in the evening measured 71.5 ms median publication including review, 372.5 ms median to visible status including page opening (439 ms p95), and 75.5 ms median from submitted script to attached (99 ms p95, 34 scripts). Combining each with its own recorded inference time yields 1,226 ms median / 1,791 ms p95 first content and 5,112 / 13,621 ms ready. All 36 estimated first displays were within two seconds and 30 ready within eight. This combines separate measurements. It is neither continuous network-to-screen timing nor evidence of semantic correctness.

In a separate replay all 10 fixtures with named input fields accepted values before attachment. For all 25 script-button cases the first action submitted twice with the same token queued once, completed and ended with changed host state. Median estimated input time was 1,243 ms. Queue drain took 77 ms median after script submission. Estimated time to first script completion was 5,524 ms median / 13,592 ms p95 and 19/25 within eight seconds. This test uses Agent events. Actual touch checks are recorded separately.

The two extra source prompts from the original round estimated 4.196 s for compass and 2.444 s for usage. Rounds 10–13 then tested the two prompts six times each per round. Costs were $0.009435, $0.010056, $0.010429 and $0.010829. In the final round the first review initially rejected one list with empty markup. After executing the pending presentation in preview and on screen, 6/6 compasses and 6/6 usage lists reached a fresh frame without heavy behavior. Estimated medians were 1.289 s and 1.238 s, maxima 1.352 s and 1.713 s, with consent pre-granted on the isolated emulator. These samples are too small to promise a latency ceiling.

On the same AVD changing the emulated magnetic field produced screenshots of 0°, 83° and 175°, followed by Agent samples of 359.97°, 85.71° and 176.74°. The test used a fixed file to isolate sensor delivery. The gallery's checks.html separates this from the generated examples. A final overlay drill preserved the native card under webMode false and the previous hydration APK, then restored the web row and its input after reinstallation and opt-in.

### Release verification and remaining device gates · 21 December

Four 15-minute runs on the isolated API 36 emulator, 16 samples at one-minute intervals per condition. CPU time as percent of one emulator core, using process counters. The profile started before the last input and preview changes. Builds and a second emulator shared the host. These measurements describe the cost of this particular moving dial and static HTML comparison, not wattage or Pixel battery life.

| Visible content | Renderer | Chromium child | Home | Assistant | Active listeners |
|---|---:|---:|---:|---:|---:|
| Static | 0.03 | 0.01 | 0.75 | 0.06 | 0 |
| Compass 10 Hz | 13.81 | 1.91 | 0.96 | 0.42 | 1 |
| Compass 30 Hz | 31.34 | 3.20 | 1.06 | 0.79 | 1 |
| Compass 60 Hz | 43.56 | 4.85 | 1.66 | 1.59 | 1 |

Zero active CardSources listeners at all four three-second hidden checks. No long hidden battery run. The last prompt round after screen inspection cost $0.0108294, with one initially blank list as detailed above. Sum of recorded usage across rounds 1–13 was $0.85503, excluding any unreported timeout billing. Earlier guidance-only changes in rounds 11 and 12 did not ship independently.

Home source 73210aee, signed APK SHA-256 prefix 4ce977900ddf, Assistant 815de60cc080 and renderer 835f3ac45f44 are archived with checksums at `~/Repo/live-cards-backup/web-spikes/release-73210aee/`. Release checks passed on the dedicated emulator. Home unit tests 950 passed, one skipped. Agent app 923 passed, typecheck and lint clean. Gateway, shortcut and usage host tests passed. The second display test used the original saved 36 files with the final missing-data gate and had no rejected files.

The Pixel has the initial opt-in packages with web mode off. At the last check another agent's screen remained in front. Do not count the emulator results as Pixel acceptance. Pending gates include an idle Home foreground, safe replacement and integrity checks, owner source decisions, actual phone timings, replay and visibility, real workspace support and power measurements. No phone voice session, recording data access, scheduled third-party app reads or payment tests. The local rollback launcher is `~/Repo/live-cards-backup/web-spikes/base/rollback` for Home and takes `--assistant` for the original Assistant too. It requires unlocked idle Home and disables web mode before restoring the version-compatible APK. The renderer stays installed and unused.

### Scheduled receipt integration · 21 December

The host suite now passes the actual ShortcutEngine dispatcher into ShortcutObservation. A saved wallet fixture gave no reading before the first run. A manual read and an interval-triggered refresh after a layout change returned different verified amounts, run IDs and capture times. A failed next refresh provided no new reading. The only enabled schedule was inside the temporary JVM test store. All 26 engine tests passed. This does not exercise a real Meituan account or a phone schedule.

Use the exact appId component returned by shortcuts/get, including the activity. The previous example used a bare package. Corrected preinstalled documentation is in Assistant cc59d0956889, replacing 815de60cc080 as the pending install candidate. Verified the signed APK's document against source and its hash against the installed copy on the isolated AVD. Without a broker receipt the approved fixture returned unavailable. Changing the activity component, revision or output returned needsConsent. The test revoked its grant. Home and renderer are unchanged. The latest package set is archived under `~/Repo/live-cards-backup/web-spikes/release-cc59d095/`.

### Pixel release and real observations · 21–22 December

At the owner's request the phone received the archived 73210aee set, in order renderer 835f3ac45f44, Assistant 815de60cc080 and Home 4ce977900ddf. The later documentation-only Assistant candidate cc59d0956889 remains off the phone. All three installed hashes matched. Web mode was off through installation. After each replacement, checks found the Live accessibility service bound, a successful broker response, unsilenced recording and matching hashes of 14 legacy card records including placement and removal. The immediately preceding APKs are in `~/Repo/live-cards-backup/web-spikes/install-20261221-232742/`. The original hydration rollback remains available separately.

The Agent sent 做一个指南针面板 to feed/panel. First attempt, from tool acceptance in Home, layout 2,121 ms, publication 2,726 ms, consent footer 3,153 ms. Tapping the native footer opened 允许所有卡片读取磁北方向？ with Android SensorManager as provider. The heading grant through sources/consent reloaded the card. A real frame was ready 252 ms from remount, 75,296 ms including the manual consent interval. Local OCR read 280° with 可用 · 系统磁北传感器 · 23:30. A second new request with consent in place took 1,259 ms to layout, 1,373 ms to publication, 1,755 ms to first status and 1,803 ms to first content and ready. No second behavior request. These are receipt times, not time from the start of speech or hardware scanout. No Live voice session was started.

The broker started a temporary Android clock workspace without a model turn. feed/region inspect matched its allocation and reported ready. Local OCR of two screenshots showed 打开工作区 · 时钟. After releasing only that allocation the native label became 工作区预览不可用. The viewer was not opened. The temporary card was removed.

Pixel warm PSS summed over Home, the renderer and the specific Chromium child bound to that renderer. 1, 3 and 6 pager cards gave 292.7, 305.0 and 316.4 MiB, with one active listener at each count. After removing those test pages the warm processes totaled 233.9 MiB and had zero listeners. This measured pager residency with one visible page, not six visible WebViews.

| 15-minute condition | CPU clusters + GPU, mW | Display, mW | Active card sensor listeners |
|---|---:|---:|---:|
| Static WebView | 139.4 | 166.2 | 0 |
| Magnetic heading 10 Hz | 234.1 | 168.4 | 1 |
| Magnetic heading 30 Hz | 392.0 | 169.8 | 1 |
| Magnetic heading 60 Hz | 488.1 | 171.7 | 1 |
| Home after removal | 125.8 | 165.2 | 0 |

Read the Pixel power HAL cumulative CPUCL0/1/2, GPU and Display counters in mWs every minute. Divide the deltas by elapsed uptime. The static view used the same dial styling without a changing value. Runs were sequential with normal background services intact. These are whole-device component readings and requested sensor rates. The phone remained at 100% on AC, with zero net charge-counter change in all five runs. No inference about unplugged battery duration. Retain the 10 Hz default. Phone captures remain private and outside the gallery.

With web mode enabled, a fresh counter reached first content in 3,937 ms and ready in 9,196 ms. The 1–2 second target remains inconsistent. Increment worked, adding 清零 took 4,805 ms to ready and preserved the count, and undo restored the previous revision and value. Clock edits stepped from 32 to 112 CSS px in increments of 16. Requests for 128 and 144 failed admission. Home retained the revision and the last screenshot matched 112 px byte for byte. Fixture replay on the Pixel exercised a deduplicated pending timer press, two checklist selections, and a bill of 144 entered before attachment and split into four shares of 36. Initial computed zeros in fixtures could still be stale until attachment. Moving the bill into the feed, removing it and undoing restored its state. Native Meituan navigation resolved the package without opening it. All 14 original records still matched after testing.

Tapping the native heading line showed 管理授权 · 磁北方向 and 撤销授权. Heading remains allowed. The owner’s usage test 今天每个应用用了多久 took 1,806 ms to layout, 2,039 ms to publication and 2,403 ms to mount in needsConsent with 点击管理授权 · Android UsageStatsManager. The ledger had no observation time. Left 允许所有卡片读取今天各应用的使用时长？ open for the owner. Usage rows, their provenance after approval and time to first true usage data remain unverified on the Pixel. No voice or third-party read was exercised.

### Decision evidence · 22 December, release 73210aee

No image-only dependency surfaced on the tested Pixel paths. The installed broker supported the clock allocation, Home bound a separately installed permissionless renderer and the Assistant delivered real magnetic readings without an allowlist, SELinux, framework or SystemUI change. This says nothing about arbitrary interactive app embedding. Do not flash for these features. The release Agent APK is usable unchanged as a rebuilt image input if paired with its matching renderer, compatible Assistant and an updated image lock. Check active overlays separately, especially at equal version codes. Home's android/build.gradle copies system/card-renderer/out/cert.sha256 into card_renderer_signer. WebPreview.trusted checks hasSigningCertificate with CERT_INPUT_SHA256 for org.taku.cardrenderer. The archived APK verifies as CN=Taku Cards Development, SHA-256 b842959b8a82c38daab2e8b8427a8f08bbd99dd2784b89a506fea5ff7ab1e89e (local system/card-renderer/out/dev.jks). A differently signed renderer requires rebuilding Home with its pin and a compatible signing/update plan. Do not distribute a development private key.

In the retained event log, two Home kills during package replacement (provider dependency and package update), zero observed renderer kills, crashes or low-memory kills during the runs. This does not measure page reclaim. Battery temperature over the 15-minute 30 Hz arm started at 31.8°C, peaked at 32.4°C and ended at 32.1°C. The no-card arm went from 31.9°C to 29.4°C. Sequential runs on AC cannot isolate thermal carryover. Free memory was not sampled alongside those earlier PSS numbers.

Archived round6 versus hydration/release, 18 prompts twice, same request text checked per pair. Using o200k_base on raw fields and compact JSON, median / nearest-rank p90 tokens were HTML 106.5 / 200, CSS 143 / 206, HTML plus CSS 263 / 331, behavior 208.5 / 827, complete web JSON 588.5 / 1306 and complete catalog card 390.5 / 500. No presentation modules in this set. Counts include generated candidates regardless of acceptance and exclude reasoning, retries and transport. These are comparable sizes, not billed tokens or a causal latency breakdown. Per-pair counts in ~/Repo/live-cards-backup/web-spikes/round6-sizes.csv. The baseline compass and usage prompts gave specific recipes and the gate checked specific results. Do not generalize their performance to novel requests.

### Architecture review · source contracts (S1 and S2)

The source contracts change removes named card recipes from WebAuthor and the renderer. SourceAdapter.describe supplies the directory metadata, including a pair of public synthetic observations and a typed projection. SensorSource implements stream and one-shot read. Home obtains the heading rate, human titles and labels from the same directory. The model sees only schemas, modes, titles and synthetic examples. The preview runs pending, changes one need at a time with sibling data present, then denies it after each sample to detect stale text. A text comparison cannot prove semantic correctness, nor admit a purely graphical change with identical text. Supply a visible text equivalent. No ordering, unit or product-specific tests are part of admission. Source descriptions cover documented projection fields, not every optional provider extension. Upgrade the Assistant before Home. Missing examples fail admission rather than using model-provided samples.

### Standard HTML defaults after 029437b3

The renderer loads base.css after generated tokens and before authored CSS. A low-priority cascade layer styles ordinary HTML, including article, headings, lists, controls, focus-visible and press feedback. Text remains selectable, and system fallback fonts cover missing token typefaces. No component runtime. The paired layout benchmark used identical fixture prompts, alternating order. Median CSS fell from 142.5 to 0 tokens and visible completion from 406.5 to 294.5 on 36 attempts. Median fast call 972 to 890 ms, p90 1369 to 1385 ms. Some inline CSS remained. These are provider round trips from the benchmark host. They do not establish a Pixel latency win.

In the no-recipe baseline both compass and clock omitted the scalar pointer. The generic instruction now shows the exact need/field and module syntax with placeholders only. This is a real regression relative to the earlier seeded prompts. An intermediate test requested preference for continuous delivery and still got a snapshot compass. The instruction now reserves read for explicit snapshots. A schema alone does not prove that the author chose an appropriate mode.

S3 storage and F1. Confirmed that the input callback serialized the entire web history and wrote it synchronously from the main looper. The live row now stores the document, history and receipts. card_states stores the current values and revision. Earlier web_cards rows import on first write in a transaction. A fallback hydration APK skips these new rows and cannot edit them. Input and dependent RPCs run sequentially on IO, with replies scoped to the original endpoint. Status is transient, disconnect marks the current slot unmounted, and raw skeleton publication returns submitted. External effects reserve an in-flight token and record success only after dispatch returns. A crash between external dispatch and the receipt can still leave an ambiguous outcome.

S3 lifecycle after 005f46c4. FeedRepository now routes both callers and commits placement, removal, restore and undo with the Feed event, preferences and state in one transaction. WebCards no longer implements the verbs. Web and native content still require different revision payloads and revision checks. Feed pins pass through the ordinary repository. Removed web widgets release allocated IDs, so undo may require binding again. Fallback rehearsal on the isolated emulator is mandatory before another Pixel update.

F2–F3 after ff8bce98. Bootstrap captures port send, receiver setter and JSON functions before authored modules. The host treats rectangles as proposals, validates the named native slot and bounds, rejects overlap with mounted siblings, and owns the effects. A page can still lie about DOM visibility or semantics. Visual-state callbacks mean a frame can be drawn, not that its content is truthful. Never authorize anything from script readiness, preview output or geometry. The revised renderer shares offline restrictions with web preview, authorizes scripts with a nonce and strict-dynamic, denies workers, supports SVG, details and inline data images, and tears down hung renderers. A shared Chromium renderer termination can affect sibling pages. Consent was already scoped to the Android user by provider Context and Android's separate app data directories. Neither provider is singleUser. Reject cross-user app UIDs explicitly, retain trusted shell access and do not discard existing grants by renaming preferences. Five emulator documents including source presentation and behavior passed after the CSP change.

### Recipe-free benchmark and action review (S1, F6, F7)

After 029437b3 and 4d199648, clarifying field syntax alone (e1d2473e, tested with a weaker mode preference) admitted 22/36 layouts and 7/36 complete on the original set. In many cases the model put expressions into set-state. With JSON response mode and script for authored local actions, the isolated Android feed/review accepted 33/36 layouts and 32/36 after behavior. Median/p90 fast provider time 828/1070 ms, sequential model sum 4400/12240 ms. No retry. These are syntactic and preview passes only. Six original requests had nonempty first-pass unmet. Do not present admission as task completion.

Twelve novel requests cover battery, storage, light, cumulative steps, calendar, now playing, battery plus storage, network plus theme, pressure, acceleration, photo names, and brightness plus font scale. Initial generic prompt 0/12, explicit binding syntax 9/12, JSON-mode run 11/12 layout and complete with fast 673/1388 ms and model sum 823/3184 ms. Storage failed to update a bound value. All four additional seeds passed preview but semantic problems remain. The compass streamed text without a moving dial, usage displayed a list but also reported an erroneous unmet about package filtering, and the Meituan navigation target was wrong. Never infer real effect success from preview.

F6 and minor JSON finding. feed/describe now exposes both web prompts while enabled. The OpenRouter author requests JSON mode and keeps numeric per-call usage and duration in the request receipt. No key, model response, observation or screenshot is part of that telemetry. End-to-end completion tokens per second includes network and queueing. It cannot isolate provider decode time.

F5 after 8faa98cc. The web body now slots into CardFrame. Feed state drives the existing capsule and aurora. Compose TakuButton, TakuDialog and the shell notice replace the raw effect buttons, alert dialogs and toast. Only provenance or consent is shown below content. The 5586 rollback drill switched off, installed the hydration Home and Assistant compatibility APKs and restored both. The unchanged legacy seed and the new input value 988 survived. The isolated Android screen showed the attaching capsule and aurora for a bill, magnetic sensor label for a compass, usage provenance, and a native external action. It also showed a poor compass layout with excessive decimals and empty space. No claim that token defaults produce good design without review.

F7. On the 12 new prompts, requiring only a fast presentation module instead of allowing scalar output produced 5/12 valid layouts in the first trial. Repeating with the same explicit needs object syntax gave 11/12 (669 ms median), matching the mixed path at 11/12 (673 ms). The latter module-only trial failed the usage clear-on-denial test, while the mixed path passed. Keep the standard output binding for now. The trial measured data presentation only, not a single combined behavior module across all 36. The code-only path did not demonstrate equal results on both decision seeds.

F4 and F6 after 271d9ca3. Remove the ignored JavaScript stream-rate argument and duplicate time.now. The declared stream rate and data.watch are authoritative. Keep data.read for a snapshot and the existing persisted, versioned schedule/cancel contract for feed/timer. It survives recreation and differs from setInterval. No background wakeups. Offscreen local script presses now use the same module and handlers in an isolated one-shot renderer with only the card's state and event. State commit requires the same revision, sequence head and state version. No sensor lease or external effect is available. Requests requiring sources or unsupported RPCs wait for visibility. On 5586 the Agent submitted two distinct presses and one duplicate before attachment. After attachment the offscreen count was two. Place, pin, remove, undo and repeated rollback passed. No owner data used.

### Paired measurements and limitations · 22 December

The final paired layout comparison uses the generic instructions plus JSON response mode for both arms. Same 36 requests. Provider timing from the benchmark host, not from Android. Rounds 33 (ask for CSS) and 30 (defaults) were sequential. Four CSS-arm provider outliers exceeded four seconds. Median fast time 935 to 828 ms, median per-pair saving 126 ms. Median visible provider tokens 379 to 274.5, median per-pair saving 102.5. Roughly 28% fewer visible tokens yielded 11% lower median layout time. The earlier alternating run also saw a smaller benefit. No evidence for a proportional reduction in end-to-end time. The CSS arm had one behavior timeout and both sets were admitted using a renderer with defaults for the last comparison. Layout and final preview 31/36 and 31/36 versus 33/36 and 32/36. Only successful model responses have usage receipts. All rounds here total $1.894615 reported plus the unknown timeout, well below the $5 budget on reported usage.

| Compact output tokens, median / p90 | CSS requested | Defaults | Old catalog |
|---|---:|---:|---:|
| HTML | 91 / 150 | 122.5 / 160 | — |
| CSS field | 129.5 / 160 | 0 / 0 | — |
| Presentation | 0 / 42 | 0 / 0 | — |
| Behavior, including zeros when absent | 211.5 / 890 | 238.5 / 924 | — |
| Full file | 584.5 / 1333 | 495 / 1350 | 390.5 / 500 |

The nearest-rank p90 for a whole file is not the sum of the individual percentiles. Full-file size includes inline styles and metadata. See round30-sizes.csv and round33-sizes.csv in the local web-spikes directory. While the usage grant dialog remained open the original process IDs were unchanged and the single waiting page measured 248.9 MiB summed PSS with 822.2 MiB free and 3584.6 MiB available. gfxinfo over the entire mixed session showed 206/1880 janky Home frames and 89/74039 renderer frames. These include other work and are not swipe-only counts or compositor drops. No gesture test while owner consent is pending.

### Review disposition and remaining decision gates

- S1 and S2 in 029437b3, e1d2473e and 8faa98cc. Generic samples and prompts, with the regressions above. Metadata for exported adapters is shared. Private matter adapters have no public card contract.
- S3 in 005f46c4 and ff8bce98. Shared live storage and repository lifecycle. Remaining differences include format-specific revision payloads and old web rows imported lazily. A legacy web row removed before migration may be absent from the global removed list until rewritten.
- F1 in 005f46c4. F2 and F3 in 3def0b8c. F4 in e89b76a5. F5 in 271d9ca3. F6 in 8faa98cc and e89b76a5. F7 data-only comparison in 271d9ca3. A universal single-module replacement is unproven. Older web scripts relying on the removed time.now or data.stream convenience methods would need an edit. None of the sampled JSON-mode files used them.
- Minor findings. The explicit Live create tool can supply feed or page. Old free-form requests without placement still use placementFor to keep the original voice and Agent interfaces working. Web edits no longer infer a move from words in the edit. Use place to move. The two APKs share Messenger constants without a new IPC framework. JSON mode and fence removal in 8faa98cc. JSON Pointer escaping and disjoint initial state names in 029437b3. Widget cleanup in ff8bce98. Keep the existing non-exported share confirmation Activity name because pending confirmations may reference its component. It rechecks revision and target before dispatch. No second confirmation screen.

### Scrolling evidence from API 36, emulator 5586 only

The Pixel dialog prevented swipes and additional launches. On 5586, generated magnetic heading, bill split, battery, battery plus storage, step count and shopping cards exercised the new shell. Some sources were ungranted. PSS includes Home, the renderer service and its bound WebView child. Each row uses sequential dumpsys meminfo reads and /proc/meminfo. These numbers cannot substitute for the Pixel.

| Cards or transition | PSS MiB | Free MiB | Available MiB |
|---|---:|---:|---:|
| 0 | 194.5 | 230.4 | 1572.0 |
| 1 | 257.6 | 203.4 | 1545.2 |
| 3 | 256.3 | 212.3 | 1554.2 |
| 6 | 264.2 | 218.3 | 1560.2 |
| Pager away | 254.4 | 240.8 | 1582.7 |
| Pager back after eight swipes | 263.5 | 213.8 | 1555.8 |
| Feed away | 275.1 | 204.3 | 1546.6 |
| Feed back after eight scrolls | 274.5 | 215.9 | 1558.3 |

Reset gfxinfo on the emulator before each eight-gesture sequence. Pager Home 8/351 janky, p95 20 ms, renderer 21/36, p95 34 ms. Feed Home 9/405, p95 19 ms, renderer 12/20, p95 34 ms. The renderer only draws a subset of gesture frames. Do not sum denominators or interpret these as compositor drops. The isolated Chromium child changed repeatedly on pager transitions. Event logs showed “isolated not needed” reclaims. Feed scrolling preserved a child. Screenshots showed that dragging over a card scrolled the outer feed, excess white space on short pages and a dark area near the lower edge of a partly visible surface. Long clicks on the WebView are already intercepted. Standard inputs retain platform editing and keyboard focus cues. Check nested scrolling, selection, touch response, Chinese font fallback, real frame deadlines and surface recreation on the Pixel before deciding. No replacement rendering technology was started.

### Candidate 7cbfbf9b

[All 36 paired records](WEB-CARDS-OUTPUT.csv) include field sizes, elapsed milliseconds and provider usage. Empty behavior columns mean no response, including one timeout. On the benchmark host these examples from round30 give effective completion throughput (all provider-reported completion tokens divided by request duration, including reasoning and transport). They do not estimate Pixel first-paint time.

| Fixture | Layout tokens / ms / tokens per s | Behavior tokens / ms / tokens per s |
|---|---:|---:|
| Compass | 262 / 1244 / 211 | None |
| Usage | 397 / 1197 / 332 | 371 / 2567 / 145 |
| Bill split 0 | 438 / 1019 / 430 | 946 / 5693 / 166 |
| Focus 0 | 480 / 689 / 697 | 2225 / 14563 / 153 |
| Shopping 1 | 548 / 882 / 621 | 660 / 5172 / 128 |

7cbfbf9b contains the explicit placement and shared Messenger changes. Final AVD package hashes match the archived set in ~/Repo/live-cards-backup/web-spikes/release-7cbfbf9b. Full compatibility rollback restored both rows and retained mode off. Test-only web mode re-enabled on 5586 after the drill. Host gateway suite, 413 runtime assertions, 26 shortcut tests, Home 952 passed and one skipped, Agent 923 passed, lint, bun check and tsc passed. Pixel stays on 73210aee. Its usage grant is outstanding. Home’s compiled signer resource and the actual local key alias dev both match the certificate above. The isolated test drive does not authorize a phone upgrade over the consent dialog.

## Second architecture review of 75f41c70..7f6a4b11

1. FeedRepository.commitWeb now commits creation, revision, placement on edit, hydration, lifecycle, input, action and timer events with their writes under one monitor. The repository trims undo history and updates removal preferences. WebCards retains document validation and mounted state. The webMode setting uses the same Feed transaction. The optional card_states.runtime column holds pending actions, deadlines and receipts beside the original values JSON so older readers still see the same state. Old combined rows migrate on write. Status and source ledger stay in memory. Use sources/last for persisted observations. The store test checks the event count, unchanged live document and reopened queue, timer and values. Raw skeleton submission returns submitted.

2. Each output uses its own data-field JSON Pointer into the observation value. Outputs sharing a name use one lease. Preview checks scalar existence, visibility and clearing per output. Existing need.field bindings remain readable for stored cards.

4. Preview records ordered control types, names, IDs and choice values. For an appearance edit the author reuses the existing script when those controls, needs and actions match, then validates the assembled document. Identical HTML skips the extra control comparison preview. The author can explicitly flag a requested behavior change. Deadlines and pending presses survive compatible edits. The appearance test asserts zero heavy calls and preserved state and deadline.

3. SourceDescription declares optional paths. The directory exposes required fields on each object in valueSchema. Paired samples vary numeric bounds and network transports. SourceExamplesTest walks every sampled leaf and permits equality only for magnetic reference and usage coverage. Equal scalar pairs still have to render and clear, but need no change between samples.

5. Consent disclosure, scoped grant metadata, argument constraints and recognition permission live with each source description. CardSources validates argument keys and values against those constraints, and still checks the grant and shortcut receipt scope. Home uses disclosure and the returned provider. SensorSource uses Android’s rotation-vector type to choose the coordinate conversion. The directory contains the only mapping from heading to that sensor type.

6–8 and S1. Both modules use default exports. Old saved presentation registrations remain readable. The prompts describe local assignment, invocation, subscriptions and visible deadline delivery, without product names or timer recipes. The digit heuristic rejected 0 of 52 in round 30 and one agenda layout in round 33, at both stages (one of 269 checked files across rounds 26–28, 30 and 32–34). Removed it. Scalar checks follow each pointer. Presentation is tested by changing one source at a time and denying it. Neither check proves the semantic truth of arbitrary authored text.

F5 and minor items. Waiting for permission and unavailable data now have persistent localized phases in the shared status capsule. The native source line remains the control for grants. Base CSS uses pressed, disabled and touch-target tokens. Live uses `create --placement=page REQUEST` or `--placement=feed`, leaving ordinary initial words untouched. Disposable local actions have separate LOCAL_ACTION and actionResult messages and bypass fixture review. Both use the same isolated state snapshot helper. The repository change removed the unreachable applied branch.

Follow-up to 1, 2 and 7. Runtime copies share the immutable document and history. The scheduler reads deadlines directly. A migration test reopens an old combined row and checks the first write moves its deadlines into runtime. Denial checks require clearing both sample readings and allow the module to choose its unavailable text. Preview errors identify the failing stage without returning script errors or observation values to the model.

Prompt and source directory follow-up. The first published mode is the live one. The author sees that mode directly as mode and can choose read for a requested snapshot. This avoids asking the author to infer a live default from an array. The full list stays available to Agents. Native inputs need no button action. Fixed assignments, scripted interactions and passive display have distinct instructions. No request-specific template or generated-code repair was added.

### Candidate c7e101a9 and comparison

| Review item | Local changes |
| --- | --- |
| 1 and raw submission status | caaea664, a01c2262 |
| 2 | ac7553e1, a01c2262 |
| 4 | eb4fb791 |
| 3 | 21180042 |
| 5 | ee1637ae |
| 6, 7, 8 and S1 | 5b1715e4, a01c2262, c7e101a9 |
| F5, tokens, offscreen dispatch and Live command parsing | 1a46d454 |

[Per-request results](WEB-CARDS-REVIEW-2.csv) cover the original 18 prompts twice, 12 unfamiliar source requests and four extra checks. Same fast and heavy model routes, low reasoning, JSON mode and public fixtures. Times below are benchmark-host model round trips in milliseconds, median / nearest-rank p90. Sum includes the second request only when called. Both timings include failed generations and exclude Android, review, retries and consent. Each document went through feed/review on emulator-5586. Complete requires layout admission and admission with any required behavior attached. The test does not run external actions or prove that an app exists. Local field token counts use o200k_base, completion counts come from the provider.

| Set | Round | Layout | Complete | Layout ms | Model sum ms | Mean US dollars |
| --- | --- | --- | --- | --- | --- | --- |
| 36 | 30 | 33 | 32 | 828 / 1070 | 4400 / 12240 | .00731 |
| 36 | 45 | 35 | 35 | 645.5 / 712 | 3772 / 7698 | .00736 |
| 12 | 30 | 11 | 11 | 672.5 / 1388 | 822.5 / 3184 | .00251 |
| 12 | 45 | 12 | 12 | 618 / 858 | 649 / 1013 | .00232 |
| Extra 4 | 30 | 4 | 4 | 1127.5 / 1244 | 1151 / 3764 | .00288 |
| Extra 4 | 45 | 4 | 4 | 916 / 998 | 916 / 998 | .00211 |

These are tuning results on the same prompts. There is no independent holdout. The final layout had more HTML than round 30, with median 205 versus 122.5 tokens on the 36. The timing improvement cannot be attributed to shorter markup. Round 45 missed gift-1 because its buttons had IDs without names. The compass generated a numeric stream in 998 ms, usage a watched list in seconds in 915 ms and the clock a watched display in 557 ms. No behavior request was needed for these. The 917 ms navigation layout targeted com.meituan.android, an unverified package. The target remains a semantic miss. No external action was executed. The usage module clears the list on null but leaves an empty list blank.

| Trial | 36 layout / complete | 12 layout / complete | 4 extra layout / complete | US dollars |
| --- | --- | --- | --- | --- |
| 40 | 24 / 13 | 6 / 6 | 3 / 3 | .332918 |
| 41 | 25 / 11 | 4 / 4 | 2 / 1 | .291732 |
| 42 | 25 / 24 | 10 / 9 | 3 / 2 | .358105 |
| 43 | 31 / 31 | 11 / 10 | 4 / 2 | .368687 |
| 44 | 32 / 31 | 9 / 9 | 4 / 4 | .330509 |
| 45 | 35 / 35 | 12 / 12 | 4 / 4 | .301360 |

The first two attempts elicited calculations inside fixed assignments. The next two clarified script and presentation responsibilities. Round 44 clarified which controls declare actions but still picked read for five live sensors. Round 45 exposed the live mode directly. All new calls together cost $1.98331. No screenshots, real observations or user state entered the author prompts.

### Isolated release checks

On emulator-5586 the installed feed/describe instructions matched the round 45 inputs byte for byte. Native permission and unavailable capsules matched feed/get. Granting then revoking one battery source populated and cleared two visible outputs with one ledger alias. Preview accepted constant reference and coverage fields, rejected a missing sibling pointer, and the directory rejected extra, missing and invalid arguments. Offscreen early presses with a duplicate request ID produced exactly two increments. Schedule, cancel, due delivery, pin, remove, placement on edit, undo with retained input and a script-free fixed assignment passed.

Screenshots under ~/Repo/live-cards-backup/web-spikes/gal show the actual round 45 compass and usage list with native provenance, bill split before and after attachment, and the clock. The clock wraps its seconds onto another line at this width. The AVD mount receipts of 179 ms for heading and 130 ms for usage are local mount intervals only. They exclude generation, grant and data availability.

Home passed 954 tests with one skip. Agent passed 923 tests, lint, typecheck and tsc. Gateway, 413 runtime assertions, 27 source sample pairs and 26 shortcut tests passed. With web mode off the fallback Home and Assistant APKs read the same native card. Reinstalling the candidate preserved mode off, the native card and the web input after re-enabling. All three installed hashes matched ~/Repo/live-cards-backup/web-spikes/release-c7e101a9/SHA256SUMS after the drill. The Agent lock refers to 5b5ece5b, which includes the results CSV. The Pixel remains on 73210aee pending owner consent. No phone interaction or voice testing in this review.

## Third review of 7f6a4b11..0be58080

S1. FeedActions.navigation is used at admission and launch. HTTPS requires a parsed host, permitted authority and a handler. Home resolves a requested app label locally using the granted apps.installed source and requires one launchable match. An explicit package uses PackageManager directly. The model receives no installed inventory or resolved packages. The resolution is held outside the authored document. Unresolved actions get a reason in unmet, disabled native buttons and blocked status. Re-edit after granting access or installing an app. Meituan installed and absent are separate synthetic PackageManager tests. They never launch it.

[Predeclared evaluation split](WEB-CARDS-SPLIT.json) has 18 previously tuned distinct requests plus six source cases for development, and 18 new requests plus six new source cases reserved until the prompt freezes. All previous rounds are development data. The four extra historical seeds remain development checks. The split SHA-256 is 97326516b11da25f4ffaf38a1b70fe2ca19a34ab704915df21f99c47e96a5037.

S2. LiveRevision carries the content format and WebCards no longer owns a row map. FeedRepository uses the same live entries, undo stack, place, remove, restore, visibility and leave animation functions for both. The serialization boundary preserves the existing web revision and runtime encoding. A regression test verifies leave and undo in the Feed. Migration note for the minor review item — git show of 73210aee confirms web_cards, need.field and present() are in the release installed on the Pixel. FeedStore imports old rows without overwriting them. The renderer retains old-file readers so the upgrade cannot silently discard the owner's cards. legacyRows and changeWeb are gone.

S3. The live mode comes from sources/list. Use snapshot:true for a deliberate single observation. The host requests behavior when it sees a script action. A complete file may already include its module. The author no longer sets behavior or changeBehavior. A changed action gets a new identity. Local calculations need an explicit interaction to request a script. Unattended logic without a script action still works in a complete Agent file. The author sees a signature for presentation and no render template. The old script is omitted from edits.

F1. Compare every element with an id or name before presentation, independent of order and text. Compare action IDs, capabilities and arguments, ignoring display labels. On a candidate reuse, the same disposable preview that checks attachment runs each script handler against synthetic state with no effects. A changed target or throwing handler discards the proposed reuse. A successful edit requires one preview. Old files lacking a target signature take the fresh behavior path once. No old script enters the fast prompt, including correction attempts.

F2. WebAdmissionTest exercises the installed feed/review path through Android instrumentation and shell on an isolated AVD. It covers accepted shared bindings, malformed HTML, empty content, native slots, unnamed controls, action mismatch, width, invalid or unchanged readings, both denial paths, presentation failure, missing handlers, changed labels or structure, script failure and retained versus discarded behavior. The rig no longer claims Home's production provider authorities. An existing test call needed the named loadLibrary parameter to compile. Only the admission test is run on the AVD.

**Third review F3 and source exceptions.** The directory rejects unsupported argument keywords before advertising or validating a schema. Nullable and optional shapes use literal value schemas. Receipt lookup, cache lifetime and scope come from the description. The host suite rejected an unsupported enum and checked paired examples for 27 sources.

**Third review F4.** Web files now use feed/write with card, or id, base and script for an attachment. feed/review takes card. Only the catalog fallback retains feed/skeleton and feed/hydrate. New documents cannot declare set-state. The installed 73210aee reader supports it, so existing controls retain playback. Output pointers, optional presentation for computed display and action handlers serve distinct needs. The test APK excludes the production signature permission to coexist with Home.

**Third review F5 and placement.** Long-press on the shared Feed shell toggles selection and opens the usual menu, including cards without a source. A consent capsule and the provenance line use the same mounted feed/manageSources operation. An unmounted request returns NOT_VISIBLE and an empty directory returns NO_SOURCES. The web path takes placement from the tool, defaulting to Feed on creation and retaining placement on edit. The legacy catalog fallback retains keyword inference. Removed the Live prompt substring assertion.

**Review 3 follow-up.** The first split admitted 11/24 tuning and 12/24 held-out layouts. The tuning cases exposed empty assistant delegations for local operations. The host now requires an actual delegation prompt. The author receives the directory first and the action shapes and layout contract last. It has no per-card recipes. WEB-CARDS-SPLIT-51.json replaces the consumed holdout with 24 fresh requests for the frozen candidate. Round 54 uses its tune and held keys plus four separately reported development seeds. The full Home suite also caught a catalog-only regression in the legacy free-text move command. That fallback stays available when the catalog author is active.

The preinstalled Agent reference now covers passive modules in complete files, missing source-sheet targets and the apps.installed grant. A passive file carries its script directly. A behavior flag alone starts no work.

**Admission follow-up.** The AVD compass showed an unbound reference and misrepresented Android SensorEvent.accuracy 3 as a degree uncertainty. It had output aliases ref and acc without declared needs. A card using external data must resolve every output[data-field] against its own needs, including second and subsequent readings. An all-local document can use standard data attributes for its own JavaScript. A new instrumentation case pairs a good binding with an undeclared binding. This catches a missing source, not a units error in arbitrary JS. The prompt remains frozen.

### Review 3 results, 22 December

Local commits cover S1 in 23b9dedf, S2 in 4323b8d0, S3 in 971aa4e6 and d6515adc, F1 in 607bcf86, F2 in 8a07e8be and f96dc065, F3 in 4e0e1230, F4 in 014d8e06 and 5085171d, F5 in 0ba0c88e. The earlier sections explain the migration exceptions and the catalog-only fallback. Candidate f96dc065 is archived under ~/Repo/live-cards-backup/web-spikes/release-f96dc065 with SHA256SUMS. Nothing from this review was installed on the Pixel.

[Per-request results](WEB-CARDS-REVIEW-3.csv) compare the previous run 45 with run 57, a replay of frozen round 54 outputs against the final gate. The [final split](WEB-CARDS-SPLIT-51.json) uses 24 development prompts and 24 unseen wordings. The held examples overlap familiar tasks and test generalization to new requests, not exclusively new domains. No prompt changes followed unblinding. After seeing the bad development compass I tightened binding validation and replayed both sets. The holdout remains blind for prompt design, not for gate development. A further 24 development cases repeat the 18 historical requests and include the remaining six historical source cases. Four familiar seeds are separate.

| Split | Previous admitted | New first layout / complete | After one layout retry / complete | Complete without unmet after retry | First layout median / p90 ms | Complete model time median / p90 ms |
|---|---:|---:|---:|---:|---:|---:|
| Tuned 24 | 24 | 17 / 17 | 17 / 17 | 15 | 686 / 865 | 3915 / 8020 |
| Held out 24 | — | 16 / 16 | 17 / 17 | 17 | 797 / 1083 | 3587 / 6401 |
| Additional development 24 | 23 | 16 / 16 | 20 / 19 | 18 | 786 / 1370 | 3804 / 13762 |
| Development seeds 4 | 4 | 1 / 1 | 2 / 2 | 1 | 1107 / 1262 | 1186 / 1325 |

The historical 36 went from 35 admitted to 28 on first pass, 30 after retry. The 12 historical source cases went from 12 to 5 and then 6. The previous gate could count unresolved navigation as valid. Complete means the isolated renderer accepted the document and any required script. It does not prove behavior or real data. A blocked native effect counts as admitted with unmet. First latency covers all attempts at the first layout, complete latency only successful admissions including any retry. Both are model wall times on fixtures, excluding host preview, mount and source reads. The CSV modelSumMs includes speculative benchmark script calls even for invalid layouts. retryModelSumMs excludes those and simulates the order used by Home. Previous runs have no measured retry. For this simulation the harness uses the validation message or generic format error and the rejected document. Total OpenRouter spend for this review was about $1.29, including calibration, speculative calls and retries. The installed feed/describe instructions matched both benchmark prompts exactly.

The regression is substantial. Invalid source IDs, missing action maps, mismatched controls and uncleared readings all occurred. The historical compass still returned undeclared aliases on retry. The historical usage list appended an error on denial while leaving old rows visible. Both failed closed. The clock passed on retry. The separate held usage request passed on the first call in 802 ms. The missing Meituan app produced an Action unavailable capsule and disabled button with 找不到唯一可打开的应用. Without consent the reported reason was 请先授权读取已安装应用. A granted installed label resolved to com.android.documentsui without launching it. Installed and absent Meituan package cases use a simulated PackageManager. To avoid transmitting an app inventory the model specifies the requested label, and the host alone resolves it. No installed labels or packages from the owner's phone were sent to a model.

**Verification.** Home ran 957 tests with 956 passing and one skip. Both WebAdmissionTest methods passed on emulator-5586 in 28.067 s. The release was also exercised through feed/write, feed/input, feed/action, feed/place, pin, remove, undo, source grants, timers and GUI capture. Long-pressing a source-free card displayed 已选中这张卡片 and selected was true. Permission needed and feed/manageSources both opened the battery grant sheet. Agent tests passed 923 cases, lint, typecheck and tsc. Gateway tests, 413 runtime assertions, 27 source sample pairs and 26 shortcut engine tests passed.

The final rollback drill switched web mode off, verified the same native document and state on the hydration APKs, restored the candidate with mode still off and recovered the web input 988 on re-enabling. All three installed hashes matched the archive. After the drill a direct direction file and the held usage file both rendered with native provenance. The AVD reported 187 and 116 ms for mount respectively. These are not request-to-pixel numbers. Captures are in ~/Repo/live-cards-backup/web-spikes/gal as direction57.png and usage57.png. The Pixel consent dialog, Pixel measurements and owner voice test remain outstanding.

### Authoring experiment after review 3

[Held-out measurements and provider probes](WEB-CARDS-AUTHORING.md) cover structured output, retries, same-model and mixed races, simplified local buttons, attachment and fixture behavior. The independent two-model repeat reached 23/24 on first submission, 24/24 with retry and 23/24 on the behavior probe. This was a benchmark only. The production author and the Pixel are unchanged.

### Candidate C · parallel authors

Home had hard-coded card routes. The web list now lives with the draft credential in TakuLiveSettings. feed/layoutAuthors reads or replaces it, and feed/describe shows the same list. The first entry is the retry route. Cerebras GPT-OSS in JSON mode and Gemini Helium minimal with a directory-derived schema start together. Each must pass the isolated preview before it can win. The parent cancels losing jobs including their OkHttp calls. Only the winner writes a revision, using the preview it already passed. The final transaction rechecks the base and request ID. With no key, Home uses the existing system model. Behavior keeps Helium low with system fallback. Inspect feed/get request.winner, modelCalls, reviewMs and publishedMs. A cancelled response with no usage report has unknown cost. The catalog author retains its route. No button-derived actions ship. Reconsider them only when a coherent source declaration also removes the needs join and improves behavioral correctness.

**Post-attachment admission.** In a fixture-only WebView, attach must preserve the original controls and element order. Run handlers against synthetic input and state, then deliver pending, A, B and denial again to every alias with the script present. Reject handler exceptions, a completely inert local action set, stale values and failed clearing. Handler and binding exercises have a 500 ms async deadline inside the existing four-second native preview deadline. A local no-op can be legitimate, so this is a conservative test of the action set as a whole. Binding and script exceptions remain failures, without attempts to synthesize the intended layout or data. A script-free layout can publish first. Its behavior must pass the gate before it can be delivered to Home. No new presentation syntax or button-derived actions.

**Preview lifecycle.** Start one blank WebView in the permissionless service at author dispatch. Only a signed Home message can request it. Consume it once and destroy an unused spare after eight seconds or service shutdown. Serialize the preview off the main thread. Reuse the winning admission result, never the preview JavaScript realm. A mounted view needs a fresh origin and capability port because the preview has exercised handlers with synthetic state. ADB shell startup and content-provider transport do not run on the in-process Live path. Log elapsed bind, create, load, bootstrap and behavior times without card content. The trusted Agent can provision the existing GUI credential by stdin through a write-only pipe and clear it. The only readable key state is presence.

### Candidate C follow-up on isolated Android

The first end-to-end pass found a false pass for an explicit unmet request and a false negative when a numeric input was exercised at zero. Keep unmet layouts blocked and exercise numeric forms at a nonzero value within bounds where possible. Allow one correction of a rejected behaviour module using the actual validation error. The old revision survives failed edits. Publish visibility on surface creation instead of waiting for the next visibility poll. These are general runtime changes. The author prompts and split remain frozen.

### Signed candidate ed8e9e41 · isolated Android · December 22

[Per-request receipts](WEB-CARDS-CANDIDATE-C.csv) use the 24 held-out IDs in split 51. No tuning entries are included. Requests ran serially through feed/panel with both routes starting together, the shipping renderer and synthetic prompts. Replayed the resulting files through the previous independent fixture scorer on the same emulator, then restored the release renderer. The scorer checks specific expected results. The production gate checks general invariants only.

| Held-out run, 24 each | First layouts | With retry | Fixture behavior | Admission median / p90 | Within 2 s |
|---|---:|---:|---:|---:|---:|
| Separate laboratory pair | 23 | 24 | 23 | 2.55 / 9.33 s | 5 |
| Signed product | 23 | 23 | 21 | 0.879 / 5.590 s | 16 |

The lab included a shell invocation for every preview. Product time starts when Home accepts the tool request and ends with publication. Provider conditions and the winning files varied, so the difference is not all an implementation speedup. Medians and nearest-rank p90s use completed samples. First content was recorded on 22 cards at 1.305 / 5.947 s, 15 within two seconds. This is a mounted-content or first-source-frame receipt, not optical proof of correctness or completeness. Twenty reached applied at 6.998 / 10.914 s, three within two seconds. GPT won 16 layouts with median publication 831 ms and Helium won seven with median 5,289 ms.

Held-03 failed even on retry because presentation could not handle a null pending observation. Bindings keep null explicit. Inventing a value or bypassing pending and denial would hide the fault. Held-05 declared a missing timer source and held-06 a missing piano history source. Both stayed blocked. Those requests can use local state, but the author did not reliably recognize that. A layout can still win with unmet items. Held-23 passed fixture heading and step updates but Android delivered no steps on the emulator, so Home withheld applied. Font scale and usage passed the independent probe. The final run needed no behavior correction. The gate rejects structural replacement and stale bindings without writing substitute code.

Across 43 isolated previews median service connection was 1 ms and rendering was 52 ms including creation 1 ms, loading 41 ms and bootstrap 10 ms. Winning reviews took 61 / 67 ms including host validation. Across 16 script previews, the complete renderer pass took 16 ms median and attachment plus behavior testing inside it took 2.0 / 2.4 ms. Mounted document creation, load and bootstrap took 2, 50 and 7 ms median. Publication to the first content receipt took 363 / 413 ms including pager reveal, surface connection and waiting for observations. These stage medians have different denominators and should not be added. No Pixel or voice timings were taken for this candidate.

Eight calls each after rollback measured 12 ms median for adb shell true, 904 ms for shell content call feed/webMode and 962 ms for shell feed/review with an attached counter. The 58 ms difference is consistent with the in-process winning preview. Live bypasses the content CLI. The full CLI cost still matters to an external shell client.

OpenRouter key usage increased $0.328584475 during the final set, including late settlement, versus $0.321273475 in completed response costs. The $0.007311 residual across 16 cancelled Helium calls would average $0.000457 if entirely attributable to them. No per-cancellation invoice was returned. The pilot and calibration increase matched their responses at $0.324803225. Round total $0.6533877. The test key was cleared and its absence confirmed again after rollback.

Verified route changes, refusal of an empty list, both instrumented admission tests, consent grant and revoke, shared bindings, offscreen action deduplication, placement and undo, timer delivery and switching web mode off. Replaced Agent and Assistant on emulator-5586 with the compatibility pair, checked the native row, restored the candidate and checked native content and web input 988. All three APK hashes matched the archive at ~/Repo/live-cards-backup/web-spikes/release-ed8e9e41. No Pixel operation. Keep the owner's demonstration on 73210aee. Six examples and recovery instructions are in ~/Repo/live-cards-backup/demo-rehearsal.md.

### Pixel deployment · December 22 · ed8e9e41

All three archive hashes matched the installed APKs. The first renderer update caused old Home to change connection status in the prior usage test row. The byte check rolled back that renderer. The revision matched the prior test receipt. Repeated the installation in renderer, Assistant, Home order with content hashes excluding only status and read ledger. After each update and at cleanup the service was bound, the broker replied, the system recording was active and unsilenced, web mode was on, and 14 native rows and 25 web rows were intact. The migration retained the old web table and copied those documents into live_cards. Removed all 11 new test cards. No voice, third-party data, payment, sound or firmware test.

#### Pixel on-device requests · five explicit scenarios outside split scoring

Milliseconds from feed/panel acceptance. Cold means the renderer process was absent, with Home running. Four deliberate background renderer exits while unbound between pairs, no Home restart for timing. Warm means the process existed. Independent generations, one per cell. Layout and behavior are elapsed provider calls including network, with the winning layout only. Phone to content subtracts the winning layout time. Phone to ready subtracts layout and behavior. These residuals include scheduling, admission and display, and are not CPU times. Mount and behavior overlap. Content uses Home's first frame receipt, not an optical timestamp. Ready means the controls passed admission and attachment, not a timed human press.

| Scenario | Author | Layout | Phone to content | Content | Behavior | Phone to ready | Ready | Output tokens layout / logic |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| Usage cold | Cerebras |1196|752|1948|0|752|1948|535 / 0|
| Usage warm | Cerebras |1035|543|1578|13976|564|15575|743 / 2081|
| Compass cold | Helium |6938|847|7785|0|847|7785|795 / 0|
| Compass warm | Helium |10121|713|10834|0|713|10834|1430 / 0|
| Counter cold | Cerebras |819|619|1438|2341|361|3521|351 / 249|
| Counter warm | Cerebras |2381|457|2838|2937|273|5591|262 / 265|
| Bill split cold | Cerebras |983|765|1748|4847|546|6376|552 / 259|
| Bill split warm | Cerebras |958|497|1455|3665|371|4994|486 / 256|
| Checklist cold | Cerebras |1104|612|1716|5292|441|6837|739 / 442|
| Checklist warm | Cerebras |1261|472|1733|9736|460|11457|726 / 1275|

Seven of ten reached content in two seconds. Warm usage added a refresh action and required two behavior calls, as did the warm checklist. Local OCR matched two app labels and the coverage line 系统使用记录 · 仅含观测时段. The phone showed a real heading and 系统磁北传感器. A purple button edit took 3,542 ms including Helium layout 3,140 ms, no behavior call, identical script and count 1 retained through removal and undo. An absent package showed 操作不可用 and a disabled button with 应用未安装或无法打开. Observed key usage including edit was $0.142213 against $0.134881 of returned costs.

#### Memory and movement

Median of three smaps_rollup PSS samples per stop for Home, renderer and its associated WebView sandbox child. MiB throughout. Counts are additional realistic test cards on the pager or Feed. Existing owner cards remain stored throughout. Zero starts at Home with no renderer. Visibility gates mounts, so six pages do not imply six active WebViews. Rows are chronological. Cache history matters.

| Test cards and surface | Total PSS | MemFree | MemAvailable |
|---|---:|---:|---:|
| 0 initial |127.1|1204.2|4401.6|
| 1 compass |247.1|719.3|4080.9|
| 6 pager |254.1|1314.4|4622.5|
| 6 pager after swipes |274.5|1095.4|4456.2|
| 6 Feed |261.2|1273.5|4605.9|
| 6 Feed after scrolls |314.6|987.0|4363.6|
| 3 Feed |285.1|1201.8|4539.8|
| 3 pager |279.5|1197.6|4548.0|
| 1 pager after removal |281.8|1185.1|4534.8|
| 0 immediately after removal |270.6|1198.5|4560.7|

Eight gestures each. Home gfxinfo delta was 8/451 janky frames in the pager and 27/540 in Feed. This misses compositor-only drops. Screenshots showed successful scroll and return without an inner page trapping the tested drags. No spontaneous Home or renderer kills, crashes, ANRs or low-memory kills observed in the available event log during measurements. No long-press text selection, keyboard focus or sound-producing interactions tested. This is a short run with substantial available memory.

The dark rectangular inset and low contrast of both list layouts were visibly web-like. Home's TakuTheme is intentionally light-only while the Pixel had night mode on. The generated lists specified dark inline text with no background. A follow-up renderer change pins the documented light token palette and form controls and supplies an explicit primary background in preview and mount. The isolated emulator displayed the same file legibly in both modes but did not reproduce the original Pixel issue. This follow-up is off the Pixel. Revisit the pin when Home supports a dark shell.

The Mac helper ~/Repo/live-cards-backup/back-cards accepts 73210aee or hydration. The older web reader sees the previous table, so newer edits do not follow it back. The hydration fallback disables web mode. Keep the APK archive and its checksums together. The current rehearsal sheet lives at ~/Repo/live-cards-backup/demo-rehearsal.md.

### Pixel night-mode follow-up · 384df349

Installed just the renderer after archiving the replaced APK. Home and Assistant remain byte-identical to ed8e9e41. In night mode the previously dark checklist rendered with a white background, dark labels, four outlined checkboxes and a readable blue button. The edited counter rendered a dark numeral and a purple button with white text. These were fresh instances of the exact previous files. Removed both and verified the original 50 live rows and 25 legacy web rows, service binding, broker response, unsilenced recording and web mode.

Both original compass receipts recorded completed Cerebras generations, 1,533 and 952 ms, but no rejection text. The author kept failures only in transient retry evidence. No retained Android log supplied the missing reason. A local follow-up now preserves rejectionCode and rejectionReason in each rejected layout attempt in feed/get request.modelCalls, even if another candidate wins. No rejected HTML is added to the receipt.

### Compass diagnostics after deployment · emulator only

The original reason cannot be recovered from the two Pixel races. The following is reproduction evidence, not a reconstruction of their missing output. Using the same synthetic request 做一个指南针面板, isolated directory, JSON mode, Cerebras GPT-OSS-120B low and admission on Android, 3/10 new files passed. Seven declared heading but used reference, ref or headingRef as an undeclared source alias. All ten wrote degrees after an Android sensor status code. No stream or rotation error appeared in these failures.

The general contract now lets an unnamed output with a data-field pointer select the only declared observation. Multiple needs still require a name, and an explicit unknown name or invalid pointer still fails. No HTML rewriting. Every sensor schema labels accuracy as a unitless Android status code. Ten new layouts passed binding checks, but nine added unsolicited app navigation. After defining actions as the requested interactions and using an empty map for displays, another ten passed without extra buttons or degree suffixes on accuracy. Median fast author latency was 1,079 ms before preview. These are numeric readings. This small development probe measures neither rotating dials nor Pixel latency. Independent smoke requests for battery, a counter and an average calculator passed. A combined brightness and battery request omitted a required alias and failed as intended. Reported model usage for 34 requests was $0.07268. No previous held-out prompts were used in this follow-up.

The deployment archive is ~/Repo/live-cards-backup/web-spikes/release-384df349. The replacement backup and local screenshot evidence are in ~/Repo/live-cards-backup/web-spikes/pixel79. Home, Assistant and renderer must be advanced together to use the subsequent binding contract. The phone remains on the verified contrast build.

Verified the rebuilt trio on emulator-5586. feed/describe returned the exact instructions used in the final probe. All ten files passed again, and one mounted example showed 359.66° and native magnetic-source provenance. Home tests had 961 passes and one environmental skip. Both instrumented admission tests passed, including single-source pointers and ambiguous or invalid names. Assistant host checks covered 27 source descriptions.

## Design hand-off, 22 December 2026

### Stage A · visual base, on the Pixel as 191a8eaa

Sized cards (380, 182, 116) use the design system's fonts, tokens and Surface defaults. Large cards follow their content, tiles are square and overflow into large without another model call. Cards saved before sizes keep their stylesheet and are pixel-identical on the Pixel in both modes. Light tokens agree with the library. Three dark ones differ, are listed in `card-renderer/library-tokens.conflicts.json` and wait for a decision. Any new difference fails the build.

### Stage B · library components, release cf04fe2f

`<taku-component type="ID">` draws one library component in a shadow root from one `data` property, set by presentation or behavior, or from a `data` attribute as starting value. Missing or mistyped fields, unknown components, text that does not fit, a reading that never changes and a button without a script action are refused with the reason. Null data shows 暂无数据 in the design's own space. The page pads itself when it holds a component, so a component as wide as the card reaches its edges.

The renderer APK carries the runtime and the catalog (`components.json`), and Home reads the catalog from the installed renderer. A renderer without them leaves cards as HTML and the author prompt unchanged. `feed/describe` returns the catalog as `webComponents`.

A component is offered if `card-renderer/library/check.mjs` finds that everything it shows comes from its data, it needs no picture we cannot supply, it asks for no pixel geometry, and its presses can reach the host. 15 of 81 pass. Ten of these are pills, a size web cards do not have, so five are offered: running counter, activity gauge, gate alert, storage card, storage tile. The catalog lists only fields the component reads.

| Held-out half, 24 requests | Valid | Fast author wins | First true content, median / p90 | Within 2 s | Output tokens per reply |
|---|---:|---:|---:|---:|---:|
| ed8e9e41, before the hand-off | 23 | 16 | 1.32 s / – | – | – |
| 3e0232c3, stage A | 22 | 13 | 1.53 s / 5.4 s | 12 | 471 |
| cf04fe2f, stage B | 24 | 17 | 1.16 s / 4.9 s | 16 | 420 |

The ed8e9e41 times come from an earlier script. One run each, so a difference of one or two cards is noise. Input tokens are not in the receipts. In that stage B run all 24 cards were free HTML. The author tried the running counter three times, was refused each time (twice for a button without its action, once for missing data) and the other author's HTML was used. In four tuning runs of 24, one accepted card used a component. No request was an update of an existing card, so of the hand-off's four choices only "reuse a component" and "generate" were exercised. Reuse is rare because five components fit few requests, and the author is told not to fill a field just to use one.

The larger gain came from naming the cause of a load failure. Before, the retry only heard that loading failed.

### Building the runtime

The library is third-party source and stays outside the repo. `card-renderer/library/` holds our tools and `runtime.lock.json`: the source hash, the hashes of the three shipped files, and what was left out. `build.sh` ships `out/library/runtime` only if it matches the lock. From a copy installed with `npm ci --ignore-scripts`: `types.cjs`, two `build.mjs` runs (blank and `SAMPLE=1`), `check.mjs`, `catalog.mjs`, `build.mjs` with `OFFER=components.json`, then `verify.py --record`.

Open for the owner: whether CI may fetch the archive from a private release by hash, as runtime assets are. Until then only a machine with the copy builds a renderer with components.

### Fourth review

1. Rows are filled by the library's rule. `rows()` is a port of `mobileRows.ts`, tested against its cases. Native half cards and component cards are never stretched.
2. A layout with `unmet` waits for the other author. With the single default author there is no race to wait for.
3. `pay` is gone. `send` stays because it opens a real confirmation. `CAPABILITIES` is the only list of capabilities.
4. Rule sentences were measured on the tuning half, two runs each. First-try admission was 30 of 48 with them and 43 of 48 without, so they are gone. Design rules in the behavior prompt changed nothing (26 of 31 worked either way), so they are gone too. A sealed set of 36 requests exists and has not been run. A run costs about $3.
5. The unsized branch and `base-unsized.css` stay. Without them all three old test cards changed visibly. 60 removed cards have that format and none of the visible ones.
6. The token check is pinned by hash, fails clearly, covers `typography.css` and prints what it does not compare and why.
7. The exerciser checks invariants only.
8. This document, `CONTRACT.md` and the agent reference match the code. `feed/skeleton` belongs to native live cards and stays. `need.mode`, `need.field` and `present()` stay because 17 removed cards need them to be restored.

Cautions. The element is not form-associated, because no offered component holds input. A missing field is refused at admission. Catalog sizes and `largeFallback` come from the library's own catalog. There are no gate cases for single components.

### Single-author repair

One author repairs its own file for up to three rounds. Every refusal names the requirement, the offending part and the accepted form. On the tuning half 23 of 24 requests were admitted, 21 at the first try. The comparison with the race on the sealed set has not been run, so whether it is better than the race is open.

### Attaching: one deadline and an honest state

The owner saw a card say 正在连接操作 for minutes. The page set that phase whenever a card needed behavior, whether or not a job existed, and nothing ended it. Now the state comes from the job (`CardRun`), so it ends with it.

- Deadline: 20 s for the whole step, later replaced by one for the whole job (see "The fast model writes everything"). With Helium as author 217 recorded attaches took 4.7 s in the middle, 9.9 s at p90, 15.5 s at p99 and 19.2 s at most.
- A page that has behavior and does not connect it within 5 s says so.
- Unit tests kill the job, start a new repository on the same store, and let the models hang. On emulator-5586 Home was force-stopped while attaching. After the restart the card said it was not connected, and Retry in the capsule connected it.

### Work in progress is shown

**Decision of the owner, 2026-12-22. It replaces "the screen only moves forward: nothing that has not passed admission is shown".** The committed card only moves forward. Work in progress is shown live and is unmistakably work in progress.

- The author writes the HTML first. The browser's parser reads the stream in an inert document, and the page shows a cleaned copy. The first version let the parser write into the page itself, and a `<meta http-equiv=refresh>` took effect before it could be removed.
- The last draft stays until the next one has something to show, and until the committed page is there. If every round fails the committed card is back.
- Aurora, capsule and elapsed time (from 3 s) come from the job. The aurora was missing on web cards during an edit because nothing published that a request had started.
- An author that cannot be reached ends the request after one long wait instead of four.

Measured on emulator-5586 with real models on 22 December:

| | |
|---|---|
| HTML first instead of JSON, tuning half | 23 of 24 admitted, 20 at the first try (JSON: 23 and 21) |
| Request to painted draft, 6 cards | 0.71 to 1.39 s, and 3.35 s when the model paused |
| First text to end of the layout reply | mostly 0.1 to 0.3 s |
| While behavior is written | the card's content stands still for that call, 2 to 10 s. Capsule and aurora move. |

GPT-OSS on Cerebras sends nearly the whole layout at once, after 0.5 to 1.4 s of thinking. Streaming therefore gains little within a layout. What people see sooner is each repair round.

### The fast model writes everything

**Decision of the owner, 2026-12-22.** Speed comes first, and somewhat lower quality is accepted for it. GPT-OSS-120B on Cerebras writes layout, behavior and every repair of both. The change does not wait for its count of admitted but wrong cards to match Helium's. The owner wants to see the picture refresh progressively and quickly, and a correction to finish within a reasonable time.

- Layout: one author and up to three repairs, as before. Behavior: the same author and up to three repairs. Each repair is a new request with every refusal so far, the offending part, the accepted form and the last rejected module. A reply that is not a module is refused the same way.
- Helium is asked once, only for behavior, only after those rounds, and only with at least 5 s left. Its median answer took 4.9 s. Nothing follows it. Without a key the phone's own model is the only author and there is no last resort.
- **One deadline of 20 s for the whole job**, layout and behavior and every repair. After it the card says what was not finished and offers Retry. Retrying a card that has its layout only connects its behavior, with a new 20 s.
- An answer of the fast model that takes more than 6 s counts as stalled and is asked for again. 190 of 199 recorded answers took under 4 s, the stalled ones up to 21 s. After two long waits in one step the rounds stop.
- Every layout round streams and is painted. A behavior has nothing to paint, so its repair rounds show in the capsule only (第 N 轮修正操作, with the reason) and the card's content stands still.

Two gaps in the gate are closed. The module gets a frozen `taku`, as on the card. Every press is made a second time in the state the first round left, except on buttons that are disabled by then. The limit for this check went from 500 ms to 1 s. All 216 scripts of the behavior experiment went through the gate again: 150 stay admitted, 63 stay refused, and the three newly refused ones were all wrong on the card.

The experiment's 55 cards. Times use recorded answers and are calculated for the new rules, not measured on a phone:

| Behavior by | Admitted | Working | Admitted but wrong | Behavior step p50 / p90 | Request to ready p50 / p90 / p95 |
|---|---:|---:|---:|---:|---:|
| Helium, one repair (before) | 53 | 53 | 0 | 5.1 / 11.4 s | 7.0 / 13.7 / 24.7 s |
| Fast model, old gate | 52 | 48 | 4 | 1.0 / 2.3 s | 2.7 / 7.1 / 14.0 s |
| Fast model, new gate, Helium last, no deadline | 55 | 52 | 3 | 1.1 / 4.1 s | 2.9 / 10.5 / 15.5 s |
| The same with the 6 s limit and the 20 s deadline | 54 | 51 | 3 | 1.1 / 3.7 s | 3.2 / 8.4 / 13.0 s |

The slowest card inside the deadline took 15.6 s, so 15 s would have cut off a card that works. Helium was needed for three cards and came too late for one of them. The three that are admitted but wrong: a traffic light whose state changes and is never drawn, a blood pressure log whose entry is never listed, and a stopwatch that failed in one of nine trials, when its own timer changed the state during a press. The first two throw nothing, and the gate does not judge what a press is worth.

On emulator-5586 with real models, four new cards could be used 1.7 to 2.9 s after the request. One of them needed a repair of its behavior.

### Fifth review

1. **Drafts.** Every component in a draft loses its `data` and keeps the room of its design, and every output with `data-field` is emptied in the copy instead of hidden by a color. The dimming is in a nameless first layer with `!important`, which no author stylesheet can outrank. `WebAdmissionTest` loads the installed renderer's page in a WebView of its own and gives it a refresh, a script, inline handlers, outside addresses, a component with data and five attempts to restore the opacity. A number written as plain text cannot be told from a label, so `CONTRACT.md` states that limit instead of claiming blank readings.
2. **Held-out run.** See below.
3. **One parser.** The renderer reads each reply and returns html, css, size, the data as text and the controls. `indexOf("<main")` and the control regexes are gone. A page for this takes about 50 ms on the emulator. Home still parses the JSON.
4. **Routes.** `AuthorRoute` holds role, reply form and patience, and replaces `LayoutRoute`, the patience by model name and the hard-coded behavior authors. `feed/authors` replaces `feed/layoutAuthors`. A list saved under the old name is ignored. Cards of the old native format keep their own models.
5. **Component catalog: open.** Whether the component path is widened or frozen is the owner's decision. Until then nothing is added to the catalog's schema keywords or to `fill()`. If it is widened, JSON Schema should replace both.

Smaller: the draft is a `StateFlow` and the 50 ms loop is gone. The catalog is read again when the renderer was updated. No round, constant or status field was added. The new names replace the ones listed in 4.

**Tuned and held-out, 22 December.** The configuration that ships: one author, HTML first, the fast model for layout, behavior and repairs, Helium last. Each request ran once on emulator-5586 through the real path, four at a time. *Tuned* is the 44 requests of the behavior experiment, from which the last two gate changes came. *Held-out* is the sealed set of 36, never run before. Its criteria were written and hashed before any of its cards existed (`bf627ba1`), but by the author of this code. A probe checked every card and then every admitted card was read by hand.

| | Tuned (44) | Held-out (36) |
|---|---:|---:|
| Admitted | 44 | 33 |
| Do what was asked, or say what is missing | 34 | 19 |
| **Admitted but wrong** | **10** | **14** |
| Probe alone, before reading | 36 pass | 12 pass |
| Request to ready p50 / p90 / slowest | 2.0 / 4.5 / 13.1 s | 2.5 / 6.0 / 7.9 s |
| Cost | $0.20 | $0.18 |

The earlier "3 of 55 admitted but wrong" counted only requests whose layout had already declared a behavior. Most failures here are in the layout, before any behavior is written:

- The layout leaves the interaction out and the card is complete for the gate: dice that show a fixed 4 + 3 = 7 without a button, a word count that never counts.
- It claims what it cannot do and declares no gap: vibrating at north, dimming the screen. A stock price was dropped without a word.
- It answers next to the question: the current temperature under 明早天气, volumes that are not sorted, a bare number for heat.
- A value that `initial` gave to an output was not painted until the state changed, so two held-out cards had an empty place where the result belongs. That was a defect of ours in `bootstrap.js`, not of the model. Fixed since, see below.
- The three that were not admitted failed all four layout rounds, mostly on an output whose name is not a declared source.

No prompt or rule was changed after the held-out set was opened. It is used up as a held-out set: whoever fixes any of this needs new requests to prove it. There is no comparison with Helium or the race on these requests, so this does not show how much of it is the price of the fast model.

**The 14 wrong held-out cards by kind.** Classification only. No rule or prompt text was added for any of these; what to trade against speed is the owner's decision. Each card is counted once, under its main fault.

| Kind | Cards | Could the gate detect it in general? |
|---|---:|---|
| Part of the request is dropped without a word (stock price, unread mail, the picture, the number of tiles) | 4 | No. The gate never sees the request. |
| Shows the raw reading instead of the answer (enough light to read?, sort the volumes, too hot?) | 3 | No, for the same reason. A bare status code could be refused if the source directory said which fields are codes. It does not today. |
| Claims an effect nothing provides (vibrate at north, dim the screen, call me when the noodles are done) | 3 | Two of three. Their code calls `navigator.vibrate` or `alert`, which do nothing on a card, and the exercise could refuse such calls. The third only writes a number to its own state. "A press changes nothing visible" would catch it, but would also refuse honest buttons, such as a calculator with empty fields. |
| Wrong arithmetic or condition (1519 instead of 1517.65, 500 hPa instead of 5) | 2 | No. |
| A label contradicts the source (the current temperature as tomorrow morning's) | 1 | No. Labels are free text and nothing compares them with the source's description. |
| A control does not work as shown (a calculator reads fields whose shown start values are not in its state) | 1 | Yes. A `value` written on a named input that `initial` lacks can be seen in the layout. |

So a mechanical gate could catch 3 of the 14 safely. Ten need something that reads the request, the label or the arithmetic, which means another model call for each card. Nobody has measured what one would catch or wrongly refuse. An interaction admitted with no control at all did not occur here, but did in the tuned set (the dice, the poll). It also needs the request to be seen.

### After the fifth review

- **Start values.** An output named in `initial` shows that value from the first paint. Text the author wrote in the output stays while the value is still the start value, because it can carry the unit. A card that is opened again now shows its saved value. Before, it showed the author's text until the next change. `WebAdmissionTest.anOutputShowsItsValueBeforeAnythingChanges` failed on the old renderer and passes on the new one. **The held-out set revealed this defect, and the fix has not been tested on unseen requests.** The two cards it concerns stay wrong for their other faults. An output is still matched by `name` only: one tuned countdown points at its value with `data-field` and stays empty, which is why the tuned count above was corrected from 9 to 10.
- **Calls that stalled after an outage.** All calls share one HTTP/2 connection. When the network goes away the connection stays open and every later request is written into it: its send queue grew by one request at a time, from 27 to 134 kB, also after the network was back. OkHttp doubts a connection only after its own read timeout of 20 s, and our 6 s limit cancels the call before that. DNS and connecting are ruled out, because no new connection was tried. An unanswered ping (2 s) now closes the connection. It replaces no other rule. It costs a ping every 2 s for as long as the connection is kept, up to 5 minutes after the last call.
- Measured with a refused key, which costs nothing: a request without network ended after 12.4 s before and after 1 to 2 s now. After eight outages no request gave up. The first call took 0.4 to 1.0 s seven times and 4.7 s once; that request had to reconnect twice and took 11.3 s, for a reason not known. Before the fix requests still failed at 12.4 s with the network back. Emulator only. A phone that changes from Wi-Fi to mobile data has not been tried.

### Two more checks in the gate

Asked for after the table above: the 3 of 14 a gate can catch without reading the request. Both are properties of any card. Neither names a request, and no prompt text was added.

- **A card has no effect outside its page.** The renderer cancels dialogs, refuses windows, mutes sound and has no permission to vibrate, so such calls did nothing and said nothing. Now a call to one of them (`alert`, `confirm`, `prompt`, `print`, `open`, `vibrate`, `share`, clipboard writes, audio, speech) ends the check with a refusal that names it. The check watches what the code does, so a call inside `try` or behind a feature test counts too.
- **What a control shows is in the state.** A control that shows a value from the start and has no entry in `initial` is refused, and the refusal gives the missing entries. Handlers and Agents read the state, so for them such a value does not exist until somebody touches the control.
- To reach code that runs when a timer ends, the check now presses each action a third time and delivers what it scheduled. This extends the two rounds it had. A handler that throws at that moment is refused as well.
- A radio button's saved value used to be written over the values of all buttons of its group. It now selects the one that has it. The second check would have led authors into this defect.

Every recorded card, before and after, on the emulator (`lab/replay.py`, no model call):

| Set | Cards | Admitted before | Admitted now | Working cards refused | Wrong cards still admitted |
|---|---:|---:|---:|---:|---:|
| Tuned | 44 | 44 | 44 | 0 of 34 | 10 |
| Held-out | 33 | 33 | 30 | 0 of 19 | 11 |
| Older recordings, not judged by hand | 371 | 370 | 368 | see below | not counted |

The three refused are the three meant: vibrate at north, call me when the noodles are done, the recipe calculator. The held-out set is used up, so this shows that the checks do what they were written for, not how often they will help on new requests. The two older cards are the same request twice, a multiplier whose fields show 0 that is not in the state. One gives no answer until both fields are touched. The other treats a missing value as 0 and gives the right answer, but an Agent reading its state would not find the 0 the owner sees.

**What it costs.** The check itself takes the same few milliseconds. No kind of model call was added. A refusal does use one of the repair rounds that already exist, where before the wrong card was simply admitted. **Whether the repaired card is right has not been tried**, because that needs paid calls. The calculator goes back to the layout author, who is told the entries to add. The other two go back to the behavior author, who cannot change the text of the layout: a button that says it reminds you may stay, with the gap named in `unmet`, or the card ends without working operations.

Not caught: an effect claimed only in text (the card that says it dims the screen), one started later by `setTimeout` or `setInterval`, and one behind a condition the test data does not meet.

### Why a simple counter is refused

A counter asked for on the Pixel came to nothing after four refused layouts. The phone kept no reasons. The same request on the emulator gave one plain HTML card, one component card after six refusals and one failure. Diagnosed from recordings only. Nothing in the gate, the prompt or the catalog was changed.

**Offering the component makes these requests worse.** In five recorded requests the fast author tried the counter (toasts, drinks, knitting rows, swimming laps and a meeting timer). Its first reply to them:

| | Requests run | First reply admitted | Ended with a card | Median to the first card |
|---|---:|---:|---:|---:|
| Components not offered | 12 | 12 | 12 | 0.9 s |
| Offered, two authors | 14 | 3 | 14, thirteen of them HTML | 3.5 s |
| Offered, one author with repairs, as now | 5 | 2 | 3 | 1.5 s |

Later single runs of the present design agree: a toast counter needed three repairs, and the three emulator runs above gave two cards. Other prompt changes were made between these runs, and the five were picked because the counter was tried in them, which makes the difference look larger than it is for counting requests in general. The toast request alone, admitted at once in 3 of 3 runs without components and in 0 of 7 with them (5 of the 7 refusals name the component), does not depend on that choice of runs. Over all recorded requests with components offered (196), 13 first replies were refused for a component and 4 cards that use one were accepted. The 80 requests of the fifth review used none.

**Cause.** The component does not follow the rules of the rest of the card, and the catalog does not say so.

1. **One question, two places.** The data has a text field called `action`, which is only the writing on the button. The action itself goes into the element's `name`. The author puts the action's ID into `action`, and reads `name` as the title, so it writes `name="Running Counter Card"`. This is the most frequent refusal.
2. **Its start value is not taken from the state.** Inputs and outputs show the value `initial` has under their name. The author does the same for a component, and is refused with "no data".
3. **A limit nobody states.** The counter holds three digits. The catalog says `number`, and the refusal only says that the text "9" does not fit.
4. **The refusal names one fault at a time.** Of 5 files corrected after "no data", none was admitted: each met the next fault. After the refusal about `name`, 3 of 6 were. Four rounds are not enough for four faults.

**An accepted counter is often wrong as well.** In three of the four that were looked at, the button reads `inc` or `increment` and a running figure stands beside a count of toasts. The fourth, by the slower author, is right.

**Tried on the 16 recorded component replies, in a scratch copy of the page:** none passes today. If the `action` field names the action, 5 pass. If the start value also comes from the state, 8 do. These are admissions, not good cards: all eight carry a second button for the same action. So widening helps, but does not reach the 12 of 12 of plain HTML.

**A second cause, not about components.** `state conflict` refused 25 of 270 recorded behavior replies, on 8 cards, and once it appears it usually comes back every round. It means that the module wrote state while attaching. The refusal says neither that nor where writing is allowed.

**Proposed, for the owner to decide.**

- Freeze: stop offering the components to the author and keep drawing them, so stored cards stay as they are. This is the recommendation before the demo.
- Or widen: `action` names a declared action and its label is written on the button, start data comes from the state by name, limits stand in the catalog, and a refusal lists every fault of the element.
- In both cases let the `state conflict` refusal say that state is written in handlers only.

At the measured average of $0.005 a request, confirming the freeze costs about $0.10 (these five requests and the counter, three times each) and about $0.30 with one more run of the 44 tuned requests. Widening needs the same runs and a new held-out set, about $0.50.

### After the two failed counters on the Pixel

The owner asked twice for a counter on 04d1bc89. Both came to nothing after four layout rounds, and his request stood in the tiles in large type. He has since decided for free HTML without preset components. The components are therefore not offered, and widening them is not pursued. Nothing of this is on the phone.

**What the "9" was.** The counter draws each digit as a strip of all digits, and the strip starts with a 9. The check found the first piece of text outside the element, which is that 9 of the fourth strip. It appears with `digits` of 4 or more and never with 1 to 3, in every card size. The refusal was therefore right, because the fourth digit is cut off, and its words were wrong: they told the author to shorten a text it had not written. Text that is not in the data is now refused as a drawing wider than the design, with the numbers that asked for it.

**What held the author to the component.** Three candidates, tested apart:

| Candidate | Finding |
|---|---|
| `lost()`, a correction keeps every control | Did not act in the eight rounds: its refusal is in none of them. It did act once in 414 recorded requests: there the author had left the component by itself after two refusals, was sent back for a missing button and failed with the component again. |
| The words "keep every control, source and action" | No effect measured. With them 6 of 6 answers kept the component, without them 7 of 7. |
| "Correct the latest rejected file", with the file | This held it. When the third round gets the refusals, no file and leave to do without that part, 0 of 7 kept the component. |

**What changed, and what each replaces.**

- *The place of a card.* The request in large type is replaced by the state: being written, or not written with a plain reason, Retry and Remove. It stays until somebody acts. The refused tile takes a whole row, because its size was chosen for a card that did not come.
- *Components.* `components` is a field of an author's route in `feed/authors`, false by default. It replaces offering them whenever the renderer ships them. No new setting, and stored cards and cards from Agents still draw them. An author list saved with this build carries the field, which older builds refuse: before going back, restore the defaults with `{"authors":null}`. Nothing is saved while the defaults are in use.
- *A repair that is refused for the same thing.* The next round is written like a first one. This replaces the rule to correct and keep for that round. "The same thing" is what the gate names before the colon. No new constant.
- *Last resort.* Layout and behavior now run through one function: first author, repairs, second author once if 5 s are left. It replaces the race between layout authors, which no default used, and the separate loop for behavior.

**Measured with real models on the emulator**, $0.18 in all:

| | Asked | Admitted | Right by hand | Ready, median and slowest |
|---|---:|---:|---:|---|
| 做一个加一计数器 | 5 | 5 | 5 | 2.2 s, 4.3 s |
| 创建简洁的加一计数器… | 5 | 5 | 5 | 1.7 s, 2.2 s |
| Ten tuned requests | 10 | 10 | 7 | 1.7 s, 3.6 s |

Wrong: the packing list writes the count to the console and never to the card, rock-paper-scissors has the labels of paper and scissors exchanged, and the plank countdown starts by itself and cannot be started or stopped. The first two pass the gate because it does not notice a press that changes nothing visible, nor what a label means. No tuned request was used to change a prompt.

Neither new path was needed in those 20, so both were provoked. With components offered again, four of four counters were refused twice for the component and came as working HTML in the third round, ready after 3.1 to 3.7 s. With a first layout author that nobody serves, Helium wrote three of three, ready after 5.1 to 6.5 s. Not shown: Helium after four slow refusals by the gate, only that the same step runs. All 448 recorded cards get the same verdict as before.

**Seen and not changed.** Free HTML follows the design system unevenly: of six counters looked at, two have blue rectangular buttons of the author's own.

### After the model evaluation

**Arguments of sources.** Five evaluated cards asked `weather.current` for `current` or `default`. They passed on sample data and would show no weather on a phone.

| Source | Gap | Now |
|---|---|---|
| `weather.current` | Any text passed. The reader takes coordinates only | Pattern for latitude,longitude, and a description. Later replaced by a name, see "Cards made of parts" |
| `memory.query` | Any text passed. Nine recorded cards made up an ID such as `blood_pressure` | Pattern for the four forms of a memory ID, and a description |
| `shortcut.result` | Only the length of the ID and of the app was given | Patterns and descriptions |
| `usage.apps` | None, its pattern existed | Description added |
| The other 23 | Take no arguments | An argument is refused |

- The evaluation says that weather also accepts `device`. For cards it does not, on purpose: the coordinates go to Open-Meteo, and sending the phone's own position is the owner's decision. A request for the weather here therefore belongs in `unmet`.
- Admission checks `args` against the published schema. This replaces finding out on the phone. It adds no round, constant or flag. The contract of a source now refuses a text argument without a pattern or a description, so a new source cannot reopen the gap.
- A stored card with such an argument stays and shows the source as unavailable, as before.

**Failed calls.** `modelCalls` keeps `httpStatus` when a server refused, also for an error inside a 200 reply, and `failure` in words. A rate limit (429) and an outage (5xx, or no status at all) can now be told apart. The tile still says the same for all of them, that the model could not be reached.

**Another author, prepared and not switched.** Muse Ember is chosen with `feed/authors` alone. home.md has the list to paste. The owner stopped the paid runs before it was tried on the emulator, so how its layout fills in while it streams is not measured. The default is unchanged.

### A pressed card that is replaced

Home ended with `LayoutNode should be attached to an owner` when a card was pressed, changed, pressed again and changed again. The page of a pressed card holds the focus, and Compose went on placing its node after the card was gone. The card that is replaced now gives up the focus first (4cb857c2, found while building the parts route). `homeOutlivesPressedCardsThatAreReplaced` in WebAdmissionTest presses and replaces a card four times. After such a crash Android also forgets which app is Home, so the Home key asks when another launcher is installed.

### After the sixth review

Range a32fe4de..55510e1e.

1. **Applied now means a visible change.** The renderer draws the old and the new file and Home compares the two pictures. This replaces the list of boxes, font sizes and two colours (`layout`), which saw neither a gradient nor a missing photo. An edit whose picture is the same ends as `unchanged`, in the receipt and in what voice is told. If only the function changed, the card is kept and the reason says so. When the author says in `unmet` what cannot be done and the picture is the same, the job ends there instead of asking again. The comparison runs only on edits. Its limits: a change that shows only after a press, or only with other readings, counts as not visible, and a card that draws the time or random numbers can count as changed.
2. **Weather for the wrong place.** Coordinates came from the author's memory. `weather.current` now takes the name as the request says it and the same place in English to search for. The source looks the place up, accepts only a result whose own name and region account for the name that was asked for, and returns the place it found, which is what the card shows. Without such a result there is no reading. This replaces the `resourceId` argument described above. Cards stored with coordinates are still read, but changing one needs the name. The phone's own position stays refused. No model has filled in the two arguments yet. Names a schema gives fields and codes for display are not sent to the author, and that args takes nothing else is said once instead of with each source, so the author's prompt is no longer than before.
3. **A fault has a name.** Each refusal by the gate and by Home carries `fault`. "The same thing twice" compares those names, which replaces cutting the message at the colon. Components stay one fault, whatever is wrong with them.

### Cards made of parts

Branch `feat/decision-cards`, 22 December 2026. **No result on unseen requests exists for this version.** An earlier prototype outside the repo was right on 12 of 36 requests it had not seen, 15 of 36 with HTML for those it sent back, against 19 of 36 for HTML alone. Those 36 have been looked at since, so they can no longer show whether the version here is better. That report advised keeping calculations on HTML. They are on here for the owner to try, not because a test supports it.

**The route.** A decision model (`choice`) answers questions generated from the parts' declarations and the source directory: which parts, options and sources, and whether they cover the request. A text model (`words`) fills in names, numbers and formulas under a JSON schema. `PartsAuthor` puts the parts together as an ordinary `taku-web-1` file, which passes the same gate and store as any other. Whatever the parts cannot do goes to the HTML author by itself. Code: `H/cards/{Parts,PartKinds,Readings,PartsAuthor}.kt`, `assets/parts/`.

**Rules that hold for every request**

- Parts make a card only when "all wishes covered" is the likeliest of the three answers. If "one wish is not" is likelier, the whole request goes to HTML, so nothing is dropped without a word.
- A number on the card was said in the request, comes from the phone or a count, is a true conversion of units, or is shown as an assumption. Digits count wherever they stand. A Chinese numeral counts only where the words model marks it or gives it to an input. A mark has to be in the request letter for letter, or as the same number in the other writing with the same unit: the model gives back 四百五十块 as 450块. The value is read from the request, not taken from the model. Limit: a Chinese numeral that the model neither marks nor uses is not noticed.
- A place is found by the source, never by a model. See below.
- A formula is checked to be arithmetic over known names and becomes a JavaScript function in the card's module. The gate runs it, so a malformed one is refused there.
- The library's counter tile is not used. It shows three digits and no fractions, and a count has no upper limit.
- `card.parts` records what a card was made from. Only the parts author's own write can set it. Any other write drops it, and the card is then edited as HTML. It carries the SHA-256 of the document (`of`) and counts only while that is right: older builds keep a record they do not know when they change a card, and an edit after coming forward again would have undone their change.

**Where the cut-offs come from.** They were all set by hand on 22 December, for `google/gemini-decision-2` alone. None was measured on a separate set, and they do not carry over to another model.

| Value | Decides | Origin |
|---|---|---|
| .5 `LIKELY` | an option, a part that may be left empty, an order | The middle of a yes or no. Never compared with another value |
| .7 `Choices.SURE` | each of several parts or values | First .9 in the prototype. .7 after a calculation nobody asked for appeared beside a water counter |
| .8 `Readings.SURE` | a source beside something else | Chosen on 12 requests, together with the wording of the two source questions, and right on those same 12. This is tuning, not a result |
| .85 `CERTAIN` | a part whose missing words are asked for again | A guess, set when a certain calculation had come back empty |
| .4 (`COVERED`) | whether the parts cover the request | Removed. It was set so that "可以再延长 5 分钟" passed (.48 for a gap), which is how a likelier gap could get through |

**Numbers nobody said.** A formula may not contain one. Conversions that are true by definition are used by name (`minutes_per_hour`, `Calculation.UNITS`, and the functions `fahrenheit` and `celsius`). A bare number is allowed only if it was said or is the form of the calculation: 0, a division by 100, 1−x or 1+x, the digits of `round`. A month of 30 days, a tip or a price is none of these. Such a value is an input with 假设，可改 beside it, until the person changes it. Texts are checked too: a title or label with a number nobody said is asked for again, and a second time sends the request to the HTML author. This checks where a number comes from. The units check what is done with it.

**A timer without a length** runs the usual one the words model names (1500 s for a 番茄钟, 300 s when nothing says what it is for). The card says 常用 25 分钟，可调 and has buttons that take away and add 5 minutes, 1 minute or 10 seconds, by length. A time that was said has to be used: one the timer does not run is asked for again, and the second time goes to the HTML author. Before the start the buttons set the length (`timer_length` in the state), later only this run. Limit: asking such a card for these buttons again changes nothing, so the HTML author rewrites it, and it is not made of parts any more.

**Waiting.** `choice` and `words` are asked again once after 5 s without an answer (`PARTS_MS`, 1.8 s before). Over the owner's phone three of four choices had taken more than 1.8 s, one was measured at 3.1 s with its repeat. These are few. The HTML author starts only after the parts give way: one question that stalls twice leaves it 10 s of the 20, two leave nothing.

**Units.** Every input and result has its unit as data, and `Units.kt` reduces a formula to base units with their scale before the card is made, on creation and on change. km × 元/升 is not 元, and km/h × minutes is not km. A formula that does not come to its result is asked for again with the reason, and the second time goes to the HTML author. The unit of a reading comes from its source. A number that was said with a unit goes only into an input of that unit. The person has to have said per what: 七块八 does not fit 元/公里, nor 元/升. The author is asked once more, then the card leaves the input open and says so. A unit that is not in the table is not judged, and the card says 单位未核对 with the names of the results. Things that are counted have no dimension, so 元 and 元/人 are the same here. Android's ICU cannot reduce units through its public classes and does not read 块 or 斤, so the table is our own. Limits: "油价改成七块八" is asked about also on a card that rightly has 元/升. A wrong formula whose units happen to fit is not noticed. The HTML author's cards are not checked.

**A pressed card that leaves.** Android looks for another view to focus when the one that has the focus is removed. In the middle of a Compose update that search reached the Feed's list, and Home ended when a pressed web card was removed above rows that cannot take the focus. `CardContent` holds every card body and gives up the focus before the view goes. On the emulator removal by the button, the panel call and an Agent, singly and several at once, edits and undo passed, and `FocusedCardLeavesTest` repeats the case with and without the rule. The list keeps the row that has the focus while it is scrolled away, so that row is not reused: 15 rounds of removing or editing such a card far off the screen, after coming back, from another page and after a second card took the focus did not end Home (touch only).

**What stays through a change.** Whether a checklist can be added to by hand is kept in `card.parts.stays` and not asked again. In the live run "加上牙刷，去掉雨伞" switched it off, and items typed by hand would have gone from view.

**Weather by name.** `weather.current` takes `name`, as the request says it, and `place`, the same in English with region and country. The source looks `place` up with the geocoding the weather widget uses and takes a result only if its own name accounts for `name`. The first result will not do: for 东京 it is a village in Jiangsu, for "Suzhou" it is 宿州. The value carries the `place` that was found and the card shows that one. On the emulator 39 of 43 names were found and none was wrong. 昆山, 常熟, 吉林 and 北京朝阳区 show no data, because the geocoder has no result there that carries that name. The English names were written by hand, so how well the words model writes them is not measured. Authors can no longer give coordinates. Cards stored with them are still read.

**Names and codes of values** are `title`, `description` and `oneOf` in each source's `valueSchema`. `display` keeps what JSON Schema cannot say: units, scale, how a time is written, order of rows. The HTML author does not get them: `WebCards.sources()` gives it the types alone. In the assembled `webInstructions` the directory is 18.6 thousand characters. It was 18.3 before the display data (calculated) and 24.2 with it. The rest is weather by name.

**Live smoke, 22 December.** 16 different requests on the emulator, 15 with one set of code and 8 with the next, one try each. It shows that the route functions and is no quality result. The 21 runs that parts could make were made of parts. Faults found and fixed: spoken numbers were labelled as assumptions, and the checklist lost its row for adding. "油价改成七块八" on a card with a price per kilometre set 7.8 元/公里 and gave 2340 元, which the units now stop (checked with the recorded answers, not live). Left: the HTML fallback for a timer with a moving cat showed neither and reported nothing as unmet.

**Switching it off** needs no build: `feed/authors` with a list that has no `choice` and no `words`. The command is in home.md.

**Proposed, not built: a look that survives.** Today a wish about the look alone ("背景换成蓝色") is not covered by the parts, so the HTML author rewrites the card and `card.parts` goes for good. Later edits of the numbers are then HTML edits too. Proposal:

1. `card.parts` gets one more field, `look`: CSS and nothing else. `PartsAuthor` writes the document's `css` as its own `parts.css`, then `@layer look { … }`. The order of the layers is declared once, so the look wins without `!important`.
2. `fits` gets a fourth answer: only the look is to change. Then no part is chosen again. One call to the layout author's model gets the finished HTML and the current look, and returns CSS alone.
3. The gate checks it as it checks any file. New is only that the look may not hide a control or an output: the gate compares the controls and texts that can be seen before and after. A refused look is repaired like a layout, and then reported as not met. The card stays.
4. An edit of the content makes the parts again and puts the same `look` over them. Undo covers both, because they are one revision.
5. A wish for a new element (a picture, another arrangement) still goes to HTML. The door then closes for a reason a person can see.

Open before building: whether a look written for one set of parts still fits after a part is added, and how often requests ask for the look alone. The first needs a check at every size on each content edit. The second needs real requests. It adds no format, because the look is standard CSS in a cascade layer.

### Stage C · report only

- Rail and pinning: Home has no rail. Ten components that pass are pills and would become usable with one. Pinning needs every card to name its pill, which HTML cards cannot do.
- Row composition: ported in the fourth review. An HTML card is redrawn at the size its row needs from the same document. A component keeps its one size.
- BotLoading and GlassSweep instead of the capsule's states: BotLoading is a React view, so using it natively means either a renderer page while waiting or a native port, and the second is a re-implementation the hand-off rules out.
- Press and number motion: components bring their own. HTML cards keep the pressed opacity.
- Native boundary: Home keeps the frame, sources, consent and system actions. The library draws only inside the card.
- Hand-off blockers: the switch's Off state and the slider's end state are inferred and unsigned, several figures in fixtures contradict each other, and glass refraction cannot be reproduced in a browser. None affects the five offered components. The counter's resting value is one of its recorded interpretations.
