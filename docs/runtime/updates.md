# Managed runtime updates on Taku OS

TAKU-597 covers built-in Codex, Claude Code, DeepSeek Harness and hosted OpenCode.
TAKU-604 adds Google Antigravity CLI (`agy`) as an independent ACP runtime.
Settings → Agent → Runtime updates and the [Agent methods](../../system/assistant/assets/skills/taku-open-access/references/assistant.md)
use one broker. Custom executables and remote bridges do not participate.
[Upstream checks](upstream.md) run separately from [release promotion](release.md).
A new model may require server-side or account access after the CLI has changed.

[Pixel 9 example](../assets/runtime-updates/pixel-schedule.png) shows the
automatic schedule on a development channel with three installed runtimes.
The scheduled time is the next eligible check. A sleeping or offline phone
may run it later.

[Physical Pixel 9 checks on December 30](pixel-qa-2026-12-30.md) cover the four
update paths and the remaining system and release checks.

## Ownership of a version

The ROM configuration records factory versions. The publisher builds one reviewed
candidate from an independent directory and carries the other releases forward in
the signed v2 catalog. The broker compares each offer with both its ROM baseline
and the selected slot on this phone. An upstream tag alone cannot start a download.

| Profile | Fixed package layout | Local health check |
| --- | --- | --- |
| Codex | Codex CLI and matching code-mode companion | CLI version and app-server initialization |
| Claude Code | CLI, Node and the verified ACP module tree | CLI version and ACP initialization |
| DeepSeek Harness | Node and the verified DSH module tree | CLI version and ACP initialization |
| OpenCode | One ARM64 musl binary in the hosted ACP directory | OpenCode version and ACP initialization |
| agy | Google Android ARM64 archive containing one unmodified `antigravity` executable | CLI and ACP versions match, ACP v1 reports session loading, HTTP MCP and personal OAuth |

All five share the update queue, signature validation, idle switching, rollback
and Settings controls. OpenCode participates only when the image supplies the
built-in ACP host and launcher. Its sign-in, account status, model listing and
chat use the same selected binary. An active sign-in or model lookup delays
activation. The offline startup check uses an empty home without provider access.
The independent bridge named `acp:opencode` and its credentials stay outside
the managed store.

The standalone `agy` profile keeps its own Google login and sessions in the
ACP host. Selecting it leaves the earlier Gemini connection under Codex intact.
Settings and `runtime/list` show the active signed version when present and
the factory pin for a fresh install. The selected slot supplies both the
login commands and the ACP process. Rollback stays within `agy`.

## First compatible system image

Ship the updated TakuAgent, Assistant gateway, broker, launchers, native helpers,
ACP host on both ARM64 layouts and the channel public key together. A new Settings
APK alone cannot enable updates. The repository ships with an empty key until
the release owner provisions a trusted signer. The device rejects both automatic
enrollment and catalog downloads without a pin. Never use the preview key on a
production phone. A supported system image can then take further compatible
releases without changing its build fingerprint.

Preinstalled profiles and on-demand profiles keep their original account homes.
On-demand installation still uses the pinned ROM assets and the existing
confirmation. An update applies only after installation. For each admitted
release, the signer must test old and new session readers against the same data.
An incompatible migration, new broker contract, updated native addon or change
in privileges needs a new compatibility decision and potentially a new image.
Use a higher minimum API and a meaningful required ROM label when incompatible.

**Launch policy is a release gate.** Verify the actual enforcing domains on the
target product. In particular, a shell test does not prove that the restricted
Codex worker can execute a native file on the data partition, or that the
preinstalled ACP path can map a downloaded Node binary. The current policy
grants no general execution permission on Taku data. Do not grant one. On
images that reject those paths, withhold promotion until a supported executable
delivery mechanism is available. A failed verification, execution or handshake
leaves the running version available. Never disable SELinux to qualify a build.

### First install of agy

Both ARM64 layouts include `TakuAcpHost`, `/system_ext/bin/agy-acp` and
`/system_ext/etc/taku-acp/agy.txt`. On either layout the user must confirm
the first download. Google serves the pinned Android archive directly.
The [factory lock](../../adapters/multi-runtime/agy.lock.json) records the
archive and executable separately. The host checks both before use. Reserve
space for both files and any retained rollback slot. No Node, musl or npm
download is needed for this profile.

An identical archive can be reused after verification. A failed transfer can
resume from a matching partial file when the origin honors byte ranges.
A changed archive needs a full download if the phone has none of that
archive. Record actual transfer bytes separately from download progress,
which also credits bytes on disk.

## How a release reaches users

The [daily monitor](monitor.md) compares upstream releases with the signed
catalog and the factory versions. It runs on release infrastructure even
when no phone is online. A new upstream version triggers regression checks.
The [publisher](release.md) promotes reviewed, device-tested packages to the
[signed channel](channel.md). A compatible device downloads those packages
without waiting for the next ROM. Phones never install a raw upstream release.
An unconfigured channel requires initial provisioning before either update
mode can deliver packages.

## Download address checks

First install, manual and scheduled checks, and update transfers share
`CheckedTransport`. Public system DNS results work as before. If every answer
is in 198.18.0.0/15, a range used for virtual addresses by FlClash, the
downloader can request IPv4 records once via [Cloudflare DNS over HTTPS](https://developers.cloudflare.com/1.1.1.1/encryption/dns-over-https/make-api-requests/dns-json/).
This applies only to HTTPS on port 443 for `nightly.taku.ai`,
`downloads.claude.ai` and `storage.googleapis.com`. The request goes to
`https://1.1.1.1/dns-query` over the current network and contains just the
fixed host name and record type. It carries no download path, runtime version
or account data. The device's VPN and DNS settings do not change.

Empty, mixed, private or other reserved system answers cannot trigger this
lookup. The response must match the question and contain a complete alias
chain to public addresses. The connection uses a checked IP and authenticates
the original hostname over TLS. Redirects remain disabled. Signature, digest,
length and range checks still apply. If verification fails, keep partial
files and retry after checking VPN and DNS settings.

## Device lifecycle

- Manual check only refreshes offers. Automatic updates are off by default.
  Once enabled, the broker checks without opening Settings, then every 24 hours
  after success. Settings shows the last successful catalog check and the
  next scheduled check. The schedule survives broker and phone restarts.
  A failed automatic check or interrupted automatic download retries after
  1, 2, 4, 8 and then 24 hours. A successful automatic pass resets the delay.
  A manual check does not move the next automatic check.
- The signed catalog fixes each file, vendor URL, size, revision, protocol,
  data schema and native dependencies. Expired catalogs cannot introduce new
  code. Earlier accepted releases can still run or roll back offline.
- One worker serializes update transfers. A confirmation binds the precise
  offer. A click on an existing transfer joins it. Switching automatic updates
  off prevents queued automatic work from starting. A transfer already started
  can finish.
- Downloads go into a separate directory. The host verifies the complete set,
  the extracted ACP tree and its ROM dependencies. An isolated preflight checks
  CLI version and protocol initialization without the user's account or prompt.
  A pending entry survives service restart. A partial transfer requires a retry.
- The broker dispatcher checks running turns, queued work, native calls, sign-in
  and task reservations before a switch. It commits the pointer by atomic rename
  and closes the idle transport under the same reservation monitor. The next
  conversation starts a new process. No prompt or tool call is replayed.
- An invalid launch or failed local initialization can revert the pointer before
  work starts. Two unexpected process failures without a successful turn trigger
  fallback. Deliberate shutdown, user cancellation and provider errors are
  handled separately. A failed revision stays quarantined across restarts.
  Later staging reclaims retired slots while keeping the current and prior slot.

## Verification before promotion

Run the release and upstream tests, the broker and gateway host suites, and the
agent-app tests. Repeat the following on a preinstalled ARM64 image and an
on-demand image using a test account. Keep the evidence with the release.

For a USB-connected Pixel, select the physical device explicitly. Check
`adb -d shell getprop ro.product.device`, `adb -d shell getenforce` and
`adb -d shell getprop ro.build.version.incremental` before and after the run.
Use the system gateway's `runtime/list` response and the Settings page on
that same build. Keep only the runtime IDs, versions and update states in
shared logs. A missing `autoUpdate` field indicates an older gateway or broker.
A test process with its own home, test signing key and local artifacts can
check staging and rollback there. Record that evidence separately. It cannot
demonstrate launch from the system service, production delivery, account
continuity or persistence across a device restart.

1. Save the build fingerprint, runtime list, process version, adapter handshake,
   test conversation, model selection and a harmless tool result. Capture no keys.
2. Confirm that background checks skip missing profiles. Install one on demand,
   then test the same signed release manually and automatically. Confirm a changed
   quote is rejected. Exercise offline retry, corrupted assets and insufficient space.
3. Hold a generation, a background task and a pending approval in separate runs.
   Check that the original task finishes once before activation and resumes history.
4. Compare the GUI, Agent read, process version and tool result after a restart.
   Check all untouched profiles. Inject local launch failure and repeated crashes.
   Verify recovery, session readability, and quarantine after another restart.
5. Exercise authorization, connectivity, quota and model failures independently.
   Verify that the active runtime stays selected and the underlying errors are visible.
6. For agy, use the [Google-specific release checks](release.md#google-antigravity-cli).
   On an isolated image, make Codex and the legacy relay unavailable. Verify
   that agy still handles a conversation, a resumed task and approved tools.
   Compare the signed version, the process version and the ACP handshake.

The [Lody release notes](https://github.com/LodyAI/Lody/blob/main/.agents/notes/implemented/process/2026-09-17-managed-runtime-refresh.zh.md)
informed the publish-last catalog design. The [Lody background updater](https://github.com/LodyAI/Lody/blob/main/apps/cli-rs/crates/runtime/src/managed_runtime_updates.rs)
informed installed-only admission and coalescing.
