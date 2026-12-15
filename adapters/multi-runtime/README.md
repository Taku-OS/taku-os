# Multi-runtime device adapter (Claude Code & DSH)

Downloads and installs prebuilt ARM64 (`linux-arm64-musl`) runtime binaries and
ACP adapters for **Claude Code** (`claude-acp`) and **DeepSeek Harness**
(`dsh-acp`) onto a Taku OS development device or emulator — **no source
compilation required**.

Prebuilt binaries are never committed to git; `downloads/` is gitignored and
verified by SHA-256 during bootstrap. Credentials and user accounts are never
packaged or copied by these scripts.

## Usage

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
