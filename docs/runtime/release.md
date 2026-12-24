# ARM64 runtime release procedure

[Upstream checks](upstream.md) identify candidates. The [publisher](../../scripts/runtime_release.py)
operates on reviewed, locked Taku artifacts. Each run replaces one profile in the
signed catalog. The other profiles keep their own binaries, dependency versions
and revisions. No ROM build or device credentials are involved in promotion.

## Configure the first compatible ROM

Before building an image that accepts updates, provision a dedicated RSA signing
key of at least 2048 bits in the protected release environment. Set `publicKey`
in [runtime-channel.json](../../adapters/multi-runtime/runtime-channel.json) to
the single-line Base64 encoding of the **public** SubjectPublicKeyInfo DER.
Retain that DER as a release input. Keep the private key outside source control,
build inputs, devices and CI logs. An empty pin disables downloads through this
channel. Existing ROM-pinned installation still works. Changing this trust
anchor requires a compatible system image.

Keep `versions` synchronized with the preinstalled and on-demand pins in the
[asset lock](../../image/runtime-assets.lock.json) and [npm lock](../../adapters/multi-runtime/package-lock.json).
The release test checks both. A device continues to use its original ROM
baseline until it accepts a newer signed runtime.

## Prepare one candidate

Use an isolated, trusted checkout of the reviewed adaptation, Python 3.10+
and OpenSSL. Start with a clean staging directory. Fetch the pinned inputs
for the desired profile. For example, to stage Codex, run the following.

```sh
python3 -B scripts/prepare-image-assets.py \
  --asset adapters/codex-runtime/downloads/codex.tar.gz \
  --asset adapters/codex-runtime/downloads/code-mode-host.tar.gz
python3 -B scripts/runtime_release.py plan --id codex --revision 12 \
  --required-rom "$TESTED_ROM" > "$QA/plan.json"
```

Codex requires the patched Taku archive, its source and patch hashes and the
matching upstream code-mode host. For Claude Code and DSH, fetch the
`adapters/multi-runtime/downloads/` assets in the lock and run
`python3 -B adapters/multi-runtime/prepare-rom.py` with npm available.
This prepares the frozen ACP dependency graph, Node, the modules archive
and the verified tree. Use `--id claude` or `--id dsh`. The Claude executable
stays at the vendor URL. The release includes the required ROM loader,
library and native addon **hashes**. Changed native code needs a matching ROM.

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
python3 -B scripts/runtime_release.py preview --id codex --revision 12 \
  --required-rom "$TESTED_ROM" --directory "$QA/preview" > "$QA/preview-plan.json"
cmp "$QA/plan.json" "$QA/preview-plan.json"
```

The preview creates a disposable key, exports only `qa-public.der`, signs
`runtimes/stable-v1.json` and copies the immutable, redistributable files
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
python3 -B scripts/runtime_release.py publish --id codex --revision 12 \
  --required-rom "$TESTED_ROM" --serial "$CHANNEL_SERIAL" \
  --evidence "$QA/report.json" --private-key "$SIGNING_FILE" --public-key "$ROM_PUBLIC_DER"
```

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
