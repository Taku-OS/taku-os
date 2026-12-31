# Connected services, Relay and cross-app tasks

Use the [shell helpers and access rules](../SKILL.md) for these commands.

## Connectors

Connectors link the signed-in Taku account to outside apps and services (Gmail, Slack, Notion, Google Calendar and others) through Taku's Composio gateway. The Connector page (sidebar > Connector, or `taku-agent://connectors`) and these methods share one source of truth; in a conversation the same operations are the `taku_connectors` tools (`list_apps`, `search_tools`, `execute`). No Composio key or service token is stored on the device.

```sh
A=content://org.agentos.assistant.open-access
# Every connectors method serves trusted callers only (root, system, shell, platform-signed).
# A third-party app gets PERMISSION_DENIED whatever it was granted.
# Every app with its state: connected | authorizing | available.
content call --uri $A --method connectors/list
# {signedIn, code?, gateway?:{status,code?,ray?}, stale?, statesKnown?, apps:[{id,name,category,state,readOnly?,needsAttention?,accountLabel?}]}
# Start or resume connecting.
content call --uri $A --method connectors/connect --arg '{"id":"gmail"}'
# {id,state:"authorizing",authorizeUrl}: the user must open authorizeUrl and sign in.
content call --uri $A --method connectors/disconnect --arg '{"id":"gmail"}'
# One app's tool permissions and, once connected, every tool it offers.
content call --uri $A --method connectors/detail --arg '{"id":"gmail"}'
# {id,connected,readOnly,permissions:{read,write,high_risk},options:{read:[..],write:[..],high_risk:[..]},counts?,tools?:[{tool,name,risk}],toolsCode?}
# Choose the permission for one kind of tool: allow | ask | block.
content call --uri $A --method connectors/permit --arg '{"id":"gmail","risk":"write","policy":"allow"}'
# Tools of a connected app matching the query, best match first: {tools:[{tool,name,description,risk:"read"|"write"|"high_risk",permission:"allow"|"ask",input}],total}.
content call --uri $A --method connectors/tools --arg '{"id":"gmail","query":"send email","limit":10}'
# Run a tool whose permission is allow (reads, by default). One that asks runs only from a conversation.
content call --uri $A --method connectors/execute --arg '{"id":"gmail","tool":"GMAIL_FETCH_EMAILS","arguments":{"max_results":5}}'
# {id,tool,risk,successful,data?,error?,truncated?}
# What a connected app can report when something happens there (a new email, a direct message), and which of it is switched on.
content call --uri $A --method connectors/triggers --arg '{"id":"gmail"}'
# {id,triggers:[{trigger,name,description,recommended,default,enabled,requires?:[..],config?}],enabledTotal,limit:20}
# default:true marks the triggers automatic reminders switch on for the app.
# Switch one on or off. config carries the settings named in requires, when there are any.
content call --uri $A --method connectors/trigger --arg '{"id":"gmail","trigger":"GMAIL_NEW_GMAIL_MESSAGE","enabled":true}'
# {id,trigger,enabled}
# An app's automatic reminders switch (on by default once connected): its default triggers, polling and Home Feed cards.
content call --uri $A --method connectors/reminders --arg '{"id":"gmail","enabled":false}'
# {id,reminders,connected?,status:"applied"|"pending_reconciliation",pending?:[trigger slugs or OFFLINE/GATEWAY_* codes not done at the gateway yet]}
# Automatic reminders as a whole: each app's switch and source, today's filtered events, the Feed agent, tracked items, cards and user actions.
content call --uri $A --method connectors/feed --arg '{}'
# {apps:[{id,reminders,connected,defaultTriggers,source:"triggers"|"polling"|"none",polledAt?,pollError?}],filteredToday:{<category>:n},
#  agent:{threadId,runtime,subscription,digestSchedule,turnsToday,dailyTurns,quietHours,digestAt},counts:{items,cardsShown,cardsWaiting,actionsToday},
#  items:[..],cards:[{cardId,item,app,kind,line,score,rank,createdAt,showFrom,expiresAt,shown,waiting}],actions:[{at,cardId,item,kind,app,action}]}
# cardsShown counts the cards the Home Feed holds now (feed/list), whoever removed one; an item's times carry the device's offset.
# To have a conversation hear an app's events as well (source connector, matchKey the app id or * for every app):
content call --uri $A --method events/set --arg '{"threadId":"THREAD_UUID","source":"connector","matchKey":"gmail","cadence":"batch","authorization":"proposal","permissionMode":"readOnly"}'
```

App ids: `gmail`, `slack`, `discord`, `zoom`, `google-meet`, `notion`, `google-calendar`, `google-docs`, `google-sheets`, `google-slides`, `google-drive`, `google-tasks`, `instagram`, `reddit`, `youtube`, `figma`, `google-photos`, `github`, `google-ads`.

- `connectors/list` always answers with the catalog. `code` says why it is not a fresh signed-in list: `SIGN_IN_REQUIRED` or `ACCOUNT_SETUP_REQUIRED` with `signedIn:false`, or a service failure (`GATEWAY_ERROR`, `RATE_LIMITED`, `OFFLINE`, `GATEWAY_UNAVAILABLE`, `GATEWAY_INVALID_RESPONSE`) with `signedIn:true`. After a service failure `gateway` carries the failed answer's HTTP `status`, the gateway's own error `code` and the Cloudflare request id `ray` (quote these when reporting the failure), and the states are either the gateway's last stored ones (`stale:true`) or unknown (`statesKnown:false`, every app `available`; do not conclude an app is disconnected). Tool calls then fail with the same code rather than `NOT_CONNECTED`.
- A missing or malformed connection list returns `GATEWAY_INVALID_RESPONSE`. A valid stored list can still be used as stale data. An explicit empty list means there are no connections. A disconnect requires a valid fresh list.
- `authorizing` means a sign-in was started and not finished, or (`needsAttention`) the connection expired and the user must sign in again. `connect` returns the same `authorizeUrl` for 10 minutes; after that the app is `available` again. When the sign-in ends, the gateway sends the browser to `taku-account://composio/callback?status=success|failed&toolkit=...`, which opens the Connector page; the link itself proves nothing, and the state is only ever read from the gateway with `connectors/list`. You cannot finish a sign-in for the user. Show them the Connector page or open the URL: `am start -a android.intent.action.VIEW -d "<authorizeUrl>"`.
- Risk is the gateway's: `read`, `write`, or `high_risk` (sends, publishes or deletes). Each app has a permission per risk, which the user sets in the app's sheet on the Connector page (`connectors/detail` reads it, `connectors/permit` sets it): `allow` runs without asking, `ask` needs the user's agreement for each run, `block` never runs (`ACTION_BLOCKED`) and its tools are not listed by `connectors/tools`. The standard is `read: allow`, `write: ask`, `high_risk: ask`. `high_risk` can only be `ask` or `block`, and a read-only app's `write` and `high_risk` stay `block`; any other choice answers `INVALID_ARGUMENT`. Do not change a permission unless the user asked you to. A tool whose permission is `ask` needs the user's agreement. In a conversation, `taku_connectors` `execute` shows the confirmation card itself and runs the tool only if the user confirms; a conversation in ask mode shows the card for every `write` and `high_risk` tool, whatever the app's permission. Over open access no caller can confirm for the user: such a tool answers `CONFIRMATION_REQUIRED`, and `confirmed` is not a parameter (`UNSUPPORTED_PARAMETER`).
- The confirmation card shows every argument the tool will run with, in full: a long value continues over several fields and extra arguments are shown as JSON. An action that does not fit the card (8 fields of 500 characters, 7 for a `high_risk` tool) answers `TOO_LARGE_TO_CONFIRM` and nothing runs; shorten it or split it into smaller actions. The card names the outside account when the gateway gives one, and a confirmation holds only for the Taku account and the connection it was shown for: if either changed while the card waited, the answer is `CONNECTION_CHANGED` and nothing runs; ask again.
- A conversation in read-only mode still reads from connected apps; a `write` or `high_risk` tool is refused there without a card, whatever its permission. Every conversation holds the user's data (each turn carries the memory card and board, buffered events and the current screen), so a `taku_phone` tool that sends what the model wrote or chose off the device is never read-only: `fetch_card_image` (a web address), `understand_video` (a link and question) and searches through Taku Workers to SerpAPI. A read-only conversation refuses them, except that the automatic reminders' hidden conversation fetches pictures for its cards within the limits given with its `feed` tool below; an `ask` conversation shows the approval card with every argument in full in `approvalDetails` (at most 8 parts of 2,000 characters; longer arguments are refused with `TOO_LARGE_TO_CONFIRM` and nothing is sent). Only tools declared to send nothing the model chose off the device run as reads; any other tool is an action.
- A connector call from a turn the user has stopped is not sent.
- `OUTCOME_UNKNOWN` means a `write` or `high_risk` tool was sent and no clear answer came back (timeout, dropped connection, server failure): it may or may not have happened. Do not run it again; check first with a read tool. `RESULT_TOO_LARGE` on such a tool means the change was made and only its result could not be read.
- `google-ads` is read-only: any change answers `ACTION_BLOCKED`.
- A started sign-in and the chosen permissions belong to the Taku account that made them. After another account signs in, every app starts from `available`.
- A tool call trusts a list from the last minute that showed its app connected; otherwise it reads the gateway's connections first. A connection removed elsewhere in that minute is still refused by the gateway (`NOT_CONNECTED`).
- `NOT_CONNECTED` on a tool of an app listed as `connected` means the app refused its stored sign-in (expired or withdrawn); the user reconnects it on the Connector page.
- The gateway limits each account to 60 tool runs a minute, 500 a day and 20 connect links an hour; beyond that the answer is `RATE_LIMITED`.
- Results above 200,000 characters come back cut with `truncated:true`; ask the tool for less.
- Triggers are how a connected app tells Taku that something happened, so nothing has to be asked over and over. None is on until it is switched on: in the app's sheet on the Connector page (Events), or with `connectors/trigger`. `connectors/triggers` lists what the app offers, the gateway's `recommended` ones first; `enabledTotal` counts the account's switched-on triggers across apps, at most 20 (`TRIGGER_LIMIT`), and the gateway takes 30 trigger changes an hour (`RATE_LIMITED`). A trigger with `requires` needs those settings in `config` (an object, at most 8,000 characters; the sheet has no fields for them, so it lists only the others). `config` with `enabled:false` is `INVALID_ARGUMENT`; switching off a trigger that is not on changes nothing; a trigger the app does not list is `TRIGGER_NOT_FOUND`. Disconnecting an app removes its triggers. Switching a trigger on has the outside app's events of that kind kept at Taku's gateway for up to seven days, so do it only when the user asked.
- Automatic reminders. Every connected app with a supported event source has a switch, on unless the user switched it off (`connectors/list` gives `reminders` for connected apps and `remindersSource` for every app; the app's sheet on the Connector page shows it with a question mark that explains it). On, the task service switches on the app's default triggers within 15 minutes (at once after connecting or switching on): Gmail new inbox mail; Slack direct messages; Notion new pages and comments; Google Calendar events starting within 60 minutes, cancelled, changed, and attendee answers; Google Drive comments and new shares; Google Tasks new and changed tasks; Zoom new recordings and meetings; GitHub issues assigned to the user (15 in all). Google Sheets and Docs (files shared with the user), Google Meet (ended meetings), Instagram (conversations, business accounts only) and Reddit (inbox) have no such trigger and are read with the app's read tool every 10 minutes instead; the first read only notes what is there. An Instagram conversation in that list has only its ID and when it changed, so a changed one is read again with `INSTAGRAM_LIST_ALL_MESSAGES` (the conversation argument the tool's schema names) and its event carries `latestMessages`: the 3 newest, each only `id`, `created_time`, `from` (`id`, `username`, `name`) and `message`, text cut to 1,000 characters. The privacy checks below run on the whole event, messages included; when the messages cannot be read, the event goes on without them. A read that answers without any list (Google Meet's `{}` when there are no meeting records) counts as no items, not a failure. Google Photos, Google Slides, YouTube, Discord, Figma and Google Ads have nothing to follow yet (`remindersSource:"none"`; the gateway offers no tool to list Google Photos' shared albums): the app shows an explanation without a switch, reports `reminders:false` and is not counted as on. Off, the default triggers are switched off, polling stops, the app's events are not read and its cards are withdrawn; disconnecting does the same. A trigger the gateway does not offer is not asked for again; a gateway limit (20 triggers, 30 changes an hour) waits an hour and the answer lists it under `pending`. The switch is saved on the phone first, and off takes effect there at once: polling stops and the app's cards (and any digest covering one of its items) are withdrawn before the gateway is asked anything. When the gateway cannot be reached (offline, or the connections are due to be read again), the call still succeeds with the saved `reminders`, `status:"pending_reconciliation"`, the failure under `pending` (e.g. `OFFLINE`) and no `connected`; the triggers follow at the next reconcile, retried after 3 minutes and then further apart, up to every 15 minutes. `status:"applied"` means the gateway is in line too. Verify with `connectors/list` (`reminders`) and `connectors/feed`.
- Before any event reaches the event bus, events whose text in any field is a verification or login code, an account-security notice (password reset, new sign-in, security alert, two-step verification, account recovery), a credential, an identity document or number, a card number (any Luhn-valid 13 to 19 digit number starting with 2 to 6, grouped or not), health records or government and tax notices are dropped whole, in Chinese and English, and only counted by category (`filteredToday`). Bills, orders and deliveries pass.
- The events reach the proactive event source `connector` (see [automation](automation.md)). While any app's reminders are on, the task service keeps one hidden conversation on the runtime the user selected, with two subscriptions created on the user's behalf and labelled "Automatic reminders": `connector` events of every app, batched (one minute of quiet, at most five), pre-authorized, read-only, quiet 22:00–08:00; and a schedule at 08:00 for the daily digest. Both are listed on the Proactivity page. The conversation is never listed and its turns are never announced; another runtime gets a new conversation. Its turns run on the runtime's cheaper model when the catalog names one (luna, nano, mini, lite, flash, haiku), at most 100 a day; past that the events wait in the conversation's buffer for the 08:00 digest.
- `connectors/feed` synchronizes GUI actions for tracked cards before returning `counts.actionsToday`.
  If `counts.actionSyncError` is present, totals may be incomplete. Read again for `CATCHING_UP`
  (more pages), `ACTION_SYNC_UNAVAILABLE` (provider unavailable), `FEED_LOADING` (the Feed has not
  loaded yet) or `FEED_UNAVAILABLE`. Other codes come from
  [Home Feed](home.md), including `UNKNOWN_METHOD` on an outdated Home build.
- The cards follow the Home Feed, whoever changed it. The event stream above carries only what the user did on Home, so after it the task service reads `feed/list` (at every tend, every three minutes, and whenever `connectors/feed` is read) and compares its `cards`, `pins` and `removed` with the cards it keeps as shown: one removed with `feed/remove` by an Agent or a command is a removal like the user's (recorded as `removed`, the item keeps the state in `removedByUserInStates`, and the same state is refused with `REMOVED_BY_USER`); one the Feed no longer holds at all (`feed/retract` from outside, `feed/reset`) is forgotten, and its item may get a card again. `counts.cardsShown` and `cards` leave out a card past its `expiresAt`, also before the tend withdraws it. So `cardsShown` equals the `rec.connector.` cards of `feed/list` (`cards` plus `pins`).
- Google Calendar reminders carry the publication zone (`displayTimeZone`) and, for timed events, `eventStartMillis`. After a time zone change, `feed/list` and Home show a local start and an explicitly zone-qualified summary until the new publication. A zone change during compilation returns `STALE_TURN`. Re-read local times before retrying.
- For a cancellation, retract the original reminder. A separate cancellation notice must bind the dismissal button to `params.actions.dismiss.label` and dispatch `dismiss`. An Open action used for dismissal or an unbound template (including a reused one) returns `INVALID_CARD`. Supply a corrected project and actions.
- A card whose item was cancelled goes without its event. A cancellation arrives as one event per item, and of several cancelled together not every one may arrive. So the task service looks each item that has a card up in its own app again, with the app's read tool under the read permission the user gave (not when it is `ask`): once an hour, and a minute at most after the app reported any event, at most 6 lookups every three minutes. Today that is Google Calendar (`GOOGLECALENDAR_EVENTS_GET` with `event_id` and `calendar_id:"primary"`): an answer holding the event with `status:"cancelled"` takes the card down (`feed/retract`, recorded as action `gone`), marks the item `goneAtSource:true` with a `checkReason`, and brings it back to the Feed agent as a `TRACKED_ITEM_CHECK` event, which may still publish a card about the cancellation (that card is not looked up again). A failed read, also "not found" (an event of another calendar), changes nothing. Other apps have no such lookup yet: their cards go by their event, the agent's `retract`, or their `expiresAt`.
- A woken turn decides what deserves a card and designs it with the model tool `feed`, which works only in that conversation and writes only this phone's Home Feed: `context` (the wake's events as untrusted data, up to 50 or 40,000 characters per read with `events.remaining` still to come, read on with another `context` of the same `wake`; buffered events up to 50 or 20,000 characters per read with `buffered.remaining` still waiting, read on with another `context` without `wake`; tracked items, cards, rules, timing guide (`cardTiming`) and design guide `cardDesign`: how a Feed card is wired, the rules every card of Taku's is written by (the text `genui` gives every conversation), and how it gets data and pictures; it holds no card to copy, so the agent designs each card from what the item is about), `library` (every `taku-ui` component with its props and the design tokens, as `genui capabilities` answers: `{nshVersion, takuUi:[{version, importSpecifier, docs, declarations, tokens}], ...}`; `LIBRARY_UNAVAILABLE` when the compiler cannot be asked), `track` (an item `<app id>:<the app's own ID>` with disposition `card`, `digest`, `track` or `ignore`, and an optional `nextCheckAt` up to 30 days ahead, when the item comes back as a `TRACKED_ITEM_CHECK` event; the check stays pending with a stable `eventId` until the event bus takes it, and one the bus did not take is offered again after a minute, then further apart up to an hour; at most 1,000 items are tracked, and when all of them have a card or a check to come a new item is refused with `TOO_MANY_ITEMS` while tracked ones still update), `publish`, `digest` (one card for items tracked for the digest), `retract`, `items`, `cards`. Times are given to the agent as the device's clock has them, never to be worked out: `context` answers `timeZone` (the zone set on the device now, read from `persist.sys.timezone` at every call, since the task service outlives a zone change), `now` with that zone's offset, `localNow` and, on every event, `localTimes`: each instant its payload names (a date and time with `Z` or another offset, up to 12), as `{written, local:"Thu 2026-12-31 11:39", clock:"11:39 AM", day:"yesterday"|"today"|"tomorrow"}`; tracked items and cards give `startsAt`, `endsAt`, `dueAt`, `nextCheckAt`, `showFrom` and `expiresAt` with the device's offset (`2026-12-31T11:39+08:00`). A card whose text says an item's `startsAt`, `endsAt` or `dueAt` exactly 12 hours off (11:39 PM or 23:39 for 11:39 AM) and nowhere the right time is refused with `WRONG_TIME` and the right time; a time written without AM or PM below 13:00 is never refused. When the device's time zone changes, quiet hours and the 08:00 digest move to it within half a minute, and every item with a card comes back as a `TRACKED_ITEM_CHECK` event with a `checkReason`, so its card is published again with its times in the new zone. The agent chooses when each card shows and when it goes: `publish` takes `showAt` (ISO 8601 or epoch milliseconds; now when left out or past) and a required `expiresAt`, and cards have no type. The item's own `startsAt`, `endsAt` and `dueAt` are kept with the item and do not move the card. A card shows at most 48 hours ahead and stays at most 48 hours; a time outside the limits is refused, never moved, so the agent chooses again: `MISSING_TIME` (no `expiresAt`), `INVALID_TIME`, `ALREADY_OVER` (`expiresAt` has passed), `INVALID_WINDOW` (`expiresAt` not after `showAt`), `TOO_EARLY` (more than 48 hours ahead: track the item with `nextCheckAt`), `TOO_LONG` (longer than 48 hours). Publishing the item again with new times moves its card. The digest's times are fixed: now until the next 08:00 (`FIXED_TIMES` if times are given). A card waiting for its time is shown by the task service without the model. Each card has a score from the agent (0 to 1), `createdAt` and `expiresAt`. The score gives the Feed's `rank` on the one scale of every card Taku publishes there, `1 + score + createdAt × 1e-14`, where a card made in a conversation with `genui` counts as score 0.5 (rank 1.5…): something starting within the hour or a change to today's plans (0.9), someone waiting on the user (0.8) and something due soon (0.7) stand above it, a suggestion (0.4) below, and of one score the newest is first. Home and `feed/list` order by that `rank`, highest first. `publish` also takes the card's width, `layout:{span:"full"}` (the whole row; the default) or `{span:"half"}` (a square tile; Home sets two half cards that follow each other side by side), for a card that reads as a square: one value or short fact and at most one button; anything else in `layout`, or a width on the digest, is refused with `INVALID_CARD`. The card's ID is `rec.connector.<app id>.<20 hex>` (`rec.connector.digest.<yyyymmdd>` for the digest), so a later state of the item replaces it. The card body is an [NSH project](genui.md): `publish` and `digest` take `project` (new TSX source, or `{projectId, projectRevision}` of a card published before, which `context`, `cards` and the `publish` answer give) and `params`, the facts it draws. The conversation is read-only and has no `genui` tool: the task service compiles the project itself from its source and assets (`params` stay with the card and go with it) and publishes the card as `taku-nsh-1`. A picture or a logo is a file of the project, as in every conversation: `taku_phone.fetch_card_image` gets it through the same checks and cache ([assistant](assistant.md)), and `project.assets` names it as `{"imageRef":"taku-media://cache/<id>"}`. Nobody watches this turn and it has read other people's text, so its fetch is held to more than a chat's: a public https page or file without `?` or `#` (`ADDRESS_NOT_PLAIN`) of at most 200 characters (`ADDRESS_TOO_LONG`), never an address that an event, tracked item or card the conversation read names, in this turn or an earlier one and however it is written (`ADDRESS_FROM_EVENT`), at most 4 requests a turn, refused ones included (`TOO_MANY_PICTURES`), and only while the turn is still the signed-in account's (`STALE_TURN`, `SIGN_IN_REQUIRED`). An address can still carry a few words in its path, so this is less than nothing leaving the phone: `settings --user 0 put secure taku_card_image_fetch 0` turns fetching off for every conversation, this one included (`IMAGE_FETCH_DISABLED`). A refused or missing picture never holds a card back. The buttons' labels arrive in `params.actions`, and a press calls `taku.action` with a declared action ID. Project, params and actions are checked before compiling (buttons naming declared actions, intents `open-url`, `open-app`, `ask-taku`, `reply-email`, `dismiss`, `none`, no remote addresses, at most 96 KiB) and the signed-in account, the wake, the app's switch and what the user did with the card are checked again after it, so nothing out of date is published (`STALE_TURN` when the account changed, or the item or digest was judged again, retracted or removed meanwhile); a wrong card is refused with its reasons (`INVALID_CARD`, or the compiler's code such as `COMPILE_FAILED` or `PROJECT_NOT_FOUND`) and nothing is shown instead. Card times are written as absolute local times, since a card's text is not redrawn. A message that needs the user's answer gets a suggested reply on its card: `reply-email` `{app:"gmail", threadId, to, subject, text}`, only on a card of the app it replies in (not the digest). Tapping it opens Taku's reply sheet; nothing is sent until the user taps Send. The sheet uses the Taku app's own `connectors` gateway operations, which open access does not offer (`UNSUPPORTED_CONNECTOR_ACTION`): `reply-target` `{id, cardId, actionId}` answers what will be sent (`to`, `subject`, `text`, the card's publication `revision`, any recorded send `attempt` `{revision, state:"sending"|"unknown"|"sent"}`, and a `confirmation` handle standing for the Taku account, the app's connection, the card revision and the action; `available:false` with the `attempt` once the card is gone); `reply` `{id, cardId, actionId, confirmation, text, cc?}` sends the user's text: the broker takes the thread and the recipient from the card, refuses a handle that no longer matches (the card replaced, another action, account or connection: `CONFIRMATION_STALE`, nothing sent), runs `GMAIL_REPLY_TO_THREAD` as the user confirmed, pinned to the connection shown, and takes down only that revision of the card. Every send is recorded before it goes. `REPLY_FAILED` and failures before sending (`NOT_CONNECTED`, `OFFLINE`, ...) sent nothing and the sheet may send again; `REPLY_OUTCOME_UNKNOWN` (the gateway timed out after taking the request) means it may have been sent, and every later `reply` of the card answers `REPLY_OUTCOME_UNKNOWN` without sending until the user checks their sent mail and says what happened with `reply-resolve` `{id, cardId, revision, sent}`; a sent reply is never sent again (`REPLY_ALREADY_SENT`). A reply that was sent but whose card could not be taken down answers `sent:true, cardRemoved:false`; the card goes at the next tend. An Agent replies to an email with `connectors/execute` and `GMAIL_REPLY_TO_THREAD`, which asks the user first. `feed/action` on a reply action opens the same sheet and sends nothing. A card the user removed, or marked done (`dismiss`), does not come back in the same state (`REMOVED_BY_USER`). What the user does with a card (`published`, `opened`, `asked`, `done`, `replied`, `removed`, `pinned`; `gone` when its item was cancelled in its app) is read back from the Feed's event stream (from its beginning on the first read, then from the saved cursor; at every tend and whenever `connectors/feed` is read) and kept in `actions`; nothing is learned from it yet. Read and manage the cards themselves with `feed/list`, `feed/get`, `feed/remove` and `feed/retract` ([home](home.md)). Queued work stays bound to what woke it: each wake of the conversation records the Taku account and each enabled app's generation (which changes when the app's switch goes off, it is disconnected or its connection changes), and every `track`, `publish`, `digest` and `retract` of its turn is checked against the present before anything changes: a turn woken for another account writes nothing (`STALE_TURN`), and an app switched off, disconnected or reconnected since the wake gets nothing written for it (`SOURCE_CHANGED`) while the turn's other apps still do. Another account signing in also moves the subscriptions to a new hidden conversation. A digest card records the items and apps it covers: switching one of those apps off or disconnecting it withdraws the digest, and its items of other apps stay tracked for the digest and come back at once as `TRACKED_ITEM_CHECK` events so a new digest can be made. Each published card carries a `revision`, new for every publication.
- To have another conversation hear an app's events as well, add a binding with `events/set` as above. The task service reads the account's queue every three minutes while a trigger is on or any app's reminders are on (hourly while neither and a binding listens; not at all otherwise), publishes each event and acknowledges it at the gateway. Events older than 24 hours when they are read, events of a connection that is no longer the app's present one, and notices that are not an app's report (a trigger disabled at the service) are not delivered. The gateway keeps at most 12 KB of an event: a larger one arrives with only the plain fields that could still be read (`dataTruncated`).

Errors (`code`): `SIGN_IN_REQUIRED` (no Taku account signed in; see `taku_account/status`), `ACCOUNT_SETUP_REQUIRED` (the account must finish registration or accept terms in the browser), `NOT_CONNECTED`, `UNKNOWN_CONNECTOR`, `TOOL_NOT_FOUND`, `TRIGGER_NOT_FOUND`, `TRIGGER_LIMIT`, `CONFIRMATION_REQUIRED`, `ACTION_BLOCKED`, `RATE_LIMITED`, `CREDITS_EXHAUSTED`, `OFFLINE`, `GATEWAY_UNAVAILABLE`, `GATEWAY_ERROR`, `GATEWAY_INVALID_RESPONSE` (the service answered in a form this device does not understand), `OUTCOME_UNKNOWN`, `TOO_LARGE_TO_CONFIRM` and `CONNECTION_CHANGED` (conversation card only), `RESULT_TOO_LARGE`, `INVALID_ARGUMENT`, `UNSUPPORTED_PARAMETER`, `PERMISSION_DENIED`.

Not available: Yelp and Google Maps (not connectors; Taku reaches them through its own services), Higgsfield (no managed sign-in), TikTok, Spotify and Lark (planned; they need Taku's own OAuth apps at the gateway first), a push channel for events (the phone reads the queue on a timer, so an event arrives up to a few minutes after it happened), the five apps above with nothing to follow, the model's `taku_connectors` tools in a conversation on an ACP runtime (the Feed agent there judges from the events alone), and reading a connection's tokens (they never leave the gateway).

## Taku Proxy services

Broker-owned gateway client for `https://worker.taku.ai/service/*` (Hyper3D Rodin v2, FAL, and other Taku Proxy services) authenticated with the signed-in Taku account inside `taku_broker`. In a conversation, use the `taku_service` native tools (`list_services`, `read_docs`, `list_receipts`, `call`); see [Hyper3D Rodin v2](../../taku-hyper3d/SKILL.md) for the 3D generation workflow.

```sh
# External root/shell CLI only (UID 0 / 2000). On-device Agent (UID 1000) must use native taku_service tools; third-party apps get PERMISSION_DENIED.
# Search available services from /service/catalog/v1 (free, no sign-in required).
taku_call "$D" taku_service/catalog '{"query":"hyper3d","limit":10}'
# Read one service's markdown docs from /service/docs/<service>.md (empty service for index).
taku_call "$D" taku_service/docs '{"service":"hyper3d"}'
# Inspect durable broker-local paid call receipts for the signed-in account (reconcile OUTCOME_UNKNOWN / PAID_SAVE_FAILED).
taku_call "$D" taku_service/receipts '{"requestId":"REQUEST_ID"}'
# Call a known-free endpoint (e.g. Hyper3D /status or /download with direct artifact download).
taku_call "$D" taku_service/call '{"service":"hyper3d","method":"POST","path":"/status","body":{"subscription_key":"SUB_KEY"}}'
taku_call "$D" taku_service/call '{"service":"hyper3d","method":"POST","path":"/download","body":{"task_uuid":"TASK_UUID"},"saveDir":"/data/local/agentos/work/3d/TASK_UUID"}'
```

- `taku_service/call` supports JSON (`body`, max 32 KiB UTF-8), streaming `multipart/form-data` (`fields` + `files:[{field,path,filename?,contentType?}]`, max 8 files / 24 MiB total, broker-staged into `/data/local/agentos/private/service-uploads` before confirmation), URL `query`, optional `requestId` (`X-Request-Id`), and `saveDir` (downloads returned `list`/`images`/`url` manifests over HTTPS — stripping all URL query strings — or stages raw binary responses inside broker-private `0700` storage first and publishes into `saveDir` via non-overwriting `CREATE_NEW | NOFOLLOW_LINKS` with zero temp files or unlinks in `saveDir`, max 128 MiB). All local paths must resolve inside `/data/local/agentos/work` or `/data/local/agentos/tmp` without symlinks (`PATH_NOT_ALLOWED` otherwise). Catalog paths returned by `taku_service/catalog` are normalized relative to the service (e.g. `/status`), and `call` also accepts matching `/service/<service>/...` paths.
- Gateway calls use the root network proxy when configured. For each artifact URL and redirect, the broker requires HTTPS on port 443 and validates the host's addresses before connecting: system DNS results without a proxy; with the loopback proxy, DNS-over-HTTPS A answers from `https://1.1.1.1/dns-query` fetched through the proxy (FlClash's synthetic DNS answers are never used), then `CONNECT <validated IPv4>:443` with TLS verifying the original host name. The broker guarantees only the address it sends in `CONNECT`; the loopback proxy is trusted, and a proxy configured to rewrite destinations (such as sniffing with `override-destination`) is outside this guarantee. Hosts without a public IPv4 answer, including IP literals in proxy mode, fail with `DOWNLOAD_BLOCKED`; a proxy refusal or a network failure reaching the resolver or file server fails with `DOWNLOAD_FAILED`; running out of `deadlineMs` fails with `TIMEOUT`.
- Free endpoints enforce strict schemas: `hyper3d` `POST /status` accepts only `body:{"subscription_key":"..."}` (no `files`/`fields`/`query`/`saveDir`), and `hyper3d` `POST /download` accepts only `body:{"task_uuid":"..."}` and requires `saveDir`. Billable endpoints (such as `hyper3d` `POST /rodin`, estimated at 108 credits / ~$0.30 only for tier `Gen-2.5-High` with no `addons` field and an empty query; the same call with `query:{"mode":"fast"}` has no estimate and its card says "Billed in Taku credits"; the estimate is never the charge: report credits charged only as the service's response or receipt states them, and when neither states an amount, say the call was billed in Taku credits without quoting a number) cannot be confirmed over open access (`CONFIRMATION_REQUIRED`; `confirmed`, `pin`, and `stageId` are rejected as `UNSUPPORTED_PARAMETER`): they run only from a conversation via `taku_service.call`, where the broker displays a native confirmation card showing the paying Taku account, all executed arguments (preserving raw keys, sources, and empty values) and staged file paths/digests in full (refusing with `TOO_LARGE_TO_CONFIRM` rather than truncating, and, for a billable call, with `ACCOUNT_UNIDENTIFIED` when the signed-in account has no email to show as the paying account; free calls carded in `ask` mode show the account only when there is one). Confirming a `taku_service` card requires a one-time voucher minted by a trusted first-party UI surface (`requests/read|submit|respond` over OpenAccess return `UI_CONFIRMATION_REQUIRED` to system/shell callers and `SECURE_INPUT_REQUIRED` to third-party apps).
- `readOnly` conversations refuse all `taku_service.call` and `taku_service.read_docs` requests before staging or fetching tokens (because request bodies/paths send model-chosen text to an external service), and refuse `taku_service.list_services` after reading from a connected app (`taku_service.list_receipts` remains local-only). `ask` conversations require a confirmation card showing full parameters for every `taku_service.call` (including free `/status` and `/download`).
- Errors (`code`): `SIGN_IN_REQUIRED`, `INSUFFICIENT_CREDITS`, `CONFIRMATION_REQUIRED`, `UI_CONFIRMATION_REQUIRED`, `STALE_CONFIRMATION`, `TOO_LARGE_TO_CONFIRM`, `ACCOUNT_UNIDENTIFIED`, `OUTCOME_UNKNOWN`, `PAID_SAVE_FAILED`, `REQUEST_CONFLICT`, `CONFLICT`, `TIMEOUT`, `TURN_NOT_ACTIVE`, `SERVICE_NOT_FOUND`, `ENDPOINT_NOT_FOUND`, `BAD_REQUEST`, `RATE_LIMITED`, `UPSTREAM_ERROR`, `OFFLINE`, `PATH_NOT_ALLOWED`, `FILE_NOT_FOUND`, `PAYLOAD_TOO_LARGE`, `FILE_TOO_LARGE`, `DOWNLOAD_BLOCKED`, `DOWNLOAD_FAILED`, `STORAGE_ERROR`, `INVALID_ARGUMENT`, `UNSUPPORTED_PARAMETER`, `UNSUPPORTED_SERVICE_ACTION`, `PERMISSION_DENIED`, `SECURE_INPUT_REQUIRED`.

## Network proxy for root runtimes

The broker (including the Taku Credits relay and connectors), Taku account requests, Codex and
Magpie send their traffic through the HTTP proxy in
`/data/local/agentos/network-proxy` (one line, `http://HOST:PORT`, owner `system:system`, mode 0640)
when the file exists. They run as the system user, so a file that only root can read breaks their
network calls. The broker accepts only a proxy on this phone: `HOST` must be `127.0.0.1`,
`[::1]` or `localhost`, which it maps to a fixed address without a DNS lookup; any other host
fails its network calls with a configuration error. Read it with `su 0 cat /data/local/agentos/network-proxy`; set it with
`su 0 sh -c 'printf "%s\n" http://127.0.0.1:7890 > /data/local/agentos/network-proxy && chown system:system /data/local/agentos/network-proxy && chmod 0640 /data/local/agentos/network-proxy && rm -f /data/local/agentos/network-proxy.auto'`
and remove it with `su 0 rm -f /data/local/agentos/network-proxy /data/local/agentos/network-proxy.auto`. Codex and Magpie read it when
they start; the broker and the assistant read it for every request. It is written automatically only for the
ROM's preinstalled FlClash (marker `network-proxy.auto`), and that automatic value is removed
when no preinstalled FlClash is present. An explicit setting is never changed. Unmarked
values from older images are preserved because their origin is unknown; inspect and remove
an unwanted legacy value explicitly. When setting the same URL manually, remove the marker
as shown above to release automatic ownership.

## Taku Relay

The owner’s Relay account and computer bindings are shared with My projects.
Use `content call --uri content://org.agentos.assistant.open-access --method <method> --arg '<json>'`.
Use an empty object for methods without arguments. A pairing approval binds a computer
to the account. Access to shared projects still requires the computer’s existing Steward pairing.

| Method | Arguments | Scope | Result |
| --- | --- | --- | --- |
| `taku_relay/status` | None | `taku.control` | `signedIn`, `environment` |
| `taku_relay/regions` | None | `taku.control` | Available Relay regions |
| `taku_relay/quota` | None | `taku.control` | `used`, `limit`, `effectivePlan`, `overLimit`, `upgradeRequired` |
| `taku_relay/machines` | None | `taku.control` | Machines, targets, status, online state and quota |
| `taku_relay/pairing/inspect` | `code`, format `XXXX-XXXX` | `taku.root` | Computer name, fingerprint and quota to review |
| `taku_relay/pairing/approve` | `code`, optional `displayName`, `relayRegion` | `taku.root` | The bound machine |
| `taku_relay/pairing/deny` | `code` | `taku.root` | `status: "denied"` |
| `taku_relay/machines/update` | `machineId`, at least one of `displayName`, `relayRegion` | `taku.root` | The updated machine |
| `taku_relay/machines/revoke` | `machineId` | `taku.root` | `revoked` and independently `kicked` |
| `taku_relay/client-keys` | None | `taku.control` | Public key IDs, fingerprints and status |
| `taku_relay/client-keys/revoke` | `clientKeyId` | `taku.root` | `revoked` |

`taku_relay/status` answers at once. Every other method contacts the Relay service on a bounded
worker and returns `{"pending":true,"operationId":"..."}` in `result`; invalid arguments and a
signed-out account still fail in the first call. From the same UID and Android user, replace `ID`
below with that value and poll until the final result or error:

```sh
content call --user "$(am get-current-user)" --uri content://org.agentos.assistant.open-access --method operation/status --arg '{"operationId":"ID"}'
```

Polling needs `taku.control` or `taku.root`. At most two requests per UID and four in total can be
in flight; excess work returns `OPERATION_BUSY`. A submitted request can't be cancelled
(`OPERATION_NOT_CANCELLABLE`). Up to 16 completed results are kept for up to two minutes in memory;
a missing, expired or foreign ticket returns `OPERATION_NOT_FOUND`. If the account signs out or is
replaced before its result is read, the poll returns `ERR_SESSION_REPLACED`.

Machine and client key IDs are UUIDs. Review the name, fingerprint and quota with the user
before approving. Errors include `ERR_NOT_SIGNED_IN`, `ERR_RELAY_SIGN_IN`, `ERR_SESSION_REPLACED`,
`ERR_INVALID_REQUEST`, `PAIRING_NOT_FOUND`, `MACHINE_LIMIT_REACHED`, `MACHINE_NOT_FOUND`,
`MACHINE_OFFLINE`, `MACHINE_REVOKED`, `MACHINE_SUSPENDED` and `RATE_LIMITED`. Worker errors
can include `details.retryAfter` in seconds or the quota fields on a limit rejection.
A binding is removed when `revoked` is true. A false `kicked` means the edge has yet to confirm
disconnection. After an ambiguous write failure, read the current state before retrying.
The Assistant retains the Taku account credential. Key registration and session bootstrap are
available only through the signature-checked native gateway.

## Share dining options as a WhatsApp poll

With the group chat visible, use the existing bottom Assistant entry. Enable
the Assistant's screenshot option and Android's assist screenshot access
when the request relies on chat context that the user has not typed.

For WhatsApp group meals, resolve the area in this order:
1. Use the explicit destination in the request or group chat. Do not silently
   substitute a different city even if Yelp does not cover that destination.
2. Otherwise call `taku_phone.location({"action":"dining_area"})` once. Android
   may use a network geocoder for rounded coordinates. Use the `device_area`
   city and countryCode. Never infer location from language, IP or time zone.
3. If location is unavailable or times out (`LOCATION_GEOCODER_TIMEOUT`),
   ask for the city directly. On `unsupported_region`, explain coverage and ask
   for a supported destination. Never open Yelp to check a default area.

For diagnostics the trusted owner-user provider call is
`content call --uri content://org.agentos.assistant.device-settings --method location/dining_area --arg '{}'`.
It accepts no fields and returns a ticket with `pending:true` and `operationId`.
Use the same UID and URI with `--method operation/status --arg '{"operationId":"<id>"}'`
until the result is final, or `operation/cancel` with the same argument to stop.
Do not resubmit the lookup while pending. The broker handles polling for the tool.
The final result contains only available city/region (`area`) and country
(`countryCode`), never coordinates. The tool applies coverage checks. Errors
include `LOCATION_DISABLED`, `LOCATION_PERMISSION_REQUIRED`, `LOCATION_FIX_STALE`,
`LOCATION_FIX_UNAVAILABLE`, `LOCATION_AREA_UNAVAILABLE` and `LOCATION_GEOCODER_TIMEOUT`.

State the search area and source. Search with `taku_phone.dining_nearby` first
using `groupMeal:true`, `area`, optional `countryCode`, `cuisines` and `prices`.
Never send chat text, participants, GPS coordinates or street numbers.
Use `recommendations` cards directly when at least two distinct matching names
and full branch addresses are available (more if requested). Use `yelpBusinessId`
as the stable ID and each card's own address. Group meals are API-only.
Never request Yelp on a background screen, even on failure. Report missing
results and ask to adjust the search. Respect denials and cancellations.

On Home, read `options` and `share` with `taku_call "$A" assistant/get '{}'`.
Pass the current `replyId` to `options/open`, `options/dismiss` and
`options/share/open`. Add `itemId` for `options/select`. In the share
editor, `options/share/pick-group` opens WhatsApp's own chooser and
`options/share/set-poll` takes `{replyId,question}`. After the user confirms
the destination and previewed question, `options/share/send-poll` takes
`{replyId}`. The preview includes the short Taku reference sent in the
WhatsApp question and used to verify this exact poll.
`options/share/cancel` takes `{replyId}`. The `options/share/continue-poll`
and `options/share/check-poll` actions take `{}` for the current poll task.
Share actions require `taku.root`. A stale reply or editor fails with
`REQUEST_EXPIRED`.

Use the poll flow after an explicit user decision to send the displayed
question and selected options to a specific WhatsApp group. The following
actions on `content://org.agentos.assistant.open-access` require `taku.root`
and use the same send journal as the share UI.

| Method | Arguments | Result |
| --- | --- | --- |
| `dining/poll/send-register` | `{intentId,sourceThreadId,sourceReply,groupName,question,options}` | Records the exact intent before execution. Use UUIDs for the intent and source thread, `{kind:"primary",replyId,turnId,revision,contractHash}` for the canonical completed reply, and two or more distinct option labels from that reply. |
| `dining/poll/send-status` | `{intentId}` | Reads the durable state, including any native send receipt. This read has no WhatsApp effect. |
| `dining/poll/send-bind` | `{intentId,executionThreadId?}` | Verifies the exact group in the owning WhatsApp task, prepares a single-choice poll and returns `prepared:true` and the bound execution thread. |
| `dining/poll/send` | `{intentId,executionThreadId?}` | Makes the one authorized send attempt in the prepared editor. |
| `dining/poll/send-inspect` | `{intentId,executionThreadId?}` | Reconciles the original message in the owning task after an uncertain attempt. |

The share UI submits an already registered `pollSendIntentId` through the
native composer with `action:"sendMessage"`, `includeInvocationScreenshot:false`
and `attachmentIds:[]`. The broker owns this task, including screen allocation,
exact group verification, editor preparation, a single send and receipt readback.
Do not start a parallel model turn, navigate the screen or replay the send.
Binding, sending and inspection require the original task and full phone permission.
A draft or changed target stops the task. A delivery check can only inspect the
original attempt, never prepare a new poll.

Check `send-status` before resuming a prior intent. Report success only when
`status:"sent"`, `sent:true` and an observed message `anchor` are present. If
the send result is `unknown`, inspect that intent without retrying the send.
An unavailable or ambiguous group, unmatched reply or different task returns
an error and leaves the action unverified.

If `send` or `send-inspect` returns a confirmed receipt with
`cleanupConfirmed:false` and `cleanupCode:"DINING_POLL_CLEANUP_UNVERIFIED"`, the poll
was sent. Assistant recovers its input connection, and the broker blocks further
automation until it can confirm cleanup. Use `send-status` to read the saved receipt.

### Book from the poll result

The native watcher reads votes for the original sent poll. It offers a
booking only when the observed votes have one leader. OpenTable submission
requires the user's decision for the current leader and the confirmed branch,
date, restaurant-local time, IANA zone and party size.

| Method on `content://org.agentos.assistant.open-access` | Arguments and result |
| --- | --- |
| `dining/poll/state` | `{}` reads the watches, current offer keys, booking state, and background receipt recovery status. |
| `dining/poll/watch` | `{intentId}` opens or reuses the watcher for an already confirmed send. The native poll receipt supplies its group and options. |
| `dining/poll/respond` | `{id,key,accepted}` records the user's decision after rechecking the current poll. |
| `dining/poll/booking-form`, `dining/poll/submit-booking-form` | `{id,key,revision}` reads the active form. Add `values` to submit the exact missing fields shown by the form. Dates use `YYYY-MM-DD`, times use `HH:mm`, zones use IANA names and party size is an integer. |
| `dining/poll/retry-confirmation`, `dining/poll/dismiss-confirmation` | `{id,key}` retries a known pre-submission failure after a user decision, or dismisses the current offer. |
| `dining/poll/verify-date`, `dining/poll/begin-submit`, `dining/poll/inspect` | `{id}`. On the bound OpenTable task, verify the full date, validate and perform the one native checkout attempt, and inspect the app's actual receipt. |
| `dining/poll/reconcile-date`, `dining/poll/reconcile` | `{id}`. After the booking task ends, read the full date or verified receipt from its retained OpenTable screen or the single OpenTable view already opened by the user. These calls do not send input. |

Keep the verified restaurant and exact request on that task's OpenTable
screen. Generic phone input is limited to supported navigation and form fields
in the booking task. Use `begin-submit` for final confirmation. Stop for changed
terms, a deposit, a payment prompt or an ambiguous target. `REQUEST_EXPIRED`
means the offer or form revision has changed. An equivalent reservation for
the same branch, time and party may already be confirmed or have an uncertain
checkout. Inspect or reconcile the existing attempt in either case. A verified
native receipt publishes or reuses one card in the existing Home Feed.

A saved checkout attempt also appears under the watch's `bookingRecovery`.
Read it with the same authority as the reservation UI:

```sh
content call --uri content://org.agentos.assistant.open-access \
  --method dining/poll/state --arg '{}'
```

Recovery statuses are `PENDING`, `CONFIRMED`, `NOT_FOUND`, `EXHAUSTED`, and
`EXPIRED`. The record supplies the attempt count `attempts`, the timestamps
`nextAttemptAt` and `expiresAt` in epoch milliseconds, and a diagnostic
`lastError` code when available. A pending attempt
wakes on usable network. A locked phone defers the lookup by 15 minutes or
until expiry, without using a retry. The pending notice appears when checkout
or receipt inspection fails, or the device is offline. It clears after
confirmation or when the watch leaves recovery. Taku first reads the original receipt when available.
Otherwise it can open the signed-in OpenTable app on an isolated execution
display, navigate to the existing reservation detail, and run the same
verification. Recovery can read and navigate only. It cannot submit, modify,
cancel, change an account, or start a payment.

`NOT_FOUND` means two separate checks of the loaded list for the current
OpenTable account found no matching reservation. A guest booking, another account,
an incomplete list, a pending update from OpenTable, or an unavailable
screen cannot establish server-side rejection. `EXHAUSTED` and `EXPIRED`
mean that automatic verification stopped without a verified receipt.
Keep the existing claim in every case. Only a verified receipt makes the
booking confirmed. The existing `dining/poll/reconcile` with `{id}` can read
a visible receipt without sending input.

### Add the meal to Calendar and prepare a ride

After sharing from the reservation card, the user selects **I sent it to the
original group** on the card or answers the Agent's Feed confirmation prompt.
The Calendar offer uses the verified reservation after that confirmation. Confirm the
writable calendar and meal details. An existing matching event is reused.
The resulting Feed card opens the exact saved Calendar event. The Uber
offer waits until Taku verifies that exact event's details and observes the user
leave them.

| Method on `content://org.agentos.assistant.open-access` | Arguments and result |
| --- | --- |
| `dining/poll/calendar-state`, `dining/poll/ride-state` | `{}` reads the authoritative continuation entries, including their phases and current keys. |
| `dining/poll/calendar-open`, `dining/poll/ride-open` | `{id}` opens the available offer for the reservation watch. Missing share or event-view evidence returns `DINING_CALENDAR_SHARE_REQUIRED` or `DINING_RIDE_EVENT_DETAILS_REQUIRED`. |
| `dining/poll/calendar-respond` | `{id,key,action}` where `action` is `confirm`, `edit`, `select` or `dismiss`. `select` additionally takes the numeric `calendarId`. |
| `dining/poll/ride-respond` | `{id,key,action}` where `action` is `confirm`, `edit` or `dismiss`. Confirm and edit open the native ride details form. |
| `dining/poll/ride-input-read`, `dining/poll/ride-input-cancel` | `{id,key}` reads the current form or cancels its draft. |
| `dining/poll/ride-input-save`, `dining/poll/ride-input-submit` | `{id,key,pickup,departureLocal}`. Use a real pickup address and local `YYYY-MM-DDTHH:mm` departure before the meal. Submit the actual user-approved form. |
| `dining/poll/ride-validate-plan` | `{id,pickup,departureLocal}` validates the proposed route and local departure without publishing a task. |
| `dining/poll/ride-resume-input` | `{id,taskId,turnId,requestId}` recovers the form only for the matching earlier choice-only task with verified terminal evidence. |

On the owned Uber screen, `taku_phone.inspect_uber_upcoming({})` checks the
visible Upcoming view before changing the draft. If it cannot establish
the state, ask the user to verify it. After preparing the ride, call
`taku_phone.handoff_for_review({title,summary})` to keep the same Uber
screen and draft for user control. The user verifies the live quote and
performs the final reservation and any payment in Uber.
