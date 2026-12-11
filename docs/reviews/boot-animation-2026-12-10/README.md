# Taku boot animation acceptance — 2026-12-10

The Taku mark animation passed a real ARM64 emulator cold-boot check. Automatic entry into Taku Home did not pass: the emulator showed the LineageOS setup wizard after the animation. Home was opened explicitly for the desktop screenshot below.

## Tested source and environment

- Branch: `vela/boot-animation`, source commit `51b37f34349822b744497cd4f60011ed5ed5aad1`, plus the `Android.bp` filegroup fix included in this PR. That fix declares `taku-ai-client-sources` for the existing Shopping Observer dependency.
- Cloud target: `lineage_taku_emu_arm64-cp2a-userdebug`; native x86_64 build host cross-compiling ARM64, reusing source and build caches.
- System build: `20261210092000`; AVD: `Taku_Connector_Cloud_20261209`, serial `emulator-5582`, screen 1080 × 2424.
- SELinux: Enforcing. ADB shell UID: 2000. Existing userdata was preserved; a pre-upgrade conversation remained readable.
- The pinned Taku Agent APK was reused after checking its source inputs and SHA-256. The development image used a source-matched audio override; production runtime locks were not updated.

## Verification

| Check | Result |
| --- | --- |
| Full cloud image build | Passed; approximately 15 minutes including wrapper checks. |
| Structure, policy, core, ABI, privileged permissions and Assistant pair/device gates | Passed. |
| App typecheck and lint | Passed. |
| Download verification | Full archive SHA-256 matched the cloud artifact. |
| Installed artifacts | Assistant, Agent, Surf, Broker and boot animation hashes matched the build artifacts. APK signatures were verified. |
| Cold boot | Taku mark faded in, held and faded out on black; `sys.boot_completed=1` was observed. Crash buffer was empty. |
| Post-boot destination | LineageOS setup wizard appeared. Taku Home was opened explicitly. |
| Physical device / full product regression | Not run. |

The archive SHA-256 was `62467bd93475ad394e7d3819777ab90f3d903729e3ea7ddb53058a34c5ca1835`. The installed `/product/media/bootanimation.zip` SHA-256 was `2d3d76d7291c353c6f1ed04e37bf252f8aa65f38e62d461f1aa81e788bb9e37d`.

The ZIP contains 133 stored PNG frames. Its descriptor uses a 400 × 400 canvas at 60 fps: 72 fade-in frames, a repeating hold frame, then 60 fade-out frames. The generator uses eased opacity without moving or scaling the mark. A regeneration with Pillow 13.0.0 produced identical decoded pixels, descriptor and trims; compressed PNG bytes differed, so the committed ZIP was used for the build.

## Actual emulator captures

These are unedited screenshots from a cold boot with animation enabled, not generator previews. ADB sampling was about four frames per second; this does not verify frame-perfect 60 fps playback or exact on-device fade durations.

| Fade in | Full mark | Fade out |
| --- | --- | --- |
| ![Fade in](boot-fade-in.png) | ![Full mark](boot-logo.png) | ![Fade out](boot-fade-out.png) |

## Remaining startup issue

The emulator showed the following screen after the animation:

<img src="post-boot-setup-wizard.png" alt="Observed LineageOS setup wizard after boot" width="300">

Read-only checks returned `device_provisioned=1` and `user_setup_complete=1`, while resolving the HOME intent still selected `org.lineageos.setupwizard/.SetupWizardActivity`. The cause and whether this predates the branch have not been established. This PR does not fix the setup wizard or HOME selection.

Taku Home was then launched explicitly; this screenshot demonstrates that the desktop can open, not that boot routes there automatically:

<img src="boot-home.png" alt="Taku Home after explicit launch" width="300">

## Scope and deployment

This replaces the image boot-animation asset and adds no GUI setting, Agent operation or new access boundary. Applying it requires rebuilding/installing the ROM image; an APK-only update does not replace the product animation. No production APK pin or release was published. The cloud machine was stopped after the build and artifact retrieval, retaining its source and cache.
