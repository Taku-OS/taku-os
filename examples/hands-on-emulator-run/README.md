# Hands-on emulator run

A community run of Taku OS by Prompt Engineer (Prompt Engineer 48): the prompts, the setup script and what happened, failures included. Disclosure: Taku AI sponsored the accompanying video. The run was done in December 2026.

**Versions tested**

| Build | Host | Outcome |
|---|---|---|
| `emulator-x86_64-202612030738` (reports Taku OS 1.4.4) | Windows 11 | Did not finish booting |
| `v1.4.4-20261202140001` ARM64 | Apple Silicon Mac | Did not finish booting |
| `v1.4.0-20261118070714` ARM64 | Apple Silicon Mac | Booted; all tasks below ran on this build |

These are observations from one environment, not a compatibility statement. Later builds may behave differently.

## Which machine can run it (what I found)
| Host | Result |
|---|---|
| Windows x86_64 emulator preview (`emulator-x86_64-202612030738`) | Boot-loops: `system_server` crashes on `MODIFY_AUDIO_ROUTING not in privileged permission allowlist` (tried `-gpu host` and `swiftshader_indirect`). Fixed on `main` by #200; not in a release as of 2026-12-15. See `results/windows-boot-loop.md` |
| Apple Silicon Mac, ARM64 image v1.4.4 | Boot-loops: `SCHEDULE_EXACT_ALARM not in privileged permission allowlist` (fixed on `main` by #200; not in a release as of 2026-12-15) |
| Apple Silicon Mac, ARM64 image v1.4.0 | Boots and works; all runs below |

Also: the `start.py` shipped with v1.4.4 rejects that release's image (`VerifiedBootParams.textproto`); the script pins the fixed one from `main`.

## Reproduce
1. Apple Silicon Mac (M1+): `bash scripts/mac-setup.sh --check`, then `bash scripts/mac-setup.sh` (installs v1.4.0; `TAKU_VERSION=1.4.4` opts into the newer build). It verifies every checksum, boots the image and runs Taku's own verify commands. The SDK and AVD live under `~/taku`. Leave ports 5580 and 5581 free and close any existing `emulator-5580`, including offline instances. Launch and ADB verification share a 450-second timeout. Guest RAM is 3072 MiB on hosts with less than 16 GB and 4096 MiB otherwise. The script does not capture screenshots or logcat.
2. On the device, sign in with ChatGPT (as in the recorded runs) or connect another model. Enter keys and logins only on the device.
3. Run the prompts in `prompts/` in order. Each file has the exact prompt, where I stepped in, and the result.

## Results at a glance
| # | Task | Result | Nudge needed |
|---|---|---|---|
| 00 | Read Android version + SELinux | Correct | No |
| 01 | Change settings, read back | Correct | No |
| 02 | Build "Token Tally" app | Local web app in this test environment (see the note in the prompt file) | No |
| 03 | Calendar event + reminder | Saved correctly | No |
| 04 | Vague prompt | Asked for details | n/a |
| 05 | SDK from terminal | Works | n/a |
