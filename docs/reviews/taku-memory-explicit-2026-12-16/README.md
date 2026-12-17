# Saved memory confirmation on Android

[PR #277](https://github.com/Taku-OS/taku-os/pull/277) · December 16, 2026

The released TakuAgent 0.5.55 (68) rendered three native choices in chat. UI Automator located the English labels and the test tapped their bounds with Android input. The same emulator retained each prior choice across all three turns.

| Chat tap | Broker receipt | Library after Memory restart | Trusted `explicitList` |
| --- | --- | --- | --- |
| [Cancel](cancel-chat.png) | `cancelled=true` | [0 rows, including tombstones](cancel-library.png) | 0 |
| [Save privately](private-chat.png) | `created=true`, revision 1, `allowUse=false` | [1 row, private](private-library.png) | 0 |
| [Save and allow use](shared-chat.png) | `created=true`, revision 1, `allowUse=true` | [2 rows, one shared](shared-library.png) | 1, only the new ID |

Capture, chat recording, general reads and analysis stayed off. [Receipts, rows, settings and visible IDs](results.json) were checked after each tap. The test compares the choice to the receipt and the SQLite rows independently, then opens the real library. All data is synthetic.

The trusted `explicitRevokeAll` call removed three grants with general history off (four entries retained) and two with it on (six retained). Both runs left zero grants. The test checked every body and revision, the GUI, a second call returning zero and unchanged switches. [Bulk operation results](bulk.json)

These results predate the follow-up that restricted manual API saves to private entries. The original bulk fixture seeded grants directly. New runs use the same chat confirmation taps for the additional grants.

## Test boundary

- The fixture supplies the current user message, thread metadata and a deterministic `memory_remember` tool request. The existing test model endpoint captures the real Broker reply. No model service or account is required.
- The installed Agent calls the installed Assistant's `AgentGatewayProvider.answer`. The production `NativeBridge` handles the pending question. Both saves require the Assistant's one-time voucher and its consumption through `TakuProxyRelay`. The test never sends an answer RPC, issues a voucher or replaces the verifier. The installed Memory provider makes the write.
- This covers the tap through the storage receipt. Live model selection of a quote, a final generated reply, hardware and full Taku ROM startup remain untested.

## Reproduction

Use a disposable, offline, rooted userdebug emulator with an empty Memory database, English UI, a working Assistant voucher socket, and no resident Broker. Build Memory and Assistant from this branch. Install Assistant, Memory and the matching platform-signed [Agent release](https://github.com/Taku-OS/taku-os/releases/tag/agent-ui-0.5.55-code68-1ef4278a). The Agent runs as an ordinary app, Assistant as system, and the standalone Broker fixture as root. The runtime requires system-owned `/data/local/agentos/runtime` with `tasks` and `sockets` directories. Run from the repository root with the SDK, JDK, Kotlin and `ANDROID_SERIAL` set.

```sh
bash system/assistant/tests/memory-chat-device/run.sh
```

The [driver](../../../system/assistant/tests/memory-chat-device/check.py) writes screenshots and receipts under `system/assistant/out/memory-chat`. The [turn fixture](../../../system/assistant/tests/memory-chat-device/MemoryChatTurn.java) is test-only. Shut down the read-only AVD to discard the test state.

This run used TakuDecisions on emulator-5594, Android 16 API 36 ARM64, Memory 0.18.0 and Assistant 20261207-assistant. Stock AOSP denied creation of the Taku account socket. On the offline read-only AVD, SELinux was temporarily permissive for socket startup, then restored to enforcing before the recorded run. All recorded taps and bulk calls ran in enforcing mode. This does not validate Taku ROM SELinux policy.

## Regression checks

- Isolated SQLite suite `explicit` passed 85 checks both with and without the encoder. It covers mixed grants from one utterance, retries, per-quote deletion, suppression of delayed capture, exact spacing on edit and bulk revocation.
- Default StoreTests passed 496 checks with the default build. The vector-enabled `hybrid` suite passed 13 checks.
- As an extra experiment, running the default suite against the vector-enabled test APK failed at `query escaping`. The same combination failed at that assertion on unmodified base `36a10c9`. The default suite expects no hits for that query while the vector index can return candidates.

## Manual-save follow-up on December 17

On a fresh Android 37 AVD with SELinux enforcing, the trusted shell's direct grant request returned `MEMORY_USER_CONFIRMATION_REQUIRED`. Neither the library nor the trusted list contained the rejected entry. A private save using the same operation ID then succeeded. With general reads both off and on, tapping Allow use in the library made the entry visible to the Agent. Calling `explicitRevokeAll` returned one, then zero. The library retained the private entry after restart and the switches stayed unchanged.

The explicit suite passed 87 checks with and without vectors. The default build passed 496 checks and the hybrid suite passed 13. The earlier three chat choices were reviewed from the recorded screenshots and receipts. The revised chat driver was syntax checked but was not rerun on this AVD.
