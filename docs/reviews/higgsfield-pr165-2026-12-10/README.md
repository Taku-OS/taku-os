# PR #165 merged-main review — 2026-12-10

Reviewed original head `71728f6b766729bb339c5432df6d5c6c232bfad8` and merged main `405880d45866e8aedd29119fbbe90a659b8a1b68`.

## Historical CR

All ten comments were checked against the implementation:

1. Proposal labels are displayed only for user-created bindings.
2. Native downloads are admitted per conversation, with shared stable-target deduplication and free-space checks instead of a lifetime system-UID quota.
3. Transfers use a 15-minute overall budget and a 25-second idle timeout, with at most three attempts.
4. Cancellation/timeout propagates through the bridge, including cancellation racing submission.
5. Screenshot and album watermarks ignore the other collection before holding pending rows.
6. Download queries explicitly include pending rows and hold their watermark.
7. Album scanning checks binding availability once per scan, skips publishing when disabled, and caps each batch at 24 photos.
8. Status polling backs off from one second to ten seconds.
9. Trusted shell/system/native requests share the gallery namespace; receipts use the actual saved path.
10. The agent's private-source documentation includes album_photo and user-grant requirements.

## Access boundaries

- MediaDeliveryProvider captures Binder UID before dispatch and enforces App Permission Center. Ordinary applications have UID-specific directories, quotas and receipt ownership; status/cancel hide another UID's job as MEDIA_JOB_NOT_FOUND.
- Fixed submit_native/cancel_native to admit platform-signed callers alongside root/system/shell. Ordinary callers cannot select a thread namespace even with root/control grants.
- New album enabled/source socket operations remain restricted to first-party producers. The ordinary plugin socket does not admit native phone dispatch. Album bindings remain user-grant-only.
- HTTPS targets and every redirect reject private/reserved addresses; validated DNS answers are pinned to the connection. Signed URLs are not returned in receipts.

## Validation

- Local Assistant APK and complete Broker compilation passed, API 37.0; Android API checker found zero missing references.
- npm run verify: 62 commands passed. Proactive host suite passed.
- Manual MediaDownloadTest: 94 checks; tool schema: 7 checks; album/proposal and pending-row manual checks passed.
- Isolated emulator-5594: installed Assistant APK. Ordinary UID 10204 with explicit root/control grants passed five boundary checks; platform-signed Agent UID 10171 passed both native entry checks. See untrusted.txt and trusted.txt.
- Actual 11,053,871-byte HTTPS MP4 download, MediaStore publication, scanner and notification passed. Repeating it reused exactly the same media URI. The on-device native tool dispatch/bridge also passed. See download-receipts.json and device-download.log.
- Host proxy DNS initially returned 198.18.*; the downloader correctly rejected it. The isolated emulator temporarily used the DNS-over-HTTPS-resolved public address for media.w3.org. The host override was removed after testing; Mac proxy settings were not changed.
- Agent APK source lock check passes unchanged at 0.5.29/code 41 from PR #140. This PR changes Assistant/Broker inputs, not the pinned Agent APK input set; no new Agent APK pin is needed.

## CI scope and limits

Removed this PR's automatic media tool, native approval, album and pending-row test additions. Manual test sources remain. Existing CI jobs and main's security checks remain; registry expectations were updated for the new provider/source. No new automatic test job is added.

No paid Higgsfield generation or user-account operation was performed. Album proposal processing was checked with host fixtures; a new camera-to-paid-generation workflow was not exercised. Initial device app_process execution as shell was killed; rerunning the same acceptance as the authorized root caller passed.
