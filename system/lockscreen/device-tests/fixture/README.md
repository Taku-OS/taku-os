# Notification Demo (third-party acceptance fixture)

Independent test certificate, ordinary application UID, no network permission and no platform
signature. Not included in production images. The app uses standard Android notifications and
Taku's documented action extras; it has no direct access to lockscreen or AI internals.

Build: `bash system/lockscreen/device-tests/fixture/build.sh`.
Install `out/lockscreen-notification-demo/NotificationDemo.apk` on an isolated emulator, grant
`android.permission.POST_NOTIFICATIONS`, then open Notification Demo. Its three buttons are also
available through the same activity:

```sh
adb -s SERIAL shell am start -f 0x10008000 -n org.taku.demo.notifications/.Demo --es scenario messages
adb -s SERIAL shell am start -f 0x10008000 -n org.taku.demo.notifications/.Demo --es scenario custom
adb -s SERIAL shell am start -f 0x10008000 -n org.taku.demo.notifications/.Demo --es scenario clear
adb -s SERIAL shell run-as org.taku.demo.notifications cat files/last-event.json
```

- `messages`: Mary sender photo through `Person.icon`, application icon fallback on other cards,
  ordinary grouping, and AI **Add to tasks** / **Reply** actions.
- `custom`: real app-owned `RemoteViews`, a local **Mark reviewed** callback, and AI **Summarize**.
- `last-event.json`: actual last PendingIntent callback, including received RemoteInput text.
  It does not exist before a callback. No message is sent to a person or external service.
- AI generation uses the user's configured text model and requires the same consent as any
  third-party app. Do not replace a missing model response with canned success text. `task` produces
  a proposal only; it does not create a task in this release.

Use `cmd statusbar lockscreen notifications`, `card KEY expand`, and `ai` / `ai run KEY INDEX` /
`ai tone KEY shorter` / `ai send KEY` to verify the same state as the GUI. Consent remains governed
by the central permission center. See `docs/notification-agent-actions.md`.

`res/drawable/mary.png` is the sender-image asset from the user-provided Figma design
MdImIDNqePpNZ62C0GLArW, node 979:662 (export e807e9e5-6145-4b41-9414-02061dbaa2d8).
It is fixture content, not a built-in fallback avatar. The speech-bubble application icon is
specific to this demo; the app does not impersonate Slack or another installed service.
