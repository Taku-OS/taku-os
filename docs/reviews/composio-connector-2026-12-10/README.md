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
- The original development image used verified inputs. The final main integration APK and pin are recorded below.
- Backend event queues/webhooks and the other Phase 2 integrations remain outside this client PR. Yelp, Maps and Higgsfield are not in its 19-app Composio catalog.
- The cloud builder was stopped after artifact collection and idle verification.

## Final main integration — 2026-12-11

- Synced main through PRs 211, 165, 177, 157 and 170 (main `18c39c48103821809fe37f5fa706a9efc126b7dc`), preserving the calendar approval card and shared UI access implementation. The last merge conflict was only the review-document index; both entries remain.
- Removed new Connector tests from automatic CI: the model suite is explicitly manual, the added routing assertions were removed, and the new gateway test class/execution was removed. Existing checks retain the production compile dependencies they require. The Connector host suite remains available for manual use.
- Final Assistant/Broker build passed, including zero missing Android API references. Final frontend lint and all 349-file type checks passed. Manual Connector host (140 checks), model (10 checks) and existing gateway checks passed during integration.
- On a separate isolated emulator, installed the final Assistant and verified `connectors/list` returns the 19-app catalog and `SIGN_IN_REQUIRED`. This is a fresh signed-out smoke check, not another real OAuth test. The existing signed-in emulator and its accounts were untouched.
- The isolated emulator uses the previously built ROM; this pass does not claim a fresh complete ROM image, new SELinux policy acceptance or physical-device acceptance.
- Final Agent APK: 0.5.47/code 60, source `8373de9bab14a0f6f5b2ca933e5910ba04f56911`, SHA-256 `5224e8e48366dff51ca57d3cad84cc8a9db0c3722558f32ae120f8283704b4be`, 66,491,778 bytes. Release: `agent-ui-0.5.47-code60-8373de9b`. Built locally with the matching development certificate; installed successfully on the isolated emulator. The actual Connector page showed the same catalog and signed-out state as the native interface.
