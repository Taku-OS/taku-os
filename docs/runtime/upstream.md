# Tracking upstream runtimes (TAKU-597)

The [workflow template](runtime-upstream.yml.example) is inactive. A maintainer
with workflow permissions can review it, copy it to
`.github/workflows/runtime-upstream.yml` and merge that change on `main`.
Then run **Runtime upstream preflight** once from Actions to verify delivery.
The schedule checks the default branch at 00:17 UTC daily. The job uses
read-only repository access and no signing credentials.
The run summary contains the version table and blockers. Download the JSON
report and regression logs from that run's artifacts within 30 days.

For a local check, run from the repository root with Python 3.10+, Git and OpenSSL.

```sh
python3 -B tests/runtime-upstream.test.py
python3 -B scripts/runtime_upstream.py --output /tmp/runtime-report.json
```

The report separates the ROM pin, the independently published signed version
and upstream. The `current`, `new` and `older` statuses compare upstream to
the signed version if present, falling back to the ROM pin for each missing
runtime. A phone can be running an earlier revision. Host libraries always
use the ROM pin. For Claude Code and DSH, the signed package graph includes
the adapter, SDK and Node versions. Node appears twice when the two profiles
have different baselines.

The default check reads the [ROM public key](../../adapters/multi-runtime/runtime-channel.json).
An empty key displays **unconfigured** and permits ROM-only checks. Once
pinned, the job reads only the [stable v2 catalog](https://nightly.taku.ai/runtimes/stable-v2.json)
without following redirects. It verifies the signature, schema, expiry and
release layout. A rejected catalog blocks the check. Diagnostic ROM comparisons
still run and never count the rejected versions as published.

To inspect a local QA channel, provide both a signed catalog and its matching
DER public key. The report labels these results **local QA**. The command
leaves the ROM key and remote channel untouched.

```sh
python3 -B scripts/runtime_upstream.py \
  --channel /path/to/signed.json --public-key /path/to/qa-public.der \
  --output /tmp/runtime-qa-report.json
```

A nonzero exit indicates incomplete checks or blocked candidates. Unrelated
sources are still inspected. Version drift triggers the host regression suite
even when another candidate fails. A successful check means the preliminary
checks passed. It never approves, publishes or installs a release.

## Respond to drift

1. Start the adaptation from the exact run commit. Attach the report and run
   URL to the tracking issue. Compare the [asset pins](../../image/runtime-assets.lock.json)
   and [adapter graph](../../adapters/multi-runtime/package-lock.json) with the
   proposed versions. The baseline is source control. A deployed phone can be
   running a different release. Keep the working release when a check fails.
2. For [Codex](https://registry.npmjs.org/@openai/codex/latest), the job tries the
   plugin transaction patch and panel retirement patch in build order against
   the corresponding upstream Rust tag. It checks the matching ARM64 musl
   code-mode host. Port both patches, re-pin the source commit, Cargo lock,
   toolchain and source inputs, then rebuild the Taku executable. Run the
   plugin transaction tests and app-server handshake on a dedicated ARM64 test device.
   Never substitute the generic npm executable.
3. For [Claude Code](https://downloads.claude.ai/claude-code-releases/latest),
   inspect the vendor's ARM64 musl manifest, adapter and its exact Claude SDK
   and ACP SDK versions. Verify the executable against the vendor digest. Keep
   the vendor download URL. For [DSH](https://registry.npmjs.org/@deepseek-ai/dsh/latest),
   follow the top-level distribution's exact ACP app, adapter and nested SDK
   versions. Child `latest` tags can be older. Recheck Android session creation
   and migration in the compatibility shim.
4. For [OpenCode](https://api.github.com/repos/anomalyco/opencode/releases/latest),
   the job requires a stable `vX.Y.Z` release from `anomalyco/opencode` and
   exactly one uploaded `opencode-linux-arm64-musl.tar.gz`. It checks the
   release and asset URLs, streams the archive, and verifies its length and
   SHA-256 against GitHub metadata. Replacing the pinned archive under the
   same version blocks the check. Verify the extracted executable on ARM64
   and test ACP sessions, permissions and tools before promotion.
5. Update both npm inputs together. Check the proposed npm tarball integrity
   and entry points, then run a frozen install with scripts disabled. Inspect
   the full dependency and license diff. Rebuild the [ARM64 profile](../../adapters/multi-runtime/README.md).
   The job follows the pinned Node major and Alpine branch. Verify the Node
   musl build digest independently. Changes to the loader, native add-ons,
   system libraries, permissions or broker protocol require a compatible ROM.
6. Run both preinstalled and on-demand profiles, verify real process versions,
   active tasks, history, authentication, tools and rollback. Record the exact
   tested inputs. The host tests cover the checked-in implementation and do
   not run unreviewed upstream code. An HTTP size probe is only an availability
   check. Use [release procedure](release.md) for a tested,
   reviewed package. Verify the immutable public bytes before exposing a signed
   channel update. Never use the upstream report as a phone update manifest.
