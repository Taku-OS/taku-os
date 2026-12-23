# Taku Home feed contract (`taku.feed-card/1`)

The feed is one pipeline with replaceable sources:

```text
Memory reminders (`feed/publish`) ─┐
agent `content call … publish`     ├─► FeedCard (this contract) ─► FeedRepository ─► Compose shell + RN card body
future recommendation source      ─┘                                   ▲
                                          content://org.agentos.agent.home-feed (Agent)
```

The native shell (Kotlin + Compose, `org.agentos.agent.home`) owns the page, the
glass card surface, ordering, paging, pinning, removal, long-press, blur and
animation. The card **body** is AI-generatable UI and is rendered by React Native
with `@json-render` from `ui.spec`. Pinned pills are rendered natively from `pin`.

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
                                         // control: surface/600, fully rounded, padding 4, height 64
                                         // media: no glass and no padding; the body draws a photo (Cover)
  },
  "rank": 0.92,                          // higher first; ties keep source order
  "createdAt": 1793865600000,
  "expiresAt": null,                     // optional epoch ms; expired cards are dropped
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
    "catalog": "taku-feed-1",
    "spec": { "root": "card", "elements": { /* json-render elements */ } },
    "state": { /* initial json-render state, e.g. {"data": {...}, "ui": {...}} */ }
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
| `ask-taku` | `prompt` | Adds `prompt` to the draft of Taku's main conversation, below what is there, and opens it. Never auto-sends. Creates that conversation only when there is none. |
| `open-app` | `package`, optional `uri` | Launches the app (or VIEW `uri` inside it). |
| `open-url` | `url` (https) | Opens the URL. |
| `share-text` | `package` (`com.whatsapp`), `text` | Opens WhatsApp's text share picker. The user chooses a recipient and sends from WhatsApp. |
| `confirm-dining-share` | none | Home adds this action to OpenTable dining reservation cards. After sending to the original group, the user can confirm from the card or in a prompt opened by `feed/action`. |
| `dismiss` | – | Removes the card (same path as long-press → Remove, including the dust animation). |
| `none` | – | Accepted and recorded; used by sample cards whose real integration does not exist yet. |

A card carrying a retired `panel` intent fails validation as `INVALID_CARD`; the old
`PanelActions` bridge and its provider no longer exist. Content panels open through the
Assistant's `panels` operation instead.

Unavailable integrations must say so (`none` + a truthful prompt), never fake success.

### Asset references

Card-body image references accept `asset:feed/<path>` and `https://…`.
HTTP URLs, including LAN addresses, are rejected without guessing a replacement URL.
Bundled paths resolve to the APK asset `feed/<path>`. React Native decodes raster images;
bundled SVG is read through `TakuHome.readAssetText`, and network SVG is fetched and rendered through `SvgAst`.
SVG URLs use a `.svg` path suffix, optionally followed by a query or fragment.
Remote SVG requires `image/svg+xml`, an HTTPS final response URL, a 10-second fetch deadline, and at most
256 Ki characters (also rejects a declared Content-Length above 256 KiB). Only static
geometry/text, gradients, masks and local fragment references are accepted; entities,
external references, CSS, scripts, foreignObject and embedded images are rejected.
Fetch requests redirect rejection, but React Native's XMLHttpRequest-backed fetch may follow
HTTPS redirects before returning the final URL. Android release network policy blocks HTTP
downgrades; do not claim that redirect rejection prevents all intermediate HTTPS requests.
These are rendering checks; a failure uses the existing image error presentation.
The developer web gallery may still serve bundled assets from its configured local server.
The native `source.icon` and `pin.icon.src` metadata retain their separate envelope rules;
these card-body rules do not add network-image rendering to native pin pills.

## React Native side

* Root component registered with `AppRegistry`: **`TakuFeedCard`**, initial props `{cardId: string}`.
* The root renders the card body on a **transparent** background; the native shell draws the glass
  surface and padding. Width is the surface's inner width (356dp full, 158dp half; control: 372dp).
* The root wraps content in a `View` with `onLayout` and reports its height via `reportCardHeight`.
* json-render action **`dispatch`** `{actionId: string, select?: string[]}` → `TakuHome.dispatchAction(cardId, actionId, valuesJson)`
  where values is an object of `{statePath: value}` for each `select` path.

## Native module `TakuHome`

| Member | Kind | Notes |
|---|---|---|
| `getCard(cardId)` | sync → `string \| null` | FeedCard JSON. |
| `readAssetText(path)` | sync → `string \| null` | UTF-8 text of an APK asset under `feed/` (SVG). |
| `reportCardHeight(cardId, heightDp)` | sync | Native sizes the surface to this height. |
| `dispatchAction(cardId, actionId, valuesJson)` | async → `string` | `{"ok":true,"result":{…}}` or `{"ok":false,"code","message"}`. |
| `onCardChanged` | event `{cardId}` | Re-read with `getCard`. |
| `getCardState(cardId)` | sync → `string \| null` | `{"state":{…},"revision":n}`: the realised state. The renderer's store reads only this. |
| `cardInput(cardId, path, valueJson)` | sync → `boolean` | A bound control wrote `path`. False when the path cannot be written. |
| `reportCardIssues(cardId, issuesJson)` | sync | What validation found in the version being shown: `[{"element","message"}]`, empty when sound. |
| `selectCardElement(cardId, elementJson, rectJson)` | sync | The user pointed at an element (`{"id","type","props"}` and its bounds in dp inside the card), or `"null"` for none. The next draft request is about it. |
| `onCardState` | event `{cardId}` | The realised state changed. Re-read with `getCardState`. |
| `beginFeedGeneration(attemptId)` | sync → `boolean` | Internal headless-task claim for the exact active ReactContext. |
| `completeFeedGeneration(attemptId, receiptJson)` | sync → `boolean` | Internal one-shot preparation receipt; never publishes. |
| `panelNavigation()` | sync → `string` | Raw `{available: string[], visible: string[], selectedPanelId: string \| null}`. Never throws; before the first projection, with HomeActivity stopped or with a foreign Assistant contract it is `{"available":[],"visible":[],"selectedPanelId":null}`. |
| `onPanelsChanged` | event `{listRevision}` | A committed Panel directory change, cross-process included. An invalidation token: reread every page, never infer a delta. |
| `onPanelNavigation` | event `{available,visible,selectedPanelId}` | Emitted on every settled selection or mounted-page change. |

`openPanel` is gone. Opening a panel uses the Assistant operation
`callAgent('panels', {operation:'open', args:{panelId}})`.

## Panel pages

Home shows live Feed pages first. Pinned Assistant pages follow independently. Compose mounts the RN root **`TakuPanel`** with props
`{panelId}` only; the root resolves the matter through the Assistant (`panels/get` +
`readMatter`) and renders the same `GenUiCard` the chat renders. Compose owns the page title,
order, pager keys (`panelId`) and lifecycle; it mounts the selected page plus at most one page
either side. A page that is mounted but not selected holds no matter subscription: the shared
coordinator in `src/panels/matterDemand.ts` subscribes only when
`visible.includes(panelId) && selectedPanelId === panelId`, under two leases of at most 32
matters. Continue calls `TakuAgent.openPanelConversation(panelId)` and sends nothing itself.
`content://org.agentos.agent.panel-navigation` (method `navigation`) projects the same pager
state for shell callers. Method `directory` returns the pinned projection read count, listRevision and last error (null after success). Only an unsupported contract shows a version warning. Other errors retain cached pages and display their code. Unknown methods answer `{ok:false,code:"UNKNOWN_METHOD",message}`.

Long-pressing the desktop card opens the Unpin menu. Normal input, selection and action taps keep their existing behavior. The menu uses the shared card's native Unpin operation and displays its errors. A root runs one read at a time and coalesces invalidations received during that read into the latest pending read. Starting directory observation is idempotent. The initial directory replay is retained: it can include a commit that arrived while the root was starting, and the root coalesces it with its initial read.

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
`feed/publish`, `feed/retract`, `feed/load-more`, `feed/reset`, `feed/generate`.
See `README.md` for parameters and errors.

Dismissals have no count-based eviction limit: removing later cards cannot reveal
earlier dismissed cards. `feed/restore`, replacement `feed/publish`, and `feed/reset`
clear the relevant dismissal. A restored or replaced card is no longer a leaving
animation item, and appears at most once in the GUI and `feed/list` snapshot.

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
provider) with `wake: <wakeId>` on its first open only. Its conversation is new and is created at the user's
first final words in the call, so a false wake or a call that never opens leaves none behind;
`assistant/live-get` shows it as `threadId` once it exists. The chat does not open. Unlocked, the Live card opens expanded at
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
| `origin` | Optional, `gui` or `agent`. Describes the operation's entry point, not the publisher or a tenant. |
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
The `confirm-dining-share` button records a local GUI acceptance. Call
`feed/action {"id":"…","actionId":"confirm-dining-share"}` to ask the user
from the Agent API. The action takes no values. The reply includes
`requiresUserConfirmation:true` and the `eventCursor` of the Agent event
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

The description path calls the existing configured `generateUi` route with the
`taku-feed-1` vocabulary. It parses the entire returned text as one JSON object with
`summary`, `ui` and optional `actions`, then assembles the host-owned envelope.
Fences, prose, JSONL, partial JSON and malformed content fail. The gateway's nonblank
model or routing-group ID is returned on success. The file path makes no model call and retains
the original candidate. Both use the canonical `validateFeedSpec` before publication,
including conditional branches, references, graph cycles and actual repeat scopes.
Empty repeat templates check literals and expressions without inventing item values.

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
96,000 UTF-8 bytes, and bodies 96 elements. Expression nesting is bounded at 64 levels
and expanded bodies at 2,048 elements. Validation permits at most 8,192 visits and
deduplicates empty templates by element and scope. The JS claim has a 10-second startup deadline;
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

## Opt-in web cards

`feed/webMode {"enabled":true}` selects HTML for new Live and Agent cards.
`false` hides the web rows, invalidates pending publication and selects the original
card writer. Neither operation migrates, republishes or edits a legacy card.
Use the original renderer for existing native cards. Build the isolated ordinary-UID
renderer with `bash system/card-renderer/build.sh` (`--components` includes the pinned
component library) before assembling Home. Keep
its development keystore across upgrades. Home checks the signer and fails closed
if the pin is missing. See [the plan and implementation record](docs/WEB-CARDS-PLAN.md).

`feed/panel` is the shared tool for create, edit, place, remove, undo and action.
Supply request on create/edit, id for existing cards, base to guard against stale
edits, placement feed/page to move and actionId to invoke a declared action.
Agent callers read feed/get by id after acceptance. Live receives the status through
the same writer. Closing a panel only navigates away. Removal is reversible.

`feed/write` accepts a taku-web-1 file with title, html, css, size (large, medium
or small, see `CardSize`; older cards have a fixed height in dp instead),
initial state, needs, actions, optional regions and unmet. All data and action
names are document-local. Bind named inputs, and outputs with a data-field pointer. An
output named like a state value shows it from the first paint. A
need names a directory source, its args and optionally snapshot:true. A sized card may draw a design library component with
`<taku-component type="ID">` and its `data` property; feed/describe lists them in webComponents, empty when the renderer ships none. Use a presentation
module exporting a default (observations,root) function for formatting or lists. A script
action requests a module with a default attach(taku) export. `feed/write` with id, base
and script attaches one; the same file can carry the script on first publication.
The review gate reads fixture observations, never user data. A control that shows a value
from the start has it in `initial`, and a call to a dialog, window, vibration, sound, share
or clipboard function is refused, because a card has none of them. Neither browser text
nor script return values are receipts for system effects. The host keeps the
document in live_cards and its state, bounded pending events and deadlines in
card_states in FeedStore. The Agent can read them with feed/get.

The preinstalled **taku-open-access** home reference lists source permissions,
arguments, errors, control operations and limitations. Exercise the renderer
on a dedicated emulator with `ANDROID_SERIAL=emulator-PORT npm run check:web-cards-device`.
Review screenshots as well as status and geometry.

### How a web card is written

The committed card only moves forward. Work in progress is shown live and is unmistakably
work in progress (owner's decision of 2026-12-22).

- On `feat/plain-page`, a new card is a plain page (`taku-page-1`) by default: one model call writes `<style>`, `<main>` and one
  script, the renderer sanitises it, and Home shows it. No parts, gate, repair or picture comparison. `feed/authors {"route":"parts"}`
  switches new cards to the route below and `{"route":"page"}` back. A stored card is edited in the format it has. The page
  reaches the phone through `taku.watch/read/open/ask/share`; Home accepts an effect only right after a touch it forwarded to
  that card. Opening an app by its name waits at most 2 s for the list of apps, then answers `UNAVAILABLE` (手机正忙，请再试一次)
  and does not open it later. A page's `ask` and the `assistant` actions of web cards share one path: while a card's question is being opened a second
  one is `BUSY`, and the status capsule and `feed/get` `ask` (`{status:"opening"|"failed", reason}`) say what became of it. Ask Taku
  in the long-press menu and `feed/ask-taku` open the same draft without that guard and without that report. The consent sheet lists every
  source a card waits for and grants them with one press, through `sources/consent` once per source, then restarts the card once,
  300 ms after the last grant. Every other card that reads those sources does the same. Grants further apart than that, as from
  separate shell commands of an agent, restart the cards each time.
  It opens by itself once for each version that was just asked for. Agents cannot press or fill in such a page yet (`NOT_AVAILABLE`), and `feed/write` does not accept one.
- On `feat/decision-cards`, prepared parts are tried first: counter, timer, checklist, calculation, and readings and lists of
  the phone. `choice` picks them and `words` fills them in. A request they do not cover goes to the layout author. They have no
  result on unseen requests. `feed/authors` without `choice` and `words` switches them off. See "Cards made of parts" in
  [the plan](docs/WEB-CARDS-PLAN.md).
- `card.parts` (`{asked, words}`) says what such a card was made from. Only the parts author writes it. `feed/write` ignores one that
  a caller sends and drops the one that was there, because the file is then the caller's own.
- One author writes the layout, by default GPT-OSS on Cerebras. `feed/authors` is the setting for layout and behavior.
  The first route of a role writes and repairs. The second is asked once after it, if at least 5 s are left, and starts
  from the request. By default that is Gemini Helium for both roles.
- The layout author writes free HTML. It is offered the design library's components only when its route says
  `"components":true`. The gate and the renderer take them from anybody, so stored cards keep drawing.
- A route with reply `html` streams `<style>`, `<main data-size>` and then one
  `<script type="application/json">` with the rest. Other routes and Agents use one JSON object.
  The renderer reads the reply with the browser's parser and returns its parts and controls. Home reads no HTML.
- A refused layout goes back to its author with every refusal so far, up to three rounds. A refusal
  has `message`, `expected` (the accepted form) and `fragment` (the offending part). A correction
  that drops a control, source or action without an `unmet` entry is refused too. In the last round
  it is admitted and Home adds the `unmet` entry. When two files in a row are refused over the same thing, the next one
  is written anew from the request, without the refused file and without having to keep what it had.
- A receipt says `applied` for an edit only when the card looks different, by every pixel the renderer draws of the old and
  the new file with the same readings and saved values, or was moved. Otherwise it says `unchanged` and why.
- A refusal carries `fault`, a fixed name for what it is about. Messages are for reading and are never taken apart.
- Sample data answers any argument, so admission checks each need's `args` against the `argsSchema` its source publishes.
  A source cannot be published with a text argument that lacks a pattern or a description.
- The place of a card that was not admitted never shows the request. While a job runs it says so, with the aurora
  around it. Afterwards it says that the panel was not written and why, with Retry and Remove (`feed/retry`,
  `feed/remove`), until one of them is used. The gate's own words are in `modelCalls` of the receipt.
- The draft is painted by a renderer page with no way to act: it gets a cleaned copy of the HTML, no
  scripts, no data and no touches. It is held in memory and never stored. It is dimmed by a rule that no
  stylesheet of the author's can undo. Outputs with `data-field` and components are always blank in it.
- Limit: a number the author writes as ordinary text, or as the value of a `progress`, is painted as written, in the
  draft and in the card. The page cannot tell it from a label or a fact of the request, and the HTML arrives before
  the sources are declared. Nothing guesses.
- The same model writes behavior, with up to three repairs on the same kind of evidence. Without a key the phone's own model is the only author.
- The whole job has one deadline of 20 s: layout, behavior, checks and repairs. An answer that takes longer than its
  route's `patienceMs` (6 s for the fast model) is asked for again. A job that runs out says what is missing and can be retried.
- Admission gives the module a frozen `taku` and presses every script action twice, the second time in the state
  the first round left and only where the button is enabled.
- What is going on is asked of the running job (`CardRun`), never of a stored phase. When a job ends in
  any way, including a restart of Home, nothing says it is working. A card whose operations have no
  handler is reported as failed with `canRetry` until `feed/retry` connects it. Presses made before
  that are queued for the committed card.

`feed/get` returns `run` (`{step: writing|repairing|attaching, message, elapsedMs}` or null),
`preview` (`{committed:false, size, text}`, what the author has written so far, or null), `failure`
and `canRetry` beside the committed card. `feed/retry {id}` does what Retry in the capsule and in the
card menu does: it connects a card that is there without behavior, or repeats the last failed request.
It refuses with `BUSY` while a job runs and with `NOTHING_TO_RETRY` when nothing failed. The last
request is remembered in memory, except the one a card was written for, which is kept as `asked`.

## Live cards: skeletons, hydration and state

A card is one serialisable thing: what it shows (`ui.spec`), what it holds (`ui.state`) and what
can be done to it (`actions`). The host supplies everything else. Four things vary on their own
and are plain fields, not kinds of card: where the data comes from, where the card sits
(`layout.placement`), whether logic is attached, and which effects the host offers. A person, the
Live model and a device-local Agent all change a card through the same repository operations.

### What a card may now contain

* `source.id` `live`: written with the user, by voice in Taku Live, by hand or by an Agent
  through `feed/draft`. It is stored apart from Agent-published cards (see Persistence).
* `layout.placement`: `"feed"` (default, a card in the stream) or `"page"` (its own page of the
  home pager, after the app pages and before pinned Panels). A `page` card is absent from the stream;
  pinning shows it in the pinned row as well.
* Intent `{"type":"local","do":[step,…]}`: changes the card's own state and nothing else.
  A step is `{"set":"/ui/<path>","to":expr}` or `{"timer":"/ui/<path>","run":"start"|"pause"|"reset"}`.
* Catalog component `NumberInput {label, value}` (bind `value` with `$bindState`).
* Intent `{"type":"task","prompt":string,"into":"/ui/<name>"}`: work only the assistant can do in other apps, done in
  the background as one task of a conversation kept for the card (`CardTasks`). The host reports into the state object
  at `into`: `status` is `running` from the start, then `done`, `failed`, or `needs_user` when only the user can go on
  (a payment to confirm), and `message` is one short line. The assistant is told the card's id and writes there itself
  with `feed/input`; what it leaves at `running` is settled when its task ends, with its answer as the message. It is
  told never to pay or confirm what cannot be undone. A task is started only by a `SlideToAct` (`on.complete`).
  A skeleton must already include that slide. Attaching a task to an ordinary button is rejected.
  `feed/action` on a task answers `{effect:"task", taskId, into}`; `BUSY` while one is running, `TASK_NOT_STARTED`
  when the assistant did not take it (the card then shows `failed`).

### State

`ui.state` is what the card starts with: nested objects under `ui`. A value in it is one of

| Form | Meaning |
|---|---|
| a JSON literal | a value the user or an action changes |
| an expr object | a derived value, recomputed after every change; never written to |
| `{"seconds":n}` | a countdown of `n` seconds, started and stopped by actions |
| `{"until":"HH:MM"}` | a countdown to that local clock time today, running by itself |

`expr` is a literal, `{"$state":"/ui/path"}`, `{"$add"|"$sub"|"$mul"|"$div"|"$mod"|"$min"|"$max":[expr,expr]}`,
`{"$round":[expr,decimals]}`, `{"$random":[low,high]}` (whole number, ends included),
`{"$pick":arrayExpr}`, `{"$at":[arrayExpr,indexExpr]}`, `{"$length":arrayExpr}`,
`{"$if":[cond,then,else]}` with `cond` `{"$eq"|"$lt"|"$gt":[expr,expr]}`. Division by zero is 0.
An object with exactly one key from this list is an expr; anything else is data.

Native code is the only place state changes (`CardState`): a press runs the action's steps, a
bound input writes one path, and derived values are recomputed. What React Native and Agents
read is the *realised* state: derived values computed, and each timer as
`{"total":s,"left":s,"running":bool,"clock":"MM:SS"}` (`"H:MM:SS"` from one hour, and always for
`until`). A running timer is kept as the time it ends, so it is right after a restart. Setting a
timer's `running` or `left` with a `set` step does what the `timer` step does.

The renderer never holds state of its own: `getCardState` is its store's snapshot, a bound
control calls `cardInput`, a `local` action goes through `dispatchAction` like every other
action, and `onCardState` says the snapshot changed. Two mounted roots of one card (its row and
its pinned preview) therefore always agree.

State is kept per card id with a revision that grows on every change. When a card is rewritten,
a stored value is carried over if the same path still holds a value of the same JSON type;
everything else starts from the new card.

### Skeleton and hydration

`feed/draft`, the Home editor and Taku Live call `LiveCards.request`. The fast layout writer
(OpenRouter GPT-OSS 120B, or the configured UI text model) supplies only a literal skeleton.
The host translates this into the existing Feed catalog. Each element keeps its ID and position.
A button's `intent` describes its purpose. A bound control's ID names its value under `/ui`.
For example, a counter skeleton and its independently deliverable logic are

```json
{"summary":"Counter","root":"r","elements":{"r":{"type":"Column","props":{},"children":["n","up"]},"n":{"type":"Text","props":{"text":"0"}},"up":{"type":"Button","props":{"label":"Add"},"intent":"increment"}}}
```

```json
{"state":{"ui":{"count":0}},"bindings":{"n":{"text":{"$template":"${/ui/count}"}}},"actions":{"up":{"type":"local","do":[{"set":"/ui/count","to":{"$add":[{"$state":"/ui/count"},1]}}]}}}
```

The initial tree must pass catalog validation and contain content beyond the header. NumberInput, Switch, Segmented, Checklist, Pager
and LevelTrack hold their own values immediately. Pending actions carry `pending:true`.
GUI and Agent dispatch share a per-card FIFO (128 pending events, in memory). A press waits
for its handler and any older event. Replacing the skeleton invalidates outstanding events.
SlideToAct is required for background tasks. No ordinary button can acquire a task handler.

Hydration starts 1.5 seconds after publication or immediately on touch, done or Live session
end. A new edit cancels pending work. The writer receives the request history, skeleton and
sampled behaviour and design diagnostics. OpenRouter Gemini Helium uses low reasoning and
the same key. The configured UI text model handles missing keys and request failures.
The first JSON line supplies state, dynamic prop bindings and the lead handler. Further lines
add actions by ID. The renderer can use a validated prefix while the tail arrives. A later
answer cannot replace an attached handler or the tree. Each writer gets one validation retry.
The last usable version remains visible on failure. A new edit has up to 20 undo revisions.
Discard returns to the last ready card or removes an unfinished new card.

`feed/get` returns the skeleton in `live.skeleton`, the compiled card, state and revision.
`live.status` and the status in `feed/list` are writing, skeleton, attaching, ready or failed.
`live.failure` holds the latest problem for this process. Use `feed/list.pages` for page placement.
New cards default to page. An explicit placement wins over the request text. Feed or 信息流
selects the stream. Panel, 面板 and 页面 select a page. Live close returns Home and preserves cards.

### Agent methods (same provider, same repository calls as the GUI and Taku Live)

| Method | Arguments | Result |
|---|---|---|
| `feed/describe` | `{}` | `{catalog, instructions, finalizeInstructions}`: what a card may contain, as the models are told |
| `feed/draft` | `{prompt, id?, placement?, selected?}` | Starts writing; `{id, created}`. Poll `feed/get` until `live.writing` is false |
| `feed/undo` | `{id}` | `{id, revisions}`; `NOTHING_TO_UNDO` |
| `feed/discard` | `{id}` | `{id, removed}` |
| `feed/skeleton` | `{skeleton, placement?, manual?}` | Validate and publish, returning `{id,revisions}`. Use manual true to supply logic yourself without scheduling a speculative call. |
| `feed/hydrate` | `{id,logic?}` | Without logic starts the writer and returns `{id,started}`. With logic, validates one combined object as above and returns `{id,ready:true}`. Errors include INVALID_ARGUMENT, CARD_CHANGED, INVALID_CARD and INVALID_SPEC. |
| `feed/finalize` | `{id,card?}` | Compatibility alias. For a skeleton, card is the logic object. Only legacy cards without a skeleton accept a complete replacement. |
| `feed/place` | `{id, placement}` | `{id, placement}` |
| `feed/state` | `{id}` | `{state, stateRevision}` |
| `feed/input` | `{id, path, value}` | Writes one bound path; `{stateRevision}`; `READ_ONLY_STATE` for derived values, a timer's computed fields and paths outside `/ui`. A path under `/ui` that the card does not hold yet is created, since a control may bind one |
| `feed/action` | unchanged | Pending actions answer `{effect:"queued"}`. A `local` action answers `{effect:"local", stateRevision}` |

Errors: `NOT_LIVE_CARD`, `NOT_FOUND`, `NO_DRAFT`, `NOTHING_TO_UNDO`, `BUSY`, `MODEL_UNAVAILABLE`
(with the reason), `INVALID_ARGUMENT`. Events gain the operations `draft`, `undo`, `discard`,
`finalize`, `place` and `state` (one per committed state change, with the action or path).

## React Native notes

* **Live cards in the renderer.** `src/feed/cardStore.ts` is the json-render store of a card: an adapter whose snapshot is
  `getCardState(cardId).state` and whose writes call `cardInput`; it keeps nothing of its own once native state exists
  (without the native module, in the web gallery and in tests, it holds state in memory). `repairFeedSpec(spec, state,
  actions)` in `feedCatalog.ts` applies the tolerant fixes before validation and returns a note per fix; what remains
  after it is what `reportCardIssues` reports. Only model answers are repaired: a card handed to `feed/generate
  {card}` or `feed/finalize {card}` is validated as it is.
* **Pointing at an element.** While the card JSON carries `live` (it is a live card, pending or ready), every element is wrapped so that a
  press held for 500 ms selects it (`selectCardElement` with its bounds in dp inside the card); the same element again,
  or the root, clears it. Buttons and scrolling are not intercepted.
* **Two prompts.** `cardInstructions()` and `finalizeInstructions()` (exported at build time to the APK assets
  `feed/contract/card-instructions.txt` and `feed/contract/finalize-instructions.txt` by
  `scripts/export-feed-contract.ts`) describe layout and logic separately and are used for live cards only.
  `feed/generate {prompt}` keeps the plain Feed prompt, and `feed/publish` / `feed/generate` reject local actions and
  `layout.placement`: such cards are stored apart, so a build without live cards still reads every published card.

Implementation: `src/feed/` (`feedCatalog.ts` = `taku-feed-1`, `feedRegistry.tsx` renderers,
`FeedCardRoot.tsx` = `TakuFeedCard`, `native.ts` = `TakuHome` wrapper). `validateFeedSpec(spec, state, actionIds)`
is the full check (json-render structure + every element's prop schema + events + dispatched actionIds);
`npm test` runs it over `sample-feed.json`, and the root renders the card `summary` instead of a rejected
or crashing spec (never a blank card).

* **Components**: Column, Row, Spacer, Text, Value, Icon, AppHeader, CornerTag, Inset, MessageQuote, Button,
  IconButton, Tags, Segmented, ProductImage, Image, Avatar, Checklist, ProgressBar, ArcGauge, MapRoute,
  OptionRow, MediaStack, SlideToAct, Pager, Dots. Descriptions and the generation prompt live in the catalog
  (`feedCatalog.prompt()`). Colors and type are tokens only (`tone`, `variant`, `fill`).
* **Events**: Button/IconButton/OptionRow/MediaStack `press`, SlideToAct `complete` (after a confirm haptic;
  the thumb resets when `dispatchAction` settles), Segmented/Checklist/Pager `change`. Every binding must be
  `{"action":"dispatch","params":{"actionId","select?"}}` under the element field `on`, for example
  `"on":{"press":{"action":"dispatch","params":{"actionId":"open"}}}`. Elements may only use `type`, `props`,
  `children`, `visible`, `on` and `repeat`; any other field (such as `events`, which json-render ignores) and a
  Button or IconButton without `on.press` are rejected (`INVALID_SPEC` for `feed/generate`; the summary at render).
  While a dispatch is pending the button shows a spinner;
  a `{"ok":false}` result is shown under the body as text.
* **Per-page actions**: a Pager cannot change an actionId, so a card with per-page actions renders one button row
  per page with `"visible": {"$state":"/ui/page","eq":<i>}` (see `slack-uiux`), and also selects `/ui/page`.
* **State paths** used by the sample: `/ui/page` (Pager + Dots), `/ui/size` (Segmented), `/ui/done` (Checklist).
* **Sizes**: a `half` body renders square (`aspectRatio: 1`, so 158×158) and its root Column should use
  `flex: 1`; `control` bodies are 56dp tall inside the 4dp padded 64dp track.
* **Glass**: React Native cannot blur what is behind it. Sub-surfaces that are blurred in the design
  (Uber option row, Instagram front post, slide thumb) use their flat translucent token (`surface/800`, `surface/900`).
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
