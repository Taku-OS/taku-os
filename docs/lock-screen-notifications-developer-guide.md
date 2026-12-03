# Lock screen notifications on Taku OS: developer guide

This guide is for app developers. It explains how your notifications appear on the Taku OS lock
screen, what you control in the expanded card, and how to offer AI actions: the AI shortcuts menu
and the AI buttons on expanded cards.

Everything here uses Android's standard notification API (`Notification`, `NotificationManager`,
`NotificationCompat`). Taku OS adds one small contract on top: three action extras for AI actions.
Nothing in this guide needs a Taku SDK, and on other Android phones your notifications behave as
usual.

Related documents:

- [`notification-agent-actions.md`](notification-agent-actions.md): the full AI action contract, the
  provider interface and every error code.
- [`lock-screen.md`](lock-screen.md): the lock screen's design specification (sections 4.5 to 4.5.2).

## 1. What reaches the lock screen

- The lock screen shows the notifications Android itself would show there: the system notification
  pipeline after the user's lock-screen settings (*Notifications on lock screen*, *Sensitive
  notifications*, silent notifications) and your channel's settings.
- **Nothing shows until the user authenticates.** While the phone is locked, the lock screen shows
  only the date, the clock and the shortcuts. Notifications appear once the user authenticates (for
  example face unlock), on the lock screen itself.
- **Sensitive content.** When the user hides sensitive content, a sensitive notification shows your
  public version (`setPublicVersion`) if you provide one, otherwise only your app's name. It then has
  no buttons and does not expand. Provide a public version if your notification is useful without its
  private details.
- A notification that the Dynamic Island already shows as an activity (for example media or a
  navigation update) is not repeated as a card.

## 2. The compact card

Every card starts compact: a 48 dp picture, a title, and one line under it.

| Card field | Where it comes from |
| --- | --- |
| Picture | Newest message's sender icon (`MessagingStyle`), else `setLargeIcon`, else your app icon |
| Title | Newest message's sender, else `EXTRA_TITLE_BIG`, else `setContentTitle`, else your app name |
| Line | Newest message's text, else `EXTRA_BIG_TEXT`, else `setContentText`; your app name if empty |
| App name and icon | Your installed app (not the notification) |
| Time | `setWhen`, else the post time; hidden with `setShowWhen(false)` |

Taps and swipes use Android's own paths:

- A tap runs your content intent (`setContentIntent`) as a shade tap does, including
  `setAutoCancel`. An activity opens after the lock screen is dismissed.
- A swipe dismisses the notification only if it is dismissable (not ongoing, not a foreground
  service you keep).

## 3. Groups

The lock screen groups notifications **by app**: every notification of your package (for one user)
forms one group, newest first. Android's own grouping (`setGroup`, group summaries) does not change
this.

- A group holds your **10 newest** notifications. When you post an 11th, the oldest leaves the group
  on the lock screen. It stays in the notification shade and in your app.
- Collapsed, every group shows up to 3 layers: the newest notification in front and up to two faint
  card backs below it (8 dp lower and inset 12 dp per side). Only the front card shows content;
  opening the group reveals each notification. A badge on the front card's picture shows the
  group's total count inside the card. There is no external `+N` label or spacer row; consecutive
  groups sit 8 dp apart, measured from the last peeking edge. Agent `groups[].hidden` still reports
  the number beyond the visible surfaces.
- Opening or dismissing the front notification brings the next one forward. A tap on the stack opens
  the whole group.

**Recommendation:** keep each notification self-contained, and update or cancel notifications that are
no longer relevant (`NotificationManager.cancel`). A burst of near-identical notifications fills your
group and pushes older, possibly more important ones out.

## 4. The expanded card: what you control

A **long press** expands a card, and a second long press closes it. A card can expand only when your
notification defines an expanded form. Taku follows Android's own rule (`Notification.Builder`): a
notification with no style, no custom expanded view and no actions has no expanded view. Long text
alone does not make a card expandable; use `BigTextStyle` for that. If there is nothing to expand, the
card answers the long press with a small bounce and a haptic, and stays compact.

The expanded card (Figma `979:642`, `979:574`) has:

1. a header: your app icon and name, and on the right your summary text (`setSummaryText` on the
   style) if you set one;
2. a message panel: the picture, the title (`setBigContentTitle` if set), the time, and the
   conversation title or sub-text (`setSubText`);
3. what your template carries (table below);
4. up to three buttons (section 5).

| You apply | The expanded card shows | Limits |
| --- | --- | --- |
| `BigTextStyle().bigText(...)` | The full text | 12 lines |
| `MessagingStyle` with `addMessage(...)` | The latest messages, sender above each | 5 messages, 3 lines each |
| `InboxStyle().addLine(...)` | The lines, one line each | 6 lines (as Android) |
| `BigPictureStyle().bigPicture(...)` | The picture under the panel, rounded, with `setContentDescription` for accessibility | Up to 240 dp tall |
| `setProgress(max, progress, indeterminate)` | A progress bar | |
| `MediaStyle` / `CallStyle` | Their buttons | Buttons as in section 5 |
| `setCustomBigContentView(...)` (also with `DecoratedCustomViewStyle`) | Your own layout, inside the card's panel | See below |
| Only `addAction(...)` | The panel and the buttons | |

### Custom expanded layouts

- Your `RemoteViews` are inflated inside the card exactly as in the notification shade.
- Taps on your views go through the lock screen: an activity intent dismisses the lock screen first,
  a broadcast or service intent is sent directly.
- The card is light. Use colours that read on a light background, or follow the system's
  notification text colours.
- Collection items inside a custom layout (list rows with fill-in intents) currently receive the row's
  intent without its fill-in extras. Prefer plain buttons in custom expanded layouts.

## 5. Buttons

- Up to **three** of your actions show on the expanded card, as Android shows them. The last is the
  primary (dark) button; an AI action (section 6) is always primary.
- Actions with a `RemoteInput` (inline reply) and contextual (system-suggested) actions are not shown,
  except a reply action that you mark as an AI action (section 6.2).
- Each ordinary button sends your action's `PendingIntent`. An activity intent dismisses the lock screen
  first. An AI action's button runs the AI instead; for an AI reply your `PendingIntent` is sent only with
  the text the user confirmed ("Send reply"), never without RemoteInput results.
- An action needs a title; an action without a title or intent is skipped.

## 6. AI actions: AI shortcuts and AI buttons

You can let Taku's AI carry out an action for the user (drafting a reply, summarising a message,
preparing a booking) by marking one of your ordinary notification buttons as an **AI action**. You
define what the AI does; Taku provides the user interface, the model call and the user's consent.

### 6.1 The contract

Add these extras to the action with `Notification.Action.Builder.addExtras`
(`NotificationCompat.Action.Builder.addExtras` works the same):

| Extra | Required | Meaning |
| --- | --- | --- |
| `org.agentos.taku.AGENT_PROMPT` | yes | Your instruction to the AI, at most 4,000 characters. |
| `org.agentos.taku.AGENT_DATA` | no | Structured context as JSON text, at most 16,000 characters. |
| `org.agentos.taku.AGENT_RESULT` | no | `reply`, `show` (default) or `task`. |

- **Label:** the button's title is shown exactly as you wrote it, in the AI shortcuts menu and on the
  card. Taku does not rename, translate or rank AI actions.
- **Fallback:** on phones without Taku OS the extras are ignored and the button stays an ordinary
  button. Give it a sensible `PendingIntent`, for example opening your own AI reply screen.
- **Validation:** an action is not an AI action if the prompt is missing or too long, the data is too
  large, the result is not one of the three values, or a `reply` action has no free-form
  `RemoteInput`.

What the AI receives: your prompt (as a request from your app, not from the user), your data, and
this notification's content (app name, title, text, conversation title, latest messages). Both your
data and the notification text are treated as data, never as instructions. The AI only produces text:
it does not send, book, pay or call anything. Do not put secrets in `AGENT_DATA`; it is sent to the
model the user configured in Taku AI.

### 6.2 Result types

| `AGENT_RESULT` | What the user sees | What reaches your app |
| --- | --- | --- |
| `reply` | A draft in the card. The user can edit it, rewrite it (Shorter, Warmer, Cooler), Cancel, or **Send reply**. | On Send reply only: the text through this action's own `RemoteInput`, exactly like an inline reply from the shade (`RemoteInput.getResultsFromIntent`, source `SOURCE_FREE_FORM_INPUT`). |
| `show` | The AI's answer in the card, with Close. | Nothing. |
| `task` | Same as `show` in this release: the AI answers or proposes, and takes no action. | Nothing. |

A `reply` action **must** carry a `RemoteInput` with `setAllowFreeFormInput(true)`; it is the only way
the confirmed text reaches you. Handle it as you handle inline replies: read the result, send the
message, then update or cancel the notification.

```kotlin
val replyInput = RemoteInput.Builder(KEY_REPLY)
    .setLabel(getString(R.string.reply))
    .build()

val aiReply = Notification.Action.Builder(
    Icon.createWithResource(this, R.drawable.ic_reply),
    "AI Reply",                                   // shown exactly like this
    replyPendingIntent,                           // your inline-reply receiver
)
    .addRemoteInput(replyInput)
    .addExtras(Bundle().apply {
        putString("org.agentos.taku.AGENT_PROMPT", "Draft a short, friendly reply to the last message")
        putString("org.agentos.taku.AGENT_DATA", JSONObject()
            .put("channel", "#product")
            .put("myRole", "design reviewer")
            .toString())
        putString("org.agentos.taku.AGENT_RESULT", "reply")
    })
    .build()

val notification = Notification.Builder(this, CHANNEL_MESSAGES)
    .setSmallIcon(R.drawable.ic_notification)
    .setStyle(Notification.MessagingStyle(me).addMessage(text, time, mary))
    .addAction(aiReply)
    .setContentIntent(openThread)
    .build()
```

A `show` action needs no `RemoteInput`:

```kotlin
val summarize = Notification.Action.Builder(icon, "Summarize thread", openThread)
    .addExtras(Bundle().apply {
        putString("org.agentos.taku.AGENT_PROMPT", "Summarize this thread in two sentences")
        putString("org.agentos.taku.AGENT_DATA", threadDigestJson)
        putString("org.agentos.taku.AGENT_RESULT", "show")
    })
    .build()
```

### 6.3 Where AI actions appear

- **AI shortcuts menu.** The user taps the Taku button in the middle of the lock screen's bottom row.
  The menu (Figma `979:746`) lists AI actions from the notifications on screen, newest first, **one
  per notification** (its first AI action) and **at most four**. If two shortcuts have the same title,
  each also shows its app's icon. With no AI actions on screen, the Taku button opens Taku as before.
- **AI button on the expanded card.** The AI action is the card's primary button, with a sparkle
  before your title (Figma `979:783`).
- Picking either opens your notification's card, scrolls to it and starts the run. The card shows a
  working glow, then the draft (Figma `979:1033`) or the answer.
- Drafts and answers exist only in memory on the lock screen. Turning the screen off, unlocking away
  from the lock screen, or your notification being removed drops them.

### 6.4 Permission and consent

- Your app needs the App Permission Center scope **`taku.agent.invoke`** ("AI actions in
  notifications"). It is off by default for third-party apps (platform-signed apps hold it).
- Answers come from the model the user chose for Taku AI's app text processing, through the Taku
  System Assistant's Taku AI switch.
- **You do not need to ask for anything.** Your AI actions appear in the menu and on your card even
  before the user decided. When the user taps one and only consent is missing (your app's scope, the
  Taku AI switch, or both), a centred alert asks over the lock screen, like an iPhone permission alert: "Allow *your app* to use AI actions with Taku AI?",
  with what is sent to the model, and **Don't allow** / **Allow**. Allow grants exactly what is
  missing, through the same path as the App permissions screen, and the action runs at once. It grants
  the scope to the requesting app only and never changes the App Permission Center's mode: in Block
  mode (the default) your app's AI actions become the one exception the user made, and every other
  app and scope stays blocked. Don't
  allow cancels it, and your actions stay out of the menu until the screen turns off again. If the
  user switched your app off in App permissions, your AI actions do not appear.
- What consent cannot fix stays an error on the card: Taku AI paused by the user, or no model set up
  for app text processing.
- The assistant checks the grant and the switch on every run. Your app is never told whether the user
  uses AI actions; you only receive the confirmed reply (`reply`).
- Agents can grant the scope as described in
  [`notification-agent-actions.md`](notification-agent-actions.md#2-permission-takuagentinvoke).

## 7. Testing on a Taku OS device or emulator

```sh
# Grant your app the scope (auto or YOLO mode; in Block or manual mode tap Allow on the lock screen),
# then lock the phone and authenticate.
adb shell content call --uri content://org.agentos.assistant.permissions --method setScope \
  --arg '{"packageName":"com.example.chat","scope":"taku.agent.invoke","allowed":true}'

# What the lock screen shows: cards, layouts, groups and the AI shortcuts menu.
adb shell cmd statusbar lockscreen notifications      # expandable, style, layout, actions, groups
adb shell cmd statusbar lockscreen card 'KEY' expand  # the long press
adb shell cmd statusbar lockscreen ai                 # menu: the AI shortcuts; runs: their state
adb shell cmd statusbar lockscreen ai run 'KEY' INDEX # a tap on the shortcut or AI button
adb shell cmd statusbar lockscreen ai tone 'KEY' shorter
adb shell cmd statusbar lockscreen ai send 'KEY'      # "Send reply": your RemoteInput receives it
adb shell cmd statusbar lockscreen ai cancel 'KEY'
```

A run belongs to the notification content and AI action it started from. If you repost the same
key with other content (another message or conversation, a changed action), the run and its draft
end, and `ai send` answers `NOTIFICATION_CHANGED` instead of sending the old draft; run it again.

Take `KEY` and `INDEX` from `notifications` (`key`, `actions[].index`). Error codes are listed in
[`notification-agent-actions.md`](notification-agent-actions.md#4-provider-interface-systemui-and-agents)
and in the preinstalled agent documentation (`taku-open-access` skill, *Lock screen*).

## 8. Checklist

- [ ] Title and text make sense in one line each (compact card).
- [ ] A public version for sensitive notifications.
- [ ] An expandable template (`BigTextStyle`, `MessagingStyle`, `InboxStyle`, `BigPictureStyle`) or
      buttons if there is more to show.
- [ ] At most three actions, each with a title and an intent.
- [ ] AI actions: a clear title, a short prompt, data without secrets, the right result type; a
      free-form `RemoteInput` on `reply` actions, handled like an inline reply.
- [ ] Cancel or update notifications that are no longer relevant.
