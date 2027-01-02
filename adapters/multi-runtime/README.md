# Multi-runtime device adapters

Downloads and installs prebuilt ARM64 (`linux-arm64-musl`) runtime binaries and
ACP adapters for **Claude Code** (`claude-acp`) and **DeepSeek Harness**
(`dsh-acp`) onto a Taku OS development device or emulator — **no source
compilation required**.

Prebuilt binaries are never committed to git; `downloads/` is gitignored and
verified by SHA-256 during bootstrap. Credentials and user accounts are never
packaged or copied by these scripts.

## Development installer for Claude Code and DSH

```sh
# 1. Download and verify pinned prebuilt ARM64 artifacts + npm ACP adapters
bash adapters/multi-runtime/bootstrap.sh

# 2. Push to an explicitly selected emulator/device under /data/local/agentos/
TAKU_SERIAL=emulator-5680 bash adapters/multi-runtime/install.sh
```

## Installed device layout

- `/data/local/agentos/runtimes/musl/lib/` — Alpine `aarch64` `ld-musl-aarch64.so.1`, `libgcc_s.so.1`, `libstdc++.so.6`
- `/data/local/agentos/runtimes/bun/bun` — Prebuilt Bun `linux-aarch64-musl` JS runtime
- `/data/local/agentos/runtimes/claude/` — Prebuilt Claude Code `linux-arm64-musl` binary + `@agentclientprotocol/claude-agent-acp`
- `/data/local/agentos/runtimes/dsh/` — `@deepseek-ai/dsh` + `@deepseek-ai/dsh-acp-app`
- `/data/local/agentos/bin/{bun,claude,claude-acp,dsh,dsh-acp}` — Android shell launchers automatically discovered by `RuntimeRegistry`

## Google Antigravity on ARM64 (TAKU-604)

Both ARM64 layouts include the TakuAcpHost app, a fixed `agy-acp` launcher and the
`agy.txt` pin generated from [agy.lock.json](agy.lock.json). The development
installer above does not install these components. The first system image must
include all three. The Google CLI stays on demand even with Claude and DSH
preinstalled. Settings obtains the Android ARM64 archive from Google's origin
after user confirmation. Keep vendor bytes and account data out of release
bundles, developer scripts and Git. See the [Google CLI reference](https://antigravity.google/docs/cli/reference/)
and [runtime release guide](../../docs/runtime/release.md).

The independent `agy` profile never starts Codex, forwards a Magpie credential or
inherits a Gemini connection. Google login and ACP share a private home under
the host UID. The launcher uses Android's 64-bit linker with a verified open file
descriptor. A saved chat resumes with `session/load` and a new turn-scoped MCP
binding. A failed resume ends the task without submitting a replacement prompt.
See [Agent commands](../../system/assistant/assets/skills/taku-open-access/references/assistant.md)
for sign-in, transfer counts, cancellation and recovery.

## Pixel Nightly downloads (TAKU-589)

Nightly records `acpPreinstall: false` in the Pixel run input. The builder
exports `TAKU_PREINSTALL_ACP=false` for that image. Emulator and offline QA
builds keep their original preinstalled ARM64 runtimes. Codex stays installed.
Both preinstalled and on-demand ARM64 images include the download host,
verified runner and OpenCode launcher. Preinstalled builds (including Pixel)
use only `opencode.txt`, which selects the OpenCode row from `downloads.txt`.
Claude Code and DSH continue to launch from the ROM. On-demand builds
use only `downloads.txt`. Both layouts require the system UID broker and
the separate host application. A custom OpenCode bridge retains its own ID.
The x86_64 emulator does not include these ARM64 components.
The standalone development installer above does not manage on-demand profiles.

The sealed input includes the original executables and archive so the publisher
can upload the exact Node, adapter archive and OpenCode bytes referenced by the ROM.
The OpenCode archive pin must match the development lock. The Nightly publisher
serves its raw executable. The ROM includes the launcher and notices under
`/system_ext`. Review [upstream notices](../opencode-runtime/THIRD_PARTY_NOTICES.md)
and distribution requirements before publishing. For these three runtimes the
download authority on Pixel is `/system_ext/etc/taku-acp/downloads.txt`, produced by
`prepare-rom.py`. Keep content-addressed R2 objects under `runtimes/sha256/`
for the lifetime of every image using them. Exclude that prefix from any
Nightly build expiration rules. The Claude executable uses the locked vendor
URL. Do not mirror it without permission. An unavailable vendor asset fails
closed. To release another image with on-demand profiles, publish its sealed
inputs with the same gate before distributing it.

Taku AI → Agent runtimes shows remaining bytes and asks before downloading.
The Assistant open-access provider exposes the same controls. See
[Agent runtime commands](../../system/assistant/assets/skills/taku-open-access/references/assistant.md).
Claude and DSH share Node and the adapter archive. OpenCode uses neither. Download removal keeps
account configuration and private runtime working directories. Previously
installed CLI login sessions under the system user's home are not copied into
the app sandbox. A fresh CLI login may be needed after the migration.

The broker opens the owner user's ROM-only TakuAcpHost provider and holds
a reference during transfers and ACP sessions. The APK uses a separate UID
and the stock priv_app domain with only INTERNET requested. Never sign it
with the platform key. The host checks UID 1000, accepts only fixed launch
modes and uses Binder for stdio. Its runtimes call phone tools through the
broker's MCP bridge at `127.0.0.1:3429`. When the user selects Magpie, the broker
issues a per-process credential for port 3431. OpenCode can only post to
`/v1/responses`. Claude Code and DSH can only post to `/v1/messages` and
`/v1/messages/count_tokens`. The relay replaces the top-level Messages model
with the selected Magpie ID (default `group/route-assistant`) and authenticates
to the gateway. Credentials expire on disconnect or close. Direct API keys
and subscription logins bypass this relay.
`taku-netguard` admits only UID 0, UID 1000 and the APK's UID to these two
ports. The gateway and Codex worker relay remain inaccessible to the host.
The ports deny the APK until its UID is known. `taku-netguard`
retries a failed Package Manager lookup, and init reruns it if those retries
run out. The host has no access to the broker's private cache. It checks file
lengths and SHA-256 at installation. The launcher
checks the extracted tree against the ROM's `modules.tree` digest at startup
and hashes each executable before passing its open descriptor to the loader.
OpenCode skips module extraction. Its internal `serve --stdio --port 0` child
re-enters the same verifier because Linux reports the loader as the executable.
If the tree differs, launch stops. Retry rechecks the cached archive and
extracts a clean tree. Check `runtime/read` for the specific download error
if `runtime/test` reports `RUNTIME_UNAVAILABLE`.
Native addons, the musl loader and the Android compatibility library stay in
the ROM. The library reports io_uring as unavailable to Linux clients so
libuv uses epoll under Android's existing syscall policy.

AOSP forbids `priv_app` to hard-link files, so the kernel denies the `link()`
DSH uses to publish a new or migrated session log. When `link()` fails with
`EACCES` or `EPERM`, the same library publishes that log with
`renameat2(RENAME_NOREPLACE)`. An existing log still returns `EEXIST` and is
never replaced. The fallback matches only DSH's staged session file names next
to their target log. Every other denied hard link keeps its original error.
Recheck the names in `android-compat.c` when updating the DSH pin.

For acceptance, use an isolated device with the downloaded profile, install
DSH, pause and resume, wait for installed, then test, select and switch back
to Codex before uninstalling. Verify shared storage, restart behavior,
a digest failure and a failed network request. The host test uses a fake
HTTP connection and dummy assets, with no runtime accounts required.

### DSH on Android 17

| Paused download | Integrity check failed | Repaired and ready |
| --- | --- | --- |
| <img src="../../docs/assets/runtime-downloads/paused.png" width="240" alt="Resume a paused DSH download"> | <img src="../../docs/assets/runtime-downloads/invalid.png" width="240" alt="An unexpected module blocked launch"> | <img src="../../docs/assets/runtime-downloads/repaired.png" width="240" alt="DSH is ready to use after retry"> |
