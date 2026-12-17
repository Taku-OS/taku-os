# Getting help

Use the [public documentation](https://docs.taku.ai/) for installation, Agent, plugin, and troubleshooting guides.

## Product ownership and issue routing

This repository covers **Taku OS** (the Android system components, on-device agent UI, SDK, plugin host, and ROM/emulator tooling). Route questions and bug reports to the owning surface so they reach the right maintainers directly:

| Product surface | Where to report / get help | Public test or contract entry |
| --- | --- | --- |
| **Taku OS (Android ROM, emulator, SDK, Agent UI, God Mode plugins)** | [Taku-OS/taku-os Issues](https://github.com/Taku-OS/taku-os/issues) · [Discussions](https://github.com/Taku-OS/taku-os/discussions) | `npm run verify` · [`docs/first-change.md`](docs/first-change.md) |
| **Community Skill / MCP plugins (`.codex-plugin`)** | [Taku-OS/taku-os-plugins Issues](https://github.com/Taku-OS/taku-os-plugins/issues) | [First plugin guide](https://docs.taku.ai/os/extensions/first-plugin/) |
| **Taku Publisher & Taku Sites CLI** | [Taku-OS/taku-publisher Issues](https://github.com/Taku-OS/taku-publisher/issues) | [Publisher docs](https://docs.taku.ai/publisher/) |
| **Developer documentation (`docs.taku.ai`)** | Page feedback form on [docs.taku.ai](https://docs.taku.ai/) | — |
| **Taku for Mac, hosted Marketplace & accounts** | In-app Feedback (`Help → Feedback`) or [Discord](https://discord.gg/NYK47Ngucm) | Maintained separately outside this repository |

## What to include in a bug report

Include the product version, full build number, device model, reproduction steps, expected and actual behavior, and minimal redacted logs. For download or upgrade issues, include both the source and target builds. Do not submit accounts, conversations, private keys, complete userdata images, or raw sensitive logs.

Report vulnerabilities through the private route in [SECURITY.md](SECURITY.md). Taku OS is a development preview; the [latest release manifest](docs/releases/latest.json) defines supported devices and tested scope.
