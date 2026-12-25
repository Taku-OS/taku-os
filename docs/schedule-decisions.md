# Schedule decisions

A decision describes an overlap between a confirmed, currently shared plan and a final invitation to the device owner. Memory computes the overlap in absolute time. A meeting ending when the next begins has zero overlap. A separate opt-in lets Memory present notification conflicts on Home. Decisions never send messages or write to a calendar.

## Inputs

Notifications enter through the existing [proactive event bus](proactive-event-bus.md). Only a receipt carrying the normalized notification version can start classification. The broker requests the eligible text once, after opening the model session. The selected app, notification permission, pending version, model choice and availability of shared plans are checked at handoff. Local capture and ordinary message reminders have independent settings.

The notification listener owns ordinary reminders for all observed apps. A comparison uses the event bus version. Other posts use the captured record ID. A keyless accessibility observation cannot initiate a reminder. An older post or removal cannot replace a newer one. During a repost, pending model reads wait outside the store lock. The same version releases the original work once. A different version invalidates it.

A comparison may stop because the last plan disappeared or its model changed. Ordinary reminder eligibility survives those changes and the expiry of comparison replay markers. Removing the notification, forgetting its record or revoking source access cancels pending work. Regranting access cannot revive an earlier job.

Memory checks the record and source grant at model input and delivery. A captured prompt lives only in process memory. System hints, Android notifications and Home writes recheck eligibility immediately before publishing and settle a late write if cancellation races publication.

Memory remembers the last 32 normalized versions for each active notification key. If an older version reappears with the current posting timestamp, the current version wins even when no conversation subscribes to the event. An edit with a later posting time may restore earlier wording.

A comparison reservation starts when Android posts the notification. Its 12-second deadline includes time in the publication queue. Memory withdraws the previous decision if the current receipt never arrives and ignores late callbacks. The publisher waits up to 10 seconds for a provider call, with at most two outstanding Binder calls and no automatic retry. The two-minute input lease starts only after the receipt is accepted.

After removal, Memory keeps only the notification key and last Android posting time for up to two minutes in this process. It rejects an older or equal posting during that window. A genuinely newer notification may reuse the same key and wording. The comparison cache admits up to 32 accepted notification keys. Waiting for a bus receipt does not consume a slot. When full, the cache reclaims the oldest unrelated, terminal or expired entry. A key awaiting a receipt, an in-flight model job and a still-valid invitation stay protected. If all slots are protected the new comparison is skipped. Normal capture and independent bus subscriptions are unaffected.

Live Mode and Skydive have a session API for trusted adapters. This API does not start either product or authorize microphone, screen or transcript collection. A session owner must already have permission to use its final observation for comparison. It must close the session on consent loss, session end or handoff. Only send a final semantic result. Keep media, partial transcripts, screen text, caller names and instructions out of the request.

All three paths use the same typed invitation, clock, calendar rules and decision revisions. Time fields ending in `At` are Unix milliseconds. Selection times are local ISO minutes in the supplied IANA zone. An adapter resolves relative phrases against the observation time. A partial time, an unclear addressee or an ambiguous zone cannot establish an invitation.

## Session owner contract

Call `content://org.agentos.memory` from the signed owner or its trusted platform bridge with `org.agentos.memory.ACCESS_MEMORY`. Use `ContentResolver.call(uri, method, json.toString(), extras)`. The result string in the returned Bundle contains `ok` and either `result` or `message`.

Create one new Binder per authorized session. Keep it alive in the owning process and pass the same `Bundle().apply { putBinder("grant", binder) }` on all three calls. The service checks the caller UID, session ID, binder lifetime and deadline. An ordinary CLI JSON call has no session binder. A model output cannot choose a source or grant.

| Method | Required fields | Effect |
| --- | --- | --- |
| `invitationOpen` | `origin` (`LIVE_MODE` or `SKYDIVE`), `sessionId`, `expiresAt` | Opens a bounded session. A grant cannot be shared between origins. |
| `invitationUpdate` | `sessionId`, `eventId`, `revision`, `observedAt`, `expiresAt`, `final=true`, `selection` | Accepts a new event or a newer revision. The result includes an opaque invitation reference. The earlier expiry of the session and event applies. |
| `invitationClose` | `sessionId` | Withdraws this session's evidence. Binder death and expiry also withdraw it. |

Use a stable event ID within the session. For Live Mode, keep the transcript entry ID across partial and final updates and submit only the final one. For Skydive, the adapter must validate that the observation still belongs to the active screen and capture generation. A frame number alone does not establish identity across views.

Example final observation from an already authorized session

```json
{
  "sessionId": "call-17", "eventId": "entry-3", "revision": 1, "final": true,
  "observedAt": 1975953600000, "expiresAt": 1975954200000,
  "selection": {
    "intent": "invite_self", "start": "2032-08-13T19:30", "end": "2032-08-13T20:30",
    "zone": "Asia/Shanghai"
  }
}
```

Send a higher revision with `{"intent":"cancelled"}` in `selection` for cancellation. Other non-matches are `ambiguous`, `other_person` and `unrelated`. For a change that cannot be interpreted, send `ambiguous` to retire the earlier interpretation. Equal and older revisions return `duplicate` and `stale` without changing the decision. A newer final observation received after its own deadline can retire earlier evidence only within that authorized session. The result is `cancelled` for a cancellation and `expired` otherwise. Neither can start a new conflict. Session and event lifetimes use elapsed time as well as wall time. Expiry removes the structured observation and any cross-source link. Only the event ID and latest revision remain until the session closes, so delayed updates and clock rollback cannot resurrect it. Invalid grants, origins, incomplete intervals and nonfinal observations are rejected.

When a trusted adapter can establish identity with another source, provide `sameAs` with the other source's current `invitationId` and `invitationRevision` on that update. The service checks the version, distinct origin and identical absolute interval. An invalid link returns `INVITATION_LINK_NOT_CURRENT`. Only the original owner may change its decision. Linked observations do not take over if its authority disappears. Without a verified link, even identical intervals remain independent.

## Consumer contract

Use the [preinstalled Memory commands](../system/assistant/assets/skills/taku-open-access/references/assistant.md#confirmed-plans-and-invitation-checks) on the trusted open-access provider. Register a ContentObserver for `content://org.agentos.memory/invitation-decisions` before reading the initial `invitationStatus` snapshot. The observer carries no text. On change, call `invitationChanges` with the last cursor and follow `hasMore`. Reconcile the full snapshot on startup or reconnection and when a cursor is unavailable. Notifications may coalesce. Track the change cursor separately from the decision revision. If a read overlaps an unconfirmed repost, the snapshot hides the previous match and the feed records `pending`. Confirmation of identical content restores `active` with a newer cursor but the same decision ID and revision. Update the existing presentation even if the revision is unchanged. An identical repost that never interrupted a read needs no new change record.

* `conflicts` is the current actionable set. `decisions` also includes per-input diagnostic states. Key a presentation by `decisionId`, keeping the matching `decisionRevision`. A plan edit or a newer invitation updates the same decision while the pair exists.
* The change feed returns only the latest transition per decision. `pending` immediately invalidates an earlier reference during classification. Only `active` can be displayed. Hide `cancelled`, `withdrawn` and `expired` decisions. Check `expiresAt` even if the device was asleep.
* Call `invitationCheck` before publishing and again before any action. A matching ID alone cannot authorize an action. Old references and invalid grants return `unavailable`. Recheck after reconnecting even when a card was cached locally.
* SQLite holds opaque decision ID, revision, cursor, state, reason and transition time. It contains no event payload, notification key, session binder, schedule content or model input in this table. Maintenance prunes inactive rows after one day. On process restart, active and pending handles become withdrawals with reason `process_restart`. A new event and live permission are required for further use. The underlying explicit schedule has its own grant and retention policy.

## Home reminders

The `invitationCards` setting defaults to false and grants no access. It is independent of general recording, message nudges, individual memory grants and the selected notification app. Only notification decisions participate in Home. Live Mode and Skydive continue to produce decisions through their existing interfaces.

The trusted `invitationStatus.home` object and the Settings hint read the same setup state. It reports the user's preference, Home compatibility and the next missing requirement. `ready` indicates local eligibility for new posts. It cannot establish successful model execution or display.

The Home snapshot has a process-local revision. The response carries up to 32 cards of at most 8192 UTF-16 units each. Each card carries the first decision route, a decision count and an opaque group revision. Memory compares every ordered decision ID and revision when assigning that group revision, including secondary overlaps. Use `invitationAction` with `detail` to read all currently authorized matches. An invalid card is omitted individually. Home retries failed observation and storage cleanup, and waits for an in-flight refresh before comparing a draft with the current group.

Each new post records whether the user enabled live cards and whether the installed Home Feed provider holds the signature permission for invitations. A toggle changes the delivery generation. Turning cards off hides them immediately. Re-enabling applies to new versions and never restores a revoked card. An older Home keeps the ordinary reminder path.

The notification ticket owns delivery for its `occurrenceId` and `sourceRevision`. The Broker's [shadow inspection](proactive-event-bus.md#shadow-decisions-for-notification-invitations) remains read-only. User-created event subscriptions stay independent. There is no new model call for card presentation.

- A timely, authorized conflict takes precedence over an unfinished ordinary suggestion. A single card covers every overlapping plan. Ignoring or later removing it does not start a replacement message.
- When an ordinary suggestion is ready first, its publication waits asynchronously for up to two seconds for comparison. Changes in notification version still require a receipt even after this window. A failed comparison or an invitation without a conflict keeps the ordinary path eligible.
- The ordinary path claims the version before saving a reminder or publishing to any surface. Once claimed, a later conflict is available through `invitationStatus` only. The claim prevents a second card even if the first delivery has an uncertain result. The existing display, event and Feed boundaries continue to check for revocation.

Home observes `content://org.agentos.memory.open-access/invitation-home` and requests the same snapshot as the trusted `invitationHome` operation. The explicit broadcast and its receiver require `org.agentos.memory.READ_INVITATION_FEED`, a signature permission. A framework `ResultReceiver` returns the projection and a binder tied to the Memory process. Process death triggers a new read even if a change notification was missed. Each invitation revision contributes one transient card. Its `expiresAt` is the earliest validity deadline of its citations. Overlap minutes are the union of the intersecting intervals. The detail page lists all current authorized quotes and can correct each separately. Saving changes writes text and time in one transaction. Saving identical values does not create a new revision. The time label includes both offsets across a change of UTC offset.

The snapshot also returns `retained`, a set of opaque IDs whose placement and dismissal choices remain valid while the source is temporarily hidden. Home never writes these cards to its published-card table. During migration it removes existing Memory-owned conflict rows. A provisional repost hides the card without consuming its pin. An identical receipt restores the same ID. Changing retention updates the validity deadline without changing content identity. Ignoring hides the entire invitation revision. The choice and the Home placement ID stay with that notification version when the last plan disappears and a later repost rebuilds the comparison. Ignoring does not change a grant or silence later versions.

Invalidation, resume, clock changes and expiry hide stale content before Home reads another snapshot. Every read has a generation and deadline. A failed read leaves the cards hidden and schedules a retry. A newer invalidation may proceed while an earlier read is stalled. Only the newest response can replace the display. Home also refreshes after a feed reset, Memory package changes or data clearance. During refresh, a user can still dismiss a previously shown invitation. Partial expiry leaves pins intact until Memory retires the ID. Ask Taku checks every cited decision version at acceptance, before creating the conversation and before each draft transfer. No per-card publication or withdrawal call is required.

The two read-only destinations require the same signature permission as the Feed receiver. They open independently of an existing Memory settings task so Back returns to Home. Ask Taku carries just the localized summary, including the invitation zone. Refreshing an unchanged card during handoff is safe. Withdrawal, removal, expiry or a changed summary or citation stops further handoff attempts. A draft already saved by the user has its own lifetime.

See the [trusted operations](../system/assistant/assets/skills/taku-open-access/references/assistant.md#confirmed-plans-and-invitation-checks) for inspection and control and the [device checks](reviews/memory-schedule-conflicts/README.md) for reproduction. Deploy matching Home and Memory versions. Do not run a second publisher for these decisions.
