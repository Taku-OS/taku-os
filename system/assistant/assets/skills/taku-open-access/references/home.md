# Home, onboarding and Panels

Use the [shell helpers and access rules](../SKILL.md) for these commands.

## Device setup

Taku Setup is a temporary HOME before the desktop cards. Run these commands from the authorized
device shell. A missing completion value or 0 is incomplete. Both must be 1 for desktop onboarding.

```sh
settings get global device_provisioned
settings --user current get secure user_setup_complete
settings --user current get secure taku_setup_step
settings --user current get secure taku_setup_failures
settings --user current get secure taku_setup_history
settings get global secure_frp_mode
am get-started-user-state $(am get-current-user)
cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME
dumpsys activity activities | grep topResumedActivity
```

The per-user step survives a restart and is cleared at handoff. `taku_setup_failures` is `<page>:<streak>:<total>` (absent when nothing failed): a page that failed twice in a row is skipped, and after five failures the wizard shows a plain screen with Finish setup, Skip this step, Retry and Emergency call. `taku_setup_history` lists the visited page IDs (oldest first) that Back returns through. `secure_frp_mode` 1 means factory reset protection is active: Google's setup verifies it when installed; otherwise the wizard shows "This phone is protected" and cannot continue. While the user is
`RUNNING_LOCKED`, the wizard waits before deciding whether a saved biometric step is still
available. Check again at `RUNNING_UNLOCKED` after the first unlock of this boot.
If a supported sensor is still starting, step 11 lets the owner retry or skip.
An absent step before setup starts
means Welcome. System screens such as credential entry keep their parent step. The foreground
activity distinguishes them. The values below are the sources the wizard uses.

| Step | Read from the device shell |
| --- | --- |
| 01 welcome, 01.1 device, 01.2 accessibility | `getprop ro.product.model`, `getprop ro.product.device`, `getprop ro.serialno` (01.1 shows the serial number, or Unavailable), `settings --user current get system font_scale` (default 1.0, larger 1.3) |
| 02 language/region | `settings --user current get system system_locales`, `getprop persist.sys.locale`, `am get-config` for the effective default. Three choices, the languages Taku OS supports end to end: en-US, en-GB, zh-CN |
| 03 network | `cmd wifi status`, `cmd wifi list-scan-results`, `cmd wifi list-networks` (a network joined in setup is saved and stays after reboot), `dumpsys connectivity` for validated internet access and `CAPTIVE_PORTAL`. Every Wi-Fi flow stays in the wizard; nothing opens Android Wi-Fi Settings. Rows are per name and security family; a saved profile of that family is joined by ID and never overwritten (wrong saved credentials offer "Re-enter password", which updates it in place). "Add network" (last row of Available networks) takes name, security (None, Enhanced Open, WEP where allowed, WPA/WPA2-Personal, WPA3-Personal, WPA2/WPA3-Enterprise), credentials and Hidden network. Enterprise: PEAP (MSCHAPV2, GTC) or TTLS (PAP, MSCHAP, MSCHAPV2, GTC), CA "Use system certificates" with a required domain or "Trust on first use" where supported; no unvalidated option. EAP-TLS, 192-bit, SIM/AKA, WAPI, Passpoint and disallowed WEP show an explanation instead. The agent equivalent is `cmd wifi connect-network <ssid> open\|owe\|wpa2\|wpa3\|wep [<passphrase>] [-h]` (`-h` hidden) or `add-network`; `cmd wifi` has no enterprise (EAP) or captive-portal command, so use the wizard UI for those. While joining, the header reads "Connecting…" with Cancel. A wrong password shows "Wrong password for …" about a second after the attempt (Networks / Try again). An IP-ready Wi-Fi link can show Connected before validation; a captive portal shows "Sign-in required" and "Sign in to network", a FLAG_SECURE sheet (screenshots are blank; use `uiautomator dump`) that closes once the network validates, or offers "Continue offline" if WebView is unavailable. Toggle, scan or disconnect failures show an in-wizard message with Retry. Check the hint and the offline confirmation on Continue |
| 04 SIM if needed | `getprop gsm.sim.state`, `dumpsys isub` (look for `mSimState`), `settings get global airplane_mode_on` and `pm list features` for telephony/eUICC. If a lone slot returns UNKNOWN, the wizard requires an explicit slot 0 ABSENT broadcast, no card and airplane mode off to show the missing SIM page. With all other slots absent, a NOT_READY slot only counts as empty if the mapped active eSIM port is available, the slot has no subscription and airplane mode is off. Check again queries the system before showing Still no SIM. Only an unrestricted administrator can add an eSIM. Active SIM or no cellular radio skips this page |
| D.4–D.6 eSIM detour (from 04) | `pm list features` for `android.hardware.telephony.euicc`, `getprop gsm.sim.state`, `dumpsys isub`, `dumpsys econtroller` (eUICC controller and LPA service state). Shown only for an unrestricted administrator with an enabled eUICC service. D.4 Add an eSIM takes the carrier code (`LPA:1$<SM-DP+>$<matching ID>`, or matching ID plus SM-DP+ address, plus a confirmation code when required) or lists a plan the carrier assigned to this phone via Carrier activation; QR scanning is not available in setup. The wizard downloads with `EuiccManager.downloadSubscription` itself; the LPA resolution screen appears only for policy-rule or SIM-switch consent. Codes are kept in memory only and never logged. D.5 Activating eSIM (up to five minutes for the download, then two minutes for the SIM to report READY; Cancel stops waiting, an accepted download can still finish), D.6 eSIM activated. A wrong code returns to D.4 with a field error; another failure or timeout shows the D.7 dialog: Set up later (or tap outside) goes to 05, Try again to D.4. Without the direct API the LPA provisioning screen is used instead |
| 05 date and time | Read `date`, `getprop persist.sys.timezone`, `settings get global auto_time`, `settings get global auto_time_zone`, `settings --user current get system time_12_24`. Setup defaults an unset clock format to 24. For 12 or 24, use `settings --user current put system time_12_24 <12 or 24>` then `am broadcast -a org.agentos.assistant.action.ANNOUNCE_TIME_FORMAT -n org.agentos.assistant/.TimeFormatReceiver`. Zone and city are read-only while `auto_time_zone` is 1. Date and time are read-only while `auto_time` is 1. Change only the requested switch with `settings put global <key> <0 or 1>`. In manual mode use `cmd alarm set-timezone <IANA ID>` or `cmd alarm set-time <epoch milliseconds>`. Preserve unedited fields and verify by reading back. |
| 06 apps and data | `pm path com.stevesoltys.seedvault`, `dumpsys backup`. Seedvault owns restore progress, with no public per-file success or key readout |
| 06.1–06.8 Seedvault setup restore (when installed) | `cmd package resolve-activity --brief -a com.stevesoltys.seedvault.RESTORE_BACKUP -p com.stevesoltys.seedvault`, `bmgr list transports`, `sm list-volumes public`, `dumpsys connectivity`, `dumpsys activity activities` for the Seedvault page on top. No matching activity means the integration is unavailable. Every setup page and prompt is a Taku page, including WebDAV sign-in, the 12-word code, app choice, installation, details, reuse and files. Storage roots come from Seedvault itself; no system file picker opens. Only a phone that already has a screen lock shows Android's lock prompt before a code is stored. Restore progress, the code and WebDAV credentials have no shell readout |
| 07 location | `cmd location is-location-enabled`, `settings get global assisted_gps_enabled` (1 enabled, 0 disabled) |
| 08 diagnostic preference | `settings --user current get secure taku_share_diagnostics` (1 opted in, 0 or absent off). Only a local preference in this build |
| D.1 device preferences | Not offered: the vendor page (`org.lineageos.settings.device.SUW_SETTINGS`) is not part of Taku Setup. Its settings remain in Settings after setup. |
| D.2 Recovery updates | Check `ls /vendor/bin/install-recovery.sh`, `pm list packages -s org.lineageos.updater` and `getprop persist.vendor.recovery_update`. The wizard also checks the Updater’s visibility flag. Update with OS requests true and Keep current recovery requests false. Confirm the readback after tapping. Neither option installs anything during setup. |
| D.3 lock confirmation | `dumpsys device_policy` for keyguard restrictions, `pm list features` for fingerprint and face. After a secure lock is set with no eligible biometrics, tap Continue or dismiss the dialog. A temporary sensor error offers retry on 11 instead. |
| 03A initial PIN, password or pattern | `cmd package resolve-activity --brief -a com.android.settings.SETUP_LOCK_SCREEN -p com.android.settings` checks the Settings entry point. `settings --user current get secure user_setup_complete` reports provisioning (0 incomplete, 1 complete). The user chooses and confirms the lock in Settings. A mismatch stays in confirmation. Only Lineage offers larger grids. Secure windows block capture. No external API exposes the input, partial pattern or confirmation state. |
| 09 lock, 11 biometrics, D.8–D.11 face | `dumpsys lock_settings`, `dumpsys fingerprint`, `dumpsys face` for supported sensors and enrollment state; `pm list features` shows `android.hardware.fingerprint` and `android.hardware.biometrics.face`. A missing service can mean unsupported hardware. 11 is fingerprint consent; D.8 appears in the wizard only without a fingerprint sensor, otherwise in Settings after fingerprint. Within 8 minutes of setting the lock, enrollment starts without asking for it again; later, or after backing out of enrollment, Settings asks for the screen lock first, on a setup-styled "Confirm your PIN/pattern/password" screen that keeps Settings' own check, attempt limit and lockout. These Settings screens keep the setup layout at every font size and display size, in right-to-left languages and with TalkBack (they scroll instead); split screen, landscape enrollment and the parental, admin and work-profile cases keep the stock Settings screens. The wizard only holds Android's gatekeeper password handle in memory between 09 and 11. No credential, recovery code, token or biometric template is available to the wizard or the shell |
| 12 theme | `cmd uimode night` (`yes` or `no` after an explicit choice, replacing `auto` or a schedule), `content call --uri content://lineagesettings --method GET_secure --arg berry_black_theme` (1 pure black, default off) |
| 13 navigation | `cmd overlay list --user 0 android` on the owner profile, `settings --user current get secure navigation_mode` (2 gestures, 0 buttons), `content call --uri content://lineagesettings --method GET_system --arg navigation_bar_hint` (0 hidden, default visible) |
| 14 ready | Both completion values stay unchanged until the final tap or upward swipe. |

For an authorized test, use `adb -s emulator-PORT shell` on an isolated emulator.
Confirm `getprop ro.kernel.qemu` prints 1 and check `getprop ro.boot.qemu.avd_name` against the intended AVD.
Only inspect non-sensitive pages. Never dump, record or automate a credential or recovery-code form.
On 06 choose Restore from backup through the wizard. In the Taku Seedvault build, an offline
WebDAV choice opens You’re offline: Go back stays on the sources, and Wi-Fi ends Seedvault with
result code 101 and the boolean extra `org.agentos.setupwizard.extra.NEEDS_WIFI` so the wizard
can show its own Wi-Fi page and return to the backup. Seedvault never opens Android Wi-Fi
settings in setup. A mounted USB volume becomes selectable. Go back from an empty source to
choose another. The owner enters the code and confirms the backup and apps. Processed package
counts drive the percentage. After interruption use Sources or reconnect and choose Try again.
Check View details for skipped packages. A chosen file backup is restored in full; files keep
restoring in the background after setup continues. Reaching 07 alone does not establish restore
success because Set up as new also advances to 07.
While restoring, Cancel or Back opens Stop restoring?. Stop returns to 06 with the message about
returning from Seedvault. Android finishes the app in progress; apps restored so far keep their data.
Back on a failed result also returns to 06; on a completed result it continues. With no apps
selected the restore completes without data.

Run `uiautomator dump /data/local/tmp/setup-ui.xml && cat /data/local/tmp/setup-ui.xml` after each non-sensitive
transition. Use `input tap X Y` at the center of the visible enabled row, toggle or button bounds
(for example `[63,2193][1017,2319]` gives `input tap 540 2256`). Wait for the new hierarchy before
tapping again. Use the same controls to change each choice, then read back its value. On 03, open, Enhanced Open, WEP and personal WPA2/WPA3 networks join in the wizard; personal ones open a secure password dialog, enterprise ones the wizard's enterprise sheet, and "Add network" its add sheet. Nothing opens Android Settings. The owner
enters credentials in the protected UI. Cancel returns to the list. Use `cmd wifi status` to
verify association and IP and `cmd wifi list-networks` to inspect saved networks. A network joined in setup is saved
and survives a reboot. An unconfirmed join times out after 30 seconds. On 05 turn
off the corresponding automatic switch before editing. On 05 the picker uses the device's manual date range and retains the previous time
on validation failure. On 08 the privacy policy opens a read-only dialog and does not change
the preference. On 12 and 13 previews apply on confirmation.
Use `input keyevent BACK` or the visible back button to return. A failed write shows a retry message
or a retry/skip prompt. Recheck the system value before proceeding.

On 01 tap the opening (`setup_skip_intro`) to skip or use `input keyevent BACK` while it is
playing. After it settles, tap `setup_replay` to replay. For example, use `input tap 540 900`
on the 1080×2424 reference emulator with default font size. The intro lasts 2.74 s at normal
speed. Returning from language does not restart it. Check `settings get global animator_duration_scale`.
A value of 0 disables motion and replay. For emulator testing, save the previous value, use
`settings put global animator_duration_scale 0`, then restore the original value (use 1 for the
normal speed and `settings delete global animator_duration_scale` if originally unset).
These are system-wide animation preferences. No page progress or credentials change on replay.

For the shortest path, use `org.agentos.setupwizard:id/setup_primary` to proceed. Confirm offline if
prompted, use `setup_secondary` to skip a missing SIM or set up as new on 06, and choose Later on
09 if offered. Confirm the visible Skip dialog. A lock policy can require credentials. Stop for the
owner at verification, credentials or biometrics. Never pass secrets through shell commands.
On 14 tap `org.agentos.setupwizard:id/finish_setup` or use `input swipe 540 1800 540 900 300`
on a 1080×2424 gesture-navigation emulator. Swipe up more than 44 dp with less sideways
movement, or send `input keyevent KEYCODE_DPAD_UP`. Three-button mode ignores swipes, and a
short or cancelled gesture leaves both flags untouched. There is no intent or settings flag for bypassing setup.
Do not set provisioning flags or the step directly. Verify both flags and the resolved
`org.agentos.agent/.home.HomeActivity`. Desktop onboarding has its own state.
Read it with `taku_call content://org.agentos.agent.home-onboarding onboarding/get` as described below. A finished device setup alone
does not guarantee a visible card.

Emergency call (Welcome, the plain fallback screen and "This phone is protected") opens
TeleService's `com.android.phone/.EmergencyDialer` in Taku style, and the call screen of a call
placed there uses Taku colors in Dialer's `com.android.incallui.InCallActivity`. While
`user_setup_complete` is 0 the dialer shows no emergency information card, whoever opened it, so
it can't open the Emergency Info app. Both are user screens with no state or shell path of their
own. `dumpsys activity activities | grep topResumedActivity` shows which one is up, and
`logcat -s TakuEmergency TakuEmergencyInCall` shows when one kept its stock look. Agents must not
place test emergency calls.

## First-run onboarding

Home shows a first-run onboarding card (Figma 1155:527, 1379:1785, 1379:2012, 1379:2239–1379:2907, 1341:782) only when **all**
are confirmed: onboarding is not completed, AI is confirmed unavailable (`account/status`
`aiAvailable:false` with a settled `phase`), and the phone is ready (`device_provisioned=1`, this
user's `user_setup_complete=1`, user unlocked). Anything uncertain keeps it hidden: a broker that
is still loading, verifying or unreachable, or a readiness value Home cannot read. Once a
settled answer exists, a failed or unsettled account read keeps it for up to 15 s, so a single
busy call or a broker restart does not hide a card the user is working in; after that the status
is unknown again. While it is pending, Home re-checks every 3 s in the foreground (backing off to
1 min while the account cannot be read), so the card appears once everything is confirmed. Once the user reaches the AI step (`connect_ai`), the card stays there through
sign-in and verification, and after AI connects, until **Continue** (`onboarding/finish`), which
moves to **You’re all set** (`all_set`). On the Jev and fal key forms, **Skip for now** advances
to the next service or finishes the last step without saving a key. The AI introduction,
ChatGPT sign-in and connected pages offer **Set up later** (`onboarding/dismiss`). It writes `dismissed` and immediately
restores Home without requiring AI or showing a misleading connected/all-set screen. It does not
clear the name, accounts or keys; an already submitted connection may still complete. Configure AI
later from Settings → Finish Setting Up Taku. Settings checks
`content call --uri content://org.agentos.assistant.open-access --method runtime/list`.
Find the entry whose `id` matches `active`. The reminder appears when its `account.configured`
is explicitly false, even after completed setup. Hide it during loading, sign-in or verification,
on unknown or failed reads, and for custom bridges that manage their own login. Local OpenCode
uses its runtime account. Jev, fal, inactive runtimes and the process running state do not affect it.

For Codex, `onboarding/get.canResume` means the user dismissed setup and the phone is ready.
It controls where Continue leads. When true, call `onboarding/resume` with no parameters to
restore `connect_ai` without replaying name setup, then bring Home to the foreground.
Other steps return `WRONG_STEP`, a locked or unprovisioned device returns `NOT_READY`.
Otherwise Continue opens the selected runtime's account page. See [runtime account commands](assistant.md)
for `runtime/account/read` and sign-in options. During `intro`, `name` and
`connect_ai` Home composes only the wallpaper, the empty-Home message and the card (no Feed, home
pages, status bar or AI entry; assistant intents are ignored). During `all_set` Home shows the
real Feed (its usual cards, or the Ask Taku invitation when empty) pinned to the Feed page, with
the card on top. The AI entry shows its usual hint on arrival (`assistant/get` `hintExpanded:true`,
folding back after 4 s as always). The entry and Feed cards work. **I’ll explore**, or tapping
any Feed card or the Ask Taku invitation (the tap still reaches the card), completes onboarding;
for Agents both are `onboarding/explore`. The card is
not a Feed item and is not the SystemUI island, so `feed/list` never contains it.

Progress is per Android user in `Settings.Secure` `taku_onboarding_step`
(`intro`, `name`, `connect_ai`, `all_set`, `completed`, `dismissed`; missing or unknown means `intro`). A factory reset
clears it, so onboarding runs again. Before the AI step, confirmed available AI
(`aiAvailable:true`: a ChatGPT sign-in, or Magpie running with a model) writes `completed`, even
if the card was never shown (existing users). At `connect_ai` it enables Continue instead, so Jev
and Fal can still be added; `all_set` waits for I’ll explore. Neither `completed` nor `dismissed` restarts automatically, including after reboot or OTA. Losing AI afterwards does not
restart it. An unknown account state never completes it. The name is Memory's `userName`
(`content://org.agentos.memory.open-access`, unset value `我`); when it is already set, the name
step is skipped and `connect_ai` is stored.

```sh
O=content://org.agentos.agent.home-onboarding
content call --uri $O --method onboarding/get
# Card actions, with the GUI's validation, in order:
content call --uri $O --method onboarding/set-up                 # intro → name ("Set up Taku")
content call --uri $O --method onboarding/submit-name --arg '{"name":"Deki"}'   # name → connect_ai ("Continue")
content call --uri $O --method onboarding/skip-name              # name → connect_ai ("Skip for now")
# AI step (connect_ai only). The card walks ChatGPT → Jev → Fal one page at a time ("Connect AI
# Agent", then each page's Connect / "Skip for now" / "Next"); the pages are card navigation only,
# not stored state, and these calls work whichever page the card shows:
content call --uri $O --method onboarding/connect --arg '{"service":"chatgpt"}'  # device-code sign-in; the card shows chatgptSignIn
content call --uri $O --method onboarding/cancel-sign-in
content call --uri $O --method onboarding/connect --arg '{"service":"jev"}'   # use a Jev Magpie already serves (the card tries this on opening the Jev page)
content call --uri $O --method onboarding/connect --arg '{"service":"jev","key":"apikey_..."}'   # TypeSafe or OpenRouter key
content call --uri $O --method onboarding/connect --arg '{"service":"fal","key":"..."}'
content call --uri $O --method onboarding/finish                 # connect_ai → all_set (last page's "Continue" or "Skip for now"; needs available AI)
content call --uri $O --method onboarding/explore                # all_set → completed ("I’ll explore")
content call --uri $O --method onboarding/dismiss                # connect_ai → dismissed ("Set up later"); no parameters or working AI needed
# Jev or Fal skipped during onboarding: the same setup page (Figma 2-3 / 2-5) at any step,
# with the same validation as the card. Answers {service, connection[, opened]}.
content call --uri $O --method ai-setup/get --arg '{"service":"jev"}'      # connection: not_connected | connecting | connected | unknown
content call --uri $O --method ai-setup/connect --arg '{"service":"jev","key":"apikey_..."}'   # no key: a Jev model Magpie already serves
content call --uri $O --method ai-setup/connect --arg '{"service":"fal","key":"..."}'
content call --uri $O --method ai-setup/open --arg '{"service":"fal"}'      # shows the page over the current screen
# Agent-only: back to intro (available AI completes it again immediately).
content call --uri $O --method onboarding/reset
settings get secure taku_onboarding_step
```

For a local full-flow replay without deleting accounts, keys, Memory or desktop layout:

```sh
settings put secure taku_onboarding_test_mode 1
content call --uri content://org.agentos.agent.home-onboarding --method onboarding/reset
# Disable replay and return to ordinary first-run rules:
settings put secure taku_onboarding_test_mode 0
```

This per-user switch defaults off; only `1` enables it (missing/other values mean off).
`onboarding/get.testMode` reports the same value used by Home, and `testModeSetting` names it.
In replay, existing AI does not auto-complete intro/name and an existing name does not skip
that page. The phone must still be provisioned and unlocked. Every page shows real connection
states; Continue still requires working AI. A service that is already connected shows its
connected state and the way forward; to test a fresh sign-in, sign out from the assistant's
account page first. Replay never signs out or clears credentials.
Completing the replay hides the card normally; call reset again for another run, or disable
replay. On the AI step, `onboarding/dismiss` exits without working AI; repeated dismiss calls are
harmless. On other unfinished steps it returns `WRONG_STEP`.

Every method returns `{ok:true,result}` with the state (`dismiss` reads local progress only so
it never waits for an account/network refresh; service fields retain the last observed values):
`{setting, testModeSetting, testMode, stored, visible, step, hiddenReason, phoneReady, ai, nameSet, canFinish, canDismiss, services, chatgptSignIn, chatgptFailure}`, where
`services` is `{chatgpt, jev, fal}`, each `not_connected`, `connecting`, `connected` or `unknown`
(`fal` is `null` when Taku Audio is not installed; the card then has no Fal page). `step` is the
card being shown (`null` when hidden). `canDismiss` is true on `connect_ai`. `hiddenReason` is `completed`, `dismissed`, `ai_available`,
`ai_unknown` or `phone_not_ready`. `ai` is `available`, `unavailable` or `unknown`. `nameSet` is `null` when
Memory could not be read. `chatgptSignIn` is `{url, code}` exactly as the card shows them while a
ChatGPT device-code sign-in is pending (`services.chatgpt` is `connecting` and the broker phase is
`pending`), and `null` otherwise, including when the broker's URL is not an `https` page on
`auth.openai.com` or `chatgpt.com` (that sign-in is then cancelled and reported as `unavailable`).
`chatgptFailure` says why this card's last ChatGPT sign-in ended: `network` (the authorization
service could not be reached), `expired` (the code ran out or was not approved), `task_running`,
`unavailable`, or `null`. It stays until the next attempt or until the page is left. Retry with
`onboarding/connect` for ChatGPT.

Callers: Agents and ADB (root, system, shell) and platform-signed components have full access. A
third-party app needs App Permission Center `taku.control` (default deny); even then
`chatgptSignIn` is always `null` for it, and `onboarding/connect` and `ai-setup/connect` (starting
a sign-in, saving a key) are refused with `PERMISSION_DENIED`. No method ever returns a Jev or Fal
key. Errors are `{ok:false,code,message}`:

| Code | Meaning |
|---|---|
| `WRONG_STEP` | The action belongs to another step (for example `submit-name` at `intro`) |
| `ALREADY_COMPLETED` | Onboarding is completed or AI is available |
| `AI_STATUS_UNKNOWN` | The broker has not settled whether AI is available; the card is hidden |
| `PHONE_NOT_READY` | Setup wizard, provisioning or unlock not finished |
| `INVALID_NAME` | `name` missing, blank after trimming, or over 20 characters (Memory's rule) |
| `NAME_NOT_SAVED` | Memory rejected or could not save the name; the step does not change |
| `UNSUPPORTED_PARAMETER` | An argument the method does not take |
| `SETTINGS_WRITE_FAILED` | `taku_onboarding_step` could not be written |
| `AI_NOT_CONNECTED` | `finish` before AI is available |
| `INVALID_SERVICE` | `service` is not `chatgpt`, `jev` or `fal` |
| `INVALID_KEY` | A blank key, over 4096 characters, or with whitespace or commas; for Jev, not a TypeSafe (`apikey_…`) or OpenRouter (`sk-or-v1-…`) key |
| `KEY_NOT_SAVED`, `MAGPIE_UNAVAILABLE`, `NO_DECISION_MODEL`, `AUDIO_UNAVAILABLE` | The key store rejected or could not take the key. With a Jev `key`, `NO_DECISION_MODEL` and `MAGPIE_UNAVAILABLE` are not errors: the key is saved, `services.jev` reads `connecting`, and onboarding keeps retrying `jev/enable` every 5 s for up to 3 minutes (then `not_connected` and a card notice). Without a key, `NO_DECISION_MODEL` means a key is needed |
| `JEV_MODEL_UNAVAILABLE`, `JEV_IMAGE_MODEL_REQUIRED`, `SETTINGS_CHANGED` | Jev without a key: the chosen model is no longer served (it is kept; choose another with `bindSystemAi` or `bindSystemAiModel`), no listed Jev accepts images, or the Jev settings changed meanwhile. With a key, `SETTINGS_CHANGED` means Jev was switched off meanwhile (it stays off) or a connection switch took too long; the key is saved |
| `TASK_RUNNING`, `LOGIN_UNREACHABLE`, `LOGIN_UNAVAILABLE`, `ACCOUNT_UNAVAILABLE` | ChatGPT sign-in could not start (see `account/login/start`) |
| `PERMISSION_DENIED` | A third-party app without a `taku.control` grant, or one calling a credential method (`connect`) |
| `UNKNOWN_METHOD` | Not one of the methods above |

The `connect_ai` card walks the services one page at a time (Figma 2-0 to 2-5): a greeting with
**Connect AI Agent**, then **ChatGPT**, **Jev** and **Fal** (no Fal page when Taku Audio is not
installed), with a progress bar (green once a service is connected) and a back chevron (Android
Back does the same; leaving ChatGPT mid-sign-in cancels it). A service that is already connected
shows "… Connected" with the next step and is not managed there. The pages are card navigation
only; the stored step stays `connect_ai`.

**ChatGPT** asks for a device code on arrival when no AI is available yet (`account/login/start`
with `type:"chatgptDeviceCode"`, `open:false`); when Magpie already serves a model it waits for
Connect, because a sign-in switches Magpie away. Nothing opens: the page shows three steps, the
official link (`chatgptSignIn.url`, printed without `https://`) and the one-time code
(`chatgptSignIn.code`), each with a copy button. Connect stays disabled while the sign-in waits
for approval on another device. When a sign-in fails, the reason (`chatgptFailure`) replaces the
steps and the button reads **Try again**. The page turns connected by itself
when the account lands. If the user leaves Home while it is pending, the island shows "Signing…"
and a brief "Connected" when the account lands (only while Home is away), and the assistant
brings Home back. Backing out (Back, a failed or abandoned sign-in) switches a previous Magpie
connection back. **Jev** first switches on a Jev model Magpie already serves (`jev/enable`); the
page otherwise shows where to make a key, then a key field that takes a TypeSafe (`apikey_…`) or
OpenRouter (`sk-or-v1-…`) key (`jev/connect`), configured into Magpie in the background.
**Fal** shows the same steps for a fal key (Taku Audio `settings` `saveFalKey`). Key fields show the
key by default; the eye masks it (presentation only, no state). While a key saves (Jev up to about
30 s) the field locks and Connect reads "Connecting…". If a Jev key is saved before Magpie lists
its model, the page stays "Connecting…" while onboarding retries `jev/enable` (every 5 s, up to 3
minutes); a rejected key is said under the field at once. **Skip for now** moves on unconnected.
ChatGPT is required to finish (or Magpie with a model); Jev
and Fal are optional. A development device that must skip onboarding without AI can run
`settings put secure taku_onboarding_step completed` from the shell. That writes the setting
directly, without the provider's checks.

## Home feed

```sh
taku_call "$A" assistant/open '{"mode":"text"}'
taku_call "$A" assistant/get
```

IDs beginning with `memory.invite.` belong to [Memory](assistant.md#confirmed-plans-and-invitation-checks). These are live reminders. Do not republish, copy or manually retract them. Use the Memory actions to inspect a plan, correct it or ignore the invitation. Home pin and removal operations apply to the same invitation revision.

Check `loading` and `error` in `feed/list` before concluding that there are no invitations. Read again if still loading or if Memory reports `MEMORY_UNAVAILABLE`. Operations on invitation IDs wait up to five seconds for a current snapshot and can return `FEED_UNAVAILABLE`. If Ask Taku returns `CARD_CHANGED` or `NOT_FOUND`, discard the old summary and let the user choose from the refreshed list. Ask Taku pre-fills the time summary including its zone. The signed Home opens the detail or local reply editor from the foreground. A successful `feed/action` records dispatch only. Android may prevent background launches. Read the [Memory actions and setup status](assistant.md#confirmed-plans-and-invitation-checks) for non-visual inspection.

```sh
taku_call "$F" feed/list '{}'          # cards, pins, removed, eventCursor
taku_call "$F" feed/connector-actions '{"after":"0"}' # trusted callers only
taku_call "$F" feed/get '{"id":"CARD_ID"}'
taku_call "$F" feed/load-more '{}'
taku_call "$F" feed/remove '{"id":"CARD_ID"}'
taku_call "$F" feed/restore '{"id":"CARD_ID"}'
taku_call "$F" feed/pin '{"id":"CARD_ID","index":0}'
taku_call "$F" feed/unpin '{"id":"CARD_ID"}'
taku_call "$F" feed/reorder-pins '{"ids":["ID1","ID2"]}'
taku_call "$F" feed/action '{"id":"CARD_ID","actionId":"ACTION","values":{}}'
taku_call "$F" feed/ask-taku '{"id":"CARD_ID"}'
taku_call "$F" feed/publish "$(printf '{"card":%s}' "$(cat /sdcard/Download/feed-card.json)")"
taku_call "$F" feed/generate '{"prompt":"Generate a progress card: 3 of 8 items completed, 37.5% progress. Show only these data."}'
taku_call "$F" feed/generate "$(printf '{"card":%s}' "$(cat /sdcard/Download/feed-card.json)")"
taku_call "$F" feed/retract '{"id":"CARD_ID"}'
taku_call "$F" feed/reset '{}'
```

```sh
content read --uri 'content://org.agentos.agent.home-feed/events?after=0&cardId=acme.review.1&origin=gui&op=action'
content read --uri 'content://org.agentos.agent.home-feed/events?after=0&follow=1&cardIdPrefix=acme.&origin=gui&op=action'
content read --uri "content://org.agentos.agent.home-feed/events?after=$PROCESSED_CURSOR&follow=1&cardId=acme.review.1&origin=gui&op=action"
```

```sh
node system/agent-app/modules/taku-home/scripts/read-feed-events.mjs --serial "$SERIAL" --after "$PROCESSED_CURSOR" --follow --card-id acme.review.1 --origin gui --op action
```

`feed/connector-actions` reads the same committed Feed events as the GUI stream, restricted to
GUI operations on `rec.connector.` cards. Pass `after` as the string `"0"` or a returned
`nextCursor`. Process `events` (up to 64, metadata only, no input values; each `remove`, `action` and
`pin` names the card's publication `revision` it was taken on, which the task service compares
with the card it holds, so an action on a card that was since replaced leaves the replacement alone), then save
`nextCursor` even for an empty page. Continue while `hasMore`. Errors include
`PERMISSION_DENIED`, `INVALID_ARGUMENT`, `INVALID_CURSOR`, `CURSOR_AHEAD`,
`CURSOR_EPOCH_MISMATCH` (restart at 0 after database replacement), and `STATE_READ_FAILED`.
Use the account-scoped `connectors/feed` for daily totals.

`feed/list` returns `cards,pins,removed,eventCursor`. If loaded with no visible cards or pins, `emptyState` describes the Ask Taku invitation (`type,app,title,message,action`); null during load/error or with content. The invitation has no card ID and opens text without sending or recording. Retry load with `feed/load-more`. `feed/ask-taku` pre-fills the composer. `feed/ask-taku` and `feed/reset` require `taku.root` for ordinary third-party callers (trusted callers retain full access). Remove persists until restore, replacement or reset (`feed/publish` with `unlessRemovedSince`, a `card.revision`, answers `CARD_REMOVED` instead when the user removed that publication or a later one); reset preserves event history and UUID.

`feed/generate` takes exactly one `prompt` or full `card`. Prompts use the Magpie `agent-ui.text` route; imported cards make no model call. Generation stores a new card first, returns `id,replaced:false` and the model route when relevant, and executes no card actions. Repeating generates another card. Limits: 96,000 UTF-8 bytes per request, 16,000 UTF-16 units per prompt. Errors include `INVALID_CARD`, `LEGACY_FORMAT_RETIRED`, `INVALID_MODEL_OUTPUT`, `RUNTIME_UNAVAILABLE`, `MODEL_GATEWAY_NOT_READY`, `MODEL_GATEWAY_INVALID`, `RUNTIME_TIMEOUT`, `RUNTIME_LOST`, `BUSY`, `STATE_WRITE_FAILED`. The two `MODEL_GATEWAY_*` errors identify a missing/unreadable or malformed device-local gateway credential; the matching Magpie wrapper, authenticated gate and network guards must be installed and running. Updating only the APK/broker on an old image does not supply these components. Do not disable authentication or import desktop credentials. Check `feed/list` after lost replies. The host can run `node system/agent-app/modules/taku-home/scripts/generate-feed-card.mjs --serial SERIAL --prompt TEXT` or `--json-file FILE`; optional `--adb PATH`.

Read events after publication to receive choices. Finite replay ends with a checkpoint. `after` excludes a cursor (default `0`); `now` starts at the opening head; `follow=1` replays then waits. Use a quoted URI and URI-encode filter values. Up to 128 repeated `cardId` values or one literal `cardIdPrefix`, not both. Filters: `origin=gui|agent`, `op=action|publish|generate|remove|restore|pin|unpin|reorder-pins|retract|reset`. Invalid cursor, unknown/duplicate scalar fields, or URI over 16 KiB fails. Filters do not enforce ownership.

The host reader accepts repeated `--card-id`, `--card-prefix`, `--adb` and `--help`. Android callers use a worker thread and a reliable `ContentResolver.openFileDescriptor(uri,"r")` pipe; check its error after EOF. NDJSON frames: `ready`, flat `event`, `checkpoint`. Action event fields include `cursor,cardId,actionId,actionSource,intentType,phase:"accepted",values`; JSON value types are preserved. Acceptance is persisted before the action runs; use the operation result for success. Successful action replies include `eventCursor`. New values/events are bounded to 64/128 KiB.

Persist each opaque cursor with the business result or use it for idempotency. Advance to `checkpoint.through` only after all earlier matching events complete. `ready.through` and pipe output are not acknowledgments. Store progress per device, database UUID and filter. Reconnect from processed progress, discard incomplete lines and dedupe replay. To follow a snapshot, use its `eventCursor`. Idle checkpoints arrive every 10 s; leases expire at 300 s (`STREAM_LEASE_EXPIRED`); backpressure may cause `STREAM_SLOW_CONSUMER`. Follow EOF is a disconnect even with a zero Android exit code. Feed cannot wake a stopped Agent.

The OpenTable reservation card's `share` action uses `share-text` with
`package:"com.whatsapp"` and `text`. `feed/action` launches WhatsApp's picker
and returns `dispatchCursor` and `requiresUserConfirmation:true` when the
launch succeeds. The matching `phase:"dispatched"` event includes the
original `acceptedCursor`, package and SHA-256 of the UTF-8 share text.
Recipient choice and message delivery happen in WhatsApp. After the user sends,
call `feed/action {"id":"…","actionId":"confirm-dining-share"}` with no values
to ask the user if they sent this reservation to the original group. The reply
includes `requiresUserConfirmation:true` and the request's `eventCursor`. Read
the same card's Feed events after that cursor. A prompt response has
`origin:"gui"`, `phase:"accepted"` or `"declined"`, and the matching
`requestedCursor`. The card's own confirmation button opens the same prompt.
Actions a card's body asked for have `origin:"gui"` and `via:"card"`, and never
stand for the user's confirmation. Check `dining/poll/calendar-state` to see whether the follow-up is
available. A changed or unavailable reservation card can return `CARD_CHANGED`
or `NOT_FOUND`.

No history count/time cap. A one-time SQLite import retains available legacy actions as `legacy`, with `phase:"legacy-recorded"`; `ready.legacyImportedCount/legacyHistoryMayBeIncomplete` describe the import. Legacy events may exceed new limits. Clearing app data invalidates cursors. Storage errors do not fabricate an empty Feed.

Cards use `taku.feed-card/1`; repository schema and parameters are in `system/agent-app/modules/taku-home/README.md` and `CONTRACT.md`. Image bodies allow HTTPS or known `asset:feed/<path>`. Remote SVG needs a `.svg` path, HTTPS final URL and `image/svg+xml`; static drawing only (no CSS/entities/scripts/external references/embedded images), max 256 Ki characters, 2,048 tags and 10 s. Invalid generated references return `INVALID_SPEC`; raw publication has render-time validation. Icon and open-url rules are separate.

A card with an `expiresAt` leaves `feed/list` and the screen at that moment. `feed/pin`, `feed/action` and `feed/ask-taku` on it then answer `CARD_EXPIRED` and do nothing; `feed/get`, `feed/remove`, `feed/unpin` and `feed/retract` still take it.

Feed errors: `NOT_FOUND`, `INVALID_ARGUMENT`, `INVALID_CARD`, `CARD_TOO_LARGE`, `CARD_REMOVED`, `CARD_EXPIRED`, `INVALID_ORDER`, `ID_CONFLICT`, `NOT_AGENT_CARD`, `UNKNOWN_ACTION`, `APP_NOT_INSTALLED`, `NO_ACTIVITY`, `STATE_READ_FAILED`, `STATE_WRITE_FAILED`, `EVENT_TOO_LARGE`, `TIMEOUT`, `UNKNOWN_METHOD`. Streams also return `INVALID_CURSOR`, `CURSOR_EPOCH_MISMATCH`, `CURSOR_AHEAD`, `STREAM_BUSY`.

## Home apps, layout and widgets

```sh
taku_call "$L" apps/list '{}'          # key, package, label, system, glyphIcon, iconAsset, page, index, folderId
taku_call "$L" apps/launch '{"key":"PACKAGE/ACTIVITY"}'
taku_call "$L" apps/info '{"key":"PACKAGE/ACTIVITY"}'
taku_call "$L" apps/uninstall '{"key":"PACKAGE/ACTIVITY"}'    # shows the system confirmation
taku_call "$L" apps/share '{"key":"PACKAGE/ACTIVITY"}'        # Android chooser; does not send
taku_call "$L" apps/hide '{"key":"PACKAGE/ACTIVITY"}'         # remove from Home, keep installed
taku_call "$L" apps/show '{"key":"PACKAGE/ACTIVITY"}'         # restore to the last app page
taku_call "$L" layout/editing/get '{}'
taku_call "$L" layout/editing/set '{"editing":true}'          # same mode as Edit Home Screen
taku_call "$L" layout/editing/set '{"editing":false}'         # Done

taku_call "$L" layout/get '{}'         # mode, capacities, pages[].items[]: app | folder, in GUI order
taku_call "$L" gestures/get '{}'       # live launcher gesture policy + actual Pager state (read only)
taku_call "$L" layout/set-mode '{"mode":"scroll"}'   # pages (default) | scroll
taku_call "$L" layout/move '{"key":"PACKAGE/ACTIVITY","page":0,"index":2}'   # insert before item 2
taku_call "$L" layout/move '{"key":"PACKAGE/ACTIVITY","page":1}'             # end of page 1
taku_call "$L" layout/move '{"key":"PACKAGE/ACTIVITY","page":0,"index":4,"into":true}'  # onto item 4: folder
taku_call "$L" layout/move '{"folderId":"FOLDER_ID","page":2,"index":0}'
taku_call "$L" layout/ungroup '{"folderId":"FOLDER_ID"}'
taku_call "$L" layout/rename-folder '{"id":"FOLDER_ID","name":"Travel"}'
taku_call "$L" layout/reset '{}'       # restore default app visibility and order
taku_call "$L" widgets/get '{}'        # clock, date, alarm, weather, sleep, media
taku_call "$L" widgets/media '{"command":"play-pause"}'   # previous | next
taku_call "$L" widgets/alarms '{}'
```

Home uses shared page order even in `scroll` mode; `pages` is default. Editing is live process-local state and the setter requires boolean `editing`. `apps/list` and `layout/get` expose hidden apps. Hide preserves install/launch; show restores to Home; move a hidden app only after restoring it (`APP_HIDDEN`). WebView Browser Tester (`org.chromium.webview_shell/.WebViewBrowserActivity`) and Search (`com.android.quicksearchbox/.SearchActivity`) are hidden by default. `apps/show` makes either visible until it is hidden again or `layout/reset` restores the defaults. Uninstall invokes Android confirmation. Share opens a chooser with a Play Store URL for Play installs or a package ID otherwise.

`layout/move` requires a destination page and exactly one of app `key` or `folderId`. Page equal to count creates a page. `index` is pre-move order, 0 through item count (omitted appends). With `into:true`, drop an app onto another app to create a folder or onto a folder to join it. Moving a member out takes its key and `into:false` (default). Results report `effect` (moved/page-created/folder-created/added-to-folder/unchanged), page/index, folder ID if applicable and page count. Full pages cascade; empty later pages vanish; a one-app folder dissolves. First and later page capacities are 28 and 24 cells. Apps/folders take one cell; widgets use spans. Use returned `cellX,cellY` for actual packing.

`gestures/get` provides live window gesture inset geometry, pointer sequence (`sequence,active,terminal,startX,startY,dx,dy`), direction owner (pending/system/horizontal/vertical), current/settled page, offset, scrolling and drag state. `available:false` means Home is not composed; `TIMEOUT` means the UI thread is busy. Ownership is policy, not confirmation of Android navigation. The diagnostic changes nothing. It also reports `systemStart` and `sideBackExcluded`. During ordinary desktop browsing, side-edge Back is excluded over the full height and those swipes switch pages (`sideBackExcluded:true`, `systemStart:false`); opening a menu, folder, edit mode, dialog, AI input or onboarding restores Back. Top/bottom edges remain with Android. Icon edge paging is a separate long-press drag operation.

Errors: `APP_NOT_FOUND`, `NOT_ON_HOME`, `NOT_FOUND`, `EMPTY_CELL`, `FOLDER_FULL` (12 apps), `UNAVAILABLE`, `SYSTEM_APP`, `LAUNCH_FAILED`, `NO_MEDIA_SESSION`, `NO_ACTIVITY`, `INVALID_ARGUMENT` (including invalid page/index, or folder name outside 1–24 characters), `STATE_WRITE_FAILED`, `TIMEOUT`, `UNKNOWN_METHOD`. `widgets/get` aliases `widgets/list`. The six default widgets seed once; deletion persists.

### Standard Android App Widgets

```sh
taku_call "$L" widgets/providers
taku_call "$L" widgets/list
taku_call "$L" widgets/add '{"provider":"org.taku.widgets/.DayWidget","page":0,"index":0,"spanX":2,"spanY":2}'
# Replace 123 with the appWidgetId returned by add/list on this device.
taku_call "$L" widgets/move '{"appWidgetId":123,"page":1,"index":0}'
taku_call "$L" widgets/resize '{"appWidgetId":123,"spanX":2,"spanY":1}'
taku_call "$L" widgets/content '{"appWidgetId":123}'
taku_call "$L" widgets/action '{"appWidgetId":123,"path":"0/0"}'
taku_call "$L" widgets/configure '{"appWidgetId":123}'
taku_call "$L" widgets/remove '{"appWidgetId":123}'
```

Third-party apps need `taku.control` for `org.taku.widgets.data` and
`org.taku.weather.data` (otherwise `PERMISSION_DENIED`); the shell and Agent call them directly.

```sh
taku_call "content://org.taku.widgets.data" get
# Returns the same resolved action used by Clock's foreground Open alarms button.
taku_call "content://org.taku.widgets.data" command '{"command":"alarms"}'
# Run the returned agentCommand to open it (normally):
am start -a android.intent.action.SHOW_ALARMS
taku_call "content://org.taku.widgets.data" command '{"command":"play-pause"}'
taku_call "content://org.taku.weather.data" get
taku_call "content://org.taku.weather.data" refresh
taku_call "content://org.taku.weather.data" cities/search '{"query":"Guangzhou"}'
taku_call "content://org.taku.weather.data" location/set '{"city":"Guangzhou","latitude":23.1291,"longitude":113.2644}'
```

```sh
taku_call "content://org.taku.widgets.data" command '{"command":"calendar"}'
am start -n org.taku.widgets/.WidgetActionActivity -a org.taku.widgets.command.calendar
```

```sh
taku_call "content://org.taku.weather.data" open
# On success execute the returned agentCommand:
am start -n org.taku.weather/.MainActivity
taku_call "content://org.taku.widgets.data" command '{"command":"clock"}'
am start -n org.taku.widgets/.WidgetActionActivity -a org.taku.widgets.command.clock
```

`widgets/providers` lists component, label, spans/minimums, resize axes and configuration activity. Add may open Android binding/configuration and return `status:"pending-user-configuration"`. Read persisted `widgets/list.pending`; use `widgets/resume {appWidgetId}` or `widgets/cancel {appWidgetId}`. Cancel frees a pending ID. Resuming an already placed widget returns added; cancel returns already-added and preserves it. Reconfigure cancel preserves its existing binding. Remove releases the ID without uninstalling. Add can append a page; resize/move reflow overflow. Host spans 1–4 columns/1–6 rows and obey provider limits; invalid moves leave placement intact.

`widgets/content` reads the hosted view's text, descriptions, visibility, enabled state and click paths. Read immediately before `widgets/action`, which clicks the current path through the provider's own PendingIntent. A bitmap with no description reports `IMAGE_HAS_NO_SEMANTIC_DESCRIPTION`; collection rows exist only as instantiated and upstream private data needs its provider API. Errors: `PROVIDER_NOT_FOUND`, `NOT_FOUND`, `PROVIDER_UNAVAILABLE`, `NOT_BOUND`, `NOT_CONFIGURABLE`, `NOT_RESIZABLE`, `SIZE_TOO_SMALL`, `SIZE_TOO_LARGE`, `ACTION_UNAVAILABLE`, `INVALID_ARGUMENT`, `STATE_WRITE_FAILED`, `TIMEOUT`. Android diagnostic: `dumpsys appwidget`.

For a visible Taku Music Video Window, `widgets/content` may also return `inlineTransport` with the path `inline/toggle`. Pass that path to `widgets/action` to control its official embedded player. The preview and transport state alone do not establish that a provider delivered moving video. Video Window accepts YouTube Music only, and each source is exclusive across widget styles. Trusted callers can add and configure Glass Vinyl and Video Window directly with an optional `source` of `spotify` or `youtube_music`. When YouTube Music withholds its MV ID, Video Window looks up an official embeddable match. Use `widgets/link-mv` with a videoId or url to set or correct the link. See the **taku-music-widgets** skill for shelf and placement commands.

Clock `get` returns device timezone/epoch, time to next local midnight, next alarm (null if absent) and active media state. Clock commands: `clock,alarms,calendar,music,play-pause,previous,next`. If a reply has `effect:"activity-launch-required"`, execute returned `agentCommand`; this is the same foreground action as a widget tap. Previous/next without a session report `NO_MEDIA_SESSION`. Missing handlers report `NO_CLOCK_APPLICATION`, `NO_ALARM_APPLICATION`, `NO_CALENDAR_APPLICATION`, `NO_MUSIC_APPLICATION`; unknown commands report `INVALID_ARGUMENT`. Legacy `widgets/media` and `widgets/alarms` forward here.

### Weather

For the CLI, `cities/search` returns a pending `operationId`. Call `operation/status` on the same authority as the same UID with `{"operationId":"…"}` until the cities or an error arrive. Use `operation/cancel` with the same argument to stop waiting. The tool polls automatically. The provider permits one search per caller and two in total. A search sends the query only to `https://geocoding-api.open-meteo.com/v1/search`. Forecasts use `https://api.open-meteo.com/v1/forecast`. Neither accepts redirects or responses over 256 KiB. Deferred refreshes keep their original city, coordinates and version. A new selection schedules a separate refresh and invalidates older responses.

`taku_phone.weather` wraps the existing `content://org.taku.weather.data` CLI above; the widget, its settings and the tool share one saved location/cache:

```json
{"action":"get"}
{"action":"refresh"}
{"action":"search_cities","query":"Guangzhou"}
{"action":"set_location","city":"Guangzhou","latitude":23.1291,"longitude":113.2644}
```

`get` maps to provider `get` with `{}` and sends nothing off-device. It returns `city,latitude,longitude,locationVersion,available,stale,fetchedAt,source,attribution,error,fetching,refreshScheduled,refreshRetryAfterMs,searchRetryAfterMs`. When available, `current` includes `temperature_2m,relative_humidity_2m,apparent_temperature,precipitation,weather_code,wind_speed_10m,timezone` (and upstream fields such as `is_day,time,interval`). `fetchedAt` is epoch milliseconds; a missing cache has `available:false` and no `current`. Do not invent missing measurements or treat a cached network error as missing local data.

`refresh` maps to `refresh` and schedules/coalesces an asynchronous Open-Meteo fetch for the saved coordinates; the immediate response can still be stale. When approved in `ask` mode, the approval card snapshots `city`, coordinates, `locationVersion`, and Android user and forwards them to the provider; if the saved location or active user changes before execution, refresh fails with `WEATHER_LOCATION_CHANGED` rather than fetching a different city. `search_cities` maps to `cities/search {query}` and returns `{cities:[...]}` from Open-Meteo geocoding. Both bridge and provider require a query of 2–100 characters (trimmed length >= 2, total length <= 100) without control/bidi or line-separator characters, preserving the exact query including spaces. `set_location` maps to `location/set {city,latitude,longitude}`; both bridge and provider require a nonblank city of at most 100 characters and finite numeric coordinates within -90..90 / -180..180. It saves the location, increments `locationVersion`, clears previous measurements and starts a refresh. Unknown/extra arguments are rejected before showing any approval card.

Only `get` is an observation. `refresh`, `search_cities` and `set_location` send queries or coordinates to Open-Meteo: read-only conversations block them, ask mode requires native approval, and full mode permits them. Search approval shows the exact full query and external destination; refresh shows the current city, coordinates, location version and user; location approval shows the old city (if readable), requested city/coordinates and the ensuing external refresh. Do not call `confirm_action` separately.

CLI calls above return `{ok:true,result:{...}}` or `{ok:false,error:"..."}` (access denial can use `code`); the native tool unwraps `result` and preserves provider errors. Search throttling reports `RATE_LIMITED: wait before searching again; see get.searchRetryAfterMs`; wait the reported interval before retrying. Other failures include provider `INVALID_ARGUMENT`, `WEATHER_LOCATION_CHANGED`, `STATE_WRITE_FAILED`, `HTTP_<status>` and permission errors; bridge validation uses `INVALID_QUERY`, `INVALID_CITY`, `INVALID_LATITUDE`, `INVALID_LONGITUDE`, `INVALID_ARGUMENT`, `WEATHER_ACTION_UNSUPPORTED`, and an unavailable/malformed provider reports `WEATHER_SOURCE_UNAVAILABLE` / `WEATHER_PROVIDER_ERROR`.

Weather `open` resolves the Pixel Weather launcher and returns `package,component,agentCommand` or `PIXEL_WEATHER_UNAVAILABLE`. It cannot verify Google service/network readiness or read Pixel Weather's private city list, units or forecasts. The widget uses separate Open-Meteo data. Its settings activity is `am start -n org.taku.weather/.WeatherSettingsActivity`. `get` reports configured city/coordinates, availability, fetching, timestamps, stale/error, source and current weather/timezone. Poll after refresh; network failures retain last measurement with age. City setting saves immediately; refresh requests coalesce and start at least 30 s apart, with `refreshScheduled,refreshRetryAfterMs,searchRetryAfterMs` returned. Search tries at most once per 2 s (`RATE_LIMITED`); invalid queries consume no slot. Taku widget providers publish no launcher entries; uninstalling them removes their widgets.

### Built-in icons and the Taku app folder

`apps/list` exposes `glyphIcon,iconAsset` (null when Android provides it). Core roles and unbranded AOSP utilities use glyphs; other apps keep their icons. First launch seeds `builtin-taku` when at least two Taku apps are installed. It then behaves as an ordinary folder; inspect `apps` and launch by member key.

## Panels

```sh
taku_call "$D" panels/describe '{}'
taku_call "$D" panels/list '{"limit":50}'
taku_call "$D" panels/list '{"limit":50,"cursor":"CURSOR_FROM_PREVIOUS_LIST"}'
taku_call "$D" panels/get '{"panelId":"PANEL_UUID_FROM_PIN_OR_LIST"}'
taku_call "$D" panels/pin '{"source":{"kind":"matter","matterId":"THREAD_UUID/trip-plan"},"requestId":"PIN_REQUEST_UUID"}'
taku_call "$D" panels/pin '{"source":{"kind":"primary","threadId":"THREAD_UUID","turnId":"TURN_ID","replyId":"REPLY_ID","revision":3,"contractHash":"64_HEX"},"requestId":"PIN_REQUEST_UUID"}'
taku_call "$D" panels/rename '{"panelId":"PANEL_UUID","title":"Trip plan","expectedMetadataRevision":1,"requestId":"RENAME_REQUEST_UUID"}'
taku_call "$D" panels/move '{"panelId":"PANEL_UUID","beforePanelId":null,"expectedListRevision":4,"requestId":"MOVE_REQUEST_UUID"}'
taku_call "$D" panels/open '{"panelId":"PANEL_UUID"}'
taku_call "$D" panels/navigation '{}'
taku_call "$D" panels/unpin '{"panelId":"PANEL_UUID","expectedListRevision":5,"requestId":"UNPIN_REQUEST_UUID"}'
taku_call "$D" panels/continue '{"panelId":"PANEL_UUID","text":"Add the return flight","expectedSourceVersion":2,"requestId":"CONTINUE_REQUEST_UUID"}'
taku_call "$D" matter/read '{"matterId":"THREAD_UUID/trip-plan"}'
taku_call "$D" matter/dispatch '{"matterId":"THREAD_UUID/trip-plan","requestId":"ACTION_REQUEST_UUID","actionRef":"ACTION_REF","expectedRevision":7,"values":{}}'
taku_call "$D" card-view/read '{"matterId":"THREAD_UUID/trip-plan"}'
taku_call "$D" card-view/apply '{"matterId":"THREAD_UUID/trip-plan","expectedUiRevision":2,"requestId":"EDIT_REQUEST_UUID","changes":[{"kind":"field","id":"note","value":""},{"kind":"selection","id":"filters","itemIds":[]}]}'
```

Use `panels/describe` for the installed `taku.panels/1` fields, limits and error codes. Chat, Panels directory and desktop share one record per `panelId`. Native `pin.canPin` governs eligibility. The reply long-press menu offers Pin to Panels only for `mode:"panel"` replies; pinned replies offer Open panel and Unpin. Ordinary `mode:"card"` replies have no pin controls, and none appear below messages. Panel updates replace the source under the same ID. Unpin removes its directory entry and page while preserving conversation/work.

`list` returns `items,nextCursor,listRevision`; limit defaults to 50 (1–100). Cursors bind list revision and position. `get` returns `panel,sourceState,updateReceipt,capabilities,listRevision`; source state is current/offline/thread-unavailable/unavailable with optional code. Capabilities are canOpen/canContinue/canUnpin. The panel of an NSH project (a `genui` build for `panel:<slug>`) also has `createdTurnId` and `updatedTurnId`: the turn of `originThreadId` whose build made the panel and the one whose build changed it last (the submit's `turnId`, else the turn under way), absent where no turn did (a matter pin, a build from outside a conversation) and dropped when the panel moves to another conversation. Chat shows its View panel card (the panel's Home preview, title and a button equal to `panels/open`) under exactly those replies, from this record and never from the reply's text. Rename checks metadata revision; move/unpin check list revision; move appends for null `beforePanelId`, self is no-op. Successful mutations return updated revision and `replayed` where applicable. Panel/thread/request UUIDs are lowercase; versions are nonnegative integers; titles trim to 1–120 characters. Continue text is 1–16,000; other requests are bounded to 48,000 characters.

Pin source is a native `matterId` (`threadId/key`) or an exact primary reply (thread, turn, reply, revision, 64-hex contract hash). Only completed usable cards qualify (`REPLY_INCOMPLETE`); missing matter returns `MATTER_UNAVAILABLE`. Repeat pin of the same matter returns `created:false`. Reuse `requestId` for identical requests after unknown outcomes; changed input gives `IDEMPOTENCY_CONFLICT`. A replay returns the original result without a new write.

Open returns `{accepted:true,panelId}`; verify navigation readback `{available,visible,selectedPanelId}` (also `content://org.agentos.agent.panel-navigation`, method `navigation`). Equivalent launch: `am start -a org.agentos.agent.action.OPEN_PANEL --es panelId PANEL_UUID`. Unknown IDs fail `PANEL_NOT_FOUND`. Directory change notifications at `content://org.agentos.assistant.open-access/panels` carry no event data; re-read revision. Matter has its own subscription.

`panels/continue` sends a task bound to this panel and its expected source version (`taku.root` required for ordinary third-party callers; trusted callers retain direct access); use the ordinary submission receipt for busy/queued/unknown outcomes. The turn (here and for `composer/submit` with `action:"continue"`) gets one text item after your text: `The user is editing the pinned panel "TITLE" (panelId: PANEL_UUID, matterId: MATTER_ID, sourceVersion: N). Update this panel in your reply. Its current content:` then a newline and compact JSON `{"card":...,"cardView":{"ui":...,"review":[...]}}` — the current rendered card without `actionRef`s plus the card's drafts/selections (`cardView` omitted only when no card state can be read), cut at 24,000 characters with `[panel content truncated]`. For the panel of an NSH project (`matterId` `nsh:PANEL_UUID`) the JSON is `{"nshPanel":{...}}` instead: the project's `entry`, `files` and `purpose` with its `presentationRef`, `projectId`, `projectRevision` and an `editInstruction` naming the `genui` submit that updates it in place. Chat history never shows this item, for either kind of panel. Opening the original thread through `am start -n org.agentos.agent/.MainActivity --es threadId THREAD_UUID` keeps subsequent messages ordinary. For external Continue navigation use a fresh UUID `panelLaunchId` per intentional navigation; app-owned launches are consumed on the first accepted send and retained on rejected/unknown delivery. A deleted origin leaves the last snapshot viewable, but returns `SOURCE_THREAD_NOT_FOUND` on continue.

`matter/read` returns `{snapshot,cursor}` with native action capabilities, derived `pin,cardView,presentation`; presentation is trusted primary reply or a matter request/source. `matter/dispatch` uses declared `actionRef`, matter revision and `values`, requires `taku.root` for ordinary third-party callers (trusted callers retain direct access), and returns the GUI execution receipt. `card-view/read` returns `matterId,uiRevision,ui,review?` (draft/source/review flags and selected IDs). Apply names declared fields or selections and rejects unknown IDs/types; false, zero and empties are values. UI changes notify Matter even without a business revision change. Replacement makes old-source writes `STALE_SOURCE`; re-read and review the new schema. An already committed old-source edit can still replay its receipt. Storage exhaustion returns an error and retains pinned entries.

Results over 256 KiB can return `{ok:true,resultUri}`. Read once, as the same UID, within 30 seconds (e.g. `content read --uri "$RESULT_URI"` on shell or `ContentResolver.openFileDescriptor` from an app). The complete envelope is returned. Buffer: eight results, 16 MiB total, 8 MiB each. Failures include `RESULT_TOO_LARGE` and `RESULT_EXPIRED`.

Common codes: `INVALID_ARGUMENT`, `UNKNOWN_METHOD`, `PANEL_NOT_FOUND`, `MATTER_UNAVAILABLE`, `REPLY_INCOMPLETE`, `SOURCE_CHANGED`, `SOURCE_UNAVAILABLE`, `SOURCE_THREAD_NOT_FOUND`, `SOURCE_ALREADY_PINNED`, `PANEL_UPDATE_AMBIGUOUS`, `PANEL_UPDATE_PENDING`, `STALE_SOURCE`, `VERSION_CONFLICT`, `LIST_CHANGED`, `IDEMPOTENCY_CONFLICT`, `DRAFT_REVIEW_REQUIRED`, `THREAD_BUSY`, `THREAD_QUEUED`, `CARD_STATE_MIGRATION_PENDING`, `MATTER_STORAGE_FULL`, `STORAGE_ERROR`. The chat's sidebar and Taku Home's Tasks tab read the same conversation directory as `listThreads` / `manageAssistant threads/list` (every conversation but the chat's own main one, TAKU, which the sidebar shows as Taku Bot) and open the selected thread; a Task's "Needs you" there is a pending request of that thread, the one `requests/list` returns, and its orange dot is `unread`.

## Onboarding accounts and Jev

All `jev/*` and `account/login/*` operations require `taku.root` for ordinary
applications, including status and future methods; `taku.control` alone returns
`PERMISSION_DENIED` before parsing. Local agent/root/system/shell callers retain direct
access and Home uses the signature-protected gateway. `account/login/start` and
`jev/connect` additionally remain trusted-only even with an ordinary app's root grant.
`account/status` is a redacted control read.

```sh
# ChatGPT sign-in and AI availability (the same broker account view as the account page and Home
# onboarding; no sign-in URL or one-time code). chatgptConnected:true only after the broker's
# account/read returned a ChatGPT account; aiAvailable:true for that or for Magpie mode
# (kind:"magpie") running with at least one model. phase:"loading" or "verifying" means not yet
# settled. A cold broker's loading snapshot starts a background account/read (one at a time,
# with retry backoff); it never starts sign-in or changes the model connection.
# ACCOUNT_UNAVAILABLE when the broker cannot be reached.
taku_call "$D" account/status '{}'
# Start ChatGPT sign-in (the account page's broker control). type: "chatgpt" (browser, default) or
# "chatgptDeviceCode". Returns the account/status fields plus url and code (what the account page
# shows) and opened. open:true also opens the official page in the browser for "chatgpt", or the
# account page with the one-time code for "chatgptDeviceCode". Home's ChatGPT page uses
# "chatgptDeviceCode" without opening anything: its card shows the url and code itself.
# Trusted callers only (root, system, shell, platform-signed): it hands out the device code, so a
# third-party app gets PERMISSION_DENIED even with a Permission Center grant. jev/connect, which
# replaces the Jev key, is trusted-only for the same reason.
# Switches the assistant from Magpie to ChatGPT mode first; if that sign-in then does not land
# (account/login/cancel, failure, a refused start, or 15 min without finishing), Magpie and its
# selected model are switched back. Agent sign-ins never bring Home forward; only Home's own page
# does. Codes: INVALID_LOGIN_TYPE, TASK_RUNNING (tasks still running), LOGIN_UNREACHABLE (OpenAI's
# authorization service did not answer: check the network, VPN or proxy), LOGIN_UNAVAILABLE,
# ACCOUNT_UNAVAILABLE (account view unreachable or invalid). A sign-in that fails after it started
# reads phase:"failed" in account/status with failure:"network", "expired" (or not approved) or
# "unavailable"; failure is empty otherwise.
taku_call "$D" account/login/start '{"type":"chatgpt","open":false}'
taku_call "$D" account/login/cancel '{}'
# Jev decision model: {enabled, model, ready}. Jev always runs through the phone's Magpie.
# jev/enable switches Jev on with a Jev model Magpie already serves, within 10 s, exactly as the Jev settings' switch
# (manageSystemAi setJev): a chosen model is kept and a new group waited for, or JEV_MODEL_UNAVAILABLE; only with none
# chosen it takes a Jev that accepts text and images. Codes: NO_DECISION_MODEL (none chosen, no Jev listed),
# JEV_IMAGE_MODEL_REQUIRED (none chosen, no listed Jev accepts images), SETTINGS_CHANGED (another model chosen, Jev
# switched off, or the group taken by default deleted or changed meanwhile; kept), MAGPIE_UNAVAILABLE, KEY_NOT_SAVED, SETTINGS_WRITE_FAILED.
# TypeSafe providers include decide=https://api.typesafe.ai/v1. Broker startup/config sync repairs
# older preset-only entries in the shared Settings store without replacing keys or explicit endpoints.
# After updating the Broker, retry jev/enable; an already saved key does not need to be entered again.
# jev/connect takes a TypeSafe Jev key (apikey_..., Magpie preset "typesafe") or an OpenRouter key
# (sk-or-v1-...), adds or reuses the Magpie provider in the background (no Magpie key or admin page),
# waits for its Jev model (preferring jev-latest; the whole call is bounded to about 30 s), binds it
# and switches Jev on. Codes:
# INVALID_KEY, KEY_NOT_SAVED, NO_DECISION_MODEL (key kept; Magpie lists no Jev model for it yet;
# retry jev/enable), MAGPIE_UNAVAILABLE (key kept; Magpie's catalog never answered; retry
# jev/enable once Magpie runs), SETTINGS_CHANGED (key kept; Jev was switched off after the call began and
# stays off, or a connection switch outlasted a 10 s wait; retry jev/enable if Jev is wanted), SETTINGS_WRITE_FAILED.
taku_call "$D" jev/status '{}'
taku_call "$D" jev/enable '{}'
taku_call "$D" jev/connect '{"key":"apikey_..."}'
```
