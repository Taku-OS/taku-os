# Phone calls and missed calls

ALWAYS use `taku_phone.calls` or the CLI below for missed calls, call logs and dial preparation. NEVER open the Phone/Dialer UI to screenshot or scroll through call history. These operations read and update Android `CallLog.Calls`, the same authoritative database as the Dialer. Only `dial_prepare` opens the dialer, prefilled for the user to review; it never places a call.

## Native tool

`taku_phone.calls` takes an `action`:

| Action | Parameters and result |
| --- | --- |
| `list` | `type` defaults to `all`; accepts `all`, `missed`, `incoming`, `outgoing`, `rejected`, `blocked`. Optional time window, `query`, `unreadOnly`, `limit`, `offset`, `includeRawNumber`. Returns `items`, `summary`, `limit`, `offset`, `nextOffset`, `from`, `to`, `timezone`. |
| `list_missed` | Same list parameters, but always forces `type: "missed"`. Includes read AND unread missed calls. Rejected and blocked calls are separate types and never count as missed. |
| `get` | Positive integer `callId`; optional `includeRawNumber`. Returns one current record, or `CALL_NOT_FOUND`. |
| `mark_read` | Exactly one of `callId` or `callIds` (1–50 positive integer IDs). Sets `IS_READ=1, NEW=0` and verifies readback. Returns `{updatedCount, callIds}` containing the existing, verified IDs; duplicates count once and missing IDs are omitted. This is idempotent; count includes rows already read. |
| `dial_prepare` | Exactly one of `callId` or `number`. Prefer `callId`: the real number is resolved on-device without exposing it to the model. Returns `{prepared:true, action:"ACTION_DIAL", callId?, contactName, numberSuffix}`. |

Lists default to `preset: "today"` if no window is provided. Presets use the device's local timezone, not UTC or a rolling 24 hours:

- `today`: local midnight to next local midnight, including 23/25-hour DST days.
- `yesterday`: previous local midnight to today's local midnight.
- `last_7_days`: today and the preceding six local dates, ending at tomorrow's local midnight.
- Alternatively, supply both `from` and `to` as integer epoch milliseconds, with `from < to` and at most 366 × 24 hours. All intervals are half-open `[from,to)`. Do not combine a preset with explicit boundaries.

`query` is a case-insensitive substring of the resolved contact name or phone number, maximum 256 characters. `unreadOnly` defaults to `false`; `true` filters on `IS_READ`, not `NEW`. `limit` defaults to 20, maximum 50; `offset` defaults to 0 and must be a nonnegative integer. Rows sort by `DATE DESC, _ID DESC`. Pass `nextOffset` to the next request with the same filters, stopping when it is `null`. The live database can change between pages; use explicit `from`/`to` when a stable time window matters.

Every individual missed call remains in `items`. `summary` groups only the missed calls on the returned page, ordered by latest call (with ID as a tie breaker). Its fields are `contactName`, `contactKnown`, `numberSuffix`, `count`, `latestCallId`, `latestDateMs`, `times` (local `HH:mm` strings), and `callIds`. Counts are page counts, not totals for the entire window. Full numbers, not suffixes or contact names, determine caller identity; formatting punctuation is ignored. Hidden or empty numbers stay separate because their identity is unavailable. Different country-code formats are not guessed to be the same caller.

## Privacy and approval

By default each item contains `callId`, `type`, `contactName`, `contactKnown`, `numberSuffix`, `numberMasked`, `presentation`, `dateMs`, `dateIso` (UTC ISO 8601), `durationSec`, `isRead`, `isNew`. `numberSuffix` contains up to the last four digits; `numberMasked` is `****` plus that suffix, or all asterisks for a number of four digits or fewer. Empty/non-digit numbers have empty masked fields.

Raw numbers remain on-device unless the trusted caller explicitly requests `includeRawNumber: true` on `list`, `list_missed` or `get`, which adds `number`. Prefer IDs and suffixes for follow-up actions. Presentation values are `allowed`, `restricted`, `unknown`, `payphone`; restricted/unknown/payphone records expose no number or contact identity even with raw opt-in, and cannot be dial-prepared by ID. Allowed records use the cached name or, if blank, the system contacts lookup; a missing name means `contactKnown: false`, not an invented identity. `all` may also return upstream `voicemail`, `answered_externally`, or `unknown` call types.

`dial_prepare` always requires the native tool approval, including full mode. The approval shows the authoritative contact and number suffix for the call ID and states “Open dialer prefilled with this number (will not auto-call)”. Do not add a separate `confirm_action`. `mark_read` asks in ask mode. Read-only conversations reject all writes. The underlying CLI does not display broker conversation approvals. Direct `place_call` additionally requires the provider-side UI voucher described below.

For an explicit `number`, spaces, parentheses, dots and hyphens are removed. An optional leading `+` and 1–32 digits are accepted; URIs, letters, extension/post-dial separators and service/USSD codes are refused. Request text is limited to 32,000 characters and replies to 450,000 UTF-8 bytes.

## CLI

Authority: `content://org.agentos.assistant.calls`. Run on-device as root, system, ADB shell (UID 0/1000/2000), or a platform-signed component. All other app UIDs are denied with `SecurityException: CALLS_PERMISSION_DENIED`, even if App Permission Center grants `taku.root` or `taku.control`. Authorization precedes JSON parsing and identity changes. The Assistant needs runtime `READ_CALL_LOG` and `WRITE_CALL_LOG` grants; a missing call-log permission is an explicit failure, never an empty history.

```sh
C=content://org.agentos.assistant.calls
U=$(am get-current-user)
content call --user "$U" --uri "$C" --method list_missed --arg '{"preset":"today"}'
content call --user "$U" --uri "$C" --method list --arg '{"type":"missed","preset":"last_7_days","unreadOnly":true,"limit":20,"offset":0}'
content call --user "$U" --uri "$C" --method list --arg '{"from":1798070400000,"to":1798156800000,"query":"Alice"}'
# Replace 42/43 with IDs returned by a list or get.
content call --user "$U" --uri "$C" --method get --arg '{"callId":42}'
content call --user "$U" --uri "$C" --method mark_read --arg '{"callIds":[42,43]}'
content call --user "$U" --uri "$C" --method dial_prepare --arg '{"callId":42}'
```

CLI results are JSON in `Bundle.result`: `{ok:true,result:...}` or `{ok:false,code,message}`. Check `ok` before using data. Untrusted callers receive a Binder `SecurityException` instead of a result envelope. The native tool unwraps successful `result` and reports provider errors as tool failures.

## Errors

| Code | Meaning |
| --- | --- |
| `CALLS_PERMISSION_DENIED` | Caller is untrusted or the system call-log operation lacks permission. |
| `INVALID_JSON`, `REQUEST_TOO_LARGE` | Invalid request object or more than 32,000 characters. |
| `INVALID_TIME_RANGE`, `INVALID_PRESET` | Conflicting/missing/reversed/non-integer/oversized boundaries, or unsupported preset. |
| `INVALID_CALL_TYPE`, `INVALID_QUERY`, `INVALID_ARGUMENT` | Invalid type, query, or a non-boolean boolean parameter. |
| `INVALID_LIMIT`, `INVALID_OFFSET` | Pagination is not an integer in its supported range. |
| `INVALID_CALL_ID`, `INVALID_CALL_IDS` | Missing/invalid ID, conflicting ID parameters, or list outside 1–50 entries. |
| `CALL_NOT_FOUND` | The requested call no longer exists. Refresh history rather than guessing. |
| `INVALID_DIAL_TARGET`, `INVALID_PHONE_NUMBER`, `CALL_NUMBER_UNAVAILABLE` | Ambiguous/missing dial target, unsafe explicit number, or a record with no usable allowed number. |
| `CALLS_DIALER_UNAVAILABLE` | No activity can handle ACTION_DIAL. |
| `CALLS_UPDATE_NOT_VERIFIED` | A row did not read back with both expected flags. Read current state before retrying. |
| `RESULT_TOO_LARGE_NARROW_QUERY` | Response exceeds the byte cap; reduce page size or narrow filters. |
| `CALLS_ACTION_UNSUPPORTED` | Unsupported action. |
| `CALLS_PROVIDER_UNAVAILABLE`, `CALLS_PROVIDER_ERROR` | CallLog/provider is unavailable or failed; do not interpret as no calls. |
| `CURRENT_ANDROID_USER_UNAVAILABLE` | Broker could not determine the current Android user; it does not fall back to another user's history. |

Only rows actually present in the device call log are available. Carrier-side history, deleted rows, and identity hidden by caller presentation cannot be reconstructed. Empty successful results mean no matching visible rows; permission/provider errors remain errors.

## Direct calling

`taku_phone.calls` action `place_call` always requires a native approval card and
single-use provider-side UI voucher, even in `full` mode; `readOnly` blocks it.
Supply exactly one positive `callId` or formatted `number`. Read-only preflight
`resolve_call` resolves an allowed call-log number or normalizes the explicit number,
looks up the current Contacts name, and returns `{number,numberMasked,numberSuffix,
contactName,callId?}`. Hidden/private/unparseable call-log identities fail
`CALL_NUMBER_UNAVAILABLE`; malformed explicit numbers fail `INVALID_PHONE_NUMBER`.

```sh
# Read-only: no call and no approval is issued.
content call --uri content://org.agentos.assistant.calls --method resolve_call --arg '{"callId":42}'
content call --uri content://org.agentos.assistant.calls --method resolve_call --arg '{"number":"+1 (202) 555-0123"}'
# Intentionally fails CALLS_CONFIRMATION_REQUIRED; use taku_phone.calls for native approval.
content call --uri content://org.agentos.assistant.calls --method place_call --arg '{"number":"+12025550123","contactName":"Alice"}'
```

The approved dispatch contains ONLY the canonical `number` and displayed `contactName`
plus its separately forwarded confirmation. `place_call` rejects mutable `callId`.
The voucher binds both fields and card/thread/turn, expires after 60 seconds, and is
consumed atomically BEFORE checking CALL_PHONE or accessing TelecomManager. Changing
numbers, labels or turns, missing/forged vouchers and replays fail
`CALLS_CONFIRMATION_REQUIRED`. There is no CLI minting method or root/shell exemption.
The broker rechecks turn activity and current permissions immediately before dispatch.

Both preflight and execution reject platform emergency numbers using
`PhoneNumberUtils.isEmergencyNumber` and `TelephonyManager.isEmergencyNumber`, plus
local dial strings beginning `911`, `112`, `999`, `110`, `119`, `120`, `122`, `000`,
`118`. Three-digit forms with `+` are also rejected; longer explicit international
`+country-code` numbers still undergo platform emergency checks. Missing emergency
classification service fails closed. These calls require the user's ordinary emergency
calling UI instead. Do not use this action to test emergency routing.

Execution requires CALL_PHONE and calls `TelecomManager.placeCall(tel:number, Bundle)`.
Result is `{placed:true,state:"submitted",action:"PLACE_CALL",numberSuffix,numberMasked,contactName}`;
placed means submitted to Telecom, not connected or answered. New errors are
`CALLS_CONFIRMATION_REQUIRED`, `EMERGENCY_CALL_UNSUPPORTED`, `CALLS_SERVICE_UNAVAILABLE`
and `TOO_LARGE_TO_CONFIRM`; `CALLS_PERMISSION_DENIED` also covers missing CALL_PHONE.
Never automatically retry an uncertain call result; another attempt needs new approval.
