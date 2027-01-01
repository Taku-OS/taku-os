# Background screens and session lifecycle

Use the [shell helpers and access rules](../SKILL.md) for these commands.

## Background workspace App access

Taku BScreen, Taku AI → Background workspaces (`/workspaces`), and the live viewer use the same broker. Access requires the unlocked owner and follows the app permission policy. Other users get `USER_UNAVAILABLE`. A locked owner gets `USER_LOCKED`. Discover leases and accepted policy ranges before making changes.

### Read and configure

```sh
taku_call "$D" workspaces/list '{}'
taku_call "$D" workspaces/apps '{}'
taku_call "$D" workspaces/configure '{"patch":{"allowBackground":false}}'
taku_call "$D" workspaces/configure '{"patch":{"maxActiveScreens":2}}'
taku_call "$D" workspaces/configure '{"patch":{"blockedPackages":["com.android.deskclock"]}}'
taku_call "$D" workspaces/configure '{"patch":{"jevCloseEnabled":true}}'
```

`workspaces/livePolicy` (no arguments) returns `{blockedPackages}`: the built-in sensitive packages plus the apps blocked for workspaces. Taku Audio masks a Live screen share (`reason:"SENSITIVE_APP"`) while one of them, or an app it cannot identify, is in front. `workspaces/list` optionally takes `threadId`. `workspaces/list`, `workspaces/livePolicy`, `workspaces/inspectUi`, `workspaces/frame`, `workspaces/configure`, and `workspaces/release` accept only ADB shell, system, root, and platform-signed components (`WORKSPACE_PERMISSION_DENIED` otherwise). Third-party apps remain denied even with `taku.root`: workspace leases are not bound to their UIDs. `apps` returns `{apps,policy}` with `packageName,label,installed,allowed` (including saved blocks for uninstalled apps). `configure.patch` updates only included settings: boolean `allowBackground` (default true; false blocks new ordinary/additional requests), integer `maxActiveScreens` (currently 1–10, default 10; reducing retires excess idle screens at acquisition), and `blockedPackages` (replaces full array; defaults to the built-in list of sensitive financial, payment, wallet, password-manager, and authenticator packages, discoverable via `workspaces/list`). Sensitive or policy-blocked apps are also refused by foreground draft handoff (`SENSITIVE_APP_REJECTED` / `APP_NOT_ALLOWED`), overlay-obscured draft writes (`FOREGROUND_WINDOW_OBSCURED`), IME screenshot replies, and automatic assistant invocation screenshots. Errors: `UNKNOWN_WORKSPACE_SETTING`, `INVALID_BACKGROUND_SETTING`, `INVALID_WORKSPACE_LIMIT`, `INVALID_APP_PACKAGE`, `INVALID_SCREEN_PACKAGE`, `DUPLICATE_APP_PACKAGE`.

The Taku BScreen limit control shows `policy.maxActiveScreens` and uses `limits.maxActiveScreens.min` and `.max` from `workspaces/list`. To set the same value, pass an integer in `workspaces/configure` as shown above. Lowering the limit applies when another workspace is requested and keeps existing workspaces open.

Read `policy.jevCloseEnabled` from `workspaces/list`. It defaults to `true` on a fresh profile and in older policy files that omit the field. An explicitly saved choice is preserved. Write `false` to opt out or `true` to opt back in. `workspaces/configure` rejects any other type with `INVALID_JEV_CLOSE_SETTING`. When both the workspace switch and the Taku AI Jev switch are on, the configured Jev route can evaluate the latest user text from the current turn. The broker skips turns that carry generated handback or status messages. A keep decision, insufficient evidence, missing text, or unavailable Jev leaves an eligible workspace open. An admitted newer turn or workspace policy change invalidates a pending close. Only a successful turn is kept for a Jev decision: a failed or stopped turn, a turn with no Jev decision to ask (generated handback or status text), or an unreadable workspace policy releases the screen as with the switch off. Decisions run one at a time, in order, with none dropped. Manual `workspaces/release` works in either setting. A successful read-only follow-up preserves a ready workspace when the workspace switch is off.

To launch an app on a new BScreen, use a launcher component from `workspaces/apps` (`apps[].appIds[]`) or the selected row’s `key` from the Home apps provider (`$L`):

```sh
taku_call "$D" workspaces/launch '{"appId":"com.android.deskclock/.DeskClock"}'
```

The command accepts only `appId`. It uses the same operation as **Open With BScreen** in Taku Home. It returns `{launched,appId,threadId,screen}` after Android places the app on the background display. Use the returned lease fields to preview or release the screen. The broker creates an empty thread without starting a turn.

`INVALID_ARGUMENT`, `INVALID_APP_ID`, and `INVALID_APP_PACKAGE` reject invalid input. `APP_NOT_INSTALLED`, `APP_DISABLED`, `APP_SUSPENDED`, and `APP_NOT_LAUNCHABLE` report unavailable targets. `BACKGROUND_WORK_DISABLED`, `APP_NOT_ALLOWED`, `APP_IN_USE`, and `SCREEN_LIMIT_REACHED` report policy or capacity refusals. `APP_LAUNCH_FAILED`, `APP_NOT_OPENED_ON_SCREEN`, `OPEN_LANDED_ON_MAIN`, and `ANDROID_USER_CHANGED` report placement failures. `WORKSPACE_RUNTIME_UNAVAILABLE`, `WORKSPACE_RUNTIME_BUSY`, `WORKSPACE_EXECUTION_BUSY`, `WORKSPACE_EXECUTION_RESERVED`, `WORKSPACE_LAUNCH_INTERRUPTED`, and `WORKSPACE_LAUNCH_FAILED` report runtime failures. `WORKSPACE_LAUNCH_CLEANUP_FAILED` means launch cleanup could not be confirmed.

Each workspace row includes `allocationId`. It changes when the broker assigns the same display again, even to the same thread. `taskPackages` lists distinct packages of the current base activities in Android tasks on that display, including apps behind the foreground app. A task whose base activity is an Android permission prompt, package installer, resolver, or chooser is omitted. `packageName` is the first package in `taskPackages`, or an empty string when the list is empty. Taku Home uses `taskPackages` to mark app icons. The right-side count is the number of workspaces shown on Home.

Policy is saved before cleanup. Read `revocations` by generation: pending, released (blocked Apps cleaned up, other allowed Apps/turn/screen can remain), retained (user controls), failed (may be partial), superseded (target changed). Inspect `released,heldApps,screenRetained`. Revoked queued requests fail `APP_NOT_ALLOWED`. The next phone tool call in an affected turn returns a permission-change notice; reevaluate before further operations.

To match the Taku Home bookmark count, count `result.screens` rows with `homePreviewEligible:true`. An explicit close keeps the row counted with `stopping:true` until the broker removes it. The bookmark opens a blurred Home view with sharp preview cards. The **×** below a card releases that workspace without a confirmation dialog. Home previews return to the previous Home page on exit. A live viewer opened outside Home can also minimize to a movable preview.

### Observe the result of one input action

`tap`, `swipe` and `type_text` return their original text-only receipts when called with their usual arguments. Add `"after":"observe"` to request a frame in the same result. The default and `"mode":"full"` return a 720×1280 PNG. With `"mode":"compact"` the result carries a JPEG at quality 78 with the same coordinates. Use full for small text or precise controls.

```text
tap({"x":360,"y":640,"after":"observe"})
swipe({"fromX":360,"fromY":950,"toX":360,"toY":350,"durationMs":400,"after":"observe","mode":"compact"})
type_text({"text":"東京","after":"observe","mode":"full"})
```

Each call needs write access, the assigned screen and any required confirmation. After the user gives control back, combined actions are refused while `resumeRequired` is set, until the next admitted turn. Guarded booking input uses its existing page and authorization checks. A swipe requests the frame after releasing the pointer. Typing uses the existing Unicode input helper and requests the frame after input completion. For a drag that needs inspection while held, continue to use separate `touch` phases and `observe_background`.

| Field | Meaning |
| --- | --- |
| `action` | The input tool that was called (`tap`, `swipe` or `type_text`). |
| `actionState` | `rejected_before_input` means this invocation stopped before injection. `dispatched` means the input executor acknowledged the action. `unknown` means delivery is uncertain or this call ID was already attempted. |
| `observationState` | `fresh_frame` includes a frame produced after dispatch. It may still show an animation. `no_new_frame` means the 600 ms observation window elapsed. `unavailable` covers rejection before input, permission changes, user takeover, socket timeouts and a stopped, replaced, off or black screen. |
| `callId`, `generation`, `frameSequence` | Identify the call, screen host and returned frame. Without an image the sequence is the pre-input sequence when known. Unavailable identities are null. |
| `frame` | A returned model frame carries its own `captureRequestId`, `generation`, `displayId`, `frameSequence`, `frameElapsedMs`, `width`, `height`, `mime` and encoded byte count (`bytes`). Image data follows in the same tool result. |

A failed tool result sets `success: false` and includes `error` in its text receipt. Combined actions require a display host with model capture. If an older host reports `rejected_before_input` with `MODEL_CAPTURE_UNAVAILABLE`, use the ordinary action followed by `observe_background({})`.

If the frame or input acknowledgment is missing, use the read-only `observe_background({})` to check the page. Inspect the scroll position or field contents before deciding on further input. Replaying an attempted call ID in the same turn requires a separate observation and never repeats the input. For a smaller standalone observation, use `observe_background({"mode":"compact"})`. Omitted mode or explicit `"full"` uses the original PNG screenshot path. An older display host can still provide that PNG. Start a new conversation after deploying updated tools so the model receives their new schemas.

### Background screens while the main screen sleeps

The Android 17 image includes the independent display power-group patch. Updating only the Agent APK, broker, or display JAR does not install that framework fix. `alwaysUnlocked:true` and `keptAwake:true` alone do not prove power isolation: use `dumpsys display` to confirm the selected workspace display has a nonzero `displayGroupId`, and `dumpsys power` to check its power group separately from group 0. The main display can be OFF while the workspace is ON. Continue using `observe_background` for actual image/frame evidence; `SCREEN_OFF` or `SCREEN_BLACK_FRAME` is a failure, not an empty app page. A static page may keep the same frame timestamp; verify a screen interaction before treating unchanged frame metadata as a stall.

### Open links, read Chrome addresses, and edit webpage fields on a background screen

1. Discover the installed browser with `taku_phone.apps` and reserve it with `taku_phone.request_apps`.
2. Call `taku_phone.open_url` with `{"packageName":"com.android.chrome","url":"https://www.liblib.tv/"}` or use the discovered browser's package. Android must resolve the link in that browser. The response confirms dispatch; use `taku_phone.observe_background` to check the page.
3. Tap the intended webpage editor and verify focus. Call `taku_phone.type_text` with `{"text":"雨夜街角，镜头缓慢推近。","target":"web"}`. Omit `target` or pass `native` for Android text fields.
4. If a focused web editor prompts for an `@` mention, call `taku_phone.press_key` with `{"key":"AT"}`. Observe the candidate menu before choosing an item. Use `{"key":"ENTER"}` when the observed field uses Enter for the intended action. Check what Enter submits or sends first.
5. Use the site's save control and verify saved edits by reopening the same document.
6. To read the current link from a held Android Chrome window, call `taku_phone.read_web_address` with `{"packageName":"com.android.chrome","expectedOrigin":"https://liblib.tv"}`. It returns `url` for the full visible HTTPS toolbar value. When the current page is shown below an empty focused field, tap its edit icon to fill the original URL, select all using `press_key` with `{"key":"SELECT_ALL"}`, and read again. If the unfocused toolbar hides only the scheme, an explicit `allowSchemeElided:true` allows a response containing `candidateUrl` for a complete address on the same expected origin. Open that URL and confirm the saved page identity before returning it as the link. Truncated values still return `BROWSER_ADDRESS_ELIDED`; the option must be a boolean.

Links must be absolute HTTP(S) URLs with a host, no embedded credentials, and at most 4,096 characters. `INVALID_WEB_URL`, `APP_IS_NOT_A_BROWSER`, `BROWSER_CANNOT_OPEN_URL`, and `OPEN_LANDED_ON_MAIN` explain common launch failures. A held browser that lands on display 0 is refused without closing the user's window. `press_key` accepts `ENTER`, `AT`, and `SELECT_ALL` (Ctrl+A). Other keys return `UNSUPPORTED_PHONE_KEY`. Dispatch requires a live background screen. Observe the focused control to verify the result.

`type_text` on the background screen types into the field that has input focus, found by asking each app window for its focus, so a large native screen (a search page with long result lists) is no obstacle once the field is tapped. Without a focused field it looks for the one editable field by walking at most 2,000 accessibility nodes; more gives `BACKGROUND_INPUT_TREE_LIMIT` (tap the field so it has focus, then type again), and two focused or several unfocused fields give `AMBIGUOUS_BACKGROUND_INPUT`. Searching or typing in an app goes this way (`request_apps`, `open_app`, `type_text`), never through `prepare_foreground_draft`, which only fills an unsent chat reply in the conversation already open on the main screen; a foreground window of more than 512 nodes makes that tool fail with `FOREGROUND_UI_TREE_LIMIT` and a message that says so, and the user is not asked to reopen the app for it.

Web input pastes at the editor's cursor or selection. It requires a focused webpage editor and a clipboard that the tool can temporarily borrow and restore. `NO_FOCUSED_WEB_EDITOR` means the field must be focused again. `WEB_CLIPBOARD_PROTECTED`, `WEB_CLIPBOARD_SHARED_PROFILE`, and `WEB_CLIPBOARD_CHANGED` mean the tool cannot borrow the clipboard for that action. `WEB_CLIPBOARD_UNAVAILABLE` means the broker could not verify clipboard read access and an unlocked Android user, so the call ends before writing. `WEB_CLIPBOARD_CALLER_UNSUPPORTED` means the clipboard caller has an unsupported UID. `BOOKING_UNSAFE_INPUT` blocks opening arbitrary links or sending keys during scoped booking input. Check the editor and the saved result separately.

Address reads require Chrome on the assigned display and an HTTPS origin with an exact host and port. `BROWSER_NOT_ON_TOP` and `BROWSER_ADDRESS_NOT_VISIBLE` mean the toolbar is unavailable. `BROWSER_ADDRESS_ELIDED` or `BROWSER_ADDRESS_EDITING` mean Chrome has shortened the address or has an active edit. Observe the current tab and select the full live address. `BROWSER_ADDRESS_WRONG_ORIGIN` rejects a different origin. `INVALID_EXPECTED_ORIGIN` rejects non-HTTPS origins and origins with credentials, paths, queries or fragments.

### Force-close a specified workspace

```sh
taku_call "$D" workspaces/release '{"threadId":"THREAD_ID","screenKey":"SCREEN_KEY","generation":"GENERATION","allocationId":"ALLOCATION_ID"}'
```

Refresh the lease tuple and pass its `allocationId` when acting on a previously selected workspace. `INVALID_SCREEN_ALLOCATION` rejects malformed IDs. `SCREEN_LEASE_CHANGED` rejects a replacement allocation. Release always confirms that the screen host stopped before it removes the workspace. If the host does not stop (for example `HOST_STOP_TIMEOUT`), the call fails and the workspace stays listed as `paused` with that `lastError`; call `workspaces/release` again to retry. Use `controlRevision` to reject changes in control since the read. A stale revision returns `SCREEN_CONTROL_CHANGED`. The live viewer uses it when **Stop** releases a user-controlled screen.

Force-close stops the main turn or ends the sub-agent's access to the screen and prevents further sub-agent turns. It can interrupt the caller, so use an independent `workspaces/list` readback. `returnToThread:true` opens the original conversation after release. `opened:false,returnError` report a navigation failure after release. Errors also include `SCREEN_NOT_BOUND`, `SCREEN_OWNER_MISMATCH`, `WORKSPACE_CONTROL_BUSY`, `WORKSPACE_EXECUTION_STOP_UNCONFIRMED`, and `WORKSPACE_PROCESS_STOP_UNCONFIRMED`.

### Read the current app's controls

```sh
taku_call "$D" workspaces/list '{}'
taku_call "$D" workspaces/inspectUi '{"threadId":"THREAD_ID","screenKey":"SCREEN_KEY","generation":"GENERATION","allocationId":"ALLOCATION_ID"}'
taku_call "$D" workspaces/frame '{"threadId":"THREAD_ID","screenKey":"SCREEN_KEY","generation":"GENERATION","allocationId":"ALLOCATION_ID"}'
```

`workspaces/frame` returns the workspace's current picture as `{width,height,displayId,frameSequence,frameBase64}` (JPEG; empty when no frame is ready), the same frame the conversation's mirror shows. Regions where Taku Vault filled a credential on that screen are covered with the same masks `observe_background` applies; a frame that cannot be masked is never returned, and the call fails with `VAULT_REDACTION_FAILED`. `allocationId` is optional. Lease errors such as `SCREEN_CHANGED` follow the other workspace methods.

Copy all four identifiers from the same `workspaces/list` row. Use an unlocked owner's device. ADB shell, system, root, and platform-signed components can use both commands. Other Apps receive `WORKSPACE_PERMISSION_DENIED` even with a `taku.root` grant: the list names every conversation's screen and apps, and leases are not bound to third-party UIDs. The workspace must be live and under Agent control. The command also works on a ready workspace between turns.

In a newly started conversation, the model can call `taku_phone.inspect_ui` with `{}` (or no arguments) to inspect the active turn's workspace. Existing conversations keep the tool definitions saved when they started. Use `workspaces/inspectUi` for their current allocations. Agent can call the tool when it needs control labels, bounds, or state, and continue using `observe_background`, `tap`, `swipe`, and `type_text` as usual.

The read runs in a short-lived `taku_ui_inspect` process so app accessibility callbacks do not enter the broker's security domain. This helper cannot read runtime data or credentials; it receives only the validated screen request through a pipe. Use the tool/provider commands above, not the internal executable directly.

`Bundle.result` contains inline JSON. A success has `ok:true` and a `result` with `schema:"taku.ui-inspect/1"`, `screen`, `window`, `capturedAtMs`, `nodes`, and `truncated`. Bounds are pixels on the target display. Node IDs and parent references apply to that snapshot only. Android supplies the fields. Editable text and descriptions are omitted, and password and accessibility-sensitive subtrees are excluded. Game and custom-drawn pages may expose no usable nodes. Use a screenshot if `nodes` is empty, or if the needed part of the tree was truncated. A scroll or navigation may require a fresh snapshot.

Failure JSON has `ok:false`, a `code`, and a `message`. `INVALID_ARGUMENT` covers missing, malformed, or additional arguments. `PERMISSION_DENIED`, `USER_LOCKED`, and `USER_UNAVAILABLE` cover the caller and owner. After an Agent access change during the turn, `inspect_ui` returns `PERMISSION_DENIED` while a policy-change notice is pending; the next ordinary phone call delivers the notice. A change that lands during a read returns `SCREEN_CHANGED`. Reevaluate access before further operations. `APPS_NOT_REQUESTED`, `APP_NOT_ALLOWED`, and `UNHELD_APP_ON_TOP` follow workspace app access. `SCREEN_CHANGED` means the lease or window changed. Refresh `workspaces/list` before retrying a device call. `SCREEN_AGENT_PAUSED` means Agent control has stopped. A late model request can return `TURN_NOT_ACTIVE`.

`UI_INSPECT_PROTECTED` means Android confirmed window protection. `UI_INSPECT_BUSY`, `UI_INSPECT_TIMEOUT`, and `UI_INSPECT_UNAVAILABLE` indicate a busy reader, a timed-out read, or a window Android could not verify. Use `observe_background` when it is available under the existing screenshot rules. The platform target is the Android 17 development image. The broker and its short-lived inspection helper run as the system UID in separate SELinux domains; the helper cannot read runtime credentials.

### Preview, open, and control an exact lease

```sh
taku_call "$D" workspaces/preview '{"threadId":"THREAD_ID","screenKey":"SCREEN_KEY","generation":"GENERATION","allocationId":"ALLOCATION_ID"}'
taku_call "$D" workspaces/frame '{"threadId":"THREAD_ID","screenKey":"SCREEN_KEY","generation":"GENERATION","allocationId":"ALLOCATION_ID"}'
taku_call "$D" workspaces/open '{"threadId":"THREAD_ID","screenKey":"SCREEN_KEY","generation":"GENERATION"}'
taku_call "$D" workspaces/pause '{"threadId":"THREAD_ID","screenKey":"SCREEN_KEY","generation":"GENERATION","allocationId":"ALLOCATION_ID","controlRevision":7}'
taku_call "$D" workspaces/takeControl '{"threadId":"THREAD_ID","screenKey":"SCREEN_KEY","generation":"GENERATION","allocationId":"ALLOCATION_ID"}'
taku_call "$D" workspaces/input '{"threadId":"THREAD_ID","screenKey":"SCREEN_KEY","generation":"GENERATION","controlRevision":7,"input":{"type":"tap","x":100,"y":200}}'
taku_call "$D" workspaces/returnAndResume '{"threadId":"THREAD_ID","screenKey":"SCREEN_KEY","generation":"GENERATION","controlRevision":7,"requestId":"REQUEST_UUID"}'
taku_call "$D" workspaces/addRequirement '{"threadId":"THREAD_ID","screenKey":"SCREEN_KEY","generation":"GENERATION","controlRevision":7,"requestId":"REQUEST_UUID","text":"Review the current screen before continuing."}'
taku_call "$D" workspaces/executionStatus '{"threadId":"THREAD_ID","screenKey":"SCREEN_KEY","generation":"GENERATION","requestId":"REQUEST_UUID"}'
```

Use the exact lease tuple for every call and the current integer `controlRevision` for input/resume/requirement (7 in the examples). Preview opens the retained live viewer read-only; open opens its thread. Accepted activity launches return `{opened:true,threadId}`. Errors: `SCREEN_LEASE_CHANGED`, `SCREEN_REBIND_REQUIRED`, `THREAD_UNAVAILABLE`, `AGENT_FRONTEND_UNAVAILABLE`. Pause and takeControl use stop confirmation. Only confirmed `controlOwner:"user"` permits input. Input forms: `{type:"tap",x,y}`, `{type:"swipe",fromX,fromY,toX,toY,durationMs}`, `{type:"key",keyCode:4}`. Coordinates are integer screen pixels and duration is 100–2000 ms.

Home's app icon confirmation uses `workspaces/takeControl`. To open the live viewer after taking control, call `workspaces/preview` with the same tuple and `allocationId`. The preview reflects the confirmed owner. Cancel leaves the existing owner in place. Preview, pause, and takeControl accept an optional `allocationId` for the same exact-selection check as release. Pause also accepts an optional `controlRevision`.
After a release, the viewer disables live operations and offers a visible exit. The activity history remains available. Refresh `workspaces/list` before opening a new preview.

`workspaces/frame` returns the picture the live viewer shows. Pass the same lease tuple and `allocationId` as `workspaces/preview`. The result has `width`, `height`, `displayId`, `frameSequence` and `frameBase64` (a JPEG, empty when no frame is ready yet). A large result arrives as `resultUri`. Vault fills are masked. Only trusted callers (ADB shell, system, root and trusted platform-signed components) can use it. Other apps get `WORKSPACE_PERMISSION_DENIED`, whatever they were granted.

The BScreen instruction editor follows Taku Agent's chat appearance. `settings --user 0 get secure taku_chat_appearance` reports `light`, `dark`, or an unset value that defaults to dark. The editor sends the same `workspaces/addRequirement` operation described above.

Use a fresh lowercase UUID `requestId` for new `returnAndResume/addRequirement`; reuse only for identical parameters. Requirements are nonblank, max 4,000 characters. `executionStatus` reads the receipt even after the screen disappears; inspect `status,requiresReconciliation,screenAvailable` before retrying. Errors: `WORKSPACE_REQUEST_ID_CONFLICT`, `WORKSPACE_REQUEST_NOT_FOUND`, `WORKSPACE_EXECUTION_BUSY`, `SCREEN_CONTROL_CHANGED`.

An instruction rejected during model preflight stays in the viewer draft. The receipt reports `status:"failed"` and `phase:"preparation_failed"`. Read `account/status` if the error is `WORKSPACE_MODEL_DISCONNECTED`. Check the configured model if the receipt reports `WORKSPACE_MODEL_UNAVAILABLE`. A `WORKSPACE_MODEL_CHECK_TIMEOUT` can be retried. `WORKSPACE_IMAGE_MODEL_REQUIRED` means the operation needs a model that accepts images. After fixing the problem, submit explicitly with a fresh `requestId`.

### Delete, archive or restore a session and track cleanup

```sh
taku_call "$D" sessions/removals '{"action":"submit","threadId":"THREAD_ID","target":"archive"}'
taku_call "$D" sessions/removals '{"action":"submit","threadId":"THREAD_ID","target":"archive","requireIdle":true}'
taku_call "$D" sessions/removals '{"action":"submit","threadId":"THREAD_ID","target":"delete"}'
taku_call "$D" sessions/removals '{"action":"submit","threadId":"THREAD_ID","target":"restore"}'
taku_call "$D" sessions/removals '{"action":"get","threadId":"THREAD_ID"}'
taku_call "$D" sessions/removals '{"action":"list"}'
```

The conversation cleanup GUI uses these durable receipts. Archive preserves history and the conversation's place in `threads/list {"archived":true}`, and ends its pin; delete removes it. Restore brings an archived conversation back into the list with its history, title, latest messages and read mark, at the time it was last used. It does not bring back what archiving stopped: an interrupted turn, the dedicated screen, event bindings and open proposals. `sessions/removals` is for trusted callers only (root, system, shell, platform-signed); other apps get `PERMISSION_DENIED`, even with `taku.root`. Read `result.accepted` for persisted intent, `targetReached` for the session outcome and `completed` for finished processing/cleanup. Pending families are hidden and barred from acquiring resources or starting new turns. A completed archive with `targetReached:false,outcome:"no_record"` found no session to archive. Clean screens may stay idle for reuse.

An archive stops what the conversation is doing. With `requireIdle:true` (boolean, `submit` with `target:"archive"` only; anything else is `INVALID_ARGUMENT`) it is accepted only while nothing is: otherwise it fails, stops nothing and leaves no record. `THREAD_BUSY`: a turn runs or starts, or an answer is awaited, here or in a sub-agent. `THREAD_QUEUED`: a sent message has yet to start, including one in Codex's own queue (`thread/queue/list`). `SESSION_IDLE_UNCONFIRMED`: idleness cannot be verified now (Codex is not running or does not answer, as while another runtime runs a turn, or a stopped turn's processes are not known to have ended); try again later. It is also the permanent answer of a system image too old to check. The check and the acceptance are one step: a message sent meanwhile either makes the archive fail or is itself refused with `THREAD_UNAVAILABLE`. Omitted or `false` archives regardless.

Repeats reuse the pending request ID. Delete upgrades archive and increments revision; no downgrade. Archive and delete likewise replace a pending restore; a restore submitted while an archive or delete is still pending fails with `SESSION_REMOVAL_IN_PROGRESS` (retry once `completed`). An archived conversation can be read but runs no turn: restore it, and wait for `completed`, before sending to it. Restoring a conversation that is not archived completes without a change; one that no longer exists completes with `targetReached:false,outcome:"no_record"`. `get` can take `requestId`; `status:"unavailable"` means missing/expired receipt. Pending intents survive restart and the latest 100 completed receipts are retained. Status: pending, running, complete; phases: queued, verifying, cleanup, retry, persistence, complete. `persistence` with `accepted:false` means the write is unconfirmed. To verify absence the broker checks normal/archived history and unlimited `thread/loaded/list`; incomplete enumeration remains pending. Errors: `INVALID_SCREEN_THREAD`, `INVALID_SESSION_REMOVAL_TARGET`, `SESSION_REMOVAL_IN_PROGRESS`, `UNKNOWN_SESSION_REMOVAL_ACTION` or I/O failure.

### Turn-end cleanup

Successful `returnAndResume` turns and successful `open_app` turns with no later screen actions can retain the live workspace. So can a successful turn whose last screen step is `hand_over_screen`: the Agent's way to leave an App on a page the user must finish themselves (login, verification code, payment) after taps or typing, which would otherwise release the screen. Its result is `{handedOver:true,screenKey,generation,apps,advice}`; any later screen action cancels it, it skips the Jev close check, and it fails with `APPS_NOT_REQUESTED`, `TURN_NOT_ACTIVE` or `SCREEN_AGENT_PAUSED`. The conversation then shows the screen's card to open and take over. A successful follow-up that uses only `screen_status` or `observe_background` keeps the retained allocation. The row is `ready` and `homePreviewEligible:true`. If apps share one display, the preview shows the top app. App reservations still apply. Explicit release and app policy changes can still remove apps or the workspace. User takeover and pause retain the workspace.

An agent that already holds a background screen can call
`taku_phone.show_background` with optional integer `durationSeconds` (10–1800,
default 600) when the user asks to watch. It opens the same public
`workspaces/preview` viewer for the exact current lease while Android user 0 is
in the foreground. It neither acquires an
App nor transfers input control. Observe the App before showing it and verify
the viewer afterward; `viewerLaunched:true,requiresObservation:true` confirms
only an accepted launch, not displayed pixels or task success.

This explicitly opts the current lease into a bounded presentation hold. On
successful turn completion, `workspaces/list` reports `presentationReady:true`,
`status:"ready"` and `presentationRemainingMs`; Apps remain reserved until the
original deadline. A new turn clears the ready marker. Expiry never stops an
active turn or user-owned screen and leaves otherwise retained workspaces available.
Failed/interrupted completion, releasing all
Apps, workspace release, session deletion/archive and service loss retain their
ordinary cleanup behavior. A viewer launch failure cancels the hold. Public
`workspaces/preview` alone does not extend a lease. Errors include
`INVALID_PRESENTATION_DURATION`, `BACKGROUND_VIEWER_LAUNCH_FAILED`,
`BACKGROUND_VIEWER_OWNER_USER_REQUIRED` for a secondary-user lease and
`ANDROID_USER_CHANGED` if the foreground user changes.

`workspaces/list` shows `cleanup_failed` with `lastError:"SCREEN_CLEANUP_FAILED"`, `heldApps` and `cleanupRetryDelayMs`. The screen remains reserved. The worker retries after 30 seconds until close is confirmed. Wait and query while `stopping:true,admitted:false,canResume:false`. Empty `packageName` means current page unknown.
