# Lock screen and notifications

Use the [shell helpers and access rules](../SKILL.md) for these commands.

## Native notifications access

Use `taku_phone.notifications` for active Android notifications and notification buttons, or the
trusted on-device provider `content://org.agentos.assistant.notifications`. Read this interface
instead of scrolling or screenshotting the notification shade. Both read the framework's live
`StatusBarNotification` objects through `NotificationAccessService`; there is no notification
history database. This does not change lock-screen policy or the Notification AI actions below.

Tool actions and provider `call` methods are `status`, `list`, `get`, `dismiss`, `act`, `reply`.
The tool uses an `action` field; the CLI uses `--method` and omits `action` from its JSON.

```sh
N=content://org.agentos.assistant.notifications
content call --user 0 --uri "$N" --method status
content call --user 0 --uri "$N" --method list --arg '{"limit":20,"offset":0}'
content call --user 0 --uri "$N" --method list --arg '{"packageName":"com.example.chat","query":"Alice","includeOngoing":true,"includeGroupSummary":false,"clearableOnly":false}'
content call --user 0 --uri "$N" --method get --arg '{"key":"KEY_FROM_LIST"}'
# Mutations (`dismiss`, `act`, `reply`) require a live, single-use UI confirmation voucher bound to
# the exact opaque handle, generation, action and reply text. Direct CLI calls cannot bypass
# approval and fail with NOTIFICATIONS_CONFIRMATION_REQUIRED; use `taku_phone.notifications`.
```

Check `Bundle.result`: success is `{ok:true,result:{...}}`; errors are
`{ok:false,code,message}`. Use the current Android user in place of `0` where applicable.
Every provider entry (including query/getType/insert/update/delete) checks the caller first:
root/system/shell UIDs 0/1000/2000 and platform-signed components only. Ordinary apps receive
`SecurityException: NOTIFICATIONS_PERMISSION_DENIED`, even with App Permission Center grants.
Only `call` performs operations; no URI grants are supported.

`status` returns `{listenerGranted,listenerConnected,activeCount}`. `activeCount` is **null**
when the source is unavailable, never a fabricated zero. A granted-but-disconnected listener
requests a rebind; retry the read after connection. After unlock the system-UID TaskBroker grants default access to
`org.agentos.assistant/.NotificationAccessService` for user 0, with bounded backoff retries if the notification service is briefly unavailable at startup. It reads back Android’s grant before writing
`/data/local/agentos/private/.notification-listener-initialized`, so manual revocation in Settings
persists across subsequent reboots. A failed grant leaves the marker absent. Check the
`TakuNotifications` log tag for initialization errors. Android user choices take priority.
Reads and writes fail with `NOTIFICATION_ACCESS_DISABLED` if permission is off, or
`NOTIFICATION_LISTENER_DISCONNECTED` if it has not bound. Neither error means no notifications.

`list` accepts optional exact `packageName`, case-insensitive `query` (at most 256 characters),
`includeOngoing` (default true), `includeGroupSummary` (default false), `clearableOnly`
(default false), `limit` (1..50, default 20), and `offset` (nonnegative, default 0).
It returns `{items,total,nextOffset}` for the filtered set, newest `postTimeMs` first with
`key` as the tie-break; `nextOffset:null` ends paging. Notifications can change between pages.
Each active notification is assigned an irreversible random opaque handle (`key`, e.g. `n_<32hex>`)
and a monotonically increasing `generation` that increments on every post or in-place update.
`get` requires the exact opaque `key` from a read and returns the item directly.
An expired/dismissed handle is `NOTIFICATION_NOT_FOUND`; never guess another handle.

Items contain `key`, `generation`, `packageName`, `appName`, `id`, `postTimeMs`, `ongoing`,
`clearable`, `groupSummary`, `title`, `text`, `subText`, `conversationTitle`, `messages`,
`otpRedacted`, and `actions`, plus `tag`, `category`, `channelId`, and `groupKey` for non-redacted
notifications. `text` prefers expanded big text when available.
Messages are `{sender,text,timeMs}` from the active notification's messaging-style snapshot,
including embedded historic messages. Actions are `{index,title,hasReply,replyLabel,isAiAction}`;
use their explicit `index`, not a guessed position. Multiple input labels are joined with newlines.
Custom RemoteViews, attachments, delivery receipts and removed notifications are unavailable.
The listener reflects what Android exposes, not hidden upstream app data.

OTP, credential-like, `Notification.VISIBILITY_SECRET`, and locked `Notification.VISIBILITY_PRIVATE`
(without `publicVersion`, or when lockscreen display is disabled or lock state is unknown)
notifications have `otpRedacted:true`. While locked, a `VISIBILITY_PRIVATE` notification with a
`publicVersion` projects only `publicVersion` (still OTP-filtered), strips `tag`/`channelId`/`groupKey`,
and exposes no private actions. The record constructor discards **all** content and strips
app-controlled `tag`, `category`, `channelId`, and `groupKey` (omitted from JSON) before
filtering/searching/serialization: `title`, `text`, `subText`, `conversationTitle` are empty and
`messages`/`actions` are empty lists. Because `key` is an irreversible opaque handle, raw framework
keys and `tag` fragments never leak through metadata. The shared `OneTimeCodeFilter` checks title,
text, big text, subtext, conversation title, ticker, every messaging sender/text, action titles,
every RemoteInput label, and raw framework key / `tag` / `channelId` / `groupKey`. Expanded/inbox
text, reply history and input choices are checked too, including code words and tokens split across
fields. A redacted notification can match `query` **only** by `packageName` or `appName`: no text,
action, tag or key search oracle. Do not try other shell/UI paths to recover that content. A
redacted notification can still be dismissed if clearable; its approval card shows a redacted notice.

Every tool `dismiss`, `act` and `reply` requires a live, single-use UI confirmation voucher in
**both full and ask modes**, and is blocked in read-only conversations. Raw CLI calls cannot bypass
approval and fail with `NOTIFICATIONS_CONFIRMATION_REQUIRED`. Do not call `confirm_action` separately.
Before showing the card, the bridge calls the provider's internal `resolve_action` with
`{action,key,actionIndex?,text?}`. It validates the current notification and returns authoritative
`key,generation,packageName,appName,title,otpRedacted,clearable,actionIndex,actionTitle,hasReply,isAiAction`.
The card shows the app, notification title (or redacted notice), exact button label and, for
reply, the full reply text. The exact operation, opaque handle, `generation`, `actionIndex`,
`actionTitle`, and reply text are frozen and cryptographically bound (SHA-256) to the UI voucher.
If the notification updates or changes actions while waiting for approval, execution fails with
`NOTIFICATION_CHANGED` instead of firing a swapped PendingIntent; if it disappears, it fails with
`NOTIFICATION_NOT_FOUND`.

Group summaries cannot be dismissed with the single-item action, even if Android marks them clearable.
Only an action with `textReplyable:true` accepts free text. It must have one unambiguous free-form input.
Choice-only and attachment fields do not receive the reply.

`dismiss` requires a clearable notification, calls `cancelNotification(rawKey)`, and checks removal
for at most about 1.5 seconds. `{key,generation,dismissed:true,verified:false}` means the cancellation was
requested but removal was not confirmed; re-read rather than claiming success or retrying blindly.
`act` requires an action with a PendingIntent and no RemoteInput, returning
`{key,generation,actionIndex,actionTitle,invoked:true}`. `reply` requires a RemoteInput action and nonblank
`text` of at most 1000 UTF-16 characters, without NUL, format controls or unpaired surrogates;
it preserves the entire supplied text, adds RemoteInput results and sends the PendingIntent.
It returns `{key,generation,actionIndex,actionTitle,replied:true}`. These receipts confirm invocation only,
not app/server delivery. Never automatically repeat an action or reply after an uncertain result.
`isAiAction:true` identifies `org.agentos.taku.AGENT_PROMPT` actions: use the existing
[Notification AI actions](#notification-ai-actions) interface; both act and reply reject them.

Errors: `NOTIFICATION_NOT_FOUND`, `NOTIFICATION_CHANGED`, `NOTIFICATION_NOT_CLEARABLE`,
`NOTIFICATION_OTP_REDACTED`, `INVALID_ACTION_INDEX`, `ACTION_IS_AI_ACTION`, `ACTION_REQUIRES_REPLY`
(use reply), `ACTION_NOT_REPLYABLE` (also for attachment-only inputs), `ACTION_NOT_INVOCABLE`
(no PendingIntent), `ACTION_CANCELED`, `INVALID_KEY`, `INVALID_REPLY_TEXT`, `INVALID_LIMIT`,
`INVALID_OFFSET`, `INVALID_ARGUMENT`, `INVALID_JSON`, `REQUEST_TOO_LARGE`,
`RESULT_TOO_LARGE_NARROW_QUERY`, `NOTIFICATIONS_ACTION_UNSUPPORTED`,
`NOTIFICATIONS_PERMISSION_DENIED`, `NOTIFICATIONS_PROVIDER_ERROR`,
`NOTIFICATIONS_PROVIDER_UNAVAILABLE`, `NOTIFICATIONS_CONFIRMATION_REQUIRED`, and
`TOO_LARGE_TO_CONFIRM` (the complete card content cannot fit; nothing executed), plus the two
listener access errors above. Read the current state after a stale-key, changed-notification, or
canceled-action error; do not infer that the requested action ran.

## Lock screen

The lock screen is SystemUI's keyguard with Taku's layout. It reads the same stock Android settings
as Settings and the wallpaper picker. There is no separate Taku store for it. Values are per user, so add
`--user N` for another user.

```sh
# Clock face. Unset or unknown means the Taku clock ("TAKU"). "DEFAULT" is the stock Android clock.
settings get secure lock_screen_custom_clock_face
settings put secure lock_screen_custom_clock_face '{"clockId":"TAKU"}'
settings put secure lock_screen_custom_clock_face '{"clockId":"DEFAULT"}'
# Clock height morph follows the standard animation scale (0 disables motion).
# Read before changing, and restore the previous value after testing.
settings get global animator_duration_scale
settings put global animator_duration_scale 0
# Face unlock: 0 or unset (the Taku default) keeps the user on the lock screen after a face match,
# showing the unlocked layout. 1 goes straight to the app or Home.
settings get secure face_unlock_dismisses_keyguard
settings put secure face_unlock_dismisses_keyguard 0
# Stock notification policy. It applies only after authentication, because Taku hides every
# notification until the user authenticates. That rule is fixed and has no setting.
settings get secure lock_screen_show_notifications
settings get secure lock_screen_allow_private_notifications
settings get secure lock_screen_show_silent_notifications
# The default lock wallpaper shipped in the image. It is read-only. A wallpaper the user sets replaces it.
getprop ro.config.lock_wallpaper
# Which wallpapers the user set (lock screen and system), as WallpaperManagerService keeps them.
dumpsys wallpaper
```

The lock screen has its own wallpaper, independent of Taku Home's background. Taku Home draws its
own built-in picture and does not follow the system wallpaper. The lock screen shows, in order:
a wallpaper set for the lock screen only (`source:"lock"`), a static wallpaper set for Home and lock
screen together (`source:"shared"`), otherwise the Taku default from `ro.config.lock_wallpaper`
(`source:"default"`). A live wallpaper is not covered (`source:"live"`). The Taku blur and dark gradient
are drawn over every source. Read it from `cmd statusbar lockscreen state` → `wallpaper`. The user
picks a lock-screen-only wallpaper in the wallpaper picker ("Lock screen"). There is no stock shell
command that sets a wallpaper; an app needs `android.permission.SET_WALLPAPER` and
`WallpaperManager.setStream(..., WallpaperManager.FLAG_LOCK)`.

Waking the screen shows the lock screen at once with its wallpaper: there is no black screen and no
glow spreading from the power button. Going to sleep still fades to the always-on display. This is
fixed and has no setting.

The bottom shortcuts default to Flashlight (`bottom_start`) and Camera (`bottom_end`), with no setup.
A slot the user never changed shows its default; once changed (even to empty), the user's choice is
kept. Stock availability still applies: Flashlight is hidden on a device without a torch, and Camera
without a camera or when device policy disables it (`enabled:false` in `shortcuts`). They are
SystemUI quick affordances. The user changes them by long-pressing the lock screen, then choosing
Customize and Shortcuts. Agents use `cmd statusbar lockscreen shortcuts`, which reaches the same
selection store with the picker's rules. The picker's own provider
(`content://com.android.systemui.customization`) needs `CUSTOMIZE_SYSTEM_UI`, which the shell does
not hold.

```sh
cmd statusbar lockscreen shortcuts
# {ok, enabled, slots:[{id, maxSelected, selected:[SHORTCUT]}],
#  shortcuts:[{id, name, enabled, explanation}], openApp:{component, label, isDefault}}
# enabled:false means device policy disabled lock-screen shortcuts.
cmd statusbar lockscreen shortcuts set bottom_start taku_open_app   # SHORTCUT from shortcuts[].id
cmd statusbar lockscreen shortcuts clear bottom_end                 # empty slot (clearing twice is ok)
cmd statusbar lockscreen shortcuts app                              # current "Open app" target
cmd statusbar lockscreen shortcuts app com.example/.MainActivity    # a launcher activity of this user
cmd statusbar lockscreen shortcuts app default                      # back to Taku
```

Built-in IDs include `flashlight`, `camera`, `video_camera`, `do_not_disturb`, `mute`, `qr_code_scanner`,
`wallet` and `home`. Always take the IDs from `shortcuts`, because availability depends on the device.
`taku_open_app` ("Open app") opens one chosen app, Taku by default. The target is stored in
`settings get secure taku_lockscreen_open_app`. Change it with the command, which validates it; a
target that is missing or no longer launchable falls back to Taku. An app that cannot show over the
lock screen asks for authentication first. The picker's configure button for "Open app" opens the same
chooser.

Shortcut errors:
- `DISABLED_BY_POLICY`: device policy disabled lock-screen shortcuts.
- `INVALID_SLOT`, `INVALID_SHORTCUT`, `INVALID_COMPONENT`: the ID or component is wrong.
- `SHORTCUT_UNAVAILABLE`: the shortcut's `enabled` is false; its `explanation` says why.
- `NOT_LAUNCHABLE`: the component is not an enabled launcher activity of this user.
- `WRITE_FAILED`: the change could not be stored.

Unlocking always goes through the user's own PIN, pattern, password, face or fingerprint. An Agent
cannot bypass or perform authentication.

After the user authenticates, the lock screen shows the compact clock, one card per notification
(newest first) and the Taku button. While it is locked, it shows only the date, the tall clock and
the shortcuts. `cmd statusbar lockscreen` reads and operates the same cards. It uses the same list,
checks and stock SystemUI paths as a tap, a swipe or a button press. Every reply is one JSON line.
`ok:false,error:CODE` is a failure.

```sh
cmd statusbar lockscreen state
# {ok, state:{keyguardShowing, authenticated, dozing, available, notificationCount,
#  clockSize:"large"|"small", expanded, expansion, lockStatus:{status:"locked"|"unlocked"|null, visible}}}
# expanded/expansion (0…1) = the notifications pulled open; clockSize follows it: large (tall clock)
#  while collapsed, which is how the lock screen always appears, small (compact) while open.
#  Authentication does not change the layout, only what content shows.
cmd statusbar lockscreen expand                # the user's drag up: compact clock, full list
cmd statusbar lockscreen collapse              # drag down: tall clock, newest item above the shortcuts
# available = keyguardShowing && authenticated: only then are cards and Taku shown or operable.
# lockStatus = the padlock in the Dynamic Island at the camera: closed while locked, open for 1.5 s
#  after the user authenticates, then null. visible = the lock screen is drawing it now (false under
#  the shade, while dozing, and after an unlock that left the lock screen, where the status-bar
#  island shows it: `cmd statusbar island state` → presentation.lockStatus). A lock screen that
#  needs no authentication has no padlock. Read-only: it follows the real lock state.
# island:{key, redacted:"none"|"glyph"|null, card, capsule, cardView} = the Dynamic Island activity
#  the lock screen shows (also while locked), the key of its pinned card, and the capsule and card
#  as drawn (null when not drawn). Operate it with `cmd statusbar island ...` (taku-island skill).
#  Its notifications (capsule and pinned card) are not listed by `lockscreen notifications`.
# aiWorking:{keys, island:"taku:ai:working"|null, capsule:"Drafting a reply…"|"Taku is working…"|null,
#  edgeGlow, edgeGlowLevel} = what the lock screen shows while an AI shortcut runs (`lockscreen ai`).
#  keys = cards whose run is working. island = the Dynamic Island activity for that work while it is
#  published: an ordinary island activity (source "taku-ai", tier 3: above every app activity, below
#  calls, alarms and recording), in `cmd statusbar island list` / `get taku:ai:working` (taku-island
#  skill). It is the island's selection while it lasts, so island.key is "taku:ai:working" too, unless
#  the user or an Agent moved on with `next` or hid it with `dismiss`.
#  capsule = its text while the lock screen's capsule draws it: the thinking loader in the disc (the
#  padlock while locked: island.capsule.disc "lock", else "working") and this text in the pill
#  ("Drafting a reply…" when every working run is a reply, else "Taku is working…"; Chinese UI:
#  正在起草回复… / Taku 正在处理…). It has no card: a card already pinned stays (island.card is then
#  another key), and a tap on the capsule does nothing (`island tap|expand` answer no_card). It exists
#  only while the keyguard shows; the status-bar island never shows it. edgeGlow = the multicolour glow
#  around the screen edges (Taku Home's agent working glow) is shown; edgeGlowLevel = its fade, 0…1 (it
#  fades out after the run is ready, failed or cancelled; still, not flowing, when the animator duration
#  scale is 0); it needs the lock screen without the shade and not dozing. Read-only: they follow the
#  runs; `lockscreen ai run|cancel` start and stop them.
# bouncer:{visible, styled, input:"pin"|"pattern"|"password"|null, glassControls, wallpaper, pin} = the
#  unlock screen (PIN/pattern/password) in the Taku style. Which input shows follows the device's
#  screen lock (`locksettings`). Read-only; an Agent cannot enter the credential.
#  pin:{length, entered} (PIN screen only, else null): length = dots shown, the PIN's length, null when
#  Android has not stored it; entered = digits typed. With a known length the PIN is checked as soon as
#  the last digit is typed (there is no enter key); a wrong PIN clears entered back to 0.
# wallpaper:{source:"lock"|"shared"|"default"|"live"|null, opacity} = where the lock screen's picture
#  comes from (null before it loads) and the layer's opacity: 1 from the moment the screen wakes,
#  0 on the always-on display. Read-only.
# unlockSlide:{enabled, progress} = the swipe-up unlock. enabled = the next swipe up lifts the lock
#  screen as one layer over Taku Home's background: the lock screen is showing, needs no
#  authentication, is not covered by another app (camera, call), the unlock screen is not showing,
#  the shade and quick settings are closed, and the lock screen has come fully to rest since it last
#  was not eligible (after waking, or returning from Home, the shade or another app). enabled is
#  false in all other cases, including after the unlock; progress is then 0. progress 0 at rest …
#  1 lifted away. With a PIN, pattern or password, the swipe shows the unlock screen instead.
#  Read-only; there is no command that unlocks. `input motionevent DOWN|MOVE|UP X Y` from the bottom
#  edge performs the user's swipe.
cmd statusbar lockscreen notifications
# {ok, state, notifications:[{key, package, app, title, text, context, when, conversation,
#  sensitive, dismissable, clickable, expandable, expanded, layout:"compact"|"expanded",
#  style:"bigText"|"bigPicture"|"inbox"|"messaging"|"media"|"call"|"progress"|"custom"|"actions"|null,
#  actions:[{index, title}]}]}
# Cards show compact; expandable = the app defined an expanded form (its notification template, its own
#  expanded layout, or buttons), named by style. layout/expanded = what the card shows now.
# Empty while locked. A sensitive card carries the app's public version or only the app name.
#  groups:[{key, package, app, count, stackVisible, hidden, expanded, keys:[KEY]}] = the cards as the
#  lock screen shows them: one group per app (package and user), ordered by newest notification, at most
#  10 newest each (older ones stay in the shade and the app). Collapsed, a group shows stackVisible
#  cards as a stack (3; 5 for the top group) and "+hidden"; opening or dismissing the front card
#  brings the next one forward. `notifications` lists every card, also those past a group's 10.
cmd statusbar lockscreen ai                     # {ok, menu:[{key, index, label, package}], menuOpen, runs:[...]}
# menu = the AI shortcuts the Taku button offers: AI actions apps put on their notification buttons
#  (docs/notification-agent-actions.md), exact titles, newest card first, one per card, at most 4, from
#  apps holding `taku.agent.invoke` or not decided by the user yet (permissions `check` by mode:deny,
#  mode:manual, auto:manual_only or manual:unset; the lock screen asks first). Left out: apps
#  the user turned off in App permissions, or declined on a card since the screen came on. No Taku-made
#  shortcut, no ranking. Empty menu: the button opens Taku.
# runs:[{key, index, label, result:"reply"|"show"|"task", state:"working"|"ready"|"failed"|"consent",
#  text, error, reason, needs:["scope","ai"], permissionMode}]
# state "consent": a centred alert asks "Allow APP to use AI actions with Taku AI?" (Don't allow / Allow);
#  the card waits. `ai` shows it as consentDialog:{visible, key}.
#  needs: "scope" = the app's taku.agent.invoke, "ai" = the Taku System Assistant switch in Taku AI.
#  permissionMode = the App Permission Center mode, informational: Allow never changes it (in "deny"
#  the user's Allow grants only that app's taku.agent.invoke, the one exception Block mode honours).
cmd statusbar lockscreen ai run 'KEY' INDEX      # a chip or the card's AI button: opens the card, runs the app's prompt
cmd statusbar lockscreen ai tone 'KEY' shorter  # rewrite a ready reply draft: shorter | warmer | cooler
cmd statusbar lockscreen ai send 'KEY' [TEXT]   # "Send reply": the draft (or TEXT) through the app's reply action
cmd statusbar lockscreen ai cancel 'KEY'        # Cancel / Close: stops the run, drops its text
cmd statusbar lockscreen ai consent 'KEY' allow # Allow on a "consent" run: grants needs as an Agent, then reruns
cmd statusbar lockscreen ai consent 'KEY' deny  # Don't allow: ends the run, grants nothing
# An Agent's Allow follows the App Permission Center's Agent rules: in Block or manual mode the scope
#  is the user's (the run returns to "consent" with error USER_ONLY; ask the user to tap Allow). Poll `ai`.
# Errors: NOT_FOUND, NOT_AI_ACTION, NOT_READY, NO_CONSENT_PENDING, INVALID_TONE, INVALID_TEXT,
#  NOTIFICATION_CHANGED (the app reused the card's key for other content: the run and draft ended; run again),
#  INVALID_ACTION, CANCELED, KEYGUARD_NOT_SHOWING, LOCKED; a run that fails carries the assistant's code
#  (NOT_PERMITTED, AGENT_UNAVAILABLE + reason paused|no_model|unavailable, BUSY, TIMEOUT, consent
#  errors...). Runs and drafts are dropped when the screen turns off.
cmd statusbar lockscreen card 'KEY' expand      # a long press: the app's expanded form (NOT_EXPANDABLE if none)
cmd statusbar lockscreen card 'KEY' collapse    # a second long press
cmd statusbar lockscreen group 'GROUP' expand   # a tap on the stack: the group as a column (opens the list)
cmd statusbar lockscreen group 'GROUP' collapse # "Collapse"; errors NOT_FOUND, KEYGUARD_NOT_SHOWING
cmd statusbar lockscreen open 'KEY'            # tap: opens the notification and leaves the lock screen
cmd statusbar lockscreen dismiss 'KEY'         # swipe: only when dismissable is true
cmd statusbar lockscreen action 'KEY' INDEX    # a card button; INDEX from actions[].index. An AI button
#  (the app's AI action) does what its tap does: it runs the AI exactly as `ai run KEY INDEX` and answers
#  like it ({ok, runs:[...]}); an AI reply is sent only by `ai send`.
cmd statusbar lockscreen taku                  # Taku button: leaves the lock screen, opens Taku
```

Take KEY and INDEX from `notifications`. Never build keys yourself. Only the listed buttons are
accepted. Contextual actions are not exposed here, and a reply (RemoteInput) action is never sent by
`action` (`INVALID_ACTION`): an AI reply goes out only through `ai send`. Errors:
- `KEYGUARD_NOT_SHOWING`: the phone is already unlocked. Use the normal notification and app paths.
- `LOCKED`: the user has not authenticated.
- `NOT_FOUND`: the key or index is no longer listed; re-read `notifications`.
- `NOT_READY`: the notification is still loading; retry.
- `NOT_CLICKABLE`: the notification has no intent to open.
- `NOT_DISMISSABLE`, `INVALID_ACTION`, `CANCELED`: the app refused, or the intent is gone.
- `TAKU_UNAVAILABLE`, `USAGE`: Taku is not installed, or the arguments are wrong.
- `TIMEOUT`: SystemUI's main thread did not answer within 5 s; read `state` again before retrying.

`open`, `taku` and buttons that start an activity leave the lock screen like the matching tap, so
only run them when the user asked. If SystemUI could not register the `lockscreen` name, the same commands are under
`cmd statusbar taku-lockscreen`.

AI actions on notification buttons run through [Notification AI actions](#notification-ai-actions).

## Notification AI actions

An app marks a notification button as an AI action with `Notification.Action` extras
`org.agentos.taku.AGENT_PROMPT` (required, at most 4,000 characters), `org.agentos.taku.AGENT_DATA`
(optional JSON text, at most 16,000) and `org.agentos.taku.AGENT_RESULT` (`reply`, `show` default, or
`task`, which acts like `show`). The lock screen runs it through the provider below; the Agent and
shell can call the same methods. Full contract: `docs/notification-agent-actions.md` in the source tree.

A run is one text-only answer, without tools, from the assistant's Taku AI text route (scene
`org.agentos.assistant.text`, "App text processing"). It opens no Activity, takes no action, and keeps
its result in memory for 10 minutes only (never in receipts, task files or logs). The app's prompt is
framed as a request from that app and the notification as data. `reply` returns only the reply text in
the conversation's language; `show`/`task` return at most about 120 words.

```sh
U=content://org.agentos.assistant.agent-actions
# uid/package = the POSTING app (cmd package list packages -U PACKAGE). The shell's own identity
# (2000, com.android.shell) needs no grant, which tests the model route.
taku_call "$U" run '{"uid":2000,"package":"com.android.shell","notificationKey":"test","label":"Summarize","prompt":"Summarize this message in one sentence","data":null,"result":"show","notification":{"app":"Shell","title":"Ana","text":"The meeting moved to 3 pm in room B.","conversation":null,"messages":[{"sender":"Ana","text":"Bring the slides."}]}}'
# {ok:true,id}. Poll until state is not running:
taku_call "$U" status '{"id":"RUN_ID"}'
# {ok,id,state:"running"|"done"|"failed"|"canceled",result:TEXT|null,error:CODE|null}
# Only a done run in reply mode; tone shorter|warmer|cooler; draft = current (possibly edited) text:
taku_call "$U" rewrite '{"id":"RUN_ID","tone":"shorter","draft":"Sure, see you at 7 in room B!"}'
# Stop waiting for a run or discard its result (always ok; the run reads canceled). A canceled run stops
# counting toward the 2 at once, but its model call runs on (up to 60 s, answer dropped) and holds a System
# AI slot: a retry meanwhile may end with run error BUSY. Retry after a short wait if so.
taku_call "$U" cancel '{"id":"RUN_ID"}'
# Grant what CONSENT_REQUIRED named (only what is still missing). "from" defaults to "agent"; only
# SystemUI relaying the user's tap counts as "user". {ok,granted:["scope","ai"],origin:"agent"}
taku_call "$U" consent '{"uid":10123,"package":"com.example.chat","grant":["scope","ai"]}'
```

Callers: UID 0/1000/2000 and platform-signed components (SystemUI); others get
`CALLER_NOT_ALLOWED`. The posting app needs App Permission Center `taku.agent.invoke` (default deny,
never auto-granted, open in YOLO; platform-signed apps pass). Enable the model route with Taku AI on,
`manageSystemAi` `setApp` `{"app":"org.agentos.assistant","enabled":true}` (see Taku system AI
settings) and a group bound to `org.agentos.assistant.text`. At most 2 runs at a time.

`run` order: arguments, `PACKAGE_MISMATCH`, `USER_LOCKED`, `AGENT_UNAVAILABLE` with `reason`
(`paused` = Taku AI paused, `no_model` = nothing bound to App text processing, `unavailable` = System AI
unreachable or the model unusable; none of these is consent), `NOT_PERMITTED` (no scope and the
App Permission Center cannot grant this app), then `CONSENT_REQUIRED`
`{"needs":["scope","ai"],"app":LABEL,"permissionMode":"deny"|"manual"|"auto"|"yolo"}` (`scope` = the
app's `taku.agent.invoke`, `ai` = the assistant's Taku AI switch), then `BUSY`. On the lock screen the
lock screen asks the user in a centred alert (Allow / Don't allow) and its Allow calls `consent` as the user. `consent` writes
`scope` with the App Permission Center's own `setScope` for that app only (the App permissions
switch; the mode never changes: in `deny` mode it is the one per-app exception Block honours, and
other apps' stored grants stay inactive), and `ai` with `manageSystemAi setApp`. As an Agent it follows the
center's Agent rules: `scope` in `deny` or `manual` mode is `USER_ONLY` (nothing changes; ask the user
to tap Allow on the card); in `auto`/`yolo` it works like `$Q setScope`. Consent errors:
`USER_ONLY`, `NOT_PERMITTED`, `PACKAGE_MISMATCH`, `MANUAL_MODE_LOCKED`, `APP_NOT_FOUND`,
`PERMISSION_DENIED`, `CONSENT_FAILED`.

Errors (`{"ok":false,"error":CODE}`): `INVALID_ARGUMENT`, `UNKNOWN_METHOD`, `PROMPT_REQUIRED`,
`PROMPT_TOO_LONG`, `DATA_TOO_LARGE`, `INVALID_RESULT`, `PACKAGE_MISMATCH` (uid does not own package),
`CONSENT_REQUIRED` (above), `NOT_PERMITTED` (no `taku.agent.invoke`, not grantable), `USER_LOCKED`,
`AGENT_UNAVAILABLE` (with `reason`, above), `BUSY` (2 runs in flight, canceled ones excluded, or 4
model calls including canceled ones still waiting),
`NOT_FOUND` (unknown or expired id), rewrite `INVALID_TONE`, `DRAFT_REQUIRED`, `DRAFT_TOO_LONG`,
`NOT_REPLY`, `NOT_DONE`, and `OPERATION_FAILED`. A run's `error` is `AGENT_FAILED`, `TIMEOUT`,
`EMPTY_RESULT` or `BUSY` (System AI rate limited).

## Taku task notifications

Task updates use `(tag="task-<taskId>", id=1)` on channel `codex_tasks`; the former untagged
ID `42` is removed. Read them with `cmd notification list` or `dumpsys notification --noredact`.
Running tasks stay ongoing. Active proposals/approvals say "Taku needs your attention".
Completed, failed and cancelled tasks have dismissible terminal notices. Declined or expired
proposals, and proposals snoozed into the future, have no notice. Each tap addresses its exact
task via `taku-task:<taskId>`, opening its conversation or task detail.

Use the normal `events/proposals`, `events/snooze {taskId,delayMinutes}` and
`events/decline {taskId}` calls on `$D` for proposal lifecycle. Only the user confirms one, in Taku.
Confirm and decline refresh the same notification slot.
Use `events/snooze` to snooze a proposal. Collapsing a chat card leaves the proposal active. Older broker
versions do not broadcast snooze/decline/expiry; visible proposals are also reconciled with the
bus on a non-wakeup minute alarm (Android idle/batching can delay it). Snooze expiry is surfaced
by the broker and posts the same slot again. Broker lookup errors preserve existing notifications
for retry. Notification permission/channel settings can prevent display; they do not change tasks.
