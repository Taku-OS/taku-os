# SMS

ALWAYS use `taku_phone.sms` or the CLI below to read/search SMS or prepare replies.
NEVER open Messaging to screenshot or scroll its message history. `draft_prepare`
may open a prefilled composition screen after native approval; it never sends.

Data comes directly from Android `Telephony.Sms`, the same authoritative database
shown by Messaging. History does not include MMS/RCS or remote sync-only data. Image MMS sending is
available through `send_mms`; delivery receipts are unavailable. Permission failures are errors, not empty results.

## Native tool

`taku_phone.sms` accepts `action: threads | list | search | get | draft_prepare | send | send_mms`.
The first four are local observations. All writes ALWAYS show native approval,
even in `full` mode, and are blocked in read-only conversations. Do not invoke
`confirm_action` separately. The card shows the resolved contact and address suffix,
the FULL message body, and whether it opens a draft or sends a real SMS. An oversized
message/card fails with `TOO_LARGE_TO_CONFIRM`; text is never silently truncated.

## Read and search

`list`, `threads` and `search` run on bounded workers. The native tool polls automatically. With the CLI, a result of `{"pending":true,"operationId":"..."}` means the operation is still running. From the same UID and Android user, replace `ID` below with that value and poll until the final result or error.

```sh
content call --user "$(am get-current-user)" --uri content://org.agentos.assistant.sms --method operation/status --arg '{"operationId":"ID"}'
```

Call `operation/cancel` with the same argument to request cancellation. A cancelled read returns `OPERATION_CANCELLED`. If a message changed during paging, `SMS_HISTORY_CHANGED` means the read should be refreshed. Each provider accepts at most two concurrent jobs per UID and four in total. Excess work returns `OPERATION_BUSY`. The provider retains up to 16 completed results for up to two minutes in memory. Missing or expired tickets return `OPERATION_NOT_FOUND`.

```sh
SMS=content://org.agentos.assistant.sms
content call --uri "$SMS" --method threads --arg '{"limit":20}'
content call --uri "$SMS" --method list --arg '{"threadId":42,"type":"inbox","unreadOnly":true}'
content call --uri "$SMS" --method list --arg '{"preset":"last_7_days","limit":20,"offset":0}'
content call --uri "$SMS" --method search --arg '{"query":"meeting"}'
content call --uri "$SMS" --method get --arg '{"messageId":123}'
```

`Bundle.result` is `{ok:true,result:{...}}` or `{ok:false,code,message}`. Check `ok`.
`list`, `threads`, `search` return `items,total,limit,offset,nextOffset,timezone`.
`limit` is 1..50 (default 20), `offset` is a nonnegative integer (default 0);
`nextOffset:null` means the end. No implicit time window: omitted time arguments
read all history, newest first (`dateMs DESC,messageId DESC`).

Optional filters: `threadId` (positive integer), `type` (`all` default, `inbox`,
`sent`, `draft`, `outbox`, `failed`, `queued`), `unreadOnly` (default false), `query`.
Search requires a nonblank query; list/threads allow empty query. Query matches
contact name, raw address, or non-OTP body, case-insensitively. The optional
`preset:today|yesterday|last_7_days` uses the device timezone; last seven days includes
today. Alternatively provide BOTH `from` and `to` epoch milliseconds for `[from,to)`,
at most 366 days. Never combine explicit timestamps with a preset.

Message items: `messageId,threadId,type,contactName,contactKnown,addressSuffix,
addressMasked,dateMs,dateIso,isRead,body,otpRedacted`. `get` requires a positive
`messageId`, returns that item, and returns `SMS_NOT_FOUND` if absent. Numbers are
masked by default; explicit `includeRawAddress:true` adds `address` on all reads.
Prefer contact/thread IDs and suffixes to keep full numbers on device.

Threads group by Android thread ID and sort by `latestDateMs DESC,threadId DESC`.
Each includes `messageCount,unreadCount,latestMessageId,latestDateMs,latestType,
latestSnippet,latestOtpRedacted,otpRedacted` and contact/address metadata. Counts
cover the selected time/type/thread scope. Query and unread-only select whole
threads; the snippet always describes the actual latest message in that scope,
not an older search hit. Ordinary snippets are clipped to 160 UTF-16 characters
without splitting a surrogate pair.

## OTP redaction is mandatory

English/Chinese verification codes, login PINs, pickup codes and other messages
recognized by `OneTimeCodeFilter` have `body:""`, `otpRedacted:true`,
`redactedReason:"ONE_TIME_CODE"`. Latest OTP thread messages have
`latestSnippet:""`, `latestOtpRedacted:true`, `otpRedacted:true`,
`redactedReason:"ONE_TIME_CODE"`. Raw address opt-in never changes this.
OTP text is discarded before filtering and is NEVER body-searched: searching
for its digits or a substring cannot probe the code. Contact/address metadata
may still match and return the redacted record. Do not use another interface,
UI capture or notification scraping to recover the hidden text.

## Draft and send

Both actions require exactly ONE recipient selector: `address`, `contactId`, or
`threadId`, and `body` (nonempty after trimming, at most 1000 UTF-16 characters,
no NUL or Unicode format/bidi controls). Addresses accept digits, one leading
`+`, and ordinary phone-number formatting; no URIs, multiple recipients, service
codes or post-dial instructions. A thread must resolve to one unambiguous address.
A contact uses its super-primary/primary phone or its sole distinct phone;
multiple equally eligible numbers fail rather than guessing. Ask the user to
choose explicitly when ambiguous.

```sh
# Opens composition only; the user sends from Messaging if they choose.
content call --uri content://org.agentos.assistant.sms --method draft_prepare \
  --arg '{"contactId":42,"body":"I will arrive at noon."}'
```

Draft result: `{prepared:true,action:"ACTION_SENDTO",contactName,addressSuffix,bodyLength}`.
The CLI can prepare a draft directly for trusted callers. Native `draft_prepare`
still always requires its approval card.

Use `taku_phone.sms` with `action:"send"` to request a real send. The broker resolves
and freezes the exact number/body before asking the user. A trusted visible UI
handler issues a 60-second, single-use confirmation bound to that card, conversation,
turn, recipient and SHA-256 of the exact body binding. `SmsProvider` validates and
consumes it in the Assistant process immediately before calling `SmsManager`.
No root/shell/full-mode exception exists: raw CLI `send` or a programmatic approval
without the real UI voucher fails with `SMS_CONFIRMATION_REQUIRED`. Never fabricate,
reuse, request or copy a voucher into model arguments. There is no CLI minting method.

Send result: `{sent:true,contactName,addressSuffix,partsCount}`. This means accepted
by `SmsManager`, NOT confirmed carrier delivery. It uses the device's selected SMS
subscription and fails when none is valid. Multipart SMS may incur multiple charges.
NEVER automatically retry a send after an error/lost response: its outcome may be
uncertain, and each retry requires a new explicit user confirmation.

The trusted read-only `resolve_recipient` CLI method accepts the same selectors and
body and returns `contactName,contactKnown,address,addressSuffix,addressMasked,body,
bodyLength`; the native card uses it to freeze the actual recipient. It does not
prepare a draft, send a message or issue confirmation.

## Access and errors

Root/system/ADB shell (UID 0/1000/2000) and platform-signed components pass
`NativeAppAccess` before request parsing or Binder identity changes. Other apps
receive `SMS_PERMISSION_DENIED` regardless of broad app grants. Android `READ_SMS`
and `SEND_SMS` are dangerous runtime permissions; revoked access also fails closed.

Errors include `INVALID_JSON`, `REQUEST_TOO_LARGE`, `INVALID_ARGUMENT`,
`INVALID_QUERY`, `INVALID_LIMIT`, `INVALID_OFFSET`, `INVALID_SMS_TYPE`,
`INVALID_MESSAGE_ID`, `INVALID_THREAD_ID`, `INVALID_CONTACT_ID`, `INVALID_PRESET`,
`INVALID_TIME_RANGE`, `INVALID_SMS_BODY`, `INVALID_SMS_ADDRESS`,
`INVALID_SMS_RECIPIENT`, `SMS_RECIPIENT_AMBIGUOUS`, `CONTACT_PHONE_UNAVAILABLE`,
`SMS_NOT_FOUND`, `SMS_CONFIRMATION_REQUIRED`, `SMS_PERMISSION_DENIED`,
`TOO_LARGE_TO_CONFIRM`, `RESULT_TOO_LARGE_NARROW_QUERY`, `SMS_PROVIDER_UNAVAILABLE`,
`SMS_APP_UNAVAILABLE`, `SMS_SUBSCRIPTION_UNAVAILABLE`, `SMS_SERVICE_UNAVAILABLE`,
`SMS_ACTION_UNSUPPORTED`, and `SMS_PROVIDER_ERROR`. Narrow large reads; never infer
“no messages” from an error. Internal diagnostics log only the method and exception
class, never recipient or message contents.

## Image MMS

`send_mms` takes exactly ONE recipient selector (`address`, `contactId`, `threadId`),
required positive integer `mediaId`, and optional `body` (default empty caption,
maximum 1000 UTF-16 characters). Nonempty captions use SMS validation and trimming;
all control and Unicode format characters, including tabs/newlines, are rejected.
Recipient resolution has the same ambiguity rules as SMS.

The media ID must name one published, non-trashed image in MediaStore Images:
JPEG, PNG, GIF or WebP with size 1..1,048,576 bytes (1 MiB). Its actual bytes must
have decodable positive image bounds and the declared MIME. There is no arbitrary
path/URI, URL download, video, resizing, recompression or multiple-attachment input.

```json
{"action":"send_mms","contactId":42,"mediaId":7,"body":"Here is the photo"}
```

Read-only preflight `resolve_mms` returns canonical `address`, current `contactName`,
`addressMasked`, `addressSuffix`, canonical `body`, `bodyLength`, `mediaId`,
`attachmentSha256`, `displayName`, `mimeType`, `sizeBytes`, `width`, and `height`.
It reads bounded image bytes and computes SHA-256 without sending or granting access.
The card shows the recipient, full caption, outgoing filename/type/size/dimensions and digest.
The outgoing `displayName` is derived from the verified image type (`image.jpg`,
`image.png`, `image.gif` or `image.webp`). Both the MMS part name and Content-Location
use that filename even if the local image is renamed during approval.

```sh
content call --uri content://org.agentos.assistant.sms --method resolve_mms \
  --arg '{"contactId":42,"mediaId":7,"body":"Here is the photo"}'
# Raw send deliberately fails SMS_CONFIRMATION_REQUIRED; a digest is not approval.
content call --uri content://org.agentos.assistant.sms --method send_mms \
  --arg '{"address":"+12025550123","body":"","mediaId":7,"attachmentSha256":"<resolved-digest>"}'
```

Native approval is mandatory even in `full` and blocked in `readOnly`. The frozen
execution arguments are ONLY `address`, `body`, `mediaId`, `attachmentSha256`.
Mutable `contactId`/`threadId` are rejected. A live UI issues the same 60-second,
card/thread/turn-bound, single-use voucher used for other sensitive operations,
bound to all four frozen values. The provider atomically consumes it BEFORE any
attachment read, contact lookup or sending. It rereads the image and verifies the
digest (`MEDIA_CHANGED` on changed content); the verified bytes are exactly those
encoded. Missing/forged/replayed/changed-argument approvals fail
`SMS_CONFIRMATION_REQUIRED`, including trusted raw CLI callers. No CLI minting exists.

The pure Java encoder produces OMA/WAP `m-send-req` with a WSP multipart/mixed body:
UTF-8 caption when nonempty plus the original image. `SmsManager.sendMultimediaMessage`
uses the default valid SMS subscription. A private UUID-scoped cache PDU is exposed
only through non-exported `org.agentos.assistant.mms-pdu` with a read grant to
`com.android.mms.service`; public SmsProvider URI grants remain disabled. Failure
before queueing revokes/deletes the stage immediately; accepted stages and grants
expire after ten minutes because the service reads asynchronously. Orphan stages
are removed when the provider process restarts. This private URI is never returned
to the model or used as a general attachment export endpoint.

Result: `{queued:true,state:"submitted",type:"mms",addressSuffix,addressMasked,contactName,
mediaId,displayName,mimeType,sizeBytes,attachmentSha256,bodyLength,width,height}`.
Queued means accepted by SmsManager, NOT carrier delivery or successful billing.
Carrier size/type support may be stricter than the local cap. Security and invalid
subscription/manager arguments fail honestly; asynchronous delivery status is not
available. NEVER retry automatically after an error or lost response.

Additional errors: `INVALID_MEDIA_ID`, `MEDIA_NOT_FOUND` (missing/pending/trashed),
`INVALID_MEDIA` (bad filename, bounds or MIME mismatch), `MMS_MEDIA_UNSUPPORTED`,
`MMS_MEDIA_TOO_LARGE`, `MEDIA_CHANGED`, `INVALID_MMS_PDU`, `MMS_STAGE_FAILED`.
Existing `SMS_SUBSCRIPTION_UNAVAILABLE`, `SMS_SERVICE_UNAVAILABLE`,
`SMS_PERMISSION_DENIED`, validation and provider errors also apply.
