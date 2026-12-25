# Clock alarms and timers

ALWAYS use `taku_phone.clock` or the Clock CLI below to check, create, edit, toggle, or delete alarms and set timers. NEVER open the Clock UI to scroll/tap. These interfaces use the same DeskClock alarm templates and trigger instances shown by the Clock app, plus Android AlarmManager's next alarm. There is no separate alarm database.

## Native tool

Call `taku_phone.clock` with an `action` and its parameters:

| Action | Provider method | Parameters and result |
| --- | --- | --- |
| `list_alarms` | `alarms/list` | Optional strict boolean `enabledOnly` (default false), string `query` (default empty, max 256 characters). Returns `{items,total,enabledCount,nextAlarm,timezone}`. |
| `get_alarm` | `alarms/get` | Required positive integer `alarmId`. Returns one authoritative alarm or `ALARM_NOT_FOUND`. |
| `next_alarm` | `alarms/next` | No parameters. Returns `{nextAlarm,timezone}` from `AlarmManager.getNextAlarmClock()`. |
| `create_alarm` | `alarms/create` | Required integers `hour` (0..23), `minutes` (0..59); optional `label` (default empty), `days` (default []), `vibrate` (default true), `enabled` (default true). Returns a verified alarm. |
| `update_alarm` | `alarms/update` | Required `alarmId` and at least one of `hour`, `minutes`, `label`, `days`, `vibrate`, `enabled`. Merges supplied fields with the current alarm and returns the verified result. |
| `toggle_alarm` | `alarms/toggle` | Required `alarmId` and strict boolean `enabled`. Returns the verified result. |
| `delete_alarm` | `alarms/delete` | Required `alarmId`. Cancels the schedule and verifies deletion. Returns `{deleted:true,alarmId,time,label}`. |
| `set_timer` | `timer/set` | Required integer `durationSeconds` (1..86400), optional `label` (default empty). Returns `{started:true,durationSeconds,label,action:"ACTION_SET_TIMER"}` after launching DeskClock's timer intent. |
| `dismiss_timer` | `timer/dismiss` | No parameters. Returns `{requested:true,action:"ACTION_DISMISS_TIMER"}` after launching the dismissal intent; this is not verified dismissal. |

Alarm objects contain `{alarmId,hour,minutes,time,enabled,days,repeating,vibrate,label,deleteAfterUse}`. `time` is zero-padded `HH:mm`. When an active DeskClock instance exists, `nextTriggerMs` (epoch milliseconds) and `nextTriggerIso` (UTC ISO timestamp) are included. Missed, predismissed and dismissed instances are not next triggers. Do not invent a trigger by calculating from an enabled template alone. `deleteAfterUse` reports the actual DeskClock flag, including DeskClock's handling of one-shot API alarms.

`query` matches case-insensitive label substrings or `HH:mm`. Results sort by enabled descending, hour ascending, minutes ascending, then alarmId ascending. `total` and `enabledCount` describe the filtered results. `nextAlarm` is independent of filters: either null or `{triggerMs,triggerIso,packageName}`, with an additional `alarm` object when the package and trigger match a DeskClock alarm. Another clock app may own the system's next alarm. `timezone` is the device's zone ID. A missing show intent yields null `packageName`; no package is guessed.

## Inputs, scheduling and IDs

`days` is an optional array of case-insensitive `mon`, `tue`, `wed`, `thu`, `fri`, `sat`, `sun`. Duplicates are removed and output always runs Monday through Sunday. Empty `[]` means one-shot, not daily. DeskClock's bitmask uses Monday=1, Tuesday=2, Wednesday=4, Thursday=8, Friday=16, Saturday=32, Sunday=64; weekdays=31, weekend=96, daily=127. The provider translates these to `Calendar.MONDAY` through `Calendar.SUNDAY` for AlarmClock intents; Calendar's Sunday constant is not a bit position.

Labels are strings of 0..200 UTF-16 characters without control or format/bidi characters. Exact spaces are retained. Explicit `""` clears a label and `[]` clears recurrence. Omitted update fields are retained; JSON null is invalid. `enabled` and `vibrate` accept only JSON booleans, not 0/1 or strings.

Enabled creation launches `ACTION_SET_ALARM` with skip-UI enabled and waits up to 3 seconds for matching enabled template data AND an active trigger instance. DeskClock may reuse an identical existing alarm. Disabled creation inserts a disabled template directly and verifies it without scheduling.

Update and toggle keep the same `alarmId`. The ROM-patched DeskClock `ClockProvider.call` methods `update_alarm` and `set_enabled` load the existing `Alarm`, change only supplied fields, update the template, and call `AlarmStateManager.deleteAllInstances`. This unregisters old instances, stops a currently ringing AlarmService, clears notifications and cancels pending intents. If enabled, a new instance is persisted and registered through DeskClock's own state manager; both registration and deletion update AlarmManager's next alarm. `delete_alarm` unregisters all instances before deleting the template. No `TIME_SET` broadcast or delete-before-recreate template replacement is used.

These provider calls serialize mutations and wrap template/instance database changes in a transaction. Existing custom ringtone, increasing volume (crescendo), vibration, recurrence and `deleteAfterUse` are retained unless a supported field is explicitly changed. The Assistant exposes the six update fields above; the lower-level signature-protected provider also accepts `deleteAfterUse`. System service side effects cannot be rolled back with SQLite, and another writer can change the data after the call. The Assistant verifies the resulting template and instances for up to 3 seconds; after any error, re-read the authoritative list before retrying.

## Approval and CLI

`delete_alarm` ALWAYS requires native approval, including full mode. Its approval fetches the current alarm by ID and shows its time, days, label, enabled state and vibration. Other writes ask in ask mode and run in full mode. ALL writes are blocked in read-only conversations, including timers and direct/queued execution after a policy change. Do not call `confirm_action` separately. The raw trusted CLI does not display conversation approval cards; agents in a conversation must use the native tool for mutations so approval cannot be bypassed through shell commands.

Authority: `content://org.agentos.assistant.clock`. UID 0/1000/2000 and platform-signed components are trusted. Ordinary apps, including apps with broad App Permission Center grants, receive `SecurityException: CLOCK_PERMISSION_DENIED`. Authorization precedes parsing and Binder identity clearing. The ROM patch exports `content://com.android.deskclock` behind `org.agentos.permission.ACCESS_DESKCLOCK`, declared with `protectionLevel="signature"`; `call` also explicitly enforces that permission. The Assistant uses its platform-signed system identity. This requires `image/deskclock/clock-provider.patch` applied to pinned LineageOS DeskClock `f2a918d77ff90be2c18c4dfed8c09ab1b12781fb`; stock DeskClock's non-exported provider does not support this integration. The Assistant declares the normal `com.android.alarm.permission.SET_ALARM` permission and package visibility for `com.android.deskclock`.

Alarm and timer writes run on bounded workers. The native tool polls automatically. With the CLI, a result of `{"pending":true,"operationId":"..."}` means the operation is still running. From the same UID and Android user, replace `ID` below with that value and poll until the final result or error.

```sh
content call --user "$(am get-current-user)" --uri content://org.agentos.assistant.clock --method operation/status --arg '{"operationId":"ID"}'
```

Only one alarm mutation and one timer mutation can be in flight. Reads remain available during verification. A submitted write cannot be cancelled. If its outcome is unclear, read the clock again before deciding whether another write is needed. Each provider accepts at most two concurrent jobs per UID and four in total. Excess work returns `OPERATION_BUSY`. The provider retains up to 16 completed results for up to two minutes in memory. Missing or expired tickets return `OPERATION_NOT_FOUND`.

```sh
C=content://org.agentos.assistant.clock
U=$(am get-current-user)
content call --user "$U" --uri "$C" --method alarms/list --arg '{}'
content call --user "$U" --uri "$C" --method alarms/list --arg '{"enabledOnly":true,"query":"07:30"}'
content call --user "$U" --uri "$C" --method alarms/next --arg '{}'
content call --user "$U" --uri "$C" --method alarms/create --arg '{"hour":7,"minutes":30,"label":"Work","days":["mon","tue","wed","thu","fri"],"vibrate":true}'
content call --user "$U" --uri "$C" --method alarms/create --arg '{"hour":9,"minutes":0,"enabled":false}'
# Replace 42 with a current alarmId from list/create; use the returned ID after edits.
content call --user "$U" --uri "$C" --method alarms/get --arg '{"alarmId":42}'
content call --user "$U" --uri "$C" --method alarms/update --arg '{"alarmId":42,"hour":8,"days":[],"label":"Tomorrow"}'
content call --user "$U" --uri "$C" --method alarms/toggle --arg '{"alarmId":42,"enabled":false}'
content call --user "$U" --uri "$C" --method alarms/toggle --arg '{"alarmId":42,"enabled":true}'
content call --user "$U" --uri "$C" --method alarms/delete --arg '{"alarmId":42}'
content call --user "$U" --uri "$C" --method timer/set --arg '{"durationSeconds":300,"label":"Tea"}'
content call --user "$U" --uri "$C" --method timer/dismiss --arg '{}'
```

`Bundle.result` contains `{ok:true,result:...}` or `{ok:false,code,message}`. Check `ok` before using data. Native tools unwrap successful results and propagate provider failures. Untrusted callers get a Binder SecurityException instead of an envelope. Requests are limited to 32,000 characters and replies to 450,000 UTF-8 bytes.

The upstream provider's lifecycle calls use `arg` as the positive decimal alarm ID, with typed `Bundle` extras. `set_enabled` requires only boolean `enabled`; `update_alarm` accepts integers `hour` (0..23), `minutes` (0..59), `daysOfWeek` (0..127), booleans `enabled`, `vibrate`, `deleteAfterUse`, and string `label` (up to 200 characters). `delete_alarm` requires no extras. Each returns `Bundle.alarmId`, preserving the original ID. These are signature-protected internal commands; use the Assistant CLI above for normal Agent work. Errors include `CLOCK_PERMISSION_DENIED`, `CLOCK_ACTION_UNSUPPORTED`, `INVALID_ALARM_ID`, `ALARM_NOT_FOUND`, `INVALID_ARGUMENT`, `INVALID_LABEL`, and `ALARM_DELETE_NOT_VERIFIED`.

## Unavailable data and errors

Stock DeskClock does not expose an active timer list through a content provider. Timer state, timer IDs, remaining seconds, pause/resume and confirmed dismissal are unavailable through this interface. `set_timer` reports successful intent submission, not timer-store readback. `dismiss_timer` submits Android's standard request and may let DeskClock show its own selection UI; never claim a particular timer was dismissed or open Clock to select one yourself. Alarm fields outside this interface, such as custom ringtone and increasing volume, are not editable here; updates and toggles preserve those existing fields.

| Code | Meaning |
| --- | --- |
| `CLOCK_PERMISSION_DENIED` | Untrusted caller or Android denied the upstream operation. Never treat this as an empty list. |
| `INVALID_JSON`, `REQUEST_TOO_LARGE` | Malformed/non-object/trailing JSON or request above the bound. |
| `INVALID_HOUR`, `INVALID_MINUTES`, `INVALID_LABEL`, `INVALID_DAYS`, `INVALID_DURATION` | Invalid field type, value or range. |
| `INVALID_ALARM_ID`, `INVALID_QUERY`, `INVALID_ARGUMENT` | Invalid ID/query/boolean, or update without a mutable field. |
| `ALARM_NOT_FOUND` | No current template for that ID; refresh the list. |
| `ALARM_CREATE_NOT_VERIFIED`, `ALARM_UPDATE_NOT_VERIFIED`, `ALARM_DELETE_NOT_VERIFIED` | The required post-write state was not observed within the verification window. Changes may already have happened; re-read before retrying. |
| `CLOCK_OPERATION_INTERRUPTED` | Verification was interrupted; re-read to discover any completed writes. |
| `CLOCK_APP_UNAVAILABLE`, `CLOCK_SOURCE_UNAVAILABLE`, `CLOCK_SERVICE_UNAVAILABLE`, `CLOCK_PROVIDER_ERROR` | Missing handler, missing cursor/provider response, missing AlarmManager, or unexpected internal/upstream failure. |
| `CLOCK_ACTION_UNSUPPORTED` | Unknown action/method, including timer-list requests. |
| `TOO_LARGE_TO_CONFIRM` | Exact approval details exceed the native card's capacity. |
| `RESULT_TOO_LARGE_NARROW_QUERY` | Reply exceeds the bound; narrow query or enabled filter. |
| `CURRENT_ANDROID_USER_UNAVAILABLE` | Broker could not resolve the active Android user; it never substitutes another user. |
