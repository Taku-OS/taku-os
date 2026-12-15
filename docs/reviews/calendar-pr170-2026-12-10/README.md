# PR #170 merged-main review — 2026-12-10

Reviewed original head `3ba501870dd802fca55113f7bf23765b94c8fd4b`; merged main `405880d45866e8aedd29119fbbe90a659b8a1b68`. Source build commit: `ec014828dd843cd2c64fddac7d7f8c4898b233e7`.

## Prior review

The four blocking review items are addressed: calendar account operations require trusted callers; external FreeBusy requires writable-session approval even in full mode; Google I/O runs in bounded asynchronous jobs outside the local-store lock; cloud RSVP requires a strong ETag and verifies an existing self attendee rather than inserting one.

The ten inline CR items were checked:

1. Per-instance optional meeting-link/conflict enrichment catches failures; zero-length events do not abort subsequent meetings.
2. Updates validate and write only supplied fields, retaining oversized untouched values.
3. Event and attendee creation uses one applyBatch transaction with back references.
4. Approval details include the current event title/time and changed description preview.
5. Explicit sync is requested only if cloud RSVP did not verify; a 412 rereads and recognizes an already-applied identical RSVP.
6. OAuth completion verifies Google's actual userinfo identity before storing the account association.
7. Successfully published meetings are tracked in process; one-minute retries are reserved for failed publication.
8. Platform-signed components are admitted.
9. The bundled skill documents OAuth setup, methods, parameters, TTL and errors.
10. Added isolated-emulator acceptance against the real CalendarContract store and OAuth configuration path.

## Additional access-boundary repair

The exported CalendarProvider previously allowed ordinary apps with taku.control to enumerate all calendars, event IDs and details, conflicts and OAuth account metadata. No calendar-account ownership mapping existed. All operations now require root/system/shell or a platform-signed caller. Broad root/control grants cannot expose global device-account data. Job results additionally retain their submitting UID. The native Broker phone path still enforces session permissions and confirmation for writes and external queries.

## Validation

- Local Assistant APK and complete Broker build passed with Android API 37.0; no missing Android API references.
- npm run verify: all 62 commands passed. App typecheck, lint and all 766 tests passed.
- Manual calendar host checks: 18,028 interval checks, 54 Google API checks, asynchronous job/UID isolation and 24 input checks passed. The native routing suite passed; explicit manual --calendar run passed 193 checks including approval/decline/read-only behavior.
- Isolated emulator-5594: ordinary UID 10204 with explicit root/control grants was denied on all 17 calendar methods. Platform-signed Agent UID 10171 passed four read/error-path probes.
- Synthetic calendar CRUD, direct CalendarContract readback, overlapping-event conflicts, instances and free slots passed. OAuth configure/status/start/invalid-state/clear passed with synthetic credentials and no external token exchange. All synthetic events/calendar and OAuth configuration were removed. Evidence is in device-acceptance.json.
- Built and installed ARM64 Agent 0.5.30/code 42. SHA-256: `03d7c01f8edbdd77641e7bd5fedd75cdcbab143aaa32b64344adf8be232653b6`.
- Published release `agent-ui-0.5.30-code42-ec014828`; downloaded bytes matched before updating image/runtime-assets.lock.json. Source lock check passes.

## CI scope and limits

New Calendar tool, approval, skill, event-context and UI assertions are removed from automatic CI. The existing suites retain required production compile dependencies and updated method signatures. Calendar native approval checks are opt-in with --calendar; separate calendar host/device suites remain manual.

No real Google account/token exchange, cloud FreeBusy or remote RSVP was performed in this isolated emulator. Local CalendarContract records are synthetic; syncRequested does not establish cloud synchronization. No user calendar was modified.
