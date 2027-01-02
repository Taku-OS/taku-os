# ARM64 runtime release procedure

[Upstream checks](upstream.md) identify candidates. The [publisher](../../scripts/runtime_release.py)
operates on reviewed, locked Taku artifacts. Each run replaces one profile in the
signed catalog. The other profiles keep their own binaries, dependency versions
and revisions. The signed payload at `runtimes/stable-v2.json` keeps Codex,
Claude Code, DSH and OpenCode in the schema 2 `releases` array. A separate
optional `agy` object in the same payload lets older clients continue to read
the array. The legacy `stable-v1.json` stays untouched.

On a shared channel, publish at least one approved array entry before adding
agy. The publisher refuses an agy-only production catalog because older
clients reject an empty array. Use the updated publisher for
every subsequent promotion and renewal, since an older publisher can drop
the extension. A missing profile leaves its current installation in place.

Promotion requires no ROM rebuild or device credentials. The publisher reads
the public configuration and checks it against the target image receipt. Never change the
factory versions or the ROM asset or npm locks to ship a channel candidate.

## Configure the first compatible ROM

Use the [channel tool](channel.md) to validate the approved public key and
prepare a build overlay. Set up the [daily monitor](monitor.md) to audit
the published catalog, its expiry and upstream drift after promotion.

Before building an image that accepts updates, provision a dedicated RSA signing
key of at least 2048 bits in the protected release environment. Use the protected
build overlay described above or pin `publicKey` in [runtime-channel.json](../../adapters/multi-runtime/runtime-channel.json) to
the single-line Base64 encoding of the **public** SubjectPublicKeyInfo DER.
Retain that DER as a release input. Keep the private key outside source control,
build inputs, devices and CI logs. An empty pin disables downloads through this
channel. Existing ROM-pinned installation still works. Changing this trust
anchor requires a compatible system image.

Keep `versions` synchronized with the preinstalled and on-demand pins in the
[asset lock](../../image/runtime-assets.lock.json), [npm lock](../../adapters/multi-runtime/package-lock.json)
and [agy lock](../../adapters/multi-runtime/agy.lock.json).
The release test checks all three. A device continues to use its original ROM
baseline until it accepts a newer signed runtime.

## Prepare one candidate

Run the publisher from a trusted checkout with Python 3.10+ and OpenSSL.
Use a separate directory outside the checkout for each reviewed candidate.
Set `CANDIDATE` to that directory, `QA` to a protected scratch location, and
`TESTED_ROM` to the compatible system version. Keep the exact inputs and
`runtime.lock.json` with the release evidence. The publisher neither downloads
missing inputs nor executes candidate scripts. Without `--candidate-dir`,
`plan` and `preview` can inspect the staged ROM baseline. `publish` always
requires the independent directory.

The lock contains the selected `id`, its `version` and only that profile's
`assets`. Asset paths are relative to the candidate directory. Each record
pins a fixed upstream `url`, exact `bytes` and lowercase hex `sha256`. Check
these against the upstream publication or protected build output before
review. The URL in the approved lock cannot redirect device downloads.

### OpenCode

Place the official release archive at the path below. Use this lock shape,
substituting the verified archive size, digest and the three hashes from the
target `/system_ext`. This example uses placeholders for all hashes.

```json
{
  "id": "opencode",
  "version": "2.6.7",
  "assets": [{
    "path": "adapters/multi-runtime/downloads/opencode-linux-arm64-musl.tar.gz",
    "url": "https://github.com/anomalyco/opencode/releases/download/v2.6.7/opencode-linux-arm64-musl.tar.gz",
    "bytes": 126516829,
    "sha256": "<approved upstream archive SHA-256>"
  }],
  "romFiles": {
    "bin/ld-musl": "<loader SHA-256>",
    "etc/taku-acp/lib/libgcc_s.so.1": "<libgcc SHA-256>",
    "etc/taku-acp/lib/libstdc++.so.6": "<libstdc++ SHA-256>"
  }
}
```

The publisher extracts one regular `opencode` member and verifies ARM64.
Only the original musl ELF ships. The launcher, loader and libraries stay
on the device. This profile has no Node, npm modules or tree digest.

### Google Antigravity CLI

Use `--id agy` throughout planning, preview and promotion. Review the
[Antigravity terms](https://antigravity.google/terms/) and the
[Google terms](https://policies.google.com/terms?hl=en-US) for the intended
deployment. Keep the CLI unmodified, use its supported ACP and MCP interfaces
and leave Google authentication inside the CLI. Never copy its credentials
to a model relay or another profile. Keep the archive out of the ROM,
source control, shared QA artifacts and release storage. Both QA and
production devices download from Google.

Use [agy.lock.json](../../adapters/multi-runtime/agy.lock.json) as the shape
for a separate `$CANDIDATE/runtime.lock.json`. For an update, use the newly
reviewed version and exact Android ARM64 URL from the
[upstream check](upstream.md). Place the archive at
`$CANDIDATE/adapters/multi-runtime/downloads/agy.tar.gz`. Record the
compressed `bytes`, Google's `sha512`, the measured archive `sha256` and
the uncompressed `executableBytes` and `executableSha256`. The publisher
verifies both sets, checks for one regular `antigravity` member and checks
the Android ARM64 PIE, `/system/bin/linker64` and 16 KiB load alignment.

For agy, `tree` is the SHA-256 of that executable. The signed file entry
identifies the complete Google archive. The map `romFiles` is empty because
the Android build uses Bionic. Verify both ARM64 layouts on an enforcing
system with the hosted launcher. See [local QA](qa-channel.md#google-archive-readback)
for a reproducible signed catalog and Google archive check.

### Codex

Set `id` to `codex` and include the two asset records under
`adapters/codex-runtime/downloads/`. The Taku `codex.tar.gz` record includes
`executableSha256` and `sourceInputs` with SHA-256 hashes of the patched build
sources. Include those sources at their reviewed relative paths. The matching
`code-mode-host.tar.gz` comes from the same OpenAI release version. Both
archives and the extracted ARM64 executables are checked before publication.
Use the reviewed Taku release URL under
`https://github.com/Taku-OS/taku-os/releases/download/codex-runtime-<version>[-<build>]/`
with filename `codex-<version>-panel-arm64.tar.gz`. Review the patch provenance
before approving the build.

### Claude Code and DSH

Set `id` to `claude` or `dsh`. Prepare one reviewed ACP build in the candidate
directory. Use the trusted [staging helpers](../../adapters/multi-runtime/prepare-rom.py)
to assemble the locked Linux ARM64 musl npm graph with lifecycle scripts
disabled, prune duplicate SDK binaries, stage modules and native addons, and
apply the system interpreter to Node. Keep the following inputs.

- Place the reviewed npm lock at `adapters/multi-runtime/package-lock.json`.
  Set `packageLockSha256` in `runtime.lock.json` to its SHA-256.
- Include the Node ARM64 musl archive and its `assets` entry under
  `adapters/multi-runtime/downloads/`. The publisher replays the Node
  interpreter rewrite and compares the resulting hash. For Claude, add
  the `claude-bin` asset record from the official vendor release.
- Under `adapters/multi-runtime/downloads/rom/`, provide `node`,
  `modules.tar.gz`, `native/`, `ld-musl-aarch64.so.1`, `libgcc_s.so.1`,
  `libstdc++.so.6` and, for Claude, `claude`. In the independent lock,
  `files` maps the relative names of these files and `modules.tree` to
  approved SHA-256 hashes. Review the staging output before freezing this
  map. The publisher ignores the staging manifest and recomputes the tree.

The signed `components` map records each profile's own Node and resolved
ACP dependencies, including the nested DSH SDK. The publisher checks the
package names and versions in the archive against the locked graph. Both
profiles pin the ROM loader, libraries and native addons by hash. Changes
to those files require a matching ROM. The Claude executable stays at its
vendor URL.

### Generate the release plan

```sh
python3 -B scripts/runtime_release.py plan --id opencode --revision 12 \
  --candidate-dir "$CANDIDATE" --required-rom "$TESTED_ROM" > "$QA/plan.json"
```

Choose a positive, increasing `--revision` per profile, including for a repack
at the same upstream version. `--required-rom` is the user-facing tested system
version. `--min-api` describes the runtime protocol, currently 1. Never label an
incompatible broker, privilege change or one-way data migration as compatible.
This channel supports data schema 1 with backward-readable session storage.

## Validate the exact bytes

Run the offline publication tests and create a one-day preview in a new
directory outside the repository. Use the same candidate parameters throughout.

```sh
python3 -B tests/runtime-release.test.py
python3 -B scripts/runtime_release.py preview --id opencode --revision 12 \
  --candidate-dir "$CANDIDATE" --required-rom "$TESTED_ROM" --directory "$QA/preview" > "$QA/preview-plan.json"
cmp "$QA/plan.json" "$QA/preview-plan.json"
```

The preview creates a disposable key, exports only `qa-public.der`, signs
`runtimes/stable-v2.json` and copies the immutable, redistributable files
under `runtimes/sha256/`. It performs no network requests. Use a test transport
and this temporary verification key only in an isolated QA build. The vendor
CLI still requires the locked vendor bytes. Each preview uses a fresh key.

QA must record the tested commit, unchanged ROM build IDs, process versions,
redacted results and rollback evidence. The report passed to the publisher
contains `candidateSha256` copied from the plan and a `checks` object with each
of the following boolean fields. Mark each true only after verification.

| Field | Evidence |
|---|---|
| `preinstalled` | ARM64 preinstalled image on a test device, update and reboot, Settings, Agent and process agree |
| `onDemand` | Pixel or equivalent first install and update, other profiles unaffected |
| `idleSwitch` | No interruption or replay during generation, background work or approvals |
| `handshake` | The actual app-server or ACP adapter starts and negotiates correctly |
| `restoreSession` | Account, chosen model and conversation survive restart |
| `tools` | The resumed session can still invoke an authorized tool |
| `rollback` | Controlled start, handshake and crash failures recover without an install loop |
| `dataCompatible` | The previous release can read the resulting configuration and history |
| `licenses` | Reviewed redistribution rights, dependency notices and required source offers |

For agy, the plan requires six additional checks. Record the actual CLI version
and model on the test account. Redact authorization codes and account data.

| Field | Evidence |
|---|---|
| `googleLogin` | Both Settings entry points, consent, cancellation, timeout, sign-out and sign-in again |
| `modelDiscovery` | The account's available models, selected model and model used by the task agree |
| `noCodex` | Multi-turn work and a resumed background task run with Codex and the legacy relay unavailable |
| `cancellation` | Cancel a streaming response, then start a new turn without replay |
| `approval` | An approved phone write reads back correctly, and a denied request leaves the phone unchanged |
| `incrementalBytes` | Record actual bytes for cold install, cache reuse, interruption, resume, upgrade and retry |

For Codex, the plan also requires the three checks below on the target
system service with its production identity and security policy.

| Field | Evidence |
|---|---|
| `codeMode` | The matching companion starts, evaluates an expression and closes the session |
| `sandboxRead` | A command under the read-only policy runs and returns the expected result |
| `sandboxWriteDenied` | A command under the same policy emits a start marker, then receives an explicit write denial for a disposable file. Confirm the file is absent |

A missing helper or failure before command execution fails the sandbox checks.
Never accept a nonzero exit or an absent file alone as evidence of isolation.

For early diagnosis on a USB test device, run the [Codex device probe](qa-channel.md#codex-shell-diagnostic).
It cannot populate the three production evidence fields.

Include `runtimeChannel` alongside `candidateSha256` and `checks`. Copy the
[verified target receipt](channel.md#nightly-integration) from the protected
build record. The publisher checks the configured flag, public key fingerprint
and exact configuration digest before accessing storage. The receipt identifies
the configuration. It does not attest to the origin of the report.

The release operator is responsible for provenance of this report. Keep it
with the protected QA artifacts. The tool rejects unchecked fields and reports
for different candidate bytes. Automated discovery cannot grant approval.

## Promote and recover

Only on the release host, supply the existing Nightly R2 environment and a
dedicated private key file restricted to its owner. Grant write access only to
the necessary runtime prefix. Keep immutable objects outside image retention
rules. The public origin must serve exact bytes with a Content-Length and no
redirects. Use a globally increasing serial across all profile releases.

```sh
python3 -B scripts/runtime_release.py publish --id opencode --revision 12 \
  --candidate-dir "$CANDIDATE" --required-rom "$TESTED_ROM" --serial "$CHANNEL_SERIAL" \
  --evidence "$QA/report.json" --private-key "$SIGNING_FILE" --public-key "$ROM_PUBLIC_DER"
```

For a detached configuration add both `--overlay "$APPROVED_OVERLAY"` and
`--expected-sha256 "$APPROVED_SPKI_SHA256"` to the command. Use the approved
public inputs for the target image. The same receipt requirement applies when
the key is pinned in the repository.

The publisher verifies the previous signed catalog, reuses or publishes
content-addressed files and reads back the full bytes over public HTTPS,
including vendor assets. It signs the payload with RSA PKCS#1 v1.5 and SHA-256,
verifies it against the ROM key and finally writes the catalog using the
origin ETag as a precondition. Public readback confirms delivery.

An artifact failure leaves the existing catalog untouched. After a conflict,
timeout during the final write or failed catalog readback, inspect the origin
and public catalog before retrying. Never overwrite a corrupt immutable object
or reuse a revision with changed contents. A replacement requires a newly
tested release. Renew the 30-day catalog before expiry with the identical
approved candidate and a greater serial. Expiry blocks new installs and leaves
existing installations available offline.
