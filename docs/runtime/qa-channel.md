# Local runtime channel QA

Use this fixture to check the [runtime update flow](updates.md) before publication.
It signs a temporary schema 2 catalog, serves the verified files over loopback HTTPS
and generates a source overlay for an isolated development build. It never publishes,
deploys to a device, changes a checkout or reads production signing credentials.

## Prepare a session

Use Python 3.10+, OpenSSL or LibreSSL, and a private scratch directory on macOS or
Linux. No additional Python packages are needed. Start in the repository root.
Prepare the external, reviewed candidate directories described in
[the release procedure](release.md). Each needs a `runtime.lock.json` and the
corresponding local inputs. A remote URL alone is insufficient.

For a local Codex build with no published archive, the main archive URL in its QA
lock may be `local-build:codex-0.180.0-panel-arm64.tar.gz`, using the actual version.
The source hashes, executable pin, matching upstream companion lock, and both
archives remain required. The production publisher rejects this local source.

Set `CANDIDATE` to one such directory. Repeat `--candidate` once per other runtime
to test Codex, Claude Code, DSH and OpenCode together. Use a revision greater than
the latest installed or quarantined revision and a version newer than the ROM pin.
Choose an unused port before building.

```sh
QA="$(mktemp -d)/session"
python3 -B scripts/runtime-qa/qa.py prepare \
  --out "$QA" --candidate "$CANDIDATE" --revision 2 --port 45297
python3 -B scripts/runtime-qa/qa.py serve "$QA"
```

The destination must be new and outside the checkout and all candidates. The tool
copies candidate inputs for extraction and verifies them with the repository's
[release checks](../../scripts/runtime_release.py). The signing key is discarded
after signing. The session contains the signed manifest, hashed objects, public key,
two-day TLS certificate and a private TLS key restricted to the session owner.
The catalog expires after 24 hours. Keep the entire session private.

## Verify transport and installation

While serving in normal mode, run a full readback from a second shell.
The command checks the pinned loopback certificate, exact prepared catalog,
signature, expiry and the size and digest of every distinct served object.
It streams downloads without installing them. Only a complete pass prints
a QA report. Keep this report with the device evidence. It grants no release
approval and says nothing about public availability.

```sh
python3 -B scripts/runtime-qa/qa.py readback "$QA"
```

For a device test, build from a **disposable copy** of the same source revision.
Layer only the files in `$QA/overlay/` at their relative paths in that copy.
The overlay contains a test public channel configuration, a per-session Kotlin
transport with an embedded TLS certificate, and the three matching call sites.
Rebuild both the broker and ACP host in the disposable build. Keep normal ROM
dependencies and installed runtime versions aligned with its factory pins.
Never copy this overlay into a production build or commit it.

Connect the test device's loopback port to the same port on the host through your
existing development tunnel. The tool does not configure the tunnel. The transport
only accepts the canonical upstream URLs, preserves their paths and sends requests
directly to IPv4 loopback with no redirects or proxy. It checks TLS identity and
the pinned certificate. The existing catalog signature, digest, ABI, module tree,
preflight, idle activation and rollback checks still run. The server exposes only
the catalog and assets in that catalog. Install on-demand runtimes before this
test if the initial ROM download pins differ from the candidate files.

In Settings, open Agent and check for updates. Compare the offered version, size
and errors with the [broker commands](updates.md). Start an update during a task
and check that activation waits for idle. Verify the active version after restart.
Use a fresh test profile for a new session so prior catalog serials and installed
revisions cannot mask results.

## Failures and cleanup

Stop the foreground server with Ctrl+C and restart it with the same session.
The following modes leave all files and signatures on disk untouched.

| `serve` option | Expected observation |
| --- | --- |
| `--mode bad-signature` | The client rejects the catalog before downloading assets. |
| `--mode unavailable` | Requests return HTTP 503. |
| `--mode slow` | Transfers are limited to about 2 MiB/s for inspecting progress. |
| `--mode drop` | The server closes asset responses early. |
| `--mode corrupt` | The asset digest check fails. |
| `--mode normal` | The original signed catalog and files are served again. |

The server supports HEAD and single byte ranges for initial downloads. Runtime
slot updates restart a failed transfer from zero. Validation here covers the
local delivery path. It does not establish public CDN availability, provider
authentication, device deployment or release readiness. Run the host tests with
`python3 -B tests/runtime-qa.test.py`. At the end, stop the server, close the
development tunnel, restore the ordinary build and discard the private session.

## Codex shell diagnostic

Connect one physical ARM64 test phone with non-root USB debugging and enforcing
SELinux. Use the local output directory of a recorded Taku Codex build.

```sh
python3 -B scripts/runtime-qa/codex_device.py --version 0.180.0 --candidate-dir "$CANDIDATE"
```

The probe verifies the CLI and code-mode host against the repository build
record before execution. It uses a fresh home, disables command networking,
and sends two read-only requests to the isolated app-server. An ordinary
write in the same empty working directory establishes the control. The
first sandboxed command must return 42. The second must start, receive an
explicit denial for the test file and leave it absent. Exit 2 means the
sandbox controls failed. Exit 1 indicates a setup or transport error.
An interrupted USB session can leave a `/data/local/tmp/codex-qa.*`
directory on the test device. Inspect only that run's directory.

The report distinguishes unknown kernel options from disabled ones.
The Linux backend in the recorded 0.180.0 build requests a user namespace.
If the kernel has no user namespaces, installing the helper alone cannot
provide that isolation. Keep the version held for a compatible image or
a separately reviewed Android sandbox. Do not disable platform protections.
Even a successful shell probe cannot sign off production worker checks.
See the [release criteria](release.md).
