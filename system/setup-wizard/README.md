# Taku Setup Wizard

Android starts the platform-signed, direct-boot-aware temporary HOME on first boot. The native
pages use the shared Taku design system and the sky and dot artwork from Setup Handoff v0.6.
The [boot animation](../../image/bootanimation) plays the first 1500 ms of the welcome
(open, blink, look left and right, return to center). The launch drawable and first native
frame match the final open eyes at 420 dpi. After boot handoff and focus the wizard plays
the remaining 1240 ms from W04. Tapping the resting face replays the full 2740 ms. If Android
recreates HOME to apply a resource overlay, only
the elapsed time of an active opening survives the configuration change. Returning from
another page restores the idle illustration. Tap the face to replay or tap during the opening
to skip. Touch exploration skips autoplay.
Recovery branding and the desktop account cards are separate from this module.

The page clock follows Android's animator duration scale, pauses on focus loss and stops on
disposal. A zero scale settles the page immediately. SetupTiming.kt samples the v0.6 motion.json
tracks and SetupDots.kt reads the bundled dots.json. Initial fingerprint and face enrollment use the
Taku renderers inside Settings ([fingerprint](../fingerprint-enrollment/README.md),
[face](../face-enrollment/README.md)). The wizard shows the consent (11, or D.8 without a
fingerprint sensor) and passes Android's gatekeeper password handle from step 09, so Settings
requests its enrollment token without a second lock entry. CredentialHandle.kt keeps that
handle in memory only and revokes it on skip, failure or exit. Settings retains credentials,
the token, hardware callbacks and session cleanup. The wizard advances on
explicit skip or a completed result with confirmed enrollment.

The per-user Secure setting `taku_setup_step` stores only the current page ID. The wizard
rebuilds the page from system settings after process death, locale change or reboot. SIM and
biometric steps depend on available hardware, card state, policy and an existing screen lock.
Every Wi-Fi flow stays in the wizard (Figma 02C, handoff 03.x); nothing opens Android's Wi-Fi
Settings. Nearby networks are listed per name and security family, like the platform picker
(PSK/SAE, Open/OWE and EAP/WPA3-Enterprise each share one saved profile). Open and Enhanced Open
(OWE) networks join directly. WPA/WPA2/WPA3 Personal and WEP (only where `isWepSupported()` and
the platform's "Allow WEP networks" switch permit it; otherwise an in-wizard explanation) take
their key in a protected FLAG_SECURE dialog. Enterprise networks open the wizard's enterprise
sheet: PEAP (phase 2 MSCHAPV2 or GTC) and TTLS (PAP, MSCHAP, MSCHAPV2 or GTC) with identity,
anonymous identity and password. Server validation follows the pinned Settings dialog
(WifiConfigController2): "Use system certificates" (`/system/etc/security/cacerts`) requires a
domain, and "Trust on first use" appears only where `isTrustOnFirstUseSupported()`. Settings has no
"Don't validate" option, so neither does setup, and a profile without validation is never saved.
EAP-TLS, WPA3-Enterprise 192-bit, EAP-SIM/AKA (the wizard has no phone-state access to pick the
subscription), WAPI, Passpoint and DPP are explained in the wizard; they can be added after setup.
"Add network", the last row of Available networks (also under "No networks found"), takes a name, security (None, Enhanced Open, WEP where allowed, WPA/WPA2-Personal,
WPA3-Personal, WPA2/WPA3-Enterprise), credentials and the hidden-network flag.

On entry and when Wi-Fi turns on, the wizard requests a fresh scan even if results are cached.
While the picker has focus it requests another scan every 35 seconds and drops results older
than 70 seconds. When disconnected it asks Android once to reconnect if any saved network allows
auto-join. Android selects the network. An unfamiliar open network requires a tap. The fixed
footer always shows Skip and Continue side by side, including during a scan or join. Skip
leaves immediately and keeps an existing connection. Continue checks internet access at tap
time and asks for confirmation before continuing offline.

A new network is saved like one added in Settings, so the phone reconnects after a reboot. A
network that already has a saved profile of the same family (restored, or saved in Settings) is
joined by its network ID and never overwritten silently: if the saved credentials fail, "Re-enter
password" updates that profile in place, and "Add network" for a saved name asks whether to use the
saved settings or update them. Fields are cleared on submission or dismissal, are excluded from
saved state, autofill and content capture, and the wizard never keeps or logs credentials. If a new
join is cancelled or fails, the wizard removes the profile it created (never one another app created
or saved, and never a profile that existed before the attempt). A wrong password is reported within
about a second from the network's own authentication status, instead of waiting for the 30 s
timeout. The join belongs to the process, not the page: rotating or recreating the Activity while
"Connecting…" (03.8: the header reads "Connecting…", "Joining <network>. This may take a moment."
and Cancel appears below the network list) keeps it. Leaving the page, Cancel or turning Wi-Fi off ends it. Every Wi-Fi service
call (scan results, connection info, saved networks, adding, updating, enabling, scanning,
disconnecting) runs off the main thread; the list shows "Scanning…" until the first read returns.
A failed Wi-Fi toggle, scan or disconnect, an unreadable saved-network list, and a missing
NETWORK_SETTINGS grant each show an in-wizard message with Try again (or Close).

A matching Wi-Fi connection with an IP address shows the connected heading and Continue even while
internet validation is pending. When the network reports NET_CAPABILITY_CAPTIVE_PORTAL the row says
"Sign-in required" and "Sign in to network" opens a Taku sheet with a WebView, as AOSP
CaptivePortalLogin does: the process is bound to the portal network (its private-DNS-bypassing copy)
only while the sheet is open, the session starts and ends with no cookies, storage or cache, SSL
errors are never bypassed, downloads and non-web links are refused, the sheet is FLAG_SECURE and out
of autofill, and `reportNetworkConnectivity` asks for a new probe after each page and every 5 s. The
sheet closes once the network validates. If WebView isn't available (no provider, user not yet
unlocked) the wizard offers "Continue offline" instead. For this sheet only, the wizard holds INTERNET
(WebView and `reportNetworkConnectivity` need it) and allows cleartext like CaptivePortalLogin, since
portals intercept plain HTTP; it has no other network client. It runs under its own app UID, where
WebView is allowed (WebView refuses only root, system, phone, NFC and Bluetooth UIDs).
Agents can inspect the current state with `cmd wifi status`, `cmd wifi list-scan-results` and
`cmd wifi list-networks`. To refresh scan results use `cmd wifi start-scan`, then read the list
again. Scans can be throttled. The emulator exposes virtual access points such as AndroidWifi.
Check nearby physical networks and saved-network reconnection on a phone.
The platform handles backup restore,
[initial screen lock creation in Settings](../credential-setup/README.md) and biometric
enrollment. The wizard never reads backup keys or lock credentials. A return
code alone cannot prove enrollment or restore success. Diagnostic opt-in defaults to off and
stays local. There is no telemetry sender.

Resume and final confirmation both check factory reset protection. Google’s system setup
activity owns pending verification. While setup is pending, Android's setup mode disables
Home and Recents, including during system subpages. Back stays available. The wizard uses
one application-scoped status bar token across activity recreation and restores navigation
before retiring its HOME. A failed handoff reinstates the restriction for retry.
After both device and user completion flags read back as 1,
the wizard disables its own HOME and the Google setup HOME (when present) for this user in one
synchronous package-manager operation. Finishing the task lets Android resolve the next HOME,
including its locked-user fallback. Taku Home owns account onboarding.
The wizard never advances the desktop card. If setup is incomplete at a locked reboot,
the wizard waits for the first user unlock before it checks hardware and restores the page.
If the biometric service is still starting, step 11 offers retry or explicit skip.
A secure lock with no eligible fingerprint or face sensor shows D.3 once on the way to
theme selection. Skipping the lock skips both D.3 and enrollment.

Failures never trap setup. Each failure of the HOME process, caught or a crash in drawing,
a click or an animation, is counted against its page in the per-user Secure setting
`taku_setup_failures` (`<page>:<streak>:<total>`), which is readable before unlock. A page that
fails twice in a row is skipped on the next start, and drawing any other page ends the streak.
After five failures, or when the failing page is the last one, the wizard shows a plain screen
built only from framework widgets: Finish setup (the same completion path as page 14, so factory
reset protection and the unlock checks still apply), Skip this step, Retry and Emergency call.
Restricting the status bar is best effort. If navigation can't be restored in place, the wizard
process ends after the handoff, which releases its status bar token. Failing to retire the Google
setup HOME never blocks retiring Taku Setup's own HOME.

When the backup source needs a network (Seedvault result `RESULT_FIRST_USER + 100` with
`org.agentos.setupwizard.extra.NEEDS_WIFI`), the wizard opens its own 03 Wi-Fi page.
The saved history keeps 06 as the origin even after a restart. Continue reopens Seedvault.
Skip and Back return to 06 without reopening the picker. Neither path repeats SIM or time setup.

Back returns to the page the user actually came from (08D), not the previous page in order.
The visited pages are kept in the per-user Secure setting `taku_setup_history` (page IDs, oldest
first) so Back still works after a restart; unavailable pages are skipped, the eSIM detour is
never recorded, and the setting is cleared at handoff. The 05.12 time sheet uses Taku drums
(hour, minute and AM/PM, five rows on a 52 dp pitch over a 60 dp selection pill) with drag,
fling, keyboard and TalkBack scroll actions. 01.1 shows the serial number
(READ_PRIVILEGED_PHONE_STATE) or Unavailable. 08.2 is a page with Go back. On 13 in 3-button
mode, tapping the preview presses its Home key for 400 ms (13.3). The opening fades the status
bar in over 520 ms (W07) and a tap on the face replays the opening once it is 120 dp or smaller
(I01). D.2, D.4 and D.8 use the gray secondary button.

Factory reset protection counts as active if the persistent data block service says so, or if
`Settings.Global.secure_frp_mode` (which that service rewrites from its own state at every boot)
or the legacy Secure flag is set. An unreachable service never turns protection off. When
Google's setup is installed it owns verification. Without it nothing on the phone can lift the
protection, so the wizard explains that the phone is protected and offers Check again and
Emergency call instead of a retry that can never succeed. Finish setup on the plain screen
can't bypass protection either.

D.1 (device-specific settings) is not offered: its only action opened a vendor activity
(`org.lineageos.settings.device.SUW_SETTINGS`), a non-Taku screen. Those settings stay in
Settings after setup. A step saved as D.1 by an earlier build resumes at D.2 or lock.
After diagnostics, D.2 (Taku Recovery) requires the vendor recovery installer and an enabled system Updater
that does not hide the option. Update with OS and Keep current recovery write and verify
`persist.vendor.recovery_update` (true and false respectively). Lineage lets only system_app and
the Updater set it, so `image/sepolicy/platform_app.te` grants the same property to
platform_app_all. Neither runs the installer.
A failed readback offers a retry or continuing without confirmation. Unsupported devices
omit the page. Back on D.2 returns to lock.
Page 05 has three groups. The first sets the clock to 24 hours only when Android has no
explicit 12/24-hour choice. The second shows the time zone and its representative city.
Turn off automatic time zone to open the zone picker from either row. The third shows the
date and time. Turn off automatic time to edit those two values. The switches are independent.
The wizard checks the matching switch again on save. Date and time pickers preserve the
unedited fields at confirmation. Changing the
12/24-hour setting also asks TakuAssistant (system UID) to re-announce it with the system-only
ACTION_TIME_CHANGED and EXTRA_TIME_PREF_24_HOUR_FORMAT, as Settings does after a change.
An explicit theme choice replaces an automatic or scheduled dark mode. An appearance retry
reads back the active mode first. The language page offers only the languages Taku OS supports end to end: English (US), English (UK) and Chinese (zh-CN).

On a dual-SIM device a NOT_READY port can be an empty eSIM. The wizard uses
READ_BASIC_PHONE_STATE to match the active embedded port to the logical slot.
It requires no active subscription, an available port, airplane mode off and
all other slots absent. Insufficient evidence keeps the checking state. Check again
queries the service before showing Still no SIM. The eSIM setup option follows
Settings' administrator and mobile network restrictions and needs an enabled eUICC service (a
local profile assistant, LPA). It opens the eSIM detour; Back from it returns to 04, and
Back/Continue elsewhere never enter it.

- D.4 (Add an eSIM) takes the carrier's activation code: the full `LPA:1$<SM-DP+>$<matching ID>`
  text printed under the QR code, or the matching ID with a separate SM-DP+ address field. The
  SGP.22 structure is checked before anything is sent (`SimRules.kt`). A confirmation code field
  appears when the code's flag requires one or the carrier asks for it. Carrier activation looks
  up a plan the carrier assigned to this phone (`getDefaultDownloadableSubscriptionList`) and lists
  it with no code needed. QR codes can't be scanned: there is no in-tree decoder in the wizard and
  no camera permission during setup, so the page says to type the code. The codes stay in memory
  (rotation keeps them, a process restart drops them), the window is FLAG_SECURE and nothing
  is logged.
- The wizard calls `EuiccManager.downloadSubscription(…, switchAfterDownload = true, …)` with
  WRITE_EMBEDDED_SUBSCRIPTIONS (privileged, allowlisted), so the LPA shows no consent screen.
  The result returns through a mutable, package-explicit PendingIntent to a RECEIVER_NOT_EXPORTED
  receiver: mutable because the controller fills in the error code and resolution. OK goes on to
  D.5. A resolvable error is read from the wrapped resolution intent (`PendingIntent.getIntent`,
  GET_INTENT_SENDER_INTENT): a missing or wrong confirmation code returns to D.4 with the field and
  retries as a new download. An invalid activation code also returns to D.4. Only consent the
  wizard can't give for the user (profile policy rules, switching off another SIM, an unreadable
  resolution) opens the LPA's resolution activity, as a last resort; Back there returns to D.4.
- D.5 (Activating eSIM) waits up to five minutes for the download and then two minutes for the SIM
  to report ready, and goes to D.6 (eSIM activated). Cancel asks to stop waiting: a download the
  LPA has accepted can't be aborted, so the plan may still appear in Settings and on 04. Back from
  D.5 also stops following it. D.7 is a dialog for any other failure or a timeout: Set up later (or
  a tap outside) continues to 05, Try again returns to D.4.
- Without WRITE_EMBEDDED_SUBSCRIPTIONS (for example a build where the grant failed), D.4 falls back
  to the LPA's own provisioning screen (`PROVISION_EMBEDDED_SUBSCRIPTION`, as Lineage's wizard
  does), and D.5 waits for the SIM only.

## Development

From the repository root, run `bash system/setup-wizard/test.sh` for the state transitions and
`bash system/setup-wizard/build.sh` for a local development APK. These use the repository SDK,
JDK and Kotlin helpers. The host APK uses public AOSP test keys. Production signing and the
privileged permission policy come from Soong.

On an isolated Taku userdebug emulator the relevant files are:

- `/system_ext/priv-app/TakuSetupWizard/TakuSetupWizard.apk`
- `/system_ext/etc/permissions/TakuSetupWizard.xml` (from `privapp-permissions.xml`)

For local iteration, stage both files together on a disposable writable image with the same
platform certificate. A normal user APK install cannot replace a privileged HOME.
Use a new data partition for first-boot acceptance. Do not carry over LineageSetupWizard,
Provision or the emulator's SdkSetup. Keep the Google package on Google builds. Both the Launcher3
resource overlay and the [Quickstep patch](../../image/launcher/nav-handle-double-tap.patch)
require rebuilding Launcher3. An older Quickstep can still display its own unavailable toast
for a long press when the updated assistant refuses to start.

## Performance

The opening (05) runs on first boot while Android is still optimizing apps, so a frame does
as little as possible. Each dashed orbit track is rasterized once per radius and density into
an alpha mask, then only rotated, scaled and tinted. While the face fills the window only a
small eye overlay is redrawn. Once the face reaches its resting place the resting view draws
it. The page under the face stays invisible until the face shrinks, except for one covered frame
after the blink that uploads the sky, the track masks and the text glyphs. The title and the
mist fade without offscreen layers. Android gives the fading footer and top bar a short-lived
layer of its own. Idle loops stop on pause, focus loss and when animations are off.

To check smoothness on a Pixel during first boot (adb authorized, for example a userdebug build):

```sh
adb shell setprop debug.hwui.profile visual_bars        # on-screen frame bars
adb shell setprop debug.hwui.show_dirty_regions true    # flashes the redrawn area
adb shell service call activity 1599295570              # running apps reload the properties
adb shell dumpsys gfxinfo org.agentos.setupwizard reset
# Tap the face to replay the opening, then:
adb shell dumpsys gfxinfo org.agentos.setupwizard framestats
adb shell perfetto -o /data/misc/perfetto-traces/setup.pftrace -t 15s -b 64mb \
    sched freq idle am wm gfx view input dalvik binder_driver
adb pull /data/misc/perfetto-traces/setup.pftrace
```

Start the trace, then replay the opening. Open the trace in ui.perfetto.dev and compare the
`Choreographer#doFrame` and `DrawFrame` slices of `org.agentos.setupwizard` with the dex2oat
load. Turn the properties back off with `setprop <name> false` and the same service call.

## Emulator checks

Use the [device setup commands](../assistant/assets/skills/taku-open-access/references/home.md#device-setup)
with an explicit emulator serial. Run on the vanilla and Google products.

On the 1.4.4 ARM64 emulator, keep the SDK's matching simulator profiles in the temporary image
directory under `data/misc/modem_simulator`. If `getprop vendor.qemu.vport.modem` is empty,
the modem is unavailable and the phone service may hang. This differs from an absent SIM.
For an inactive single slot, Android can report UNKNOWN even when the phone service
reports ABSENT. The wizard rechecks the protected SIM state broadcast only in this case.
It requires an explicit slot 0 ABSENT report, no ICC card and airplane mode off.
Compare `adb -s <serial> shell dumpsys isub` (`mSimState[0]`) and
`adb -s <serial> shell getprop gsm.sim.state` with the page and Check again result.
An unknown slot alone never establishes a missing SIM.

Check manual time zone changes before reboot. On this image `/vendor/etc/init/hw/init.ranchu.rc`
sets `persist.sys.timezone` from `vendor.qemu.timezone` on boot, even with automatic zone disabled.

1. Before touching the UI, verify that HOME and the foreground activity both belong to
   `org.agentos.setupwizard` and that neither completion flag is 1. Enable boot animation
   in the emulator for the handoff check. Record the wake, blink and gaze through the full
   reveal. The centered open eyes must hold until the face shrinks, without a second wake.
   Check `logcat -b events -d` for `wm_relaunch_resume_activity` during resource updates.
   Test a configuration change during replay, skip, return from language, and changing the
   system animation scale during replay. Restore the original scale afterwards.
2. Exercise language changes, network cancellation and offline continuation, optional SIM skip,
   time and location, restore cancellation, lock and biometric capability checks, theme and
   navigation. Use the shell readbacks above. Check that settings dialogs survive a minute tick.
3. Rotate, terminate the process or reboot before completion. Verify the restored page and
   unchanged provisioning flags. With a lock set, test both sides of user unlock.
   Before finishing, check the [assistant entry points](../assistant/assets/skills/taku-open-access/references/voice.md#assistant-gestures).
   Neither a navigation-bar double tap nor a power-key hold should show the assistant or start
   capture. A long press on the navigation bar should also be silent. A saved wake preference
   must remain inactive. After handoff, check the desktop card and listener. Finish or dismiss
   the card before testing assistant gestures again with the appropriate role and permissions.
4. On the lock selection page, swipe up from the bottom edge and try to open Recents.
   The wizard must retain focus. Repeat while a system credential screen is open and use
   Back to return. On the ready page check that a short or sideways drag settles without
   finishing and that three-button navigation ignores swipes. Finish by tap or upward swipe
   in gesture mode. Check both flags, resolved HOME and foreground activity. Confirm Home
   and Recents work again, then reboot and check again. An upgrade with both flags already
   set must hand off without prompting.
5. Check that no Discover Trust notification appears in the shade after setup
   (`dumpsys notification --noredact | grep -i trust` lists only Trust security warnings, if any).
   The pinned lineage-sdk no longer posts the introduction; the
   [Trust integration](../../image/apply-trust-onboarding.py) verifies that, and removes the
   notify call if an older source still has it. Trust's SELinux and public-key warnings stay.
6. On an isolated emulator before completion, record the current page ID, set
   `taku_setup_failures` to that ID followed by `:1:5` in Secure settings and restart the wizard.
   Check that the heading and explanation appear on an opaque light surface with no launch eyes
   behind them. Retry must clear the failure count and return to the same page.
7. On a protected test device, verification must remain mandatory. A host state-machine test or
   a competing Google HOME on an unprotected emulator cannot validate real account verification.
