# Taku Setup Wizard

Android starts the platform-signed, direct-boot-aware temporary HOME on first boot. The native
pages use the shared Taku design system and the sky and dot artwork from Setup Handoff v0.6.
The [boot animation](../../image/bootanimation) holds closed eyes. The launch drawable and
the first native frame use the same pose at 420 dpi. A fresh welcome starts its 2.74 s opening
after focus and boot handoff. If Android recreates HOME to apply a resource overlay, only
the elapsed time of an active opening survives the configuration change. Returning from
another page restores the idle illustration. Tap the face to replay or tap during the opening
to skip. Touch exploration skips autoplay.
Recovery branding and the desktop account cards are separate from this module.

The page clock follows Android's animator duration scale, pauses on focus loss and stops on
disposal. A zero scale settles the page immediately. SetupTiming.kt samples the v0.6 motion.json
tracks and SetupDots.kt reads the bundled dots.json. System-owned credential, biometric,
network and restore screens retain their own transitions.

The per-user Secure setting `taku_setup_step` stores only the current page ID. The wizard
rebuilds the page from system settings after process death, locale change or reboot. SIM and
biometric steps depend on available hardware, card state, policy and an existing screen lock.
No Wi-Fi secrets, backup keys or lock credentials are read or cached. The platform handles
network credential entry, backup restore, lock creation and biometric enrollment. A return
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
An absent sensor, policy restriction or missing screen lock omits the step.
Date and time pickers preserve the unedited fields at confirmation and recheck automatic
settings before writing. An appearance retry reads back the active mode first.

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

## Emulator checks

Use the [device setup commands](../assistant/assets/skills/taku-open-access/references/home.md#device-setup)
with an explicit emulator serial. Run on the vanilla and Google products.

On the 1.4.4 ARM64 emulator, keep the SDK's matching simulator profiles in the temporary image
directory under `data/misc/modem_simulator`. If `getprop vendor.qemu.vport.modem` is empty,
the modem is unavailable and the phone service may hang. This differs from an absent SIM.
Check manual time zone changes before reboot. On this image `/vendor/etc/init/hw/init.ranchu.rc`
sets `persist.sys.timezone` from `vendor.qemu.timezone` on boot, even with automatic zone disabled.

1. Before touching the UI, verify that HOME and the foreground activity both belong to
   `org.agentos.setupwizard` and that neither completion flag is 1. Enable boot animation
   in the emulator for the handoff check. Record the last closed frame through the full reveal.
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
5. Check that Discover Trust remains in the notification shade without a heads-up banner
   over the first Home card. The [Trust integration](../../image/apply-trust-onboarding.py)
   silences only the introduction. Do not mark it as read or change warning preferences.
   On the LineageOS 24 image, inspect notification 89 in `dumpsys notification` and confirm
   that the shared TrustInterface channel retains its original high importance.
6. On a protected test device, verification must remain mandatory. A host state-machine test or
   a competing Google HOME on an unprotected emulator cannot validate real account verification.
