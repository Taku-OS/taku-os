# Taku Home feed contract (`taku.feed-card/1`)

Google Calendar automatic reminders may carry `displayTimeZone` (IANA) and `eventStartMillis` (epoch milliseconds).
While the device zone differs, Home and `feed/list` show the local start when known and mark the previous summary
with its publication zone. The pin follows the local time. This temporary display preserves the original publication,
actions and project until the Feed agent republishes or the device returns to the previous zone.

The feed is one pipeline with replaceable sources:

```text
Memory reminders (`feed/publish`) ─┐
agent `content call … publish`     ├─► FeedCard (this contract) ─► FeedRepository ─► Compose shell + RN card body
future recommendation source      ─┘                                   ▲
                                          content://org.agentos.agent.home-feed (Agent)
```

The native shell (Kotlin + Compose, `org.agentos.agent.home`) owns the page, the
glass card surface, ordering, paging, pinning, removal, long-press, blur and
animation. The card **body** is AI-generatable UI: the NSH project named by
`ui.project` (see "Card bodies"). Pinned pills are rendered natively from `pin`.

Production registers no in-process sample source. An empty Feed shows an **Ask Taku**
invitation after loading succeeds, provided both the card list and pinned row are empty.
The native invitation uses the shared Figma card tokens and opens the text composer;
it is not a published FeedCard and never enters the database, event log, or pin/removal list.
`feed/list.emptyState` exposes its text and action descriptor from the same `FeedState`
as the GUI (otherwise `null`). Its action is `assistant/open {"mode":"text"}` on
`content://org.agentos.agent.home-assistant`; `assistant/get` reads back `entry:"text"`.
Loading failures keep their retry action (`feed/load-more`).
Sample JSON remains a rendering/test fixture only. Upgrade retires source-only
pins/removals and preserves published cards and their management state.

## FeedCard

```jsonc
{
  "schema": "taku.feed-card/1",
  "id": "slack-uiux-review",            // stable, ^[A-Za-z0-9._:-]{1,96}$
  "source": {
    "id": "sample",                      // which FeedSource produced it: sample | agent | recommendation | system
    "app": "Slack",                      // display name of the originating app/service
    "package": "com.Slack",              // optional Android package, used by open-app intents
    "icon": "asset:feed/slack/logo-slack-16.svg"
  },
  "layout": {
    "span": "full",                      // full (380dp) | half (two halves share one row, square)
    "surface": "card"                    // card: surface/900, radius 24, padding 12
                                         // control: surface/600, fully rounded, padding 4, height 64, as wide as its content
                                         // media: no glass and no padding; the body draws a photo (Cover)
  },
  "rank": 0.92,                          // higher first; ties keep source order
  "createdAt": 1793865600000,
  "expiresAt": null,                     // optional epoch ms; expired cards are dropped, see "Agent access"
  "pinned": false,                       // initial pin state requested by the source
  "summary": "Jack asked in #UIUX whether you can review the final mockups today.",
  "pin": {                               // compact representation used once pinned
    "label": "Jack",                     // ≤ 24 chars; may be omitted when "value" is set (weather: "23°")
    "detail": "Review mockups",          // optional ≤ 32 chars, second line
    "value": null,                       // optional display value: "23°", "8h21m", "4 min" (digits get display type)
    "icon": {"kind": "image", "src": "asset:feed/slack/avatar-jack.png", "shape": "circle"},
                                         // or {"kind": "pixel", "glyph": "car"} – see PixelGlyphs.kt
    "trailing": null                     // optional {"icon": "play", "actionId": "playPause"}
  },
  "glance": null,                       // optional data for native home widgets, e.g. weather
                                         // {"kind":"weather","glyph":"sun","value":"23°"} or sleep
                                         // {"kind":"sleep","value":"8h21m","series":[0..1 per column],"intensity":[0..1]}
  "ui": {
    "catalog": "taku-nsh-1",             // with "brief", "project" or "body"
    "body": "summary",                   // no body: the card is its summary and buttons
    "brief": "A message the user should answer. …", // 1–1000 chars: what the body is for, quoting none of the card
    "params": { /* the facts the body draws; "state" is the publisher's own data */ },
    "project": {                         // a compiled NSH project, see the genui reference of taku-open-access
      "presentationRef": "feed:<card id>", // filled in when left out
      "projectId": "proj-…", "projectRevision": 1, "artifactKey": "…",
      "buildId": "bld-…",                // the build it came from; without it no result of showing it is kept
      "params": { /* the facts the body draws; "state" is the publisher's own data */ }
    }
  },
  "actions": {
    "reply": {"label": "Reply", "intent": {"type": "ask-taku", "prompt": "Draft a reply to Jack…"}},
    "addTask": {"label": "Add to tasks", "intent": {"type": "ask-taku", "prompt": "Add a task: …"}}
  }
}
```

### Intents

| `intent.type` | Fields | Effect |
|---|---|---|
| `ask-taku` | `prompt` | Opens the Taku conversation with `prompt` as an editable draft. Never auto-sends. |
| `open-app` | `package`, optional `uri` | Launches the app (or VIEW `uri` inside it). |
| `open-url` | `url` (https) | Opens the URL. |
| `share-text` | `package` (`com.whatsapp`), `text` | Opens WhatsApp's text share picker. The user chooses a recipient and sends from WhatsApp. |
| `reply-email` | `app` (`gmail`), `threadId`, `to`, `subject`, `text` | Only on automatic reminders cards (`source.id` `agent`, ID `rec.connector.…`). Opens Taku's reply sheet: `to` and `subject` shown, Cc and `text` (the suggested reply) editable. Nothing is sent until the user taps Send; the system assistant then replies in the thread with the recipient the card was published with (`connectors` `reply`) and takes the card down. From an Agent's `feed/action` too, it only opens the sheet. |
| `confirm-dining-share` | none | Home adds this action to OpenTable dining reservation cards. After sending to the original group, the user confirms in Home's own prompt, which the card's button and `feed/action` open. |
| `dismiss` | – | Removes the card (same path as long-press → Remove, including the dust animation). |
| `none` | – | Accepted and recorded; used by sample cards whose real integration does not exist yet. |

A card carrying a retired `panel` intent fails validation as `INVALID_CARD`; the old
`PanelActions` bridge and its provider no longer exist. Content panels open through the
Assistant's `panels` operation instead.

Unavailable integrations must say so (`none` + a truthful prompt), never fake success.

### Asset references

A bundled `asset:feed/<path>` reference resolves to the APK asset `feed/<path>`.
The developer web gallery may still serve bundled assets from its configured local server.
The native `source.icon` and `pin.icon.src` metadata retain their separate envelope rules;
these card-body rules do not add network-image rendering to native pin pills.

## Card bodies

* Home draws a card body itself: `ui/FeedCardBody.kt` mounts the card's `taku-nsh-1` project in the NSH host view
  (`NshGenUiHostView` in `modules/taku-shared`), which Chat and the Panel pages use too. No React Native is involved.
* The body draws no background of its own; the native shell draws the surface and padding. Because the body's window
  lies below Home's, the shell and the render host both paint one opaque color, the glass over the mean of the
  wallpaper behind the card (`projectGround`). A Panel page has no shell: there the host view paints the wallpaper itself
  below the project, whose cards stand on it. Width is the surface's inner width (356dp full, 158dp half; control: 372dp,
  of which the shell shows what the content takes).
* A body is a layer of its own, which no Compose clip reaches. `NshProjectBody` tells the host view what the frames around
  it leave to be seen (`visiblePart`), and that crops the layer itself with every frame of the window: the clip bounds of a
  `SurfaceView` reach the layer only where the platform's flag `clip_surfaceviews` is on. Until the body has drawn, and while
  it is `concealed`, nothing of the layer is left. It is so while its frame comes in or goes, where it would show through the
  holes of the cards next to it, and while the menu of another card or an opened pin has it in the background, where it
  would show through that, untouched by the blur, until nothing is left of the menu and the blur (`shownMenu`). The card
  the menu is of is drawn above the page only: the soft edge a blur gives its hole would let the window's background through.
* The render host is told to end a body once the window is seen without its hole, at most half a second after it left.
* A touch on a body goes to the body's own window as it begins, with everything that taps. Once it moves and nothing in the
  body claims it (`PageScroll`), that window gives it back: up or down the Feed or the Panel scrolls, and sideways the
  desktop turns its page. A list or a row in the body lets go of it at its end, and at once where it goes the other way.
  What starts sideways on a slider, or on anything else a script moves with the finger, stays the body's (`FingerFollowers`). What was given back stays in the
  host's window until the finger is up, also over another body.
* Light and dark change in place: the mounted project is told and draws itself anew, with nothing over it meanwhile.
* The body is as tall as its content measures, between 80 and 480dp, and 280dp until the first measurement. A `half`
  body is square; `control` bodies are 56dp tall inside the 4dp padded 64dp track.
* The card's `summary` stands in until the project has drawn, and replaces it when the project cannot be shown.
* **`ui.body: "summary"`** wants no body: the card is its summary and actions, and no model is ever asked. It goes with
  neither `ui.brief` nor `ui.project`.
* Home draws the actions of a card with `ui.brief` or `ui.body` itself, as buttons below the body: while it loads, when
  it has drawn and when it could not. Such a body has no `taku.action`. A new card of this kind that has actions must
  be `layout: {"span": "full", "surface": "card"}`; stored ones of another size stay readable.
* **`ui.brief`** has the body designed on the phone. Publishing answers at once and the card is on the Feed with its
  summary and actions; `FeedComposer` then asks Taku Assistant (`genui/cards/compose`) for a body. Only the brief and
  the names and types of `ui.params` (not `state`) leave Home; no value does. The body gets `ui.params` and `summary` as
  `host.params` when it runs, and can change nothing in the card.
* Home puts the body on the card (`FeedRepository.attachBody`) only if the card still has exactly the `publication` it
  asked for, records that adoption in the same write, and then tells Taku Assistant (`genui/views/settle`, `adopted`).
  An adoption that was not told, because the process ended or nobody answered, is told after the next start.
* A card without its body is the record that one is still to be made. Taku Assistant counts what is spent (see
  [agent-gateway.md](../../../assistant/agent-gateway.md)) and answers when to ask again. A design that is spent keeps its
  summary and buttons; another `brief` or another shape of the data is another design.
* Publishing the same ID again keeps the body when the brief, without the white space around it, and the shape of the
  data are the same.
* Memory's cards (`source.package: "org.agentos.memory"`) are designed only while `ui.designGeneration` is the current
  generation of Memory's `feedDescribe` switch. Home reads it before it asks for a design and before it attaches one.
* While the render host answers nobody and may not be restarted yet, nothing is mounted and nothing is held against a
  project: the summary stands in until the host is back.
* A project whose bundle is gone and that nobody can compile again gives way to the summary and buttons at once.
* A project that does not draw is mounted again on its own, one card of the screen at a time, before anything is held
  against it. Only a second failure of that kind, or an error of the project itself, refuses it. A refused body gives way
  to the last one of the **same design** that drew, or to the summary. A project that drew and stops later only leaves its
  place to the summary for a while; the card keeps it. A refused project of a card without a `brief` is not mounted again
  until the card is published with another build.
* A card saved with a built-in template that no longer exists keeps its summary and buttons.
* `host.call("taku.action", {actionId, values?})` runs one of the card's declared actions through `feed/action` of the
  Home provider, which records it as the user's. The host runs it only within 5 seconds of the user activating the
  mounted card, one action per activation: a completed tap (a swipe, a second finger or a cancelled gesture is none), an
  accessibility click or a confirm key. Mounting again forgets earlier activations. Any other call is rejected with the
  message `USER_GESTURE_REQUIRED`; every refusal's message is its code alone.
* Home gives every publication a name, `card.publication`, in the transaction that stores it; `feed/publish` and
  `feed/generate` answer with it, and what a publisher puts there is ignored. An action chosen on an earlier publication,
  in the body or on Home's own buttons, is refused with `CARD_CHANGED`.
* Publishing a card again with another `card.revision` mounts its body again, also when the project stays the same.
  Without a `revision`, new `params` for the same project only reach the mounted body as `taku.data`.
* A stored card of the retired `taku-feed-1` format shows its `summary` until it expires. `feed/publish` refuses that
  format with `LEGACY_FORMAT_RETIRED`, for every publisher.

## Native module `TakuHome`

| Member | Kind | Notes |
|---|---|---|
| `beginFeedGeneration(attemptId)` | sync → `boolean` | Internal headless-task claim for the exact active ReactContext. |
| `completeFeedGeneration(attemptId, receiptJson)` | sync → `boolean` | Internal one-shot preparation receipt; never publishes. |
| `onPanelsChanged` | event `{listRevision}` | A committed Panel directory change, cross-process included. An invalidation token: reread every page, never infer a delta. |

`openPanel` is gone. Opening a panel uses the Assistant operation
`callAgent('panels', {operation:'open', args:{panelId}})`.

## Panel pages

Desktop panel pages are not feed cards, and are drawn natively (`panels/PanelPageUi.kt`). A page reads
its panel through the Assistant (`panels/get`), then shows the panel's NSH project
(`genui/views/get`, `panel:<panelId>`) in the same host view the Feed uses. A panel pinned from a
chat card shows its matter (`readMatter`) instead: the project compiled for that card, or its
readable text, with the reply's progress and the state of its sources. Compose owns the page title,
order, pager keys (`panelId`) and lifecycle; it mounts the selected page plus at most one page
either side. Only the selected page holds a matter lease, and only while Home is started.
Continue editing resolves the panel's conversation natively and sends nothing itself.
`content://org.agentos.agent.panel-navigation` (method `navigation`) projects the same pager
state for shell callers; unknown methods answer `{ok:false,code:"UNKNOWN_METHOD",message}`.

A page runs one read at a time and coalesces invalidations received during that read into one more.
Starting directory observation is idempotent. A failed read shows the reason and **Try again**. A
project that fails after it was read leaves its text and its own **Try again**. The page has no Unpin
control; panels are unpinned from the chat's Panels list or through `panels/unpin`.

## My projects

Home ships one built-in page and one Feed card for My projects (Codex and Claude Code sessions on
the user's computers, served by each computer's Taku bridge). Neither is an Assistant Panel or a
published FeedCard: they need no Assistant change, never appear in `panels/list`, the Panel
navigation projection or `feed/list`, and cannot be unpinned or removed.

* **Page.** `HomePagerOrder` places it after the app pages and before the Panel pages
  (`builtins = 1`, key `builtin:my-projects`). Compose mounts the RN root **`TakuMyProjects`**
  with props `{bottomInset}` while the page is on screen or one page away, like a Panel page.
* **Feed card.** When at least one computer is paired, the first card under the pinned row is the shared glass frame around the RN root
  **`TakuMyProjectsCard`**, sized by `TakuSteward.reportFeedCardHeight`. Its one action, Open Panel,
  starts `HomeActivity` with action `org.agentos.agent.action.OPEN_MY_PROJECTS`, which scrolls the
  pager to the page.
* **Native module `TakuSteward`** (`steward/`): `notify(json)` posts one standard notification per
  bridge `notification_trigger` of kind `approval_requested`, `question_asked`, `review_ready` or
  `run_failed` (deduplicated by `eventId`; tag `steward:<computerId>:<sessionId>`), `cancelSession`,
  `pairedComputers` (public pairing metadata), `openMyProjects`, `openSession`
  (starts `StewardSessionActivity` with extras `computerId`, `sessionId`, `openDiff`),
  `closeSession`, `pickImage`, `notificationsAllowed`, `requestNotifications`, `deviceName`.
* **Session window.** `StewardSessionActivity` mounts the RN root **`TakuStewardSession`** (props
  `{computerId, sessionId, openDiff}`) on the shared ReactHost with its own light theme
  (`Theme.TakuStewardSession`, window `#C6D3E8`, dark status icons). It never starts `MainActivity`
  or the Expo Router stack: from Home it stacks on Home's task, from a lock-screen card it starts
  its own task, and one Back (header button or system edge swipe) finishes it. The Model and
  Changes sheets are RN modals that take Back while open. Lock-screen Open session / Review diff
  open the same activity.
* **Lock-screen card.** Private visibility with a public version, the provider mark as large icon,
  the computer as sub text and at most two authentication-required actions: `Open session` first,
  then the primary (`Approve once`, `Reply`, `Review diff`). Approve once broadcasts to
  `StewardActionReceiver`, which verifies the paired computer and submits the original approval ID.
  Expired requests dismiss only their own card. An unreachable computer leaves Open session available.
* **Network.** The taku-agent release network policy permits plain HTTP only to `127.0.0.1`, `localhost` and
  `*.local` (the bridge over USB `adb reverse` or mDNS); other release destinations require HTTPS. Debug builds permit LAN IPs and Metro.
  For a paired request, the phone verifies a fresh HMAC challenge for the paired origin and caches
  the result for up to 60 seconds. USB pairing may also save a verified mDNS origin. The phone
  signs the method, path and body of each request, including events, images and notification actions.
  The paired secret is never used as an HTTP bearer on these paths. Local pairing and content
  still need a trusted transport. A bridge without proof support must be updated.
* **Relay.** `taku-relay://pair?code=XXXX-XXXX` opens My projects with a short-lived pairing code.
  The same confirmation screen handles scanned and typed codes. Approval links the computer to
  the Taku account. The app verifies an existing Steward pairing with a challenge, or asks for
  the computer's separate six-digit Steward code. The native store deduplicates by `computerId`.
  My projects pairs over Relay only: its setup prompt opens the bridge's pairing with a code from the
  phone, which binds the computer once it appears on the account. Disconnect (`removeComputer`)
  drops only this phone's LAN record or Relay binding; Unlink revokes the machine on the account.
  `bridgeRequest`, `openBridgeStream` and private media handles are shared by LAN and Relay.
  The stream resumes with `Last-Event-ID`. A failed write is checked on the original session
  before a user retries it. Relay signs Gate requests with ES256 DPoP and sends the bridge
  signature in `Steward-Authorization`. Session and pairing secrets stay in native code.
* **Preview.** The `preview` target uses a private WebView process and data directory. The
  activity consumes a one-use native handle for the same-origin attach URL. It requires a
  preview CSP that restricts resources and connections to the same origin, with explicit
  `object-src 'none'`, `base-uri 'none'`, and a restricted `form-action`. The preview serves
  production or staging HTTPS targets only, with file and content URL access blocked.
  Account changes and unlink close affected previews. Exiting clears the preview WebView state.
  The target's deployed CSP and same-origin WebSocket behavior require live verification.

## Agent access

`content call --uri content://org.agentos.agent.home-feed --method <method> --arg '<json>'`
returns `Bundle[{result=<json>}]` with `ok`. Methods: `feed/list`, `feed/get`, `feed/remove`,
`feed/restore`, `feed/pin`, `feed/unpin`, `feed/reorder-pins`, `feed/action`, `feed/ask-taku`,
`feed/publish`, `feed/retract`, `feed/load-more`, `feed/reset`, `feed/generate`, `feed/projects`.
`feed/projects` returns the `cardIds` Home still holds and the `projects` on them
(`{projectId, projectRevision, artifactKey, buildId}`), which Taku Assistant's daily cleanup keeps, and the
`eventCursor` they are as of (see `feed/list`). The cleanup deletes nothing when that has moved on by the time it would.
See `README.md` for parameters and errors.

Dismissals have no count-based eviction limit: removing later cards cannot reveal
earlier dismissed cards. `feed/restore`, replacement `feed/publish`, and `feed/reset`
clear the relevant dismissal. A publisher that numbers its publications (`card.revision`)
passes `unlessRemovedSince`, the oldest revision whose removal it would not know of yet;
if the user removed that publication or a later one, `feed/publish` answers `CARD_REMOVED`
and changes nothing. A publisher that may have to repeat itself, as Taku Assistant does for the builds it
publishes, passes `replaces`, the `publication` its card takes the place of (`""` for none), with a card that names its
`ui.project.buildId`. The build that already took the place of that publication is then answered with the publication
it is and changes nothing; a card that is any other publication by now, also one of the same build, or was retracted,
answers `VERSION_CONFLICT` and stays as it is. A card the user removed answers `CARD_REMOVED` and stays removed, unless
the publisher knew of the removal (`removed` in `feed/get`) and says `restores:true`. Home keeps on the card which
publication it took the place of (`card.inPlaceOf`), absent for a publisher that named none and ignored in what is published.
A restored or replaced card is no longer a leaving
animation item, and appears at most once in the GUI and `feed/list` snapshot.

A card leaves the screen, its pin included, at the moment of its `expiresAt`, which is also when `feed/list` leaves it out:
Home waits for the earliest end among the cards it holds and looks again whenever it comes back to the foreground.
From that moment `feed/pin`, `feed/action` and `feed/ask-taku` on it, and the buttons of a card still on its way out,
answer `CARD_EXPIRED` and do nothing (a Memory invitation: `NOT_FOUND`). `feed/get`, `feed/remove`, `feed/unpin` and
`feed/retract` still take it.

`feed/list` returns `eventCursor` with the Feed snapshot, captured under the same
repository lock. This cursor is the boundary for reading changes after that
snapshot. `recentActions` is removed from `feed/list`. Existing history consumers
use the event stream below and own their durable processed cursors.

## Hey Taku wake calls

Taku Audio calls `assistant/live-wake` on `content://org.agentos.agent.home-assistant` after it
heard "Hey Taku", with exactly `{"wakeId":"<uuid>","locked":<bool>}`. Only the platform-signed
`org.agentos.audio` UID may call it; root, shell, system, platform-signed Agents and App
Permission Center grants get `PERMISSION_DENIED`. A missing or extra field, a `wakeId` that is no
UUID string, a non-boolean `locked` or any extras are `INVALID_ARGUMENT`. A Live call that is
connecting or running, or any other voice input, is `VOICE_BUSY` (the wake is ignored); a Live call
that already failed or disconnected is replaced. `TIMEOUT` means the call never started.

On success (`{"sessionId", "lockScreenMode"}`) the Agent opened a normal Live Talk session
(`audio.session.open`, purpose `LIVE_TALK`, no `profileId`, so Taku Audio uses the user's Live
provider) with `wake: <wakeId>` on its first open only. The first final user transcript or an explicit
tap on the unlocked card creates the conversation. A greeting alone leaves no chat behind.
`assistant/live-get` shows the resulting `threadId`. An explicit `assistant/live-open` with
the active `sessionId` uses the same operation as the tap. Both wait for any creation in flight.
The creation binds the `threadId` to its call even if the tap is left before it finishes; only
the navigation is dropped. If creation fails, the call continues and Retry reuses its session.
A tap on a newer call's card while an earlier Retry prompt is visible replaces that prompt and
opens the newer session. Unlocked, the Live card opens expanded at
the top of the screen over the current app, with the edge glow and the bottom voice light field;
tapping the card's blank area or Open chat opens the chat in Live Talk, and the glow fades when
the card folds or the call ends. Locked, it is a locked Live call with the locked card and nothing
drawn over the keyguard. `assistant/live-get`, `assistant/live-stop` and the other `assistant/live-*`
methods act on the wake call as on any Live call.

When Home resumes it reads Taku Audio's settings off the main thread and, only when `wake.enabled`
is true and `wake.state` is `off` (on, not started in this boot) or the read fails, sends
`org.agentos.audio.action.ENSURE_WAKE` to `org.agentos.audio/.AudioEngineService` with
`startForegroundService` while still resumed (Taku Agent holds `org.agentos.audio.USE_AUDIO`), so
listening resumes after the first unlock after boot. With Hey Taku off nothing is started. A failure
is only logged. The setting itself (`configureWake`, `wakeControl`) belongs to Taku Audio.

## Yelp candidates and WhatsApp polls

Call these methods on `content://org.agentos.agent.home-assistant`.
`assistant/get` projects the completed primary reply as `options`, including the selected
item and visibility, and the active poll editor as `share`. The Agent reads and changes the
same Assistant session that the GUI renders.

| Method | Arguments |
| --- | --- |
| `options/open`, `options/dismiss` | `replyId` |
| `options/select` | `replyId`, `itemId` |
| `options/share/open`, `options/share/pick-group`, `options/share/cancel` | `replyId` |
| `options/share/set-poll` | `replyId`, `question` |
| `options/share/send-poll` | `replyId`, with a group selected in WhatsApp's chooser |
| `options/share/continue-poll`, `options/share/check-poll` | Empty object, current poll execution |

The share methods require `taku.root`. Opening the editor, picking a group and editing
the question do not send. The explicit send action registers the completed source
reply, exact group name, question and choices in the native journal. The preview and
`share.wireQuestion` include the reference suffix that WhatsApp displays. A separate execution
thread carries out this one intent. Native code must verify a unique matching group and
every single-choice poll field. A confirmed send requires a native message anchor.
A poll with uncertain delivery can only be checked against its original attempt.

Outdated replies or editors fail with `REQUEST_EXPIRED`. Invalid poll fields fail with
`INVALID_POLL_TARGET`, `INVALID_POLL_QUESTION` or `INVALID_POLL_OPTIONS`.

## Event stream

The read-only resource `content://org.agentos.agent.home-feed/events` has MIME type
`application/x-ndjson`. Android callers open it with
`ContentResolver.openFileDescriptor(uri, "r")`. The device command is
`content read --uri 'content://org.agentos.agent.home-feed/events?after=0'`.
There is no consumer registration, server acknowledgement, or Bundle events method.
The Provider remains open to device-local callers. Filters do not provide access
control or identify card ownership.

### Query parameters

The complete URI is at most 16 KiB UTF-8. Unknown keys and duplicate scalar keys
are rejected before opening a pipe.

| Parameter | Contract |
|---|---|
| `after` | Optional, default `0`. `0` starts before the first event. `now` captures the current committed head when opening. Otherwise supply the full returned UUID:decimalSequence cursor. The cursor itself is excluded. |
| `follow` | Optional, default `0`. Only `0` and `1` are valid. `0` ends after the captured history window. `1` replays history, then waits for later commits. |
| `cardId` | Repeatable, at most 128 IDs. Each ID matches `^[A-Za-z0-9._:-]{1,96}$`. IDs within this parameter combine with OR. |
| `cardIdPrefix` | Optional, mutually exclusive with `cardId`. A nonempty prefix of at most 96 valid ID characters. Matches literally and case-sensitively, including underscores. |
| `origin` | Optional, `gui` or `agent`. Describes the operation's entry point, not the publisher or a tenant. `gui` includes what a card's body asked for (`via:"card"`). |
| `op` | Optional, `action`, `publish`, `generate`, `remove`, `restore`, `pin`, `unpin`, `reorder-pins`, `retract`, or `reset`. |

Different filter dimensions combine with AND. An absent filter accepts all values
for that dimension. Global `reset` and `reorder-pins` events have no single card ID
and do not match a card filter. Event filtering uses persisted event fields, even
after a card is replaced or retracted. Changing a filter does not recover events
before the supplied cursor.

Cursors are opaque strings containing the database UUID and a decimal sequence.
They are independent of timestamps and UI revisions. Clients preserve the complete
string without JavaScript numeric conversion. Malformed, wrong-database, and
future cursors fail explicitly. They never fall back to `0` or `now`.

### NDJSON frames

Every complete frame occupies one UTF-8 JSON line. A connection starts with `ready`,
then emits flat `event` objects in increasing cursor order. A `checkpoint` follows
each fully scanned, bounded history window. Unmatched events can cause sequence
gaps. Example values below illustrate the format.

```json
{"type":"ready","schema":"taku.feed-event-stream/1","after":"7ce87ec1-59d8-4fe8-906b-8ff6ad2d12a6:0","through":"7ce87ec1-59d8-4fe8-906b-8ff6ad2d12a6:44","follow":true,"legacyImportedCount":0,"legacyHistoryMayBeIncomplete":false,"leaseMillis":300000}
{"type":"event","schema":"taku.feed-event/1","cursor":"7ce87ec1-59d8-4fe8-906b-8ff6ad2d12a6:44","at":1794096000000,"origin":"gui","op":"action","cardId":"acme.review.1","actionId":"confirm","actionSource":"declared","phase":"accepted","intentType":"none","values":{"/ui/page":2,"/ui/size":"grande","/ui/done":["review"],"/ui/confirmed":true}}
{"type":"checkpoint","through":"7ce87ec1-59d8-4fe8-906b-8ff6ad2d12a6:44"}
```

`ready.after` is the resolved starting cursor. `ready.through` is the opening
window's committed head, not evidence that events have been delivered or processed.
`follow` is a JSON boolean. `legacyImportedCount` is the actual imported row count.
`legacyHistoryMayBeIncomplete` reports whether old storage could already have lost
earlier history. `leaseMillis` is `300000`.

Common event fields are `type="event"`, `schema="taku.feed-event/1"`, `cursor`,
`at`, `origin`, `op`, and `cardId`. `at` is the recorded epoch time in milliseconds.
Mutation events contain `detail`. New action events also contain `actionId`,
`actionSource="declared"` or `"ask-about"`, `phase="accepted"`, `intentType`, and
`values`. The reserved Ask Taku action uses `actionId="ask-taku"` with
`actionSource="ask-about"`. `intentType` is `ask-taku`, `open-app`, `open-url`,
`share-text`, `confirm-dining-share`, `dismiss`, or `none`. A successful `share-text` launch emits a
second action event with `phase="dispatched"`, `acceptedCursor` and
`intent:{package,textSha256}`. The digest is lowercase SHA-256 over UTF-8 shared
text. The dispatch event records Android accepting the picker launch. WhatsApp
does not report recipient selection or message delivery through this Intent.
An action that a card's body asked for (`taku.action`) has `origin:"gui"` and `via:"card"`:
it is use of the card, but the body is its publisher's code and can ask without a tap, so
it never stands for the user's confirmation.
The `confirm-dining-share` button and
`feed/action {"id":"…","actionId":"confirm-dining-share"}` from the Agent API both ask the
user in Home's own prompt. The action takes no values. The reply includes
`requiresUserConfirmation:true` and the `eventCursor` of the event
with `phase:"requested"`. A response in the prompt emits a GUI event with
`phase:"accepted"` or `"declined"` and the original `requestedCursor`.
An obsolete reservation card returns `CARD_CHANGED` or `NOT_FOUND`.
Assistant requires a GUI acceptance after a matching picker launch on the
same reservation card before offering to add the meal to Calendar.
The `open-calendar` action on a dining calendar card also records a successful
dispatch with `intent:{package,uri}` for its exact Calendar event. The ride
handoff separately checks the event shown on the device.

`values` preserves the selected state paths and JSON types. It can contain strings,
numbers, booleans, arrays, objects, or null values. Paths are keys, not reconstructed
nested objects. No selected values produces `{}` for a new accepted action.
New `values` objects are at most 64 KiB UTF-8. Complete new events are at most
128 KiB UTF-8, excluding the newline. Oversized input fails with `EVENT_TOO_LARGE`
before any local intent executes.

Feed resolves the card and declared action and persists the accepted choice under
the repository lock. The existing intent executes from that accepted snapshot only
after the durable commit. `accepted` records a user choice. It does not prove that
an external app, model turn, or business operation succeeded. Existing local intent
errors still return after acceptance. Successful action replies add `eventCursor`.
The `share-text` action also returns `dispatchCursor` and `requiresUserConfirmation:true`.
The dining calendar action returns `dispatchCursor` for its event launch.
A failed acceptance write prevents intent execution. Replay does not execute the
local intent again. An accepted dismiss can also produce a separate remove event.

`checkpoint.through` identifies a fixed window whose matching events all precede
that checkpoint. A finite connection ends after its final checkpoint. A follow
connection reads later committed windows and sends a checkpoint every 10 seconds
while idle. It expires after 300 seconds with `STREAM_LEASE_EXPIRED`, which can
interrupt a frame. A reliable-pipe error is a stream failure, not successful replay.
A trailing incomplete JSON line is not an event.

### Processed cursors and reconnects

Consumers own durable processed cursors. No pipe write, stdout write, `ready`, or
checkpoint is an automatic business acknowledgement. A consumer can save an event
cursor after processing that event and every earlier matching event. It can save
`checkpoint.through` after all earlier matching events finish, including concurrent
handlers. Business state and progress belong in the same consumer transaction.
External business work can use the full event cursor as its idempotency key.

Reopening with `after` excludes the stored cursor and can repeat delivered events
whose processing was not committed. Consumers deduplicate by cursor. Progress is
specific to the device, database UUID, and complete filter. A broader filter needs
an earlier cursor or an explicit choice to begin at `now`.

A running listener is required for immediate delivery. Feed stores events during
downtime but does not wake stopped consumers. The consumer decides when to reopen
after lease expiry, EOF, transport failure, or restart, using its own processed
cursor. A snapshot consumer can open after `feed/list.eventCursor` without a gap
between the snapshot and subsequent changes.

### Resource limits and failures

The companion accepts at most four active streams with at most four writer threads.
One bounded scheduler owns their leases. Each stream reads bounded metadata batches
and BLOB chunks of at most 16 KiB. Pipe writes and waits hold neither the repository
lock nor a database cursor. Partial writes and backpressure are handled without an
unbounded event queue. Five seconds without write progress closes a slow stream.
Closing the read descriptor cancels its connection and releases its resources.

Open errors include `INVALID_ARGUMENT`, `INVALID_CURSOR`, `CURSOR_EPOCH_MISMATCH`,
`CURSOR_AHEAD`, `STREAM_BUSY`, and `STATE_READ_FAILED`. Errors after opening use the
reliable pipe's error status, including `STREAM_LEASE_EXPIRED` and
`STREAM_SLOW_CONSUMER`. Android consumers check `ParcelFileDescriptor.checkError()`
after reading to EOF and before closing the descriptor. Error EOF cannot advance
processed progress past complete events that the consumer actually committed.

### Host caller

`scripts/read-feed-events.mjs` uses Node builtins. `--serial` is required.
`--after` defaults to `0`. `--follow` selects `follow=1`; omission selects finite
replay. `--card-id` repeats up to 128 times. `--card-prefix`, `--origin`, and `--op`
map to their query parameters. `--adb` selects an executable and `--help` shows usage.
All options except `--card-id` are scalar. Unknown options, positional arguments,
and duplicate scalar options fail.

The caller uses `ADB`, then the SDK under `ANDROID_SDK_ROOT` or `ANDROID_HOME`,
then `adb` on PATH unless `--adb` overrides it. It invokes an explicit device with
`adb -s SERIAL shell -T content read --uri URI`. Query encoding and remote shell
quoting preserve the URI as one argument. stdout receives the raw bytes with
backpressure, including arbitrarily large legacy lines. A bounded 4 KiB control
frame detector requires an opening `ready`, a final complete `checkpoint`, and a
complete trailing line. For finite replay, the final checkpoint must match the
opening head. Event lines larger than that detector buffer pass through without
JSON parsing. No complete legacy line or complete replay is accumulated.
Shell mode keeps provider diagnostics separate from event bytes.

Android `content read` can exit 0 after a provider exception. Its
[reader copies the raw file descriptor](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/cmds/content/src/com/android/commands/content/Content.java)
without checking the reliable-pipe status. The tested API 36 command omitted lease
and slow-reader error details. The host caller treats every EOF while following as
a disconnect and exits nonzero, even after complete checkpoints. Finite replay
still requires its exact opening-head checkpoint.

The caller also checks stderr. It retains at most an 8 KiB diagnostic prefix and
reports only known error codes or classes, without raw provider text or selected
values. Normal adb daemon startup messages are allowed. Empty output, missing
control frames, child failures, and provider diagnostics fail explicitly even if
adb exits 0. The caller never saves cursors, acknowledges processing, or reconnects.
SIGINT closes adb and exits 130. SIGTERM closes adb and exits 143. A closed stdout
pipe closes adb and exits 0. Device, host, and Android examples are in
[Read and follow card actions](README.md#read-and-follow-card-actions).

## Live Memory invitations

The `memory.invite.` prefix is reserved for the [Memory invitation source](../../../../docs/schedule-decisions.md#home-reminders). Ordinary `feed/publish` calls cannot claim those IDs. Home requests the current presentation asynchronously from Memory through a signature-protected receiver. It exposes the transient cards through the existing list, pin, remove, restore and action interfaces. The source owns their expiry and withdrawal. The feed database retains only opaque placement and removal choices for these cards. Earlier persisted conflict rows owned by Memory are retired before restoration. Other sources keep their existing persistence and event semantics.

The GUI and `feed/list` share the initial loading state. Provider operations targeting invitation IDs wait up to five seconds for the live snapshot, including after a cold start. A timeout or failed read returns `FEED_UNAVAILABLE`. A live read failure sets `error` to `MEMORY_UNAVAILABLE` and hides invitation content. The event cursor tracks feed mutations. Check the snapshot's loading and error fields for live source readiness. Reset starts a new read and discards older responses. A pending refresh preserves removal choices and pins until the next authoritative snapshot. Ask Taku rechecks all decision versions before creating a conversation and handing off a draft.

## Persistence and migration

`FeedRepository` is the single writer of current Feed state and events. Both live
in the companion's `databases/home-feed.db`, using SDK SQLite, WAL, and
`synchronous=FULL`. Each state mutation and its event commit in one transaction
before the in-memory state changes or notifications are published. Published cards
are separate rows. Replacing an ID preserves its insertion order. An action appends
an event without rewriting every card or earlier event.

`feed/publish` and `feed/generate` have no card count cap and do not evict older or
pinned cards. Existing ID, expiry, rank, and pin rules still apply. Actual disk or
transaction failures are explicit. There is no count or time retention cutoff for
events. Disk usage grows with persisted cards and history. `feed/reset` clears
current cards and preferences, appends a reset event, and preserves history, UUID,
and sequence. Clearing app data or replacing the database creates a different UUID.

The first open imports legacy `files/home-feed/state.json` and its actually retained
actions once. Cards, pin order, removals, defaults, history, UUID, and the migration
marker commit together. A crash before commit retries the transaction. A crash
after commit does not duplicate imports. The old file remains read-only migration
input and never becomes a fallback or a second writer. Old APKs do not see later
SQLite changes. Corrupt legacy state fails explicitly instead of starting empty.

Imported events have `phase="legacy-recorded"` and `legacy` containing the exact
old entry. Only fields present in the old entry are normalized. `action:ID` maps
to `op="action"` and its recorded action ID. Missing values, time, origin, or
intent fields are not invented. Legacy recording happened under the old timing
rules and does not claim acceptance before the local intent. Legacy bytes are not
cut to new event limits. The old 50-entry retention policy can already have removed
history. `legacyHistoryMayBeIncomplete` exposes that limitation, and
`legacyImportedCount` reports only rows actually recovered.

## New-card generation

`feed/generate` accepts exactly one own request key, `prompt` or `card`. `prompt` is a
nonblank description; `card` is a complete parsed FeedCard object. File paths and JSON
strings are not card objects. The host caller in `scripts/generate-feed-card.mjs`
loads the real file and submits its object. Request-level extra keys are rejected.

The description path calls the existing configured `generateUi` route for an NSH project. It parses
the entire returned text as one JSON object with `summary`, `project` (`entry`, `files`, optional
`purpose` and `params`) and optional `actions`, compiles the project on the device through
`genui/builds/submit`, then assembles the host-owned envelope with `ui.catalog:"taku-nsh-1"`.
Fences, prose, JSONL, partial JSON and malformed content fail. The gateway's nonblank
model or routing-group ID is returned on success. The file path makes no model call and retains
the original candidate, whose `ui.project` must name a compiled project. A `taku-feed-1` body fails
with `LEGACY_FORMAT_RETIRED`.

Native publication assigns a fresh `agent-generated:<uuid>` ID, creation time, a finite
rank above the loaded maximum, `source.id="agent"` and `pinned=false`. All other file
content is retained. An expired card or exhausted rank fails without replacing or
evicting another card. There is no published-card count cap. A SQLite transaction
stores the new card and its generate event before readable in-memory insertion and
notifications. An unsuccessful write does not expose a new card. Declared actions
execute only through normal user or Agent action calls after generation.

The operation initializes the existing shared ReactHost and a module-scope
`TakuFeedGeneration` headless task. It needs no Activity or Feed surface.

ReactHost acquisition and startup are queued on the main thread after application
initialization, because Provider Binder calls can arrive before `Application.onCreate`
has initialized the native libraries.

One process attempt runs at a time; concurrent calls return `BUSY`. Internal claims and receipts
must match the attempt and ReactContext; duplicate, retired and expired receipts are
rejected. The JS task validates and reports, while the waiting native operation owns
publication. Finishing a headless task does not cancel an upstream model request, but
a closed attempt cannot later publish its response.

Requests allow at most 96,000 UTF-8 bytes, descriptions 16,000 UTF-16 units, model text
96,000 UTF-8 bytes. The JS claim has a 10-second startup deadline;
the precommit deadline is 60 seconds, including up to 5 seconds for source readiness.
The caller waits up to 120 seconds. Once persistence starts, native waits for its actual
result rather than reporting a timeout that could be followed by a late insertion.

Results use the existing Bundle envelope with fresh `id`, `replaced:false`, and optional
`model` for descriptions. Failures preserve safe gateway codes and bounded diagnostics.
Runtime loss, unavailability, invalid body/output and storage failure insert no
placeholder. A transport failure or process death around commit can leave an unknown
outcome; read `feed/list` before choosing to resend. This is a create operation with no
automatic retry or deduplication across process death. Android callers must invoke it
off the main thread.

## Other notes

`src/feed/native.ts` wraps the `TakuHome` module. `feedVisual.tsx`, `feedTokens.ts` and `feedIcons.ts` are
the drawing parts of the chat's cards and the web gallery.

* **Pin glyphs** used by the sample: `sun`, `moon`, `car`, `lock`, `list` (`PixelGlyphs.kt` must define them).
* **Ask Taku handoff**. The Feed creates a conversation and saves the prompt as its editable draft.
  The Feed opens `org.agentos.agent/.MainActivity` with the saved `threadId` after the commit.
  A successful action returns the `threadId`, `draft`, and `eventCursor`. The handoff never submits a request.


## TikTok character confirmation

A real bottom navigation gesture on TikTok captures the current screen through
Android's assistant. The reference is bound to that hold or text entry and is
never returned as pixels through the Home provider. A matching outfit request
opens the native card. Only the user's `Try on` action may hand the current
reference to Try-On and open the front camera.

Trusted Taku callers can read the current metadata with `assistant/get`.
`assistant/character-request` opens the confirmation for the fresh invocation.
`assistant/character-cancel` accepts the current request ID and returns
`STALE_REQUEST` for a replaced request. Calling `assistant/character-confirm`
returns `USER_CONFIRMATION_REQUIRED`. The SystemUI Island command likewise
requires the user to confirm through the card. Home shows its own confirmation
overlay on SystemUI versions without that protection.
Run `scripts/test-character-tryon.sh` for host-side matching and invocation-admission checks.

The Home Assistant provider is trusted-only because its session, draft and character reference are global. Ordinary applications remain denied even with `taku.root` or `taku.control`; authenticated system gesture delivery has its dedicated path.
