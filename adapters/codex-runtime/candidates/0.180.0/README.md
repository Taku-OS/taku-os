# Codex 0.180.0 candidate

These files are build and test inputs for the independent runtime channel.
The factory Codex version, the release signing key and the live channel remain
unchanged. The two patches apply to the official `rust-v0.180.0` source archive.
The transaction engine is shared with the
[existing adapter](../../plugin-transaction/transaction.rs).

## Prepare and build

Run from this directory with Python 3.12+, Git, curl and a native Linux Docker
builder. Choose a fresh path outside the source checkout. The final checks
execute Linux ARM64 binaries, so use an ARM64 host for native validation.

```sh
./build-source-experiment.sh "$HOME/taku-codex-0.180.0"
```

To check patches and downloads separately, use another fresh directory.

```sh
python3 -B prepare.py "$HOME/taku-codex-input-check" aarch64
../../plugin-transaction/test-host.sh
```

For either preparation or build command, append `--cache /path/to/artifacts` to reuse a complete
set of downloaded inputs. Each file is verified before use. The container
also needs network access for the toolchain, Debian and Cargo dependencies.
The default of one Cargo job limits peak memory when compiling Codex Core
and App Server. The release build uses optimization level 2 and disables LTO.
Only the terminal UI crate uses level 0 to fit a small Docker builder. Larger
builders can set `TAKU_CODEX_BUILD_CPUS`,
`TAKU_CODEX_BUILD_MEMORY` and `TAKU_CODEX_BUILD_JOBS`.

The build pins revision `cc8ab2ea5654c15673ca3095fee461c88429a0c3`,
normalizes the release tag's workspace versions in the temporary Cargo lock,
and checks both lock hashes. It uses Rust 1.99.1, Zig 0.14.0 and the V8
152.2.0 ARM64 musl archive and bindings verified against the upstream
manifest. The V8 Git dependency resolves to its exact locked commit with
the prebuilt library. No Chromium checkout is needed.

## Verify and promote

The build produces `out/codex-aarch64-unknown-linux-musl` and
`out/codex-code-mode-host`. It checks the ELF architecture and static
linkage. The [smoke test](smoke.py) starts the real app-server in an isolated
home and exercises plugin installation, upgrade, rollback, pin persistence
after restart and explicit reinstallation against the
[local fixture](../../../../examples/codex-plugin-lifecycle/README.md).
It does not read a user account or connect to a phone.

Keep the source archive, paired host archive, license evidence and hashes
with the QA materials. Follow the [runtime release procedure](../../../../docs/runtime/release.md)
for packaging and device acceptance. A successful host build does not
authorize a production release.

The test also sends a turn to a loopback Responses endpoint and checks that
retired Panel tools disappear while other similarly named tools remain.
Explicit Linux sandbox execution needs a compatible bubblewrap installation
and kernel namespace support. The build retains its matching `bwrap` under
`source/codex-rs/target/aarch64-unknown-linux-musl/release/`. The current
two-file channel carries only Codex and its code-mode host. Confirm sandbox
availability on each target before relying on sandboxed shell operations.
