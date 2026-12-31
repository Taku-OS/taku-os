# Personal event sources on Android 16

These screenshots show synthetic data on a disposable offline API 36 arm64-v8a emulator. The selected meeting, task, places and plugin receipts are fixtures. No chat account, real location, third-party interaction or model call was needed.

| One calendar instance and optional sources | Task result link and receipt history |
| --- | --- |
| ![Event sources showing the selected Workshop occurrence and opt-in controls](calendar.png) | ![An accepted suggestion, Studio and Office arrivals and a completed delegated task](activity.png) |

## Reproduce the calendar checks

Install matching Memory and Assistant builds on a disposable English emulator. Use a local writable calendar, grant Assistant calendar access and grant Memory notification access. Start with an empty selection and a synthetic future event on the first picker page. These checks change permissions. Do not run them on a personal device.

```sh
tests=system/memory/tests/personal-decisions
python3 "$tests/calendar_access.py" "$ANDROID_SERIAL" "$EVENT_ID"
python3 "$tests/calendar_editor.py" "$ANDROID_SERIAL" "$CALENDAR_ID"
python3 "$tests/calendar_delivery.py" "$ANDROID_SERIAL" "$CALENDAR_ID"
```

- The first check revokes and restores access without reading Memory between those operations, then tests both providers while access is denied.
- The second accepts the Android notification prompt from the editor. Both providers expose the selection and reselecting it keeps the alert checked. A write through the trusted provider also appeared in the GUI.
- The third creates two events with the same title and start. An email-only reminder leaves Memory eligible. A device alert takes priority. Restoring notifications inside the lead window produces one Memory notice for the email-only occurrence.
- The calendar scripts remove their temporary selections and events. Discard the emulator overlay to restore permission flags and test state.

## Coverage and limits

The Memory instrumentation suites passed 84 source checks, 470 recall and conflict checks, 100 explicit memory checks and 13 hybrid checks. The source suite uses controlled provider responses and real Memory storage. It exercises delayed denials after a fresh selection, permission changes during a first selection, overlapping reads, a policy write during IPC, a four-minute outage recovery window, pruning while another alert is due, a linked excerpt beyond the first 32 choices, task origin checks and receipt ordering. The receipt host tests simulate JobScheduler rejection after the Broker accepted an event and check that only the projected receipt is retried. The host bus tests match calendar proposals by calendar ID, event ID, start and end. They do not measure notification visibility to a person.

For a short outage, a synthetic event was about four minutes away. With the Assistant calendar gateway disabled, the test removed the original local alert and triggered the Memory receiver. The next alarm was scheduled about 176 seconds before the start. After the gateway was restored the test observed only the Android notification list. Memory posted the notification about 129 seconds before the start. These times describe one run.

A UID 1000 test driver ran the native Broker with a synthetic handoff. Finishing the task twice left one entry. Tapping that entry opened the matching result. A signed producer fixture submitted two distinct place IDs and a choice receipt. An acceptance without a presentation was rejected. With the Memory provider disabled, the receipt job stayed pending. After restoring the provider and running the pending job it delivered the receipt. The host choice tests use simulated notifications and time.

No physical-device delivery latency, third-party calendar notification reliability, battery impact or full ROM boot was measured. Android can defer inexact alarms. The permission-change test exercises a running Memory observer while Android terminates Assistant. It does not simulate a force-stopped Memory package.
