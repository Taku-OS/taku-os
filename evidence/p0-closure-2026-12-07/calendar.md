# Google Calendar P0 closure — 2026-12-07

## Scope and outcome

Universal CalendarContract provider and broker tool implemented on `origin/main` baseline
`f04b3452e` (`feat/calendar-p0-closure`). Worktree:
`/Users/ldx/.t3/worktrees/taku-os/t3-a3145396-85be4f03787d7c33`.
No other worktree modified; no push performed. Commit SHA is recorded in the final handoff.

Device: Pixel 9 `46080DLAQ002CU`, `TakuOS1.4.2-20261206103920`, production/non-root ADB.
Assistant versionCode 92 deployed with the existing development signature, preserved app data,
backup and installed-APK readback. The system broker was not replaced or remounted.

Read and non-recurring CRUD, sync requests/acknowledgements, conflicts, on-device mutual free time,
and APK pre-meeting enrichment passed real-device acceptance. Live broker delivery remains blocked
by the installed older read-only broker. RSVP transport and external-person FreeBusy are explicitly
not claimed as completed features. No real invitations/emails were sent, no real events modified.

## Implementation

- `content://org.agentos.assistant.calendar`: `call` methods `calendars`, `instances`, `get`,
  `create`, `update`, `delete`, `conflicts`, `find_free_slots`. Uses
  `AppPermissionProvider.enforceLocal(callerUid, SCOPE_TAKU_CONTROL)` before clearing identity.
  Raw insert/update/delete/query entrypoints cannot bypass that gate.
- `taku_phone.calendar` / `CalendarBridge`: same real provider. Five read actions work in read-only
  turns; create/update/delete use the existing native permission/approval flow. Unknown actions
  fail closed. No UI screen lease is needed for calendar data.
- Calendar listing includes ID, display/account names and type, primary/writable/visible/sync flags.
  Instance reads enrich Events + Attendees with epoch/ISO times, timezone, all-day, location,
  clipped description, organizer, self status, dirty/sync-ID presence and structured meeting links.
  Reads page at 50 records; windows are bounded to 366 days and 10,000 instances; oversized results
  fail explicitly rather than silently report incomplete free time.
- Pure Java `CalendarLogic`: validated URLs/host boundaries, half-open overlap, merging/clipping,
  free intervals, timezone/string/range/all-day validation. Declined/canceled/free events are excluded
  from busy calculations; all-day is configurable. Explicit selection permits writable synced Google
  secondary/shared calendars; automatic choice retains Dining's unique owned primary rule.
- Mutations require exact IDs, refuse missing/deleted rows, verify readback, return conflicts and
  request Google Calendar account sync. Updates/deletes use the base Events URI with bound `_id`
  and `deleted=0`, since Pixel rejects selection on an item URI. Recurring-series writes are refused
  until occurrence/series semantics are explicitly supported. Partial updates never silently truncate
  existing long text.
- Source producer adds `meetingLink`, `conflictCount`, `conflictTitles`; normalization bounds fields
  and the full UTF-8 payload to 8 KiB, marking `contextTruncated` when necessary. `ProactiveEventBus`
  itself is unchanged and payload-agnostic. Provider writes request an immediate scan. Due meetings
  retry each minute; other apps' edits are polled at most every 30 minutes (no persistent observer).
  Therefore a meeting newly added elsewhere less than 30 minutes ahead can still be missed.
- Built-in `taku-calendar` covers reading, confirmed writes, conflict checks, free slots, private
  calendar/notification/screenshot/SMS grants, untrusted-source extraction, pre-meeting memory
  preparation and cron briefings. It documents actual `events/set` user grants, `cadence` and
  `confirm_action`; it does not grant itself private sources or write from read-only wakes.

## Host build and tests

Preparation in this worktree: Node 22.21.1 (`PATH` below), `npm ci` in `system/agent-app`, official
Kotlin 2.3.20 toolchain under `out/toolchains/kotlin-2.3.20`, and
`bash system/assistant/build-audio-client.sh`. Initial environment failures (Node 23 engine mismatch,
missing Kotlin) were resolved without changing project dependencies. No agent-app source changed.

Commands run from the worktree root unless stated otherwise:

| Command | Final result |
| --- | --- |
| `PATH=/Users/ldx/.nvm/versions/node/v22.21.1/bin:$PATH bash system/assistant/build.sh` | PASS APK + broker; Android API check: 0 missing references |
| `bash system/assistant/test-proactive-events-host.sh` | PASS 592 checks: bus 121, events 67, sources 123, native sources 189, window 92 |
| `bash system/assistant/test-native-turn-skills-host.sh` | PASS 144 checks, including real bundled calendar skill installation/loading |
| `bash system/assistant/test-builtin-skill-host.sh` | PASS 73 checks, including calendar content upgrade/local-edit protection |
| `bash system/assistant/test-native-routing-host.sh` | PASS routing 173, family 54, socket 17, ownership 241, observed action 36, calendar definitions 14; DiningBrokerTest also passes |
| `bash system/assistant/test-agent-view-routing-host.sh` | PASS routing 96 checks/8 cases, projection 12 cases, thread order 5 checks/3 cases |
| `bash system/assistant/test-dining-calendar-host.sh` | PASS 68 checks |
| `bash system/assistant/test-calendar-host.sh` | PASS 18,028 interval/link/validation checks + 10 real request-boundary checks, including 300 randomized interval-complement trials |
| `git diff --check` | PASS |

The seven required host suites all pass; existing Kotlin/deprecation warnings remain. The calendar
permission test exercises actual NativeBridge routing with host endpoints: all five reads execute,
all three writes are blocked in read-only mode and require approval in ask mode; declines execute none.

## Pixel 9 acceptance

Deployment command (final backup path):

```sh
PATH=/Users/ldx/.nvm/versions/node/v22.21.1/bin:$PATH \
  python3 scripts/push-l3-apk.py assistant --serial 46080DLAQ002CU \
  --backup-dir "$PWD/out/calendar-pixel-backup-final"
```

Android rejects incremental installation for this system package; the deployment script's normal
streamed install succeeds. It verifies package/signature, backs up the installed APK, installs with
app data preserved, pulls the installed APK, and confirms versionCode 92 and its checksum.
Earlier backups from the debugging deployments remain only in ignored `out/`.

```sh
bash system/assistant/test-calendar-device.sh 46080DLAQ002CU --allow-synthetic-calendar-writes
```

This compiles a tiny acceptance runner, stages the compiled production broker and runner under a
unique `/data/local/tmp/taku-calendar-acceptance-*` directory, calls `PhoneNativeTools.execute`
against the real APK provider in isolated ART, and removes the staged directory on exit. No live
bindings/tasks are created by the isolated bus acceptance.

| Item | Observed result |
| --- | --- |
| Native definitions + bus | PASS `CalendarToolTest: 14 checks`; `CalendarBusDeviceTest: 5 production ART checks` for enriched payload, delivery, dedupe, verbatim context and wake generation |
| Read calendars | PASS 8 calendars; all required metadata fields present; writable synced Google primary available. Default selection correctly reports ambiguity when several owned primaries exist; explicit calendar ID used for writes. No account names/emails recorded here. |
| Read schedules/attendees | PASS 6 existing instances in the queried -1/+30-day window. All 6 returned attendee arrays; 0 had attendee records. Nonempty real-attendee reads were therefore not demonstrated on this device sample. No synthetic attendee was added. |
| Meeting links | PASS both synthetic events returned `google_meet` and exact synthetic URL `https://meet.google.com/abc-defg-hij` from location/description. No URL was opened. |
| Input validation | PASS absent event ID, blank title, invalid interval and invalid timezone rejected before writing. Invalid types/lengths, all-day rules and selection also have host coverage. |
| Create | PASS two `[Taku-Test]` events; verified local readback and `syncRequested=true` for both. |
| Google create sync | PASS both first checks returned `dirty=false`, `hasSyncId=true` after the requested sync, without any Google Calendar UI tap. |
| Update | PASS exact synthetic ID title/end change, verified readback and `syncRequested=true`. First sync check returned `dirty=false`, `hasSyncId=true`. |
| Conflict detection | PASS first synthetic candidate excluded itself and returned the second overlapping synthetic event. Writes also return their actual conflict summary. |
| Mutual free slots | PASS across all 8 on-device calendar IDs, minimum 15 minutes; one maximal free interval in the tested window. Host tests prove merge/boundary/all-day/declined/free semantics. |
| Delete | PASS both exact synthetic IDs deleted through the new native tool/provider, with verified readback; later `get` returns `CALENDAR_EVENT_NOT_FOUND`. |
| APK pre-meeting source | PASS actual scans for meetings starting in 8/10 minutes, including a real source log with `meetingLink=true conflictCount=1`. |
| Live broker delivery/wake | BLOCKED: installed broker responds `Unsupported native operation` to `proactiveEventSource`. Thus no claim of a live model wake, pre-meeting agent response, cron briefing, or installed new broker tool/skill. Production replacements pass host and isolated ART tests. |
| Cleanup | PASS raw Events query reports zero `[Taku-Test]` rows, including tombstones; raw Instances reports zero in ±366-day window. The global zero Events count also rules out an outstanding test event outside that instance window. All acceptance staging directories removed. |

Final full device runner: `CalendarDeviceTest: 92 checks passed; createdAndDeleted=2`.
An earlier failing round created 2 test events before revealing the item-URI selection restriction;
those exact prefix-verified IDs were deleted with CalendarContract directly. Final global cleanup
includes that earlier round. No real event was updated/deleted and no external attendees were added.

Sanitized actual producer log (2026-12-07, device local time):

```text
04:41:47.141 I TakuEvents: Calendar context prepared: meetingLink=true conflictCount=1
04:41:47.143 W TakuEvents: Calendar event not published: Unsupported native operation
```

Local `dirty=0` plus `_sync_id` presence is sync-adapter acknowledgement, not an independent Google
server API readback. No OAuth credential was requested or fabricated for this task.

## Remaining boundaries and next verification

1. **System broker deployment:** `/system_ext/framework/agentos-task-broker.jar` is on read-only
   `/dev/block/dm-21`, `ro.debuggable=0`, ADB UID 2000, no su. No remount/root/OTA/signing bypass was
   attempted. Integrate this commit in the normal signed OS build, then verify real user calendar
   binding, model wake, and cron briefing on that matching image. Compiled broker ART acceptance is
   not presented as a live system service replacement.
2. **RSVP:** Android does support the local attendee-update path. AOSP Calendar updates the owner's
   Attendees row; CalendarProvider maintains SELF_ATTENDEE_STATUS. Hence OAuth is **not inherently
   required for all local RSVP**. Actual organizer delivery depends on the installed account sync
   adapter, and local status/readback alone cannot prove that delivery. This task's no-real-invites/
   no-real-event-mutation constraints leave that transport unverified; the tool exposes no attendee
   write/RSVP action. Next: controlled invitation accounts with explicit authorization, exact owner
   attendee binding, response update + sync + organizer-side verification. An alternative is OAuth
   Calendar API `events.patch` for the self attendee response (`attendeesOmitted=true`, preserving
   other participants), followed by server readback. Do not label an unverified local edit as sent.
   Sources: [AOSP Calendar response implementation](https://android.googlesource.com/platform/packages/apps/Calendar/+/96cce4a/src/com/android/calendar/EventInfoFragment.java),
   [Android Events status copy](https://developer.android.com/reference/android/provider/CalendarContract.Events),
   [Google responseStatus/attendeesOmitted](https://developers.google.com/workspace/calendar/api/v3/reference/events),
   [events.patch authorization](https://developers.google.com/workspace/calendar/api/v3/reference/events/patch).
3. **External-person FreeBusy:** CalendarContract only knows calendars synchronized on-device. For
   another person's private calendar, an authorized API integration plus that calendar's access grant
   is required; an email address alone is insufficient. Next: OAuth scope such as
   `calendar.events.freebusy`/`calendar.freebusy`, explicit target calendars, `freeBusy.query` and
   per-calendar error handling. Public calendars may permit unauthenticated access; do not generalize
   the OAuth requirement to public data. No external FreeBusy result is mocked.
   Source: [Google freeBusy.query](https://developers.google.com/workspace/calendar/api/v3/reference/freebusy/query).
4. **Conservative scope:** recurring-series writes are not implemented; cross-app changes use bounded
   polling rather than a content observer; nonempty attendee data was unavailable in the sampled
   device records. These are visible limitations, not claimed passing device scenarios.

## Phase 2B Closure: RSVP + Google Calendar API v3 OAuth & External FreeBusy (2026-12-07)

- **Implementation added on `feat/calendar-p0-closure`**:
  - `CalendarGoogleApi.java`: pure-Java Google OAuth 2.0 PKCE (`buildAuthUrl`, `exchangeCode`, `refreshAccessToken`), Google Calendar API v3 `freeBusy.query` (merges external busy spans with `CalendarLogic.free` and reports per-email errors such as `notFound` via `emailErrors`/`incomplete`), and cloud RSVP `patchRsvp` (preserves all other attendees and verifies returned `responseStatus`).
  - `CalendarOAuthStore.java`: hardware-backed AES-256-GCM Keystore session storage (`calendar_oauth/session.enc`, mirroring `TakuAccountStore`), never exposing client secrets or tokens; admin OAuth setup methods (`oauth_configure`/`oauth_start`/`oauth_complete`/`oauth_clear`) restricted to UID 0/1000/2000 in `CalendarProvider`.
  - `CalendarStore.java` & `CalendarBridge.java`: added `respond` (local `CalendarContract.Attendees` update via item URI without modifying read-only `SELF_ATTENDEE_STATUS` + account sync + optional cloud `patchRsvp` verification), optional `attendees` on `create`, optional external `emails` on `find_free_slots`, and read-only `oauth_status`. `respond` is classified as a write action (blocked in `readOnly`, approval-gated in `ask`).
  - `AndroidManifest.xml` aligned sequentially back to `versionCode="82"` (`20261207-assistant`) for `main` after device verification.
- **Host tests**: `CalendarGoogleApiTest` (30 checks), `CalendarInputTest` (13 checks), `CalendarToolTest` (16 checks), `NativeBridgeRoutingTest` (179 checks), plus all 7 assistant host suites passing.
- **Live verification**:
  - **Pixel 9**: verified two-account Google invitation creation + automatic Google sync + remote guest calendar arrival (`ORG_CREATE_SYNCED=true`, `GUEST_INVITE_RECEIVED=true`), caught and fixed Android `CalendarProvider2` read-only `SELF_ATTENDEE_STATUS` restriction; test events deleted.
  - **Live Google Calendar API v3 (production `CalendarGoogleApi` + `CalendarLogic`)**:
    - OAuth PKCE code exchange (`EXCHANGE_OK=true`, 3599s TTL) and token refresh (`REFRESH_OK=true`) passed.
    - `freeBusy.query` returned the synthetic `[Taku-Test]` busy span (`busyCount=1`, `hitTestBusy=true`), computed exact 2 free slots (`freeSlots=2`), and preserved `unsharedError=notFound` for an unshared external address.
    - Cloud `patchRsvp` verified `needsAction -> accepted -> tentative` with server readback (`CLOUD_RSVP_OK=true`), and deleted the synthetic test event (`TEST_EVENT_DELETED=true`). No tokens, secrets, or account emails stored in repository.

## Final artifact identity

- `system/assistant/out/AgentOSAssistant.apk` SHA-256: `8b7c4c1d9a246314a22b26ec7725f6da8a3fba9f5960fe0f62d091ab4d7ef947`.
- `system/assistant/out/task-broker.jar` SHA-256: `36d3f2de1eee45e6beba6f1c79b9d6b50a723d3e78b02fc1edc206b71369970c`.

Final deployment completed with installed versionCode 92 and checksum readback in 34.30 seconds.
After that final APK refresh: calendarCount=8; raw Events=0 and raw Instances=0 test rows;
acceptance staging directories=0. The final refresh corrects only the bundled user-binding route
wording to `events/set`; the production CRUD implementation is identical to the 92-check device run.

## Changed files

- `docs/proactive-event-bus.md`
- `evidence/p0-closure-2026-12-07/calendar.md`
- `system/assistant/AndroidManifest.xml`
- `system/assistant/assets/skills/taku-calendar/SKILL.md`
- `system/assistant/broker/org/agentos/lab/AgentSkills.java`
- `system/assistant/broker/org/agentos/lab/CalendarBridge.java`
- `system/assistant/broker/org/agentos/lab/NativeBridge.java`
- `system/assistant/broker/org/agentos/lab/PhoneNativeTools.java`
- `system/assistant/broker/org/agentos/lab/ProactiveEventSources.java`
- `system/assistant/src/org/agentos/assistant/CalendarEventSource.java`
- `system/assistant/src/org/agentos/assistant/CalendarEventWindow.java`
- `system/assistant/src/org/agentos/assistant/CalendarLogic.java`
- `system/assistant/src/org/agentos/assistant/CalendarProvider.java`
- `system/assistant/src/org/agentos/assistant/CalendarStore.java`
- `system/assistant/src/org/agentos/assistant/DiningCalendarSelection.java`
- `system/assistant/test-agent-view-routing-host.sh`
- `system/assistant/test-calendar-device.sh`
- `system/assistant/test-calendar-host.sh`
- `system/assistant/test-native-routing-host.sh`
- `system/assistant/tests/calendar/org/agentos/assistant/CalendarInputTest.java`
- `system/assistant/tests/calendar/org/agentos/assistant/CalendarLogicTest.java`
- `system/assistant/tests/calendar/org/agentos/lab/CalendarBusDeviceTest.java`
- `system/assistant/tests/calendar/org/agentos/lab/CalendarDeviceTest.java`
- `system/assistant/tests/calendar/org/agentos/lab/CalendarToolTest.java`
- `system/assistant/tests/native-routing/org/agentos/lab/NativeBridgeRoutingTest.java`
- `system/assistant/tests/native-routing/org/agentos/lab/NativeBridgeTestDoubles.java`
- `system/assistant/tests/native-turn-skills/org/agentos/lab/NativeTurnSkillsTest.java`
- `system/assistant/tests/org/agentos/assistant/CalendarEventWindowTest.java`
- `system/assistant/tests/org/agentos/lab/BuiltinSkillUpdateTest.java`
- `system/assistant/tests/org/agentos/lab/ProactiveEventSourcesTest.java`

## December 9 review follow-up

Host validation covers field-level edits of legacy events, invitation identity, conditional
RSVP readback after an ETag conflict, approval details, and retries after failed reminder
publication. The Android API's calendar provider remains the source for the event and attendee
records. The test fixture verifies Google identity and RSVP responses without using a live account.

Isolated API 36 emulator startup was blocked by the host's available disk space. Real
CalendarContract writes and OAuth setup on that emulator still need device validation. The
earlier Pixel evidence above belongs to its recorded commit.
