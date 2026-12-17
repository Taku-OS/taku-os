# Taku Agent APK distribution

This document explains how `TakuAgent.apk` (`org.agentos.agent`) releases are tracked across two separate channels:

1. **Current ROM-pinned `agent-ui-0.5.x` GitHub Releases**: Active `TakuAgent.apk` builds are published as GitHub Releases tagged `agent-ui-<versionName>-code<versionCode>-<shortSha>` and pinned directly in [`image/runtime-assets.lock.json`](../image/runtime-assets.lock.json) for ROM integration. The current pinned APK in `image/runtime-assets.lock.json` is **`0.5.19` (`versionCode 31`, commit `ac1075e8`)**.
2. **Historical `0.2.0` manual stable registry**: On 2026-10-29, release maintainers promoted the accepted **agent-app 0.2.0 / versionCode 2** build to the manual stable pointer at `docs/releases/agent-app/stable.json`. That registry preserves the historical `0.2.0` standalone canary promotion and is not connected to automatic app updates, the system Updater, or current `1.4.x` ROM builds.

## Historical `0.2.0` manual stable record

- [Stable pointer](releases/agent-app/stable.json) → [0.2.0 release manifest](releases/agent-app/0.2.0.json). This is the **agent-app-specific manual APK distribution registry** created for `0.2.0`; it is not connected to automatic app updates or the system Updater.
- [Release page](https://github.com/Taku-OS/taku-os/releases/tag/agent-app-v0.2.0), with tag `agent-app-v0.2.0` pinned to build source `c6210fce88c3eaeddd13ea59ceea33025702963f`. Later registration-document commits are not the build source.
- [Download the original ZIP](https://download.taku.ai/releases/0.2.0/TakuAgent-0.2.0-arm64-canary.zip), 44,154,745 bytes; SHA-256: `a8331edeca93585b7209e3f94bdd7770556e64884661c4e596e9c1d068f5f6fc`.
- `TakuAgent.apk` inside the ZIP is 44,152,192 bytes; SHA-256: `426cf8e7dd577e84a5058c60347ac15ec367621b47cff45c0a642f517cfaca7f`.

`canary` in the `0.2.0` download filename and embedded manifest is the original archive identity and remains unchanged. Promotion changed only the external registration; the APK, ZIP, signature, embedded manifest, and build timestamp were preserved without rebuilding or recompressing.

## Installation and runtime

Development packages use the repository development platform certificate, SHA-256 `c8a2e9bccf597c2fb6dc66bee293fc13f2fc47ec77bc6b2b0d52c11f51192ab8`. They are not signed with a production release key.

The application ID is `org.agentos.agent`, and the ABI is `arm64-v8a`. The target device must have the Assistant gateway and TaskBroker from the same source commit, with matching signatures and conversation-streaming protocol. Their SHAs are recorded in the release manifest. Standalone APK distributions include no system image or runtime update; installing the APK alone does not supply protocol support missing from an older runtime.

After verifying the archive checksum, extracted APK checksum, signature, and version information, update in place on an explicitly selected compatible device:

```sh
adb -s <assigned-serial> install -r TakuAgent.apk
```

Preserve existing app data; do not uninstall first. In-place frontend APK updates and incremental ROM OTAs built from exact source are separate workflows.

## Acceptance and promotion process

The historical `0.2.0` candidate was built on a build host from source commit `c6210fce88c3eaeddd13ea59ceea33025702963f` already merged into `main` with passing CI. After downloading the published ZIP, an independent GPU emulator passed installation preserving data, version checks, real model-streaming conversations, and visual acceptance. See the [original acceptance report](archive/rn-markdown-streaming-mini-2026-10-29.md) for performance and visual scope. Pixel hardware and full-ROM acceptance were tracked separately.

Future standalone promotions follow the [versioning rules](versioning.md) and [agent-app build and canary process](../system/agent-app/README.md):

1. Pin the accepted ZIP/APK bytes, checksums, signature, source, matching runtime, and acceptance receipts, and record maintainer approval of the exact version on the build host.
2. Redownload the published ZIP and verify its complete size, SHA-256, ZIP CRC, APK signature, and package identity. Promotion does not rebuild, recompress, resign, or replace the archive.
3. Add an immutable stable manifest at `docs/releases/agent-app/<version>.json`. Point the stable release tag to the original build source; mark the GitHub Release non-prerelease with `--latest=false` (API: `make_latest=false`), otherwise `releases/latest` moves to the agent-app release and the ROM download links return 404; attach the manifest and checksum file, and link the existing ZIP.
4. After publication, update `stable.json` in this directory, binding the version manifest's SHA-256; update `main` through an ordinary Git fast-forward commit, refusing to overwrite concurrent changes. Verify the remote manifest, tag, Release status, and download checksum.
5. Before and after promotion, compare the bytes, ETag, and LastModified of Desktop `apps/taku/releases/latest/active.json` and `beta/active.json` read-only. This component's registration, tag, Release, and archive are independent of Desktop update pointers; do not change Desktop metadata or releases.

Version manifests and Release attachments remain immutable once formally published. Later APK byte changes require a new version and new acceptance; only promotion of the same candidate retains the version. `stable.json` is a mutable component pointer referencing a published immutable version manifest.

Original publication, download/installation, stable-promotion, and Desktop-comparison receipts for `0.2.0` are kept outside Git under ignored `out/releases/0.2.0/` on the build host worktree. Credentials, device conversation bodies, and build artifacts must not be committed to the source repository.
