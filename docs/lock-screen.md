# Taku lock screen: specification and implementation plan

Status: agreed direction, implementation in phases. Branch: `vela/lock-screen`.

Design: Taku Mobile OS "Lock screen" specification (archived externally; node reference `979:428`).
Base: LineageOS 24.0 / Android 17 (`cp2a`) for Pixel 9 (`lineage_tokay`); frameworks/base pinned at
`7f6de40b6429462d47ba9ba351b99943269c8067` (`image/island/manifest.json`, `image/manifests/*.xml`).
Source references below are paths under `packages/SystemUI/src/com/android/systemui/` at that revision
unless stated otherwise.

## 1. Product decisions

| Topic | Decision |
| --- | --- |
| What it is | The real system lock screen, implemented in SystemUI's Keyguard. No separate lock-screen app or overlay activity. |
| Data | Real data only. Date and time follow the device clock, locale and 12/24-hour setting. |
| Locked (not authenticated) | Date, clock and the two shortcuts only. No notifications, no Taku AI button. (Like the iOS lock screen before Face ID succeeds.) |
| Authenticated, still on the lock screen | Notifications appear as a flat list of cards and the Taku AI button appears (frames 1–6). Swiping up goes to Taku Home. |
| Face recognition fails | The standard flow: the status line explains the failure, and swiping up (or tapping a card / the Taku button) shows the PIN, pattern or password bouncer. |
| Taku AI | Available only after authentication. |
| Wallpaper | The design's wallpaper is the default lock-screen wallpaper, independent of Taku Home's background. A lock-screen-only wallpaper the user sets replaces it (4.1). Waking shows it at once, with no black screen or reveal glow (4.1.1). |
| Status chips / small widgets (Spotify, weather, tasks) | Later phase; user-configurable when they arrive. |
| Media controls | Later phase. |
| Notifications | Real Android notifications from the system notification pipeline, rendered natively by SystemUI in the Taku style. Flat list, no pagination. Tapping opens the app (after authentication when required). |
| Shortcuts | Flashlight (start) and Camera (end) by default; replaceable by the user with other actions or apps. |
| Dynamic Island | On the lock screen: the lock status (padlock, 4.8) and island activities, as a capsule at the camera and a card pinned above the notifications. Activities and Now Playing stay visible while locked. See the [island lock-screen spec](dynamic-island-lock-screen-spec.md). |

## 2. Screen states

| State | Shown | Notes |
| --- | --- | --- |
| **Before first unlock** (after reboot, credential-encrypted storage locked) | Date, clock, shortcuts. | Biometrics are unavailable until the PIN/pattern/password is entered once; Taku apps cannot run yet. |
| **Locked** | Date, large clock (frame 0 clock), shortcuts. | Notifications are hidden whatever the stock lock-screen notification settings say. |
| **Authenticated on the lock screen** | Date, tall clock, the newest notification resting above the shortcuts, shortcuts, Taku button. Dragging the notification area up opens the list under the compact clock (frames 1–6). | Reached with face unlock while "skip lock screen" (`Settings.Secure.FACE_UNLOCK_DISMISSES_KEYGUARD`) is off. Taku ships with it off, so face unlock keeps the user on the lock screen like Face ID. |
| **Bouncer** | Stock PIN / pattern / password screen in the Taku style (4.9): the lock wallpaper under a dark overlay, liquid-glass controls. | Shown on swipe-up when not authenticated, after face failure or lockout, and before any action that needs authentication. A correct credential runs the pending action (the notification or app that asked), else shows the screen underneath (Taku Home or the app that was open), with no intermediate lock screen. |
| **Fingerprint** | Stock behaviour: a successful fingerprint goes straight to Home. | The fingerprint icon stays at the sensor position. |
| **Always-on display** | Stock. | Out of scope for this design. |

Interactions:

- Tapping a notification while locked shows the bouncer, then opens the app. When already authenticated it opens directly (apps that may show over the lock screen open directly in both cases).
- The Taku button exists only in the authenticated state.
- Authentication decides what content shows, never the layout. Every time the lock screen appears it
  is collapsed (tall clock); dragging the notification area up expands it (compact clock, full list)
  and dragging down collapses it (4.5.1).
- Swiping up from the gesture bar at the very bottom is the system unlock. When no authentication is
  needed, the lock screen slides up with the finger as one Liquid Glass layer over Taku Home's
  background and gives way to Home at the end (4.10); else the bouncer. With notifications on
  screen, a swipe up elsewhere opens them instead of unlocking. With none, a swipe up anywhere is the
  stock unlock.

## 3. Architecture

Flexiglass (the scene container) is **off** in this build: no release config in the `cp2a` chain sets
`com.android.systemui/scene_container`, and its declaration (`aconfig/systemui.aconfig:1469-1474`) has no
default. The running lock screen is the legacy `KeyguardRootView` assembled from a `KeyguardBlueprint`.

### 3.1 Taku blueprint

- `DefaultKeyguardBlueprint` lists the sections that build the lock screen (clock, smartspace, notification
  stack, shortcuts, device entry icon, indication area, status bar, accessibility, AOD).
- Taku adds `TakuKeyguardBlueprint` (id `taku`) and makes it the default:
  - `keyguard/ui/view/layout/blueprints/KeyguardBlueprintModule.kt`: bind it `@IntoSet`.
  - `keyguard/domain/interactor/KeyguardBlueprintInteractor.kt:64-71`: return `taku` for single shade.
  - `keyguard/data/repository/KeyguardBlueprintRepository.kt:64`: start from `taku`.
- **Kept stock sections** (security and accessibility): `DefaultDeviceEntrySection` (fingerprint icon at
  the UDFPS location; its padlock picture is hidden, see 4.8), `DefaultIndicationAreaSection` (biometric and charging messages),
  `DefaultUdfpsAccessibilityOverlaySection`, `AccessibilityActionsSection`, `DefaultStatusBarSection`,
  `DefaultSettingsPopupMenuSection` (long-press customise), the AOD sections.
- **Taku sections**: date, clock, notification cards, Taku button, background, and the lock status in
  the island (4.8).
  Taku sections supply the constraint ids other sections expect (`smart_space_barrier_top/bottom`).
- The primary bouncer (`keyguard_bouncer_container`) and the UDFPS alternate bouncer are outside the
  blueprint. Their logic stays untouched; `TakuBouncerSection` restyles the primary bouncer (4.9).

### 3.2 Delivery

Same pattern as the Dynamic Island (`system/island`, `image/island`):

- Owned source in `system/lockscreen/src/com/android/systemui/taku/lockscreen/`.
- `image/lockscreen/systemui-lockscreen.patch` + `manifest.json` (before/after SHA-256 of every touched
  upstream file), applied by `image/apply-lockscreen-patches.py` from `image/build.sh` and
  `image/emulator/build.sh` after the island patch. Both patches edit the SystemUI manifest. The lock
  screen's manifest entry is layered on the island's final bytes (`layeredOn: island`, before-hash = the
  island's after-hash). The island script accepts the layered result as applied, so incremental
  re-integration and resume verification work in either script. `tests/lockscreen-island-integration.test.py`
  applies both patches in build order to the pinned upstream files, then repeats every re-run.
- `system/lockscreen/update-patch.py` regenerates the patch from owned source and pinned upstream bytes.
- `system/lockscreen/typecheck.py` compiles owned sources against API doubles on the host (as
  `system/island/typecheck.py` does); real verification needs the platform build and an emulator/device.
- SystemUI resource defaults (shortcut slots) are set through a Taku SystemUI runtime resource overlay.

## 4. Components

### 4.1 Background

- Default lock wallpaper: the design's wallpaper (`979:429` fill), shipped as the system default lock
  wallpaper and portrait-cropped for 1080×2424. Lock and home wallpapers stay independent.
  `system/lockscreen/media/default_lock_wallpaper.jpg` is the fill's centred 815×1814 crop (Figma's
  `object-cover` in the 412×917 frame). The fill is the same picture as Taku Home's
  `feed/home/wallpaper.jpg` (`1:2522`). The lock screen looks darker because of the overlay below,
  not because the picture is different.
- Picture order, per user: a wallpaper set for the lock screen only (`FLAG_LOCK`, `source:"lock"`);
  else a static wallpaper set for Home and lock together, which the lock screen mirrors
  (`FLAG_SYSTEM`, `source:"shared"`); else the Taku default via
  `WallpaperManager.getBuiltInDrawable(…, FLAG_LOCK)`, which opens `ro.config.lock_wallpaper`
  (`source:"default"`). The framework's default home wallpaper is never used. Taku Home draws its own
  background and does not follow the system wallpaper, so a Home-only wallpaper does not change the lock
  screen. Agents read `wallpaper {source, opacity}` from `cmd statusbar lockscreen state`.
- Overlay (`979:430`): blur 24 over the wallpaper and a vertical gradient `rgba(0,0,0,0.48)` →
  `rgba(0,0,0,0.08)`. Because the wallpaper is static, the blurred copy is computed once per wallpaper change
  (not a live blur).
- The drawable decodes its own bitmap from `WallpaperManager.getWallpaperFile(which, userId)`
  and closes the descriptor. It must not retain `getBitmapAsUser`'s shared cache: ImageWallpaper can
  recycle those pixels while a RenderNode still uses them, causing a native SystemUI abort. Old
  snapshots are garbage-collected, never explicitly recycled; detach releases the display lists.
  A live wallpaper stays uncovered (`source:"live"`); the built-in default is decoded fresh as well.
- Bottom bar (`979:451`): 176 dp tall, blur 12, with the "Taku · Edge Refraction" shader (dispersion 0.4,
  flare 0.4). The Figma WGSL is ported line for line to AGSL and applied as a `RenderEffect` runtime shader.
- Drawn on a non-interactive sibling below the notification panel and keyguard root, above the
  behind/notification scrims. The panel's status bar stays visible. The sibling follows the root's
  visibility, alpha and unlock translation and disappears when keyguard stops showing. SystemUI's burn-in model
  (`AodBurnInViewModel`) moves the large clock down by `topInset - minViewY` whenever a visible
  keyguard child starts above the status-bar inset. A full-screen child at y = 0, or the stock date at
  the top, would push the tall clock below its 76 dp position.

#### 4.1.1 Waking

- The lock screen appears finished the moment the screen wakes: wallpaper, overlay, clock and
  shortcuts. There is no black screen and no glow spreading from the power button (stock
  `PowerButtonReveal`), tap point or sensor (`TakuLockscreenPolicy.INSTANT_WAKE`).
- Three parts: the `LightRevealScrimInteractor` hook runs the reveal scrim with duration 0 for
  wake-ups from OFF, DOZING or AOD into LOCKSCREEN, PRIMARY_BOUNCER or ALTERNATE_BOUNCER
  (`TakuLockscreenPolicy.revealsInstantly`); the `DozingToLockscreenTransitionViewModel` hook sets
  the keyguard root's alpha to 1 at once (upstream's earlier `immediatelyTransitionTo(1f)`); and
  `TakuBackgroundSection` keeps the background opaque while `PowerInteractor.isAwake`.
- Going to sleep is unchanged: the background follows 1 − doze amount into a black AOD, and the
  scrim closes as before. Biometric wake-and-unlock straight to an app or Home keeps the stock reveal.

### 4.2 Date

- `979:468`: Space Grotesk Regular 24 sp, line height 1.05, tracking −1 %, `rgba(255,255,255,0.8)`, centred,
  76 dp from the top (below the status bar); 24 dp above the clock.
- Localised long date ("Tuesday, Oct 29" / "10月29日 周二"), updated on time, date, time-zone and locale
  changes.
- While the Taku clock is current, `TakuStockDateSection` keeps the stock Smartspace date/weather
  views and Lineage's legacy `keyguard_slice_view` GONE, so there is only the design's centred date.
  The legacy Slice is used when no Smartspace provider exists. Both are suppressed in the constraint
  set (after the stock sections) and after every layout, for tall and compact clocks. Switching to
  another clock or removing the section restores the original visibility; no alpha override leaks
  into the stock clock.

### 4.3 Clock

- Both sizes use native Kotlin `Path`/`Canvas` outlines with Space Grotesk proportions.
  The tall endpoint is 320 dp; the supplied `09:30` layout is 316 dp wide. Other times follow their
  glyph advances and fit constrained widths uniformly.
- `KeyguardRootViewBinder` normalizes the stock large clock's 0.9 awake scale for Taku only.
  This keeps the actual tall clock at 320 dp and the date at 76 dp, rather than scaling the entire
  face around its centre (288 dp clock, date shifted to about 94 dp). AOD's relative shrink and
  translations remain intact, as do other clock faces' stock scaling.
- The designer's `clock-height-morph` contours for 0, 3, 9 and the colon are preserved. Digits
  6 rotates the authored 9; 1, 2, 4, 5, 7 and 8 interpolate cubic centre lines before native
  constant-width outlining (14 px tall, 10.08 px compact). Curves retain normal stroke width,
  and the two bowls of 8 share one waist without a stretched bridge.
- Native `TakuClockSizeTransition` morphs corresponding cubic control points, not a `scaleY` of text.
  It uses the handoff's spring (0.78, 9), 720 ms to compact, 1050 ms to tall, and opacity 0.5888 → 0.64.
  Android's animator duration scale is respected, including 0 (no motion). No JS/WebView runs on device.
- The clock is registered as `TAKU` with SystemUI's `ClockRegistry`. Selection is the stock
  `Settings.Secure.LOCK_SCREEN_CUSTOM_CLOCK_FACE` JSON, readable/writable through `settings`.
- Time and date follow device time, 12/24-hour preference and time zone. The date is localized;
  clock digits remain Latin 0–9 and both 12/24-hour modes zero-pad the hour (`09:51`).
- The morph hooks the existing blueprint large/small-clock transition, only for TAKU; stock clock
  transitions remain unchanged.
- Size follows the notification area's expansion, not authentication and not whether notifications
  exist (4.5.1). The clock is tall whenever the lock screen appears and while the notifications are
  collapsed; it turns compact as soon as a drag up starts (so the morph runs with the finger) and
  stays compact while they are open. `TakuLockscreenPolicy.clockSize()` is applied by the panel hook
  (`NotificationPanelViewController.computeDesiredClockSizeForSingleShade`) and by the notification
  section when the expansion changes.
- Source preparation and native test harness: `system/lockscreen/motion/README.md`.

### 4.4 Shortcuts

- Buttons (`979:455`, `979:463`): 56 dp circles, `rgba(255,255,255,0.92)` with blur 16, dark 24 dp icon,
  16 dp from the sides and 40 dp from the bottom.
- Resting colours come from `TakuLockscreenPolicy` through a hook in `KeyguardQuickAffordanceViewBinder`.
  The stock binder uses framework-wide Material colours, which a SystemUI overlay cannot change. The
  overlay sets a 28 dp radius (circle) and 16 dp padding (24 dp icon). The activated state (torch on) keeps
  the stock colours, because the design does not define it.
- Defaults: `bottom_start:flashlight`, `bottom_end:camera` (`config_keyguardQuickAffordanceDefaults`,
  upstream `home` / `wallet`). The patch changes SystemUI's own `res/values/config.xml`, and the
  overlay repeats it, so the defaults also hold on a SystemUI-only install without the overlay.
  Upstream's `home` and `wallet` are hidden without smart-home controls or a wallet, which left both
  slots empty there. A slot the user never changed shows its default; any choice, including none, is
  kept. LineageOS already enables custom shortcuts (`custom_lockscreen_shortcuts_enabled`).
- Stock availability still applies: Flashlight is hidden without a torch (`FlashlightController`
  reports it unavailable when no camera has a flash unit), Camera without
  `FEATURE_CAMERA_ANY` or when device policy disables the camera or secure camera.
- The stock shortcut configs keep their flows: Flashlight toggles `FlashlightController`; Camera calls
  `CameraGestureHelper.launchCamera`, which uses the secure camera intent over a secure keyguard.
- User choice uses the stock selection store: long-press the lock screen, then Customize and Shortcuts in
  the wallpaper picker. Taku adds an "Open app" shortcut (`taku_open_app`, `TakuOpenAppQuickAffordanceConfig`)
  to the stock config set, because stock shortcuts cannot launch an arbitrary app. It opens one chosen
  launcher activity, Taku by default.
  - The target is stored in `Settings.Secure taku_lockscreen_open_app`, per user. A missing or
    unlaunchable target falls back to Taku.
  - The icon is the app's themed (monochrome) icon, because the keyguard tints shortcut icons, or a
    generic apps glyph when there is none.
  - Triggering returns `StartActivity(canShowWhileLocked = false)`, so an app that cannot show over the
    lock screen goes through the bouncer first.
  - The picker's configure action opens `TakuShortcutAppActivity`, an app chooser in SystemUI added by
    a manifest hook and protected by `CUSTOMIZE_SYSTEM_UI`.
- Agent access: the stock `CustomizationProvider` requires `CUSTOMIZE_SYSTEM_UI` (signature|privileged),
  which the shell UID lacks. `cmd statusbar lockscreen shortcuts [list] | set SLOT SHORTCUT | clear SLOT
  | app [COMPONENT|default]` therefore calls the same `KeyguardQuickAffordanceInteractor` with the
  picker's rules: only listed, enabled shortcuts, and device policy respected.

### 4.5 Notification cards (authenticated state)

- Source: the keyguard-filtered shade list from the notification pipeline (`NotifPipeline`
  after-render list). The stock finalize filters have already applied lock-screen settings and
  `VISIBILITY_SECRET`. Groups and bundles contribute their children, so there is one card per
  notification, newest first by post time. There is no grouping and no pagination.
- Locked state: hidden entirely. Authenticated state: full content. A notification that is still
  sensitive (for example a locked work profile) shows its public version, or only the app.
- Layout (`979:574`):
  - Compact card (`979:680`): 72 dp tall, a 48 dp picture, the title and one line below it. The
    picture is the large icon, or the app icon when there is none. A large icon adds a 16 dp app
    icon to the second line.
  - Expanded card (`979:642`, `979:574`): every card starts compact; a long press expands it, and a
    second long press closes it. Only what the app defined expands (`TakuNotificationCard.expandable`,
    the platform's own rule from `Notification.Builder`: no style, no custom expanded view and no
    actions means no expanded view, so long text alone does not expand). Nothing is per app.
    With nothing to expand, the card swells 3 % and settles back with the "reject" haptic.
    The expanded card has an app header (with the app's summary text on the right, where Figma has
    "Message 2/3"), a message panel (sender picture, the big title or title, time, conversation name),
    then what the app's template carries (`TakuCardDetails`, from `EXTRA_TEMPLATE` and its extras):
    `BigTextStyle` its full text (12 lines); `MessagingStyle` its latest 5 messages, sender above each;
    `InboxStyle` its lines (6); `BigPictureStyle` the picture (up to 240 dp, 12 dp corners, the app's
    description); progress a bar; `MediaStyle`/`CallStyle` their buttons; a custom expanded view
    (`setCustomBigContentView`, also with `DecoratedCustomViewStyle`) the app's own layout, inflated
    from its RemoteViews in a panel, with taps routed through the lock screen dismissal
    (`TakuRemoteViews`). Then up to three buttons (Android's limit); the last is primary. The change
    animates (300 ms); collapsing the list closes every card. Reply (RemoteInput) and contextual actions
    are still not shown. An app's custom layout keeps the app's own colours, which assume a light
    notification background.
- Expanded, cards start 32 dp below the compact clock and scroll under the bottom bar. The slice under
  the bar gets the same blur and edge refraction as the wallpaper. Collapsed, see 4.5.1.
- Actions use the stock paths:
  - Tap goes through `NotificationActivityStarter.onNotificationClicked`. That handles the content
    intent, auto-cancel, bubbles, work challenge and click statistics.
  - Swiping sideways calls `ExpandableNotificationRow.performDismiss`, with the stock dismissibility check.
  - Buttons: activity intents go through `ActivityStarter.startPendingIntentDismissingKeyguard`; other
    intents are sent directly. Either way the click is reported with `NotificationClickNotifier`.
    Reply (RemoteInput) and contextual actions are not shown, except a reply the app marked as an AI
    action (4.5.2): an AI button runs the AI (`TakuNotificationSection.runAi`) and never sends its
    PendingIntent; `TakuLockscreenNotifications.action` refuses any action with a RemoteInput
    (`INVALID_ACTION`), so a reply is sent only with the user's confirmed text ("Send reply").
    Pulling down the shade still offers stock inline reply.
- While the lock screen shows without the shade, the stock notification stack is made INVISIBLE,
  because it sits above the keyguard views and would draw and take touches over the cards. Pulling the
  shade down shows the stock stack, unchanged.
- Taps and buttons pass the stock falsing check.

#### 4.5.0 App groups and scrolling (iPhone behaviour)

- Grouping (`TakuNotificationGroups`, one rule set for the cards and `cmd statusbar lockscreen
  notifications` → `groups`): one group per app (package and user), newest first, groups ordered by
  their newest notification. A group holds at most 10: when a new notification arrives in a full group,
  the oldest leaves the group. That is the lock screen only; the notification stays in the shade and the
  app, and delivery is unchanged.
- A collapsed group (`TakuNotificationGroupView`) shows up to 3 layers, including the topmost group
  (Figma 979:544): the newest card in front, then two surface-only backs, each 8 dp lower and inset
  12 dp per side, with the same height and 24 dp corners. The front uses surface/700 (64 % white);
  the backs use surface/300 (16 % white). Rear content is not drawn while stacked, and nearer rounded
  surfaces clip the layers behind them, including during expansion, so text never bleeds through.
  The native lockscreen glass rim separates the layers, with the design's top-left light and rear
  intensity 0.24 (front 1); the rim stays inside each rounded surface.
  The list fills the viewport even with a short column, keeping its bottom-positioned stack visible.
  With more than one, the front card's picture carries a white badge with the group's total count,
  inside the card. There is no separate count or reserved row below the stack. Consecutive groups
  have an 8 dp gap after the last visible edge, matching the spacing between expanded cards.
  Agent `groups[].hidden` remains the number beyond the three visible surfaces, not a second UI badge.
  Opening or dismissing the front card (its own tap and swipe) brings the next one forward, animated
  (320 ms). A tap on the peeking cards opens the
  group as a column with a "Collapse" label (the framework's string) that closes it; collapsing the list
  closes every group.
- Scrolling: the list spans the whole screen and its content starts 32 dp under the compact clock, so
  the first card is never cut by the list's edge. Scrolling the open list moves the date and clock up by
  the same amount until they leave the screen (`TakuClockFaceView.scrollOffset`, drawn shifted: the stock
  burn-in layer owns the clock's translation). An item passing under the status bar shrinks up to 8 %
  and fades out with the share of it that is past the edge. At the bottom, expanded items keep their
  normal spacing and pass through the progressive blur into the shortcut bar. Whole groups are not
  compressed upward: that would overlap the last card of a preceding expanded group. Collapsing the
  list still gathers its items into the bottom stack.

#### 4.5.2 AI shortcuts (Figma 979:746, 979:783, 979:1033)

For app developers: [lock-screen-notifications-developer-guide.md](lock-screen-notifications-developer-guide.md).

- Apps define AI actions on their own notification buttons (`docs/notification-agent-actions.md`:
  `org.agentos.taku.AGENT_PROMPT`, `AGENT_DATA`, `AGENT_RESULT` in the action's extras). Taku adds no AI
  shortcut of its own (notification summaries are out of this release) and does not rank or name them.
- The Taku button opens the menu when the current cards carry AI actions from apps that hold
  `taku.agent.invoke` (App Permission Center, default deny; checked again by the assistant) or that the
  user has not decided on yet (picking one asks first; nothing is granted by listing it). Undecided is
  the App Permission Center's `check` `by` of `mode:deny`, `mode:manual`, `auto:manual_only`, or
  `manual:unset` (the app has a manual grant with no value for `taku.agent.invoke`, for example one
  saved before the scope existed or made by switching other scopes). The menu asks with the unaudited
  peek (`check` with `"audit":false`), so it never adds to App permissions' Recent requests; only a
  run the assistant admits or refuses is recorded, once. Apps the user explicitly
  turned off in App permissions (`manual:deny`), or declined on a card since the screen came on, are
  left out. The actions'
  exact titles as pills around the button (two beside it, two above), newest card first, one per card,
  at most four; an app icon is added when two titles are the same. The cards behind are blurred 12 dp
  under a 620 dp veil. The button turns into a close button. With no AI actions the button opens Taku
  as before.
- On an expanded card an AI action is the primary button, with the sparkle before the app's title.
- Picking one (pill or button) opens the list, opens the card (and its group when the card is behind),
  scrolls to it and asks the assistant to run it (`content://org.agentos.assistant.agent-actions`,
  `TakuLockscreenAi`). The card shows the run inside its message panel: a breathing glow box
  ("Drafting a reply…" / "Taku is working…"), then for `reply` an editable draft with Shorter, Warmer,
  Cooler and Cancel / Send reply; for `show` and `task` the answer with Close. Send reply goes through
  the app's own free-form RemoteInput on that action (`TakuLockscreenNotifications.reply`), only on the
  tap. The draft field asks the lock screen's window for the keyboard on touch.
- Consent: when the assistant answers `CONSENT_REQUIRED` (the app lacks `taku.agent.invoke`, and/or
  the Taku System Assistant switch in Taku AI is off), the run waits in state `consent`: the card shows
  the still AI box with "Waiting for your permission…", and a centred alert (`TakuAiConsentDialog`,
  like an iPhone permission alert) asks over the lock screen, dimmed 32 % and modal: "Allow APP to use AI actions with Taku AI?" ("Turn
  on Taku AI for AI actions?" when only the switch is missing), then "This notification's content and
  APP's request go to your Taku AI text model. Taku only writes text; nothing is sent for you.", plus
  a line when Allow also turns on Taku System Assistant. Allow grants the scope to that app only and
  never changes the App Permission Center's mode: in Block mode it is the one per-app exception Block
  honours (other apps' stored grants stay inactive). The alert uses the lock screen's tokens: surface white 92 % with 24 dp corners,
  title Hanken Grotesk Medium 18 at ink 92 %, message 14 at ink 64 %, and two 48 dp pills side by side:
  Don't allow (black 8 %, secondary) and Allow (`#1B1B1B`, primary; false taps ignored); it enters
  from 108 % scale and transparent in 220 ms. Allow turns the card's box into the working glow at once, grants exactly the missing items
  through the assistant (`consent`, `from:"user"`: the App Permission Center write the App permissions
  screen makes, and Taku AI's `setApp`) and runs the same action again; it is not asked twice for one
  run. Don't allow ends the run and grants nothing. Taku AI paused or no model for App text processing
  is not asked: the card shows what to set in Taku AI (`TakuAiStrings.failed`). Agents: `cmd
  statusbar lockscreen ai consent KEY allow|deny` (an Agent's grant: `USER_ONLY` in Block and manual
  modes, the question stays), and `ai` lists `state:"consent"`, `needs`, `permissionMode`.
- Runs live in SystemUI's memory; the screen turning off, the lock screen going away or the card
  leaving drops them. Texts the framework lacks are kept in English and Chinese (`TakuAiStrings`).
- While any run is working (979:783) the whole lock screen shows it too:
  - The Dynamic Island shows it as an ordinary island activity: `TakuAiWorking` reports the work to
    the island's own producer (`IslandTakuAi`, system/island README "Taku AI work"). There is one
    activity for all working runs, key `taku:ai:working`, source `taku-ai`. It enters the island's store
    and goes through its order, selection and presentation like any other activity; there is no
    lock-screen-only capsule.
  - Its glyph is the dot-matrix thinking loader and its text "Drafting a reply…" while every working run
    is a reply, else "Taku is working…" (正在起草回复… / Taku 正在处理…; `TakuAiStrings.working`, in code
    because the patch adds no resources).
  - Priority: its tier (3) is below calls, alarms and recording/casting and above every ordinary
    activity and alert, so it is selected while Taku works. The user can still swipe to the next
    activity.
  - On the lock screen it is drawn by `TakuLockStatusSection` like any selected activity. While locked
    (and for the 1.5 s open padlock) the padlock holds the disc and the text is in the pill; otherwise
    the loader holds the disc. It carries no notification content, so `IslandLockScreenPolicy` shows it
    in full while locked. The island's switches ("Activity island", "Show activities on the lock
    screen") still remove it.
  - It has a capsule only: no card, app or actions. A tap or long press on it does nothing; swipe left
    shows the next activity, swipe right hides it until the work ends. TalkBack reads its text and the
    swipe hints. A card already pinned in the list stays while Taku works, and the capsule shows the AI
    work beside it, so the column does not jump.
  - Runs belong to the lock screen. The activity is published only while the keyguard shows and is
    withdrawn in the keyguard's own callback, so the status-bar island never shows it after an unlock.
  - Taku Home's agent working glow runs around the screen edges (`TakuEdgeGlowSection`). Its shader,
    `LiveEdgeGlowSpec` constants, fade clock and view are ported from Taku Home
    (`ui/effects/ScreenEdgeGlow.kt`, `WorkingGlowClock.kt`, `WorkingGlowView.kt` →
    `TakuEdgeGlowShader`, `TakuEdgeGlowClock`, `TakuEdgeGlowView`); `tests/lockscreen-edge-glow.test.py`
    fails when the copies drift. It is a full-screen child of the keyguard root over the cards and stock
    views, under the Taku button, its menu and the island strip; it takes no touches, is hidden from
    accessibility and is GONE once faded out. It fades in over 200 ms and out over 400 ms; with the
    animator duration scale at 0 the light is still, as in Taku Home.
  - The glow needs the lock screen without the shade and not dozing (the capsule follows the island's
    own lock-screen rules); both leave when the run is ready, failed or cancelled.
    `cmd statusbar lockscreen state` → `aiWorking:{keys, island, capsule, edgeGlow, edgeGlowLevel}`:
    `island` is `taku:ai:working` while the activity is published, `capsule` its text while the lock
    screen's capsule draws it. `cmd statusbar island list` / `get taku:ai:working` show the activity.

#### 4.5.1 Collapsed and expanded (iPhone behaviour)

The list's items are the Dynamic Island's card (when pinned) followed by the notification cards.
Authentication only decides which of them exist: notification cards appear once the user has
authenticated, the island card also while locked.

| State | Clock | Items |
| --- | --- | --- |
| Collapsed (whenever the lock screen appears) | Tall | The complete first stack rests 8 dp above the 176 dp bottom glass bar (184 dp above the screen's bottom), keeping its text clear. The others are hidden behind it. |
| Dragging up | Compact (switches when the drag starts) | The stack fans out: each item moves from behind the first to its place in the column; the hidden ones are fully shown at 35 % open. Behind the first item they sit 8 dp lower and 5 % smaller per step, at most two deep. |
| Expanded | Compact | The plain column under the compact clock, scrollable. |

- Gestures on the list's area (`TakuNotificationListView`), when it has any item:
  - drag up: opens, following the finger over the first item's travel (at least 160 dp);
  - drag down while open or partly open: closes; on the open list only once it is scrolled to the top;
  - drag down while collapsed: handed back to the window root, which pulls the shade down as before;
  - drag up on the open list at its end: nothing, so it never unlocks by accident;
  - release: a fling (600 dp/s) decides; otherwise it opens past 40 %; the settle takes up to 380 ms;
  - sideways swipes and taps go to the cards as before.
- Not the list: the bottom 40 dp above the navigation bar, and the gesture bar itself. The gesture bar's
  swipes reach the shade's touch handler directly (`LauncherProxyService.onStatusBarTouchEvent` →
  `ShadeViewController.handleExternalTouch`) and stay the system unlock. An empty list takes no
  touches.
- The lock screen resets to collapsed whenever it goes away or the screen turns off.
- Model: `TakuLockscreenExpansion` (progress 0…1 and `expanded`), shared by the drag, the clock and the
  Agent commands. The column is always laid out expanded; collapsing is translation, scale and alpha.
- Agents: `cmd statusbar lockscreen expand|collapse`; `state.expanded`, `state.expansion`.
- Not yet: the iPhone's "Notification Center" heading and clear button, grouped stacks per app, and
  the rubber-band pull of the whole lock screen on a drag down.

### 4.6 Taku AI button (authenticated state)

- `979:739`: 56 dp circle, `#1B1B1B`, white "eyes": two 6 × 16 dp bars, 6 dp apart, centred 7 dp left
  of and 4 dp above the button's centre. It is centred in the shortcut row, on the shortcuts' baseline.
- Shown only in the authenticated state. A tap leaves the lock screen (no bouncer, because the user has
  already authenticated). Then it opens Taku through Taku Home's existing `ACTION_ASSIST` entry, which
  only opens once the keyguard is gone. No assistant policy is relaxed.
- Deferred: placement against the runtime UDFPS location.

### 4.7 Authentication and messages

- Stock primary bouncer, alternate (UDFPS) bouncer, face authentication triggers, lockout, Smart Lock,
  SIM PIN, emergency call and lockdown are unchanged.
- Biometric and charging messages keep using `keyguard_indication_text`, placed just above the bottom row.

### 4.8 Lock status in the island

- The lock state shows in the Dynamic Island at the camera, not as the stock padlock above the
  shortcuts. It is the island's compact geometry with only the 32 dp disc and the camera: a white
  padlock in the disc, no text pill.
- **Locked**: closed padlock, for as long as the lock screen shows and needs authentication.
- **Unlocked**: on authentication the shackle lifts open (300 ms). The open padlock stays 1.5 s, then
  leaves (it fades out on the lock screen). This is the same whether the user stays on the lock screen (face) or goes
  straight to Home (PIN, pattern, fingerprint): once the keyguard has gone, the status-bar island
  shows the open padlock for its 1.5 s, with any live activity waiting as the circle beside it. A tap
  on the open padlock in the status bar ends it early.
- A lock screen that needs no authentication (swipe) shows no padlock.
- Source: `IslandLockStatus` (in `system/island`) owns the state and timing, from
  `KeyguardStateController` (`isShowing`, `canDismissLockScreen`). On the lock screen
  `TakuLockStatusSection` hosts `IslandStatusView`, the island's own capsule view, in the keyguard
  root, because the status-bar island is hidden while the keyguard shows. It is shown with the lock
  screen (not under the shade, not while dozing) and takes no touches.
- The stock device entry icon keeps its view, accessibility label, action and long press. Only its
  lock and unlock pictures are drawn transparent; the fingerprint picture is unchanged.
- The carrier text gets end padding while the capsule is drawn, so a long carrier name does not run
  under the disc.

### 4.9 Unlock screen (bouncer)

- iPhone-like unlock screen over the Taku lock wallpaper. The input is Android's choice from the
  configured screen lock: PIN (also SIM PIN), pattern or password.
- Background: the same lock wallpaper as the lock screen (`TakuLockscreenBackgroundDrawable`,
  `Style.BOUNCER`, same source order as 4.1), sharp, under a flat black overlay at 25 %, as on an
  iPhone. No blur (the keys frost what is behind each of them) and no bottom bar. It fades in with
  the bouncer's expansion and out with the unlock, revealing the screen below. The stock bouncer
  surface colour and blur are underneath it and no longer visible.
- Liquid glass (`TakuGlass`), modelled on the iPhone keypad: each circle is a convex lens over the
  wallpaper behind it, frosted 6 dp. The middle shows it evenly 1.25× larger (samples at 0.8 of the
  distance); only the outer 22 % of the radius bends, pulling in content from up to 1.2× the radius
  with a 2 % colour split. The lens node is padded past the circle so the rim samples real pixels.
  Over it: white at 14 % (50 % while pressed) and a 1 dp rim from white 55 % (top left) to 18 %
  (bottom right). The password field's rounded rectangle is frosted only. With a live wallpaper, or off
  the hardware renderer, only the fill and rim are drawn. (The first lens compressed samples toward
  the rim over the whole disc, which looked warped.)
  - PIN: every digit key is a glass circle; digits in Space Grotesk, letters in Hanken Grotesk Medium
    at 80 % white.
  - PIN entry (`TakuPinEntry`), as on an iPhone: no field, border, delete or enter glyph. A row of
    hollow white dots (13 dp, 1.5 dp ring, 24 dp apart), one per digit of the user's PIN
    (`LockPatternUtils.getPinLength`, 4 or more), filling as digits are typed. Typing the last digit
    confirms at once (it taps the hidden stock enter key); a wrong PIN shakes the row (450 ms, damped
    18 dp) and the stock controller clears it. The delete key is a "Delete" label (its own localized
    content description) shown only while digits are typed. The stock `PasswordTextView` stays in place,
    drawn transparent, so TalkBack, input locking during a check, failure counting and lockout are
    stock. If the PIN length is unknown (a PIN saved before Android stored lengths), the dots appear as
    digits are typed and the enter key is an "OK" label.
  - Pattern: a glass circle (up to 64 dp, 80 % of its cell) under each of the 9 dots; dots white, the
    path white at 70 %, a wrong pattern soft red (`#FF6B6B`).
  - Password: the field is a glass rounded rectangle (24 dp corners), white text, hint at 80 %. The
    keyboard is the system IME.
- Messages ("Enter PIN", errors, lockout countdown) are white Hanken Grotesk; the emergency call button
  is white text without its pill.
- Unchanged upstream: credential checks, lockout, the emergency call button's behaviour, accessibility,
  layout and orientation (portrait on phones: `config_enableLockScreenRotation` is off), and what
  happens after a correct credential (the pending dismiss action, else `keyguardDone`).
- Implementation: no upstream hook. The bouncer is in the same window, above every scrim, so the
  section inserts the background view under the security container and restyles the container before
  each frame (its views are reinflated whenever the bouncer shows and reload stock colours on theme
  changes). White type is a colour-filter render effect, which no colour reload undoes.
- With the stock blueprint (split shade) the bouncer is stock.
- Not yet built into SystemUI or run on an emulator: check the look against the reference, the lens
  while the bouncer slides in, pattern and password modes, lockout messages, TalkBack, and that a
  correct PIN lands directly on Home or the pending app.

### 4.10 Unlock slide

- Reference: the iPhone unlock. With no authentication needed (no credential, or already
  authenticated), a swipe up lifts the whole lock screen as one layer, 1:1 with the finger. Taku
  Home's background shows underneath. A release past halfway or a fling completes the slide and Home
  takes over; a lower release springs the layer back. The release rules, falsing and the keyguard exit
  are SystemUI's.
- Progress is the stock swipe, the shade panel collapsing on the keyguard
  (`ShadeRepository.legacyShadeExpansion`, 1 at rest, 0 swiped away). The slide arms when expansion
  reaches 1 on a showing, dismissible, unoccluded `KEYGUARD` with the primary bouncer hidden and
  quick settings fully closed. Leaving these conditions disarms it. Returning from Home, a covering
  activity, the bouncer, or the locked shade waits for a fully expanded lock screen before the next
  swipe can reveal Home. `TakuUnlockSlideSection` moves
  `keyguard_root_view`, including the lock-screen cards, by `-(1 - expansion) × height`.
  The shade retains control of its notification stack. On dismissal the root holds its last position
  through the exit fade. The Home underlay hides, the wallpaper offset returns to zero, and
  `unlockSlide` reports `enabled: false` and `progress: 0`.
- Hooks in `KeyguardInteractor`: `dismissAlpha` stays 1 (`TakuLockscreenPolicy.swipeAlpha`; stock
  fades the lock screen out by 18 %), and `keyguardTranslationY` is 0 (`swipeTranslationY`; stock
  shifts the children up to −180 dp). Both use `TakuLockscreenPolicy.slideToUnlock`, the same
  armed state reported by `unlockSlide.enabled`.
- Hooks in `KeyguardUnlockAnimationController`: the live Home window is requested at 0.95
  (`SHOW_HOME_SURFACE_AT`, stock 0.15) and the keyguard exits at 1 (`EXIT_TO_HOME_AT`, stock 0.3).
  Requesting the window starts "keyguard going away", whose LOCKSCREEN→GONE transition fades the lock
  screen, so it waits until the layer has nearly left; the stock 0.3 exit would end the slide under the
  finger. Home's window fades in over the last 5 %.
- Underneath: a view below the keyguard root in the shade window draws Taku Home's own background
  (`feed/home/wallpaper.jpg` from `org.agentos.agent`, centre-cropped as Home draws it; fallback the
  Taku default lock wallpaper, the same picture). It is visible only while the layer is lifted.
- Liquid Glass edge: while lifted, the root clips to a rounded rectangle with the frame's 48 dp corners.
  The 176 dp bottom band, already blurred and refracted (4.1), shows up to 30 % of the background
  underneath at its place on screen, through the same blur and edge refraction; it ramps in over the
  first 176 dp of lift. A 1.5 dp white rim, up to 55 %, runs along the rounded bottom edge.
- With a PIN, pattern or password, the stock swipe to the bouncer is unchanged.

## 5. Agent interfaces (AGENTS.md)

| Setting / state | Interface |
| --- | --- |
| Clock face | `settings get/put secure lock_screen_custom_clock_face` |
| Face unlock stays on lock screen | `settings get/put secure face_unlock_dismisses_keyguard` |
| Lock-screen notification policy (stock) | `settings ... secure lock_screen_show_notifications`, `lock_screen_allow_private_notifications`, `lock_screen_show_silent_notifications` |
| Lock-screen state | `cmd statusbar lockscreen state` (`expanded`, `expansion` 0…1, `clockSize`) |
| Expand / collapse the notifications (the drag) | `cmd statusbar lockscreen expand`, `collapse` (error `KEYGUARD_NOT_SHOWING`) |
| Unlock screen (bouncer) style | `cmd statusbar lockscreen state` → `bouncer {visible, styled, input:"pin"\|"pattern"\|"password"\|null, glassControls, wallpaper}`; the input follows `locksettings` (`locksettings set-pin`, `set-pattern`, `set-password`) |
| Island activities on the lock screen | `cmd statusbar lockscreen state` → `island {key, redacted, card, capsule, cardView}`; `cmd statusbar island state` → `presentation.surface`, `presentation.lockScreen`; setting `cmd statusbar island setLockScreen 0\|1` (`settings get global taku_island_lock_screen`) |
| Lock status in the island | `cmd statusbar lockscreen state` → `lockStatus {status, visible}`; after unlock `cmd statusbar island state` → `presentation.lockStatus`, `lockStatusInCapsule` |
| AI work in the island and edge glow | `cmd statusbar lockscreen state` → `aiWorking {keys, island, capsule, edgeGlow, edgeGlowLevel}`; the island activity in `cmd statusbar island list` / `get taku:ai:working` (source `taku-ai`); read-only, follows `cmd statusbar lockscreen ai` runs; no setting of its own |
| Unlock slide | `cmd statusbar lockscreen state` → `unlockSlide {enabled, progress}`; the swipe itself is `input motionevent DOWN\|MOVE\|UP` from the bottom edge; no setting |
| Lock wallpaper and instant wake | `cmd statusbar lockscreen state` → `wallpaper {source:"lock"\|"shared"\|"default"\|"live"\|null, opacity}`; `getprop ro.config.lock_wallpaper`; `dumpsys wallpaper`. Setting a wallpaper: no stock shell command (the wallpaper picker, or an app with `SET_WALLPAPER` and `WallpaperManager.FLAG_LOCK`). Instant wake is fixed, no setting |
| Cards, open, dismiss, buttons, Taku | `cmd statusbar lockscreen notifications`, `open KEY`, `dismiss KEY`, `action KEY INDEX` (an AI button runs the AI exactly as its tap and `ai run KEY INDEX`, answering with `runs`; a RemoteInput action is never sent here: `INVALID_ACTION`), `taku` |
| Shortcuts | `cmd statusbar lockscreen shortcuts [list]`, `set SLOT SHORTCUT`, `clear SLOT` |
| "Open app" target | `cmd statusbar lockscreen shortcuts app [COMPONENT|default]`; stored in `settings get secure taku_lockscreen_open_app` |

The command and the cards share `TakuLockscreenNotifications`: the same list, the same checks and the
same stock paths. Errors are `KEYGUARD_NOT_SHOWING`, `LOCKED`, `NOT_FOUND`, `NOT_READY`,
`NOT_CLICKABLE`, `NOT_DISMISSABLE`, `INVALID_ACTION`, `CANCELED`, `TAKU_UNAVAILABLE`, `TIMEOUT` and
`USAGE`. Shortcut commands add `DISABLED_BY_POLICY`, `INVALID_SLOT`, `INVALID_SHORTCUT`,
`SHORTCUT_UNAVAILABLE`, `INVALID_COMPONENT`, `NOT_LAUNCHABLE` and `WRITE_FAILED`.
All commands are documented in the preinstalled agent documentation and are verified on an isolated
emulator.

## 6. First unlock after reboot

What the pinned sources do (phase 4 review):

- After a reboot, biometrics stay unavailable until the first credential entry. So the first unlock is
  always the PIN, password or pattern bouncer. Bouncer success dismisses the keyguard directly; there is
  no intermediate authenticated lock screen.
- Before CE unlock, the HOME activity is Settings' `FallbackHome`, a translucent window over the
  wallpaper. It already registers for `ACTION_USER_UNLOCKED` and finishes as soon as a real HOME
  resolves. It only polls (every 500 ms) while no other HOME exists (`FallbackHome.java`,
  `maybeFinish`). Taku's home policy (`image/home`) resolves MAIN/HOME to Taku Home immediately for an
  unlocked user, so FallbackHome finishes on the unlock broadcast. Its "finishing boot" text only
  appears when it stays resumed for `config_progressTimeoutFallbackHome`, which does not happen when
  HOME resolves.
- Taku Home's `HomeRoleReceiver` already handles `USER_UNLOCKED`, so the Taku process starts at the
  same moment, and the HOME launch that follows FallbackHome's finish starts it at the latest.
- Unlock animation: `KeyguardUnlockAnimationController` plays Launcher3's in-window icon animation only
  when the activity underneath is Launcher3's registered class (`isSupportedLauncherUnderneath`).
  Otherwise it plays the standard canned or swipe-driven animation of the surface behind. Taku Home
  gets that animation like any app, on the first and every later unlock.

Result: the first unlock already lands on Taku Home, with no Taku-specific patch to Settings or
Quickstep. The earlier plan items (FallbackHome theming, finish-on-unlock, process warm-up, launcher
unlock hook) are either upstream behaviour already or unnecessary. A direct-boot-aware Taku Home shell
stays out of scope. Phase 4 therefore ships the measurement instead:
`system/lockscreen/device-tests/acceptance.py SERIAL --first-unlock` sets a temporary PIN, reboots,
checks the locked state (tall clock, no cards, Taku refused), enters the PIN, records the time until
Taku Home is the resumed activity, and removes the PIN. If that time or the hop looks wrong on the
emulator, revisit FallbackHome with that evidence.

## 7. Phases

1. **Frame**: Taku blueprint; background and bottom bar; date; clock; Flashlight / Camera defaults and
   styling; kept authentication sections; locked vs authenticated state plumbing; default lock wallpaper;
   patch tooling and host type checks.
2. **Notification cards and Taku button** in the authenticated state; compact clock on authentication;
   `cmd statusbar lockscreen` for state, cards and the Taku entry.
3. **Shortcut customisation**: Taku "Open app" shortcut with its chooser; `cmd statusbar lockscreen
   shortcuts`.
4. **First unlock and unlock animation** (section 6): reviewed against the pinned sources; already
   lands on Taku Home with the standard unlock animation. Delivered as the emulator acceptance suite.
5. Later: status chips / widgets, media, wallpaper choice, Dynamic Island on the lock screen.

## 8. Verification

Host: `system/lockscreen/typecheck.py`, patch apply/verify tests. Platform: SystemUI build at the pinned
revision; emulator (`image/emulator`) and Pixel 9 runs recorded separately. Authentication matrix:

| Method | Cases |
| --- | --- |
| PIN / pattern / password | success, wrong entry, lockout timer |
| Face | success (stays on lock screen), not recognised → bouncer, lockout → bouncer |
| Fingerprint | success → Home, failure message, lockout |
| Other | emergency call, first unlock after reboot, Smart Lock, notification tap locked / authenticated |

## 9. Open items

- Pixel 9 UDFPS sensor position (runtime value; check with `dumpsys fingerprint`); deferred. The Taku
  button and the stock fingerprint icon are placed independently until then.
- Lock status in the island (4.8): not yet run on an emulator or device. Check the capsule position
  against the camera, the shackle animation, the hand-over to the status bar on unlock, and TalkBack
  on the hidden stock padlock.
- Launch animation on a card tap starts from the hidden stock row, not the card. Check it on the
  emulator.
- Later card features from the design: "Relevant" badge, Taku reply and "Add to tasks" buttons, rich
  cards (`979:835` map), status chips, the reply composer and the Taku suggestion sheet (`979:746`).
