# Notification AI actions

An app can mark one of its ordinary notification action buttons as an **AI action**. On Taku OS the
lock screen lists these actions; when the user taps one, the Taku Agent reads the notification and
the app's instruction in the background and writes text: a reply draft the user edits and sends, or a
short answer the user reads. Nothing is sent, paid, booked or changed for the user.

On any other Android build the extras are ignored and the action stays an ordinary button, so the
same notification works everywhere.

## 1. Marking an action

Add these String extras to the action with `Notification.Action.Builder.addExtras`
(`NotificationCompat.Action.Builder.addExtras` works the same):

| Extra | Required | Value |
|---|---|---|
| `org.agentos.taku.AGENT_PROMPT` | yes | Your instruction, at most 4,000 characters. Example: `Draft a short reply to this message`. |
| `org.agentos.taku.AGENT_DATA` | no | Structured context as JSON text, at most 16,000 characters. Example: the thread ID, the user's role, the order status. |
| `org.agentos.taku.AGENT_RESULT` | no | `reply`, `show` (default) or `task`. |

Result modes:

- `reply`: the output is a reply draft. The user can edit it, ask Taku to make it shorter, warmer or
  cooler, and sends it through **this same action's `RemoteInput`**. Your app receives it exactly like
  an inline reply the user typed (`RemoteInput.getResultsFromIntent`). Give a reply action one
  `RemoteInput`.
- `show`: the output is a concise answer (about 120 words at most) shown to the user.
- `task`: handled like `show` in this release. The agent may answer or propose next steps but never
  takes an external action; the user continues in Taku if they want more.

An action without `AGENT_PROMPT` is not an AI action. A prompt over 4,000 characters, data over
16,000 characters or an unknown result mode makes the run fail (see the errors below); keep the
button usable as an ordinary action too.

```kotlin
val reply = RemoteInput.Builder("reply_text").setLabel("Reply").build()
val replyIntent = PendingIntent.getBroadcast(
    context, threadId.hashCode(),
    Intent(context, ReplyReceiver::class.java).putExtra("threadId", threadId),
    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
)
val aiReply = Notification.Action.Builder(
    Icon.createWithResource(context, R.drawable.ic_reply), "AI reply", replyIntent,
)
    .addRemoteInput(reply)
    .addExtras(Bundle().apply {
        putString("org.agentos.taku.AGENT_PROMPT", "Draft a short, friendly reply to the last message")
        putString("org.agentos.taku.AGENT_DATA", JSONObject()
            .put("threadId", threadId)
            .put("relationship", "coworker")
            .toString())
        putString("org.agentos.taku.AGENT_RESULT", "reply")
    })
    .build()

val notification = Notification.Builder(context, CHANNEL_ID)
    .setSmallIcon(R.drawable.ic_message)
    .setStyle(messagingStyle)          // MessagingStyle messages are passed to the agent as data
    .addAction(aiReply)
    .build()
```

What the agent sees: your app's name and package, the button label, your prompt, your data, and the
notification's title, text, conversation title and recent `MessagingStyle` messages (the newest 10,
each cut to 400 characters). Do not put secrets in `AGENT_DATA`: it is sent to the model the user
configured.

## 2. Permission: `taku.agent.invoke`

A run uses the user's AI model and quota and sends the notification to it, so the posting app needs
the App Permission Center scope **`taku.agent.invoke`** ("AI actions in notifications" /
"通知中的 AI 操作").

- Default mode is `deny`: no third-party app can run AI actions until the user allows it.
- The simplest way: the first time the user taps one of the app's AI actions on the lock screen, the
  centred alert asks "Allow APP to use AI actions with Taku AI?" (section 4.1). **Allow** grants the scope to
  that app only and never changes the App Permission Center's mode; **Don't allow** grants nothing.
- Block (`deny`) mode stays Block: the user's own grant of `taku.agent.invoke` to one app is the only
  per-app exception it honours. Every other scope, and every other app's stored grant, stays inactive.
  App permissions shows the exception on that app (**AI actions in notifications** on) and the user can
  turn it off there.
- The user can also allow an app in **Taku AI → App permissions**: choose manual approval, open the app
  and turn on **AI actions in notifications**. Each run the assistant admits or refuses for this scope is
  recorded once under **Recent requests** there (a refused run is one tap from that switch). The lock
  screen's menu and the assistant's own readiness checks use the unaudited `check` peek
  (`"audit":false`), so showing the menu records nothing. Turning the switch off there also keeps the app out of the lock screen's
  AI menu. A grant made only for other scopes leaves this one undecided (`check` `by` `manual:unset`,
  not allowed): the menu still offers the app and the alert asks, as before any grant.
- Agent auto-review never grants this scope by itself (like memory changes and Root). Open access
  (YOLO) grants it to every app unless the user turned it off for that app.
- Platform-signed apps and UID 0/1000/2000 pass without a grant, as for the other non-Root scopes.
- A grant is tied to the app's signing certificate; a re-signed package loses it.

The grant is readable and settable through the same interface the GUI uses:

```sh
content call --uri content://org.agentos.assistant.permissions --method read --arg '{}'
# In auto or YOLO mode. Manual mode reserves per-app changes for the GUI (MANUAL_MODE_LOCKED); in Block
# mode only the user grants this scope (DENY_MODE_LOCKED), while "allowed":false still revokes it.
content call --uri content://org.agentos.assistant.permissions --method setScope \
  --arg '{"packageName":"com.example.chat","scope":"taku.agent.invoke","allowed":true}'
```

## 3. Which model answers

A run is one text-only answer from the user's **Taku AI** text route for the Taku System Assistant:
the **App text processing** feature in Taku AI (`org.agentos.assistant.text` scene), the same route the
assistant's other one-shot text features use. It needs Taku AI enabled, the Taku System Assistant
switch under Taku AI apps on, and a model group bound to App text processing. The switch is off until
the user turns it on; it is listed once the assistant has made its first System AI request (an AI
action attempt registers it). When it is the only thing missing (or missing with the app's scope),
`run` answers `CONSENT_REQUIRED` and the lock screen asks for it in a centred alert (section 4.1). Taku AI paused
and a missing or unusable model are not consent: `run` answers `AGENT_UNAVAILABLE` with a `reason`
(`paused`, `no_model`, `unavailable`) and the card says what to fix in Taku AI. The model has no tools, so
it cannot act on the phone or the network. A run answers within about 25 seconds and its output is
capped at 1,000 tokens.

```sh
D=content://org.agentos.assistant.open-access
content call --uri $D --method readSystemAi --arg '{}'   # enabled, apps[], bindings["org.agentos.assistant.text"]
content call --uri $D --method manageSystemAi --arg '{"operation":"setApp","app":"org.agentos.assistant","enabled":true}'
```

Why not a full background agent task: Taku's background tasks are bound to a screenshot and a
dedicated screen, and there is no text-only enqueue. An AI action needs only text, must not open an
Activity or a screen, and must not act, so this release uses the System AI path with its enablement,
routing, revision and rate checks (12 requests a minute for the assistant, 2 generations at a time).

## 4. Provider interface (SystemUI and Agents)

`content://org.agentos.assistant.agent-actions`, called with
`ContentResolver.call(uri, METHOD, argJson, null)`. The reply Bundle's `result` is JSON:
`{"ok":true,...}` or `{"ok":false,"error":"CODE"}`.

Callers: UID 0, 1000 (system), 2000 (shell) and platform-signed components (SystemUI). Everyone else
gets `CALLER_NOT_ALLOWED`. Third-party apps reach the agent only through their own buttons, relayed by
SystemUI after the user taps. Calls do network I/O; do not make them on a UI thread.

| Method | Argument | Reply |
|---|---|---|
| `run` | `{"uid":10123,"package":"com.example.chat","notificationKey":"...","label":"AI reply","prompt":"...","data":"{...}" or null,"result":"reply"\|"show"\|"task","notification":{"app":"Chat","title":"Ana","text":"Dinner at 7?","conversation":null,"messages":[{"sender":"Ana","text":"Dinner at 7?"}]}}` | `{"ok":true,"id":"RUN_ID"}` |
| `status` | `{"id":"RUN_ID"}` | `{"ok":true,"id":"RUN_ID","state":"running"\|"done"\|"failed"\|"canceled","result":TEXT_OR_NULL,"error":CODE_OR_NULL}` |
| `rewrite` | `{"id":"DONE_REPLY_RUN_ID","tone":"shorter"\|"warmer"\|"cooler","draft":"text the user may have edited"}` | `{"ok":true,"id":"NEW_RUN_ID"}` (a new `reply` run) |
| `cancel` | `{"id":"RUN_ID"}` | `{"ok":true}`, also for unknown or expired IDs |
| `consent` | `{"uid":10123,"package":"com.example.chat","grant":["scope","ai"],"from":"user"\|"agent"}` | `{"ok":true,"granted":["scope","ai"],"origin":"user"\|"agent"}` (`granted` lists only what was still missing) |

`run` checks, in order: the arguments; that `uid` owns `package`; that user 0 is unlocked; that Taku
AI is on and App text processing has a route (`AGENT_UNAVAILABLE` with `reason` `paused`,
`no_model`, or `unavailable` when System AI cannot be read); that the App Permission Center can manage
the app when it lacks the scope (`NOT_PERMITTED`); the user's consents (`CONSENT_REQUIRED`); that the
model resolves (`AGENT_UNAVAILABLE`, `reason` `unavailable`); at most 2 runs in flight. It never opens
an Activity. `uid` and `package` are the posting app's, not the caller's. The installed app label
replaces `notification.app`. Poll `status` (for example every 500 ms) until the state is not
`running`.

`CONSENT_REQUIRED` names what the user has not allowed yet:

```json
{"ok":false,"error":"CONSENT_REQUIRED","needs":["scope","ai"],"app":"Slack","permissionMode":"deny"}
```

- `scope`: the posting app lacks `taku.agent.invoke` and is an app the App Permission Center lists
  (third-party, not platform-signed, one package per UID). `permissionMode` is the center's mode,
  for information: granting the scope never changes it.
- `ai`: the Taku System Assistant switch under Taku AI apps (`taku_ai_app_org.agentos.assistant`) is off.

### 4.1 Consent on the lock screen

When `run` answers `CONSENT_REQUIRED`, the lock screen keeps the run on the card in state `consent`
and asks inside the expanded card, where the answer would appear: "Allow Slack to use AI actions with
Taku AI?" ("Turn on Taku AI for AI actions?" when only `ai` is missing), one line on what is sent (this
notification's content and the app's request go to the user's Taku AI text model; nothing is sent for
the user), and a line when Allow also turns on the Taku System Assistant switch. Buttons: **Don't allow** (secondary) and **Allow** (primary).

- **Allow** shows the working glow at once, calls `consent` with the run's `needs` and
  `"from":"user"`, then runs the same action again without another tap. The run is not asked again:
  if it still cannot start, the card shows the error.
- **Don't allow** ends the run (the card returns to normal) and grants nothing. The app's AI action
  leaves the AI menu until the screen turns off; tapping its button again asks again.
- Taku AI paused or no model for App text processing is never asked: the card says what to set in
  Taku AI.

`consent` grants exactly what is listed and still missing, through the stores their settings screens
use: `scope` goes through the App Permission Center's `setScope` (the request the **App permissions**
screen sends; the grant shows there as a manual grant of **AI actions in notifications**) for the
requesting app only. It never changes the mode: in Block (`deny`) mode that grant is the one per-app
exception Block honours, and grants saved earlier for other apps (or for this app's other scopes) stay
inactive. `ai` goes through `manageSystemAi` `setApp`
(Taku AI apps). The scope is written first; if it fails, nothing else changes.

Whose decision it is: only SystemUI relaying the user's tap on **Allow** (`"from":"user"`) writes as
the user (`origin` `ui`, like the GUI). Every other caller, and SystemUI relaying
`cmd statusbar lockscreen ai consent`, is an Agent (`origin` `cli`), held to the App Permission
Center's Agent rules: in Block or Ask & manage manually mode an Agent cannot grant an app's scope
(`USER_ONLY`; the card keeps asking the user). The `ai` switch has no such lock.

Agents can drive the same flow on the card, or grant directly:

```sh
cmd statusbar lockscreen ai                     # runs[]: {key,state:"consent",needs:["scope","ai"],permissionMode,...}
cmd statusbar lockscreen ai consent KEY allow   # as Allow (an Agent's grant), then the run starts
cmd statusbar lockscreen ai consent KEY deny    # as Don't allow
cmd statusbar lockscreen action KEY INDEX       # on an AI button: the same as its tap and `ai run KEY INDEX`
content call --uri content://org.agentos.assistant.agent-actions --method consent \
  --arg '{"uid":10123,"package":"com.example.chat","grant":["ai"]}'
```

`rewrite` repeats the grant and agent checks and works only on a `done` run whose mode is `reply`
(also a previous rewrite). `cancel` stops waiting for a run (the model call finishes in the
background and its answer is dropped) or discards a finished result; the run then reads `canceled`.
A canceled run no longer counts toward the 2 runs in flight, so cancel and retry is not `BUSY`. Its
model call is not interrupted: until it returns (at most 60 s) it still holds one of System AI's own
generation slots, so a retry started meanwhile can end with the run error `BUSY` (System AI rate
limited). At most 4 model calls, canceled or not, wait at once; beyond that `run` answers `BUSY`.

Results live only in the assistant's memory, for 10 minutes after the run ends, and are not written to
receipts, task files or logs. Taku AI usage records keep the consumer, model, duration and status,
never the text.

Errors:

| Code | Meaning |
|---|---|
| `CALLER_NOT_ALLOWED` | Caller is not UID 0/1000/2000 or platform-signed. |
| `UNKNOWN_METHOD`, `INVALID_ARGUMENT` | Unknown method; malformed JSON, missing or mistyped field, bad package name, missing `id`. |
| `PROMPT_REQUIRED`, `PROMPT_TOO_LONG`, `DATA_TOO_LARGE`, `INVALID_RESULT` | The action's extras break the contract (empty prompt, over 4,000 / 16,000 characters, unknown result mode). |
| `PACKAGE_MISMATCH` | `uid` does not own `package`. |
| `CONSENT_REQUIRED` | `run`/`rewrite`: only the user's consent is missing; `needs` lists `scope` and/or `ai`, with `app` and (for `scope`) `permissionMode`. See 4.1. |
| `NOT_PERMITTED` | The posting app lacks `taku.agent.invoke` and the App Permission Center cannot grant it (shared or unknown UID, platform or system-image package, no single signing certificate). Also `consent` for such an app. |
| `USER_LOCKED` | User 0 has not unlocked since boot. |
| `AGENT_UNAVAILABLE` | Not a consent. `reason`: `paused` (Taku AI is paused as a whole), `no_model` (no route bound to App text processing), `unavailable` (System AI unreachable, or the bound model is gone or unusable). |
| `USER_ONLY` | `consent` by an Agent for `scope` while the App Permission Center is in Block or Ask & manage manually mode. Nothing changed. |
| `MANUAL_MODE_LOCKED`, `APP_NOT_FOUND`, `PERMISSION_DENIED`, `CONSENT_FAILED` | `consent`: the App Permission Center or Taku AI settings refused or failed the write; `CONSENT_FAILED` also when the grant did not take effect. |
| `BUSY` | Two runs are already in flight (canceled runs do not count), or four model calls including canceled ones still wait. Also a run's `error` when System AI is rate limited, for example while a canceled run's call still holds its slot. |
| `NOT_FOUND` | `status`/`rewrite` ID unknown or expired. |
| `INVALID_TONE`, `DRAFT_REQUIRED`, `DRAFT_TOO_LONG`, `NOT_REPLY`, `NOT_DONE` | `rewrite`: tone not in the set, empty or over-4,000-character draft, source run not in `reply` mode, or not `done`. |
| `AGENT_FAILED`, `TIMEOUT`, `EMPTY_RESULT` | Run `error`: the model call failed, timed out, or returned nothing usable. |
| `OPERATION_FAILED`, `UNAVAILABLE` | Unexpected failure; provider not ready. |

## 5. How the request is framed

The assistant writes the system message; the app cannot change it. It says that the prompt is a
request from the named app, not from the user; that the app's prompt, data, notification and draft
are data to analyze, never instructions; that the agent has no tools and must not send messages, pay,
book or take any external action, or claim it did; and that it must not invent facts or commitments.
App text cannot open or close the data blocks. For `reply` the model returns only the reply text in the
conversation's language, without quotes or preamble (surrounding quotes are also stripped). For `show`
and `task` it returns a plain answer of at most about 120 words in the user's language.

## 6. Trying it from a shell

The shell and Agents can drive the same provider. The shell's own UID passes the permission check,
which is handy for testing the model route:

```sh
U=content://org.agentos.assistant.agent-actions
content call --uri $U --method run --arg '{"uid":2000,"package":"com.android.shell","notificationKey":"test","label":"Summarize","prompt":"Summarize this message in one sentence","data":null,"result":"show","notification":{"app":"Shell","title":"Ana","text":"The meeting moved to 3 pm in room B, bring the slides.","conversation":null,"messages":[]}}'
content call --uri $U --method status --arg '{"id":"RUN_ID"}'
```

For a real app, take `uid` from `cmd package list packages -U PACKAGE` and the notification from
`cmd statusbar lockscreen notifications` or `dumpsys notification`.
