# Local socket security

All six Java/Kotlin `LocalServerSocket` construction sites derive caller identity
from `LocalSocket.getPeerCredentials()` (Linux `SO_PEERCRED`), never a UID or package
name in request JSON. Display (`taku-mirror`) and token relay (`taku-account-token`)
bind filesystem sockets under `/data/local/agentos/runtime/sockets/`, and the Audio
CLI (`AudioSocket.kt`) was migrated off `LocalServerSocket` to a Binder-transferred
`ParcelFileDescriptor.createSocketPair()` gated by `Binder.getCallingUid()`. Abstract
socket names are not authorization. SELinux further restricts reachability; these gates
still apply when a connection succeeds.

| Endpoint | Allowed caller | Rejection | Host coverage |
| --- | --- | --- | --- |
| Display, `taku-mirror` and slot-specific sockets | Root (0), system (1000), shell (2000) | Closes before reading the command. | `python3 -B tests/local-socket-policy.test.py` |
| Audio, `taku-audio-engine` | Root (0), shell (2000) | Closes before attaching the audio CLI or reading commands. System UID is denied. | `python3 -B tests/local-socket-policy.test.py` |
| Plugins, default `taku-godmode` | Root (0), system (1000), shell (2000). An app UID (10000 or above) requires the permission provider to allow `taku.root`. | Returns JSON `PERMISSION_DENIED` before reading the request. Provider failures deny access. | `python3 -B tests/local-socket-policy.test.py` |
| Broker, `taku-agent-native` | Root (0) and system (1000) pass the socket gate. Shell (2000) and callers granted root socket access by the permission policy can use the plugin request subset. Individual operations may add further checks. | Reads and parses the request before authorization. Denied requests close without dispatch. Reads exceeding 2,000,000 bytes fail before JSON parsing or authorization and the socket closes. | `bash system/assistant/test-native-routing-host.sh` (`NativeBridgeSocketTest`) |
| Account snapshot, `taku-agent-account` | UID 0, 1000 only | Closes before reading the RAM snapshot or opening output. Never reads a request. | `bash system/assistant/test-local-sockets-host.sh` |
| Audio configuration, `taku-audio-config` | Peer UID must resolve to exactly one package, `org.agentos.audio`, whose UID signature matches UID 1000 | Closes before request reads, subscriptions, settings or credential access. Package/signature lookup errors deny access. | `bash system/assistant/test-local-sockets-host.sh` |
| Account token relay, `taku-account-token` | UID 0, 1000 only | Closes before reading JSON or consulting the auth manager. Only short-lived access tokens leave Assistant; refresh tokens and Keystore ciphertext stay there. | `bash system/assistant/test-local-sockets-host.sh` |

The narrower account and audio-configuration gates are intentional internal service
boundaries. A `taku.root` grant does not bypass them; shell access is preserved only
where it was already allowed. Audio configuration has no blanket root/system/shell
bypass: it requires both the exact package and platform signature, and rejects
shared UIDs with multiple packages.

Plugins checks `content://org.agentos.assistant.permissions` using method `check`
with `{"uid":<peer UID>,"scope":"taku.root"}`. Broker uses
`AppPermissionPolicy.isRootSocketAllowed`. The policy defaults to `deny` and fails
closed on unreadable/corrupt state. Auto mode cannot grant root; manual grants and
YOLO with explicit `allowRootInYolo` retain their existing behavior.
The provider also trusts the platform-signed `org.taku.plugins.ui` for `taku.root`;
other platform-signed apps do not get that root exception.

The Broker recognizes `pluginCatalogAdd`, the plugin and MCP RPCs enumerated in
`NativeBridge.pluginClient`, and boolean `upsert` writes to a plugin's `enabled` key.
The Broker socket has a 45-second per-read timeout.
Token relay limits requests to 4096 bytes with a 40-second timeout; Audio
configuration limits a line to 16384 bytes with a 5-second timeout. Account snapshots
use 2 seconds.

## Source and regression inventory

| Production construction site | Executable regression |
| --- | --- |
| `system/display/src/org/agentos/lab/VirtualDisplayHost.java` | `tests/local-socket-policy.test.py` |
| `system/plugins/android/org/taku/plugins/host/AndroidServer.java` | `tests/local-socket-policy.test.py` |
| `system/assistant/broker/org/agentos/lab/NativeBridge.java` | `system/assistant/tests/native-routing/org/agentos/lab/NativeBridgeSocketTest.java` |
| `system/assistant/broker/org/agentos/lab/AccountBridge.java` | `system/assistant/tests/local-sockets/org/agentos/lab/AccountBridgeSocketTest.java` |
| `system/assistant/broker/org/agentos/lab/AudioConfigBridge.java` | `system/assistant/tests/local-sockets/org/agentos/lab/AudioConfigBridgeSocketTest.java` |
| `system/assistant/src/org/agentos/assistant/TakuAccountTokenServer.java` | `system/assistant/tests/local-sockets/org/agentos/assistant/AccountTokenSocketTest.java` |

`AudioSocket.kt` (`system/audio-engine/src/org/agentos/audio/AudioSocket.kt`) no longer
constructs a `LocalServerSocket`; `tests/local-socket-policy.test.py` verifies both the
absence of an abstract socket and the Binder `openFile(/cli/attach, rw)` UID gate.

`PhoneGestures.java`, named in the Phase 0 engineering appendix, is a display-socket
client and has no `LocalServerSocket` in this revision. The guard will require a new
entry and regression if one is added there or elsewhere.

## Run the checks

```sh
python3 -B tests/local-socket-inventory.test.py
python3 -B tests/local-socket-policy.test.py
bash system/assistant/test-local-sockets-host.sh
bash system/assistant/test-native-routing-host.sh
bash system/assistant/test-system-ai-host.sh
```

The inventory guard also runs in `npm run verify`. It scans tracked and unignored
new Java/Kotlin files across the repository, checks construction counts (including
extra sites in an existing file, fully qualified names and Kotlin import aliases),
and requires each entry's source and test in this document. Comments and string
literals are ignored. Only the explicit in-memory test server is exempted; the
listener test is registered as a reference with zero constructions. Reflection or
native Unix socket creation is outside this static Java/Kotlin inventory.

The CI `local-sockets` job runs all five commands with JDK 17, SDK 36/build-tools
36.0.0 and Kotlin 2.3.20. The three newly covered servers compile unchanged against
observable host transport, PackageManager and service doubles. Tests check UID
denials, forged payload identity, missing/failed peer credentials, no unauthorized
reads/writes/token refresh, closure, and successful authorized operations. Audio
configuration also tests wrong packages, shared UIDs, signature mismatches and
PackageManager failures. Display/Plugins predicates and the Audio CLI condition
are compiled from source; Broker uses its real request reader and gate. The
permission-policy suite covers default deny, manual grants, auto restrictions,
YOLO's root flag and corrupt-state denial.

These are host regressions, not device evidence: they do not exercise kernel
`SO_PEERCRED`, Binder/PackageManager, SELinux or a live permission-provider process.
