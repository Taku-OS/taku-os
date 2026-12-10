# Composio Connector acceptance — 2026-12-10

This record covers the actual Taku emulator checks performed for `vela/composio-connector`. It separates real OAuth from injected callback testing and does not treat host tests as complete device acceptance.

## Source and environment

- Security fixes: `a6946e19`; cloud image source: `ced3ff7b99606baaff0da8c1a9173b529f30b281` (also restores the missing shared AI client Soong filegroup).
- Final UI source: `4ad1f167` closes the detail sheet after successfully opening the authorization browser, so returning shows the list. Browser-launch failures retain the sheet for retry.
- Latest main at verification: `405880d45866e8aedd29119fbbe90a659b8a1b68`, already included in the branch.
- AVD: `Taku_Connector_Cloud_20261209`, serial `emulator-5582`; ARM64, `lineage_taku_emu_arm64-cp2a-userdebug`; SELinux Enforcing; ADB UID 2000. Existing user data and connections were preserved.
- Assistant and Broker were installed together in the updated system image; Assistant resolves to `/system_ext/priv-app/TakuAssistant/TakuAssistant.apk`. Surf and Agent were updated with matching development signatures.
- The final Agent APK was built locally from `4ad1f167` and installed successfully. SHA-256: `93ff5d057c3595b1aa7c01ee562e11a2ba8318d84ab02634244874407fb6ec11`.

## Verification

| Check | Result | Scope |
| --- | --- | --- |
| Connector host suite | Pass: 140 checks | Run on the security-fix tree used for the cloud image. |
| Gateway and bridge host checks | Pass | Includes compilation of the Broker. |
| `npm run verify` | Pass: 62 commands | Run on `ced3ff7b`; not rerun after the UI-only change. |
| App typecheck and lint | Pass | Rerun for the final UI change. |
| Cloud emulator image | Pass | Native x86_64 builder cross-built ARM64. Android-only Assistant and Surf changes compiled; artifact checks passed. |
| Local Agent APK | Pass | `npm run build:android`; matching signed APK installed on the same AVD. |
| Real Gmail OAuth | Pass | Existing test account reauthorized through Google. Surf automatically launched Assistant's Connector callback and returned to the list, without manually opening Agent. |
| State after real callback | Pass | `connectors/list` and `connectors/detail` agreed with the UI: Gmail connected and 61 tools (28 read, 18 write, 15 send/delete). |
| Final list-return regression | Pass, injected callback | Started Slack authorization from its detail sheet. After the browser opened, injected a success callback through ADB: the list appeared, without restoring the sheet. Slack correctly remained Authorize; no Slack authorization was completed. Manually tapping Gmail still opened its detail sheet. |
| Non-Taku callback origin | Pass | A local HTTP page issued a 302 to the callback. Surf remained foreground and did not launch Assistant. |
| Ordinary third-party caller | Pass, limited scope | UID 10210 received `PERMISSION_DENIED` for all seven `connectors/*` methods. This probe did not separately grant `taku.root` and rerun. |
| Spoofed confirmation | Pass | ADB `connectors/execute` with `confirmed:true` returned `UNSUPPORTED_PARAMETER`; no write executed. |
| Physical device | Not run | Results apply to the assigned emulator only. |

The first Composio authorization page load returned `ERR_CONNECTION_CLOSED` / `Page load failed (-6)`. Reload recovered and the subsequent real Gmail authorization and callback passed. The cause of that initial network error was not established.

## Screenshots

The screenshots are original device captures. Source commits and SHA-256 hashes are recorded in [evidence.json](evidence.json). Account detail and Google consent screenshots are intentionally omitted from this public record; no account email, OAuth URL, token, browser history or user-data backup is included.

### Real Gmail authorization returned automatically

Captured on `ced3ff7b`. This is the real OAuth result, before the later list-return UI refinement.

<img src="screenshots/gmail-real-callback.png" width="320" alt="Connector list after real Gmail authorization" />

### App detail before authorization

Captured on `4ad1f167`; the sheet is still available when a user explicitly opens an app.

<img src="screenshots/app-detail-sheet.png" width="320" alt="Slack detail sheet before Connect" />

### List after the final UI regression callback

Captured on `4ad1f167`. This callback was injected through ADB to check the landing UI, not a completed Slack authorization. The three existing Google connections were preserved.

<img src="screenshots/overview-after-test-callback.png" width="320" alt="Connector overview without a restored sheet after test callback" />

### Non-Taku origin was blocked

Captured on `ced3ff7b`; the local test page remained in Surf.

<img src="screenshots/untrusted-origin-blocked.png" width="320" alt="Untrusted-origin callback remains in Surf" />

## Remaining acceptance and deployment work

- This is not device coverage of all eight security fixes. Confirmation-card access, the read-only image restriction, ask-mode behavior with allow permissions, stop/send races, connection/account changes during confirmation, and invalid-state Taku account callbacks still need dedicated device cases.
- Socket confirmation stripping and third-party callers with an explicit permission grant were not independently re-tested on this emulator.
- No fresh end-to-end mail draft/send or full permissions/disconnect matrix was run for this security revision. No email was sent during these checks.
- The temporary probe app, local callback server and ADB reverse were removed. The final UI test's pending Slack sign-in was cleared and its active test tab closed; existing Gmail, Calendar and Docs connections were retained.
- The development image used verified inputs; this branch has not published an updated production Agent APK pin. Rebuild and re-pin the final Agent sources before freezing production ROM inputs.
- Backend event queues/webhooks and the other Phase 2 integrations remain outside this client PR. Yelp, Maps and Higgsfield are not in its 19-app Composio catalog.
- The cloud builder was stopped after artifact collection and idle verification.
