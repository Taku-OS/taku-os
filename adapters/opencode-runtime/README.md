# OpenCode ACP Runtime Adapter (Issue #231)

This adapter integrates **OpenCode** (`opencode acp`, Agent Client Protocol v1)
into Taku OS along the ACP provider path defined by
[the runtime contract](../runtime-contract.md) and
[the System AI data contract](../../docs/system-ai-data-contract.md#agent-acp-providers).

Pinned upstream: **OpenCode v2.5.1** (`anomalyco/opencode`, MIT),
`opencode-linux-arm64-musl.tar.gz`, SHA-256
`befa94dd732dbb13cfc10c01bb5c84cba25885ee82b4fa8edf656d6958ff96d7`
(see `runtime-manifest.json`; `bootstrap.sh` downloads and verifies it).

## Architecture & Boundary

- **Single scheduler**: Taku's existing `TaskBroker` remains the sole task
  scheduler and lifecycle authority. `opencode-acp-bridge.mjs` enforces one
  active turn at a time (`RUNTIME_BUSY` on concurrent turns) and never creates
  a second queue.
- **Real ACP wire shapes** (verified against the v2.5.1 binary on host):
  `initialize` with `clientCapabilities`, `session/new` with
  `{cwd, mcpServers}`, `session/prompt` with content blocks,
  `session/update` as `params.update.sessionUpdate`
  (`agent_message_chunk` text in `content.text`), permissions answered with
  `{outcome:{outcome:"selected",optionId}}`, stop via `session/cancel`.
- **Taku tools** reach OpenCode as **MCP servers** passed on `session/new`
  (the only tool channel ACP defines); the client observes `tool_call` /
  `tool_call_update` updates. There is no bespoke tool-call RPC.
- **ACP safety policy**: `acp-policy.mjs` mirrors `AgyAcpPolicy.java`
  (`taku-opencode`): `acp` keys limited to `binary` / `home` / `appDataDir` /
  `cwd` / `search` (no `env`, no `args`); `binary` under a system `bin` or
  `/data/local/agentos/acp/bin/`; `home` / `cwd` under
  `/data/local/agentos/magpie/` or `/data/local/agentos/acp/`;
  `redactSecrets()` strips credentials from stderr, deltas and errors.
- **Zero credentials**: neither this repository, the ROM image, nor Settings
  contains OpenCode sign-in state or API keys. The user signs in on-device
  (`opencode auth login`, auth method `opencode-login`) inside the private
  profile directory; the bridge spawns OpenCode with `HOME` and XDG dirs
  pinned to that profile and no inherited host environment.

## Android packaging caveat (unresolved, stated plainly)

The pinned ARM64 build is **dynamically linked against musl**
(interpreter `/lib/ld-musl-aarch64.so.1`, `NEEDED libstdc++.so.6`), which
Android does not ship — unlike the static musl Codex binary. `install.sh`
therefore requires an aarch64 musl loader + `libstdc++.so.6`, installs a
wrapper at the `acp.binary` path that launches through the loader, and gates
on an on-device `opencode --version`. Whether that pair runs OpenCode
correctly on a Taku emulator (SELinux, DNS, CA bundle) is **not yet
verified**; the alternative is an Android-targeted OpenCode build. The
executable is also large (~263 MB unpacked), which ROM packaging must budget.

## Runtime Contract Compliance Table

Host evidence: unit tests against a mock speaking the real v2.5.1 wire
shapes, plus a live host run of the real v2.5.1 binary through this bridge
(`initialize` and `session/new` pass; a prompt turn reached the provider and
returned a normalized `failed` terminal state on a provider free-usage 429 —
no signed-in provider was available on the test host). Device/emulator
recordings for Issue #231 are still pending, so nothing below claims them.

| Contract Item | Status | Notes |
| :--- | :--- | :--- |
| **Turns** | `partial` | Multi-turn `session/prompt` mapped to Taku `taskId`, single-turn guard; real binary session creation verified on host, signed-in turn pending device. |
| **Streaming** | `partial` | `agent_message_chunk` forwarded as sanitized `delta` events (mock-verified; live stream pending a signed-in provider). |
| **Taku tools and plugins** | `partial` | Via MCP servers on `session/new`; `tool_call` updates observed. No Taku MCP server is wired yet. |
| **Approvals** | `partial` | `session/request_permission` answered with ACP outcome objects for allow-once / reject; mock-verified, device UI pending. |
| **Stop** | `partial` | `stopTask()` sends `session/cancel`, resolves to terminal `cancelled`; mock-verified. |
| **Error states** | `pass` (host) | RPC errors, provider 429 and subprocess exit map to terminal `failed` with secrets redacted; verified against mock and the real binary. |
| **Runtime switcher** | `partial` | `RuntimeSwitcher` contract blocks switching while busy and preserves history/drafts; Assistant Settings + `settings`/`cmd` wiring not yet implemented (see below). |

## Java / Settings integration plan (minimal, not yet implemented)

1. `OpenCodeAcpPolicy.java` beside `AgyAcpPolicy.java`: provider id
   `taku-opencode`, system/data binary paths, profile home; reuse
   `AgyAcpPolicy.requireSafe` (already generic over ACP providers) for
   projection safety, and `ensure()` mirroring the JS `ensureOpencodeProvider`.
   OpenCode model ids contain `/` (`provider/model`), so model validation and
   the default pick need their own rule — do not reuse `validModel`.
2. Broker op `opencodeAcp` in `NativeBridge` mirroring `agyGemini`
   (`read` / `configure` / `use`), with `ModelConnection.busy()` gating the
   switch so history and drafts survive, exactly like model-connection
   switching today. Status/sign-in need a Magpie endpoint for generic ACP
   providers (today's `/_magpie/agy-acp/status` is agy-specific) or a direct
   `opencode acp` probe from the broker; that choice needs maintainer input.
3. Assistant Settings runtime selector next to Model connection, listing
   installed runtimes, plus the same choice through the agent `settings`/`cmd`
   entry point (Agent Parity), both writing the same authoritative value.
4. Host tests beside `AgyAcpPolicyTest` in `test-system-ai-host.sh`.

## License

- Upstream OpenCode is **MIT**-licensed, compatible with Taku OS's Apache-2.0
  repository and with redistributing the pinned binary in a device image,
  provided the MIT notice ships with it.
- This adapter code is **Apache-2.0**.

## Host Verification

```sh
node --test tests/opencode-runtime.test.mjs
npm test
npm run check
npm run check:structure
bash adapters/opencode-runtime/bootstrap.sh   # downloads + verifies the pinned archive
```

## On-Device / ARM64 Emulator Runbook (Issue #231 evidence)

1. `bash adapters/opencode-runtime/bootstrap.sh`, extract `opencode` into
   `adapters/opencode-runtime/downloads/`, and place an aarch64 musl loader
   (`ld-musl-aarch64.so.1`) and `libstdc++.so.6` beside it.
2. `TAKU_SERIAL=<serial> bash adapters/opencode-runtime/install.sh`
   (fails closed unless `opencode --version` runs on the device).
3. Sign in on-device (never copy host credentials), then record uncut, on
   both Codex and OpenCode: (A) a Taku-tool task, (B) an approval-gated task,
   (C) a task stopped midway, plus a Codex ↔ OpenCode switch preserving
   history and draft. Log Taku build, device, OpenCode version, model and
   per-task time; 3 runs each, at least 2 passing.
