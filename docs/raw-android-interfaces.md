# Raw Android interface inventory

The canonical English reference for raw Android interface declarations, caller qualifications, shell commands, and reproducible extraction lives in [`raw-android-interfaces.en.md`](raw-android-interfaces.en.md).

- Machine-readable inventory: `spec/raw-android-interfaces.json.gz`
- Extractor script: `scripts/collect_raw_android_interfaces.py`
- Integrity test: `npm run check:raw-interfaces` (`tests/raw-android-inventory.test.py`)
- Online capability map & reference: [capability overview](https://docs.taku.ai/os/capabilities/overview/), [API reference](https://docs.taku.ai/os/reference/), [permission layers](https://docs.taku.ai/os/security/permissions/), [system shell](https://docs.taku.ai/os/tools/system-shell/), [extension contract](https://docs.taku.ai/os/extensions/contract/), [evolution during use](https://docs.taku.ai/os/extensions/self-extension/)
- Current ROM and component verification status: [current status](current-status.md)
