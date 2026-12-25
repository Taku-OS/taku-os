# Phone contacts

ALWAYS use `taku_phone.contacts` or the Contacts CLI below for searching, viewing, saving, editing, or deleting contacts. NEVER open the Contacts UI to tap or screenshot. These interfaces read and write Android `ContactsContract`, the same authoritative database shown in the Contacts app; there is no separate address book.

## Native tool

Call `taku_phone.contacts` with an `action` and its parameters:

| Action | Parameters and result |
| --- | --- |
| `search` | Optional `query` (default `""`, max 256 characters), `limit` (integer 1..50, default 20), `offset` (nonnegative integer, default 0). Returns `{items,total,limit,offset,nextOffset,duplicateNames}`. |
| `get` | Required positive integer `contactId`. Returns `{contactId,displayName,starred,phones,emails,organization,title,note,rawContactCount,revision}`. |
| `create` | Required `displayName`; optional `phones`, `emails`, `organization`, `title`, `note`, `starred`. Returns the verified full contact plus `possibleDuplicates`, an array of other existing contact IDs with the same normalized name. |
| `update` | Required `contactId` and at least one mutable field from `create`. Updates only supplied fields and returns the verified full contact. |
| `delete` | Required `contactId`. Deletes the contact's raw records, verifies the aggregate is gone, and returns `{deleted:true,contactId,displayName}`. |

Search items contain `contactId`, `displayName`, `starred`, `ambiguousName`, `phones: [{type,number,suffix}]`, `emails: [{type,address}]`, `organization`, and `title`. Phone suffixes contain up to the last four digits. Full numbers and email addresses are available to the trusted caller; use suffixes when presenting choices to the user. `get` also includes `note` and `rawContactCount`. A contact can aggregate several raw account records; primary organization/title and note are reported when multiple rows exist. Unsupported upstream phone/email types are represented as `other`.

`query` matches case-insensitive, Unicode-normalized names, email addresses and organizations, or normalized phone digits. Empty query lists contacts. Name normalization uses NFKC, trimming, collapsed whitespace and lowercase. Phone query formatting (spaces, parentheses, dots, hyphens, leading plus) is ignored; alphabetic queries are never converted into a misleading phone match. Sort order is starred first, display name ascending (case-insensitive), then contact ID ascending. Use `nextOffset` with the same query to continue; `null` means the end. `total` covers all matches. The database is live and may change between requests.

## Duplicate names and approval

`duplicateNames` contains normalized, nonempty names shared by two or more matched contacts, across ALL matching pages. Every corresponding item has `ambiguousName:true`, including when its namesake is on a different page. Before mutating or dialing by name, ask the user to disambiguate using contact ID, number suffix, email or organization. NEVER choose the first search result simply because the name matches. Use the chosen `contactId` for mutations. If a name search reports duplicates, retain that ambiguity even if a later narrower query returns only one of them. After create, report `possibleDuplicates` rather than silently merging or deleting them.

ALL native `create`, `update` and `delete` actions require explicit native approval, including in full mode. Do not add a separate `confirm_action`. Read-only conversations reject every mutation. Approval for update/delete fetches the current authoritative contact by ID and shows its name and phone suffixes. Approval is bound to the Android user, aggregate membership, last update timestamp, starred state and each raw-contact version. After a change, fetch the contact again and request fresh approval before retrying. Create and update show the exact proposed fields, including empty values and full phone numbers/emails; long details are split into card blocks, never silently truncated. An oversized approval fails with `TOO_LARGE_TO_CONFIRM`.

A trusted CLI client can pass the exact `revision` string from `get` as `expectedRevision` on `update` or `delete` to bind the write to that selection. If omitted, the conditional write uses the records selected when the provider receives the call. Native approval always supplies the selection from the preview.

The CLI is the trusted on-device interface and does not itself display broker conversation cards. Agents in a conversation must use the native tool for mutations so its mandatory approval cannot be bypassed by shell commands.

## Input and storage rules

`displayName` is trimmed, required on create, and must have 1..200 characters with no NUL/control/format characters. `phones` and `emails` are arrays with at most 20 entries each; omitted arrays are empty on create and untouched on update. Each phone is `{number,type?}`. Allowed phone types are `mobile`, `home`, `work`, `main`, `other` (Android 2, 1, 3, 12, 7); the default is `other`. A number accepts an optional leading plus and 1..32 digits, with spaces, parentheses, dots and hyphens removed; input is at most 128 characters. Letters, URIs, service codes and extension/post-dial separators are rejected.

Each email is `{address,type?}`. Types are `home`, `work`, `other` (Android 1, 2, 3); default `other`. Addresses are trimmed and at most 320 characters; an ASCII unquoted local part (max 64), one `@`, and a dotted domain with valid DNS labels (max 253) are required. Consecutive/leading/trailing local-part dots are rejected. The domain is lowercased; the local part is preserved. This basic strict format check does not verify mailbox delivery or accept every RFC email syntax.

`organization` and `title` are trimmed strings of at most 200 characters, `note` at most 2000 (line breaks and tabs allowed), and `starred` a strict boolean (default false on create). Explicit `[]` clears phones/emails; `""` clears organization/title/note. `displayName` cannot be cleared. JSON null is not a clearing value.

Create uses one atomic batch for a local writable raw contact and its data rows, with back references. New local contacts use `AGGREGATION_MODE_SUSPENDED`: they have visible Contacts aggregates while remaining separate for same-name disambiguation. The Android Contacts UI or another trusted contact manager can subsequently change their aggregation. See the [Android RawContacts contract](https://developer.android.com/reference/android/provider/ContactsContract.RawContacts#AGGREGATION_MODE_SUSPENDED). Update atomically replaces only supplied field rows across writable raw records; organization/title update their own columns and preserve the other column. When read-only flags are visible, replacing a field backed by read-only raw/data rows fails before writing with `CONTACT_NOT_WRITABLE`; starred changes and deletion reject affected read-only raw records, and deletion also rejects read-only data. New rows prefer a writable local raw contact, then another raw contact not marked read-only. The mutation batch asserts the aggregate timestamp and starred state, the number of live members, each raw record’s membership and its approved version before any write. Read-back verifies supplied values before returning success; deletion verifies disappearance.

Android 17 rejects `raw_contact_is_read_only` on `raw_contacts` and `is_read_only` on `data` with `IllegalArgumentException: Invalid column ...` for non-sync-adapter callers. Mandatory raw-contact queries therefore use only `_id`, `version`, `account_type`, and `account_name`; the two flags are probed separately. An unsupported probe is treated as unavailable metadata, not proof of writability. The interface never impersonates a sync adapter. On those platforms, provider write enforcement, atomic version assertions and read-back verification determine success; a hidden read-only constraint may surface as an upstream batch failure or failed verification instead of an upfront `CONTACT_NOT_WRITABLE`.

## CLI

Authority: `content://org.agentos.assistant.contacts`. Root, system, ADB shell (UID 0/1000/2000), and platform-signed components are trusted. Ordinary app UIDs receive `SecurityException: CONTACTS_PERMISSION_DENIED`, including apps with broad App Permission Center grants. Caller authorization occurs before parsing or clearing Binder identity. Assistant runtime `READ_CONTACTS` and `WRITE_CONTACTS` permissions are required; missing permission is an explicit error, NEVER an empty contacts list.

```sh
C=content://org.agentos.assistant.contacts
U=$(am get-current-user)
content call --user "$U" --uri "$C" --method search --arg '{"query":"Alice","limit":20,"offset":0}'
content call --user "$U" --uri "$C" --method search --arg '{}'
# Replace 42 with a contactId returned by search/create.
content call --user "$U" --uri "$C" --method get --arg '{"contactId":42}'
content call --user "$U" --uri "$C" --method create --arg '{"displayName":"Alice Example","phones":[{"number":"+12025550123","type":"mobile"}],"emails":[{"address":"alice@example.com","type":"work"}],"organization":"Example","title":"Engineer","note":"Met at the conference","starred":false}'
content call --user "$U" --uri "$C" --method update --arg '{"contactId":42,"title":"Manager"}'
content call --user "$U" --uri "$C" --method update --arg '{"contactId":42,"phones":[],"note":""}'
content call --user "$U" --uri "$C" --method delete --arg '{"contactId":42}'
```

`Bundle.result` contains `{ok:true,result:...}` or `{ok:false,code,message}`. Check `ok` before using data; native tools unwrap `result` and turn provider errors into tool failures. Untrusted callers receive a Binder SecurityException instead of an envelope. Requests are bounded to 32,000 characters and replies to 450,000 UTF-8 bytes.

## Errors and unavailable data

| Code | Meaning |
| --- | --- |
| `CONTACT_CHANGED` | The user, selection or version changed during preview or before the write. Fetch a new preview and request fresh approval. |
| `CONTACTS_PERMISSION_DENIED` | Untrusted caller or missing Android contacts permission. |
| `INVALID_JSON`, `REQUEST_TOO_LARGE` | Malformed/non-object JSON, trailing content, or request over 32,000 characters. |
| `INVALID_CONTACT_NAME`, `INVALID_PHONE_NUMBER`, `INVALID_EMAIL` | Invalid field value/type, unsupported phone/email type, or array beyond 20 entries. |
| `INVALID_ARGUMENT` | Invalid optional field or update without a mutable field. |
| `INVALID_CONTACT_ID`, `INVALID_QUERY`, `INVALID_LIMIT`, `INVALID_OFFSET` | Invalid ID, query or pagination parameter. |
| `CONTACT_NOT_FOUND` | No current authoritative contact has that ID; search again rather than guessing. |
| `CONTACT_NOT_WRITABLE` | No writable raw contact, or the requested replacement/deletion touches read-only data. |
| `CONTACT_CREATE_NOT_VERIFIED`, `CONTACT_UPDATE_NOT_VERIFIED`, `CONTACT_DELETE_NOT_VERIFIED` | Post-write state could not be verified. Read current state before retrying, especially after create. |
| `TOO_LARGE_TO_CONFIRM` | Exact approval details do not fit the native card; shorten/split the request. |
| `RESULT_TOO_LARGE_NARROW_QUERY` | Reply exceeds the byte limit; reduce page size or narrow the query. |
| `CONTACTS_ACTION_UNSUPPORTED` | Unknown action. |
| `CONTACTS_PROVIDER_UNAVAILABLE`, `CONTACTS_PROVIDER_ERROR` | Upstream/provider failure, including a failed atomic batch or concurrent raw-record version change. Refresh before retrying; do not interpret as an empty address book. |
| `CURRENT_ANDROID_USER_UNAVAILABLE` | Broker could not resolve the active Android user; it never substitutes another user's contacts. |

Only data in the current user's Android ContactsContract database is available. Unsynced server contacts, deleted data, directory-only search results and contacts in another user/profile are not reconstructed. Photos, custom labels, secondary organization/note rows and other data kinds are outside this interface's returned fields; updates leave unrelated data kinds intact.
