# Host plugins: JVM and Android development paths

The JVM and Android hosts share one manager, registry and protocol. The Android host, management page and DEX samples are available from source and component builds. Commands, paths and identifiers for host plugins use the name `godmode`.

## Choosing an extension track

Taku OS has three separate extension tracks. Their formats and registries are distinct—do not mix them.

| Track | Manifest / registry | Where it runs | Entry point & docs |
| --- | --- | --- | --- |
| **SDK extensions** | `spec/extensions.json`, `examples/extensions/` | Local CLI process calling `taku/0.1` SDK methods | `node sdk/cli/taku.mjs extension <id>` ([developer loop](../developer-loop.md)) |
| **Codex Skill / MCP plugins** | `.codex-plugin/plugin.json` | Codex marketplace & agent runtime via `taku-plugin` RPC | [First-plugin tutorial](https://docs.taku.ai/os/extensions/first-plugin/) |
| **System / God Mode host plugins** | `manifest.json` (`manifest-v1.schema.json`), `examples/godmode/` | `taku_godmode` JVM or Android host service (Java/DEX or stdio MCP providers) | `taku-plugin godmode ...` (this document) |

## Run on a development machine

You need JDK 17 and Python 3. In the JVM sample packages, `plugin.dex` is actually a Java jar, **not Android dex**. Use an empty temporary directory, not the data directory of a device you use every day:

```sh
export JAVA_HOME=/path/to/jdk17
export TAKU_GODMODE_HOST_JAR=/tmp/taku-godmode-build/taku-godmode-host.jar
export TAKU_GODMODE_SOCKET=/tmp/taku-godmode.sock
bash system/plugins/build-host.sh /tmp/taku-godmode-build
"$JAVA_HOME/bin/java" -cp "$TAKU_GODMODE_HOST_JAR" org.taku.plugins.host.Server /tmp/taku-godmode-state "$TAKU_GODMODE_SOCKET" &
system/plugins/taku-plugin godmode install /tmp/taku-godmode-build/examples/settings-page
system/plugins/taku-plugin godmode list
system/plugins/taku-plugin godmode show org.example.settings
system/plugins/taku-plugin godmode disable org.example.settings
system/plugins/taku-plugin godmode enable org.example.settings
system/plugins/taku-plugin godmode reload org.example.settings
system/plugins/taku-plugin godmode remove org.example.settings
system/plugins/taku-plugin godmode shutdown
```

### Runtime model & package behavior

- **Single-process lock:** The service holds the manager file lock in a single process, and a second instance cannot operate on the same root. `shutdown` is a command for the JVM development service. After an abnormal exit the socket path may remain; confirm the service has exited before deleting that socket by hand, and never delete a path in use.
- **No plugin sandbox:** Calls are synchronous and plugin code runs inside the service process with no sandbox. Run only trusted plugins. Any plugin can read or change data the service process can reach, and can block the whole service.
- **Install & inspection:** `install PATH` accepts a directory or zip containing `manifest.json` and the entry file (an extra top-level directory inside the zip is not supported). A first install is enabled by default, and versions can only go up; installing the same version returns `ALREADY_INSTALLED`.
- **State visibility:** `list` gives a manifest summary, enabled flag, actual state and errors. `show ID` gives the full manifest and the UI, settings and capabilities registered by the running instance. Setting values exist only in the running instance and do not persist across stop and start. UI registration stores only the title, and there is no renderer yet.

## Authoritative state and failures

### Storage layout & transactions

`ROOT/registry.json` is this manager's only persistent index and enable state. `ROOT/installed/<generation>` holds immutable package generations, `staging` is for transactions and `runtime` keeps load snapshots. Install first copies or unpacks to staging, validates, publishes the new generation with an atomic rename on the same filesystem, then atomically replaces the registry. Startup cleans up unreferenced generations and leftover staging. File locks and synchronous operations prevent concurrent manager or request conflicts. The JSON registry is not a cross-filesystem transaction and does not guarantee directory entries are flushed on sudden power loss.

### Class loading, reload & rollback

Enabling a plugin creates a new instance with its own loader: `URLClassLoader` on the JVM and `DexClassLoader` on Android. Raw dex is wrapped in a jar containing `classes.dex`. Reload saves the old runtime snapshot, stops and closes the old instance, then builds a new loader from the installed files and runs load and start. If the new instance fails, it tries to restore from the snapshot and saves the error in the record. If an upgrade fails to start, it tries to restore the previous generation. A plugin's external side effects cannot be rolled back, and if its stop or restore callback fails, manual inspection may be needed. Disabling clears runtime registration, and restarting the service reloads according to the persisted enable state.

### CLI output & error codes

The CLI outputs one line of JSON and exits `0` on success and `1` on failure. `error.code` values include `USAGE`, `SERVICE_UNAVAILABLE`, `NOT_FOUND`, `ALREADY_INSTALLED`, `VERSION_DOWNGRADE`, `HOST_VERSION`, `INVALID_PACKAGE`, `INVALID_MANIFEST`, `LOAD_FAILED`, `STOP_FAILED`, `DISABLED`, `RELOAD_FAILED`, `LOCKED`, `CORRUPT_REGISTRY`, `PERMISSION_DENIED`, `STARTING` and `INTERNAL`. Startup errors such as `LOCKED` are reported on the service's stderr. `remove` still deletes the record if a callback or garbage cleanup fails, and returns a `warning`. The plugin's external side effects may remain. Do not blindly repeat a change after a failure: check the state with `show` first, and keep a backup of the root directory for recovery.

## Writing and testing plugins

Manifest v1 is in `manifest-v1.schema.json`. Eight examples live in `examples/godmode/`:

- **3 JVM / Android DEX host examples** (built by `system/plugins/build-host.sh` for JVM and `system/plugins/build-android.sh` for Android DEX): `status-bar`, `settings-page` and `launcher-grid`.
- **5 `tool-provider` (MCP + Skill) examples:** `hello-world`, `tool-provider`, `rea-provider`, `wechat-monitor` and `focus-mode`.

`capabilities` is metadata for discovery and orchestration, not a permission list that refuses undeclared capabilities. `minHostVersion` is compared with `1.0.0` in this JVM manager. For Java/DEX plugins, the entry class implements `TakuPlugin`: `onLoad` receives the context, `onStart` registers and `onStop` unregisters. The `status-bar` example only registers a capability, and `settings-page` and `launcher-grid` only register entries—none of them change real system UI.

```sh
node sdk/plugins/validate.mjs examples/godmode/status-bar/manifest.json
node --test tests/godmode-manifest.test.mjs
JAVA_HOME=/path/to/jdk17 bash system/plugins/test.sh
JAVA_HOME=/path/to/jdk17 bash system/plugins/test-host.sh
```

The JVM manager does not run Android DEX. Reload in Android `DexPluginLoader` stops the instance, closes a `Closeable` classloader and rebuilds it. Used on its own it has no version snapshot rollback; the manager handles snapshots.

## Real limits of Android, hooks and root

### Build and init service

`bash system/plugins/build-android.sh /tmp/taku-godmode-android-out` needs Android SDK 36 with build-tools 36 and JDK 17. It produces the host jar, a development-signed management APK and the three DEX host examples (`status-bar`, `settings-page`, `launcher-grid`). The ROM configuration installs the root `taku_godmode` init service, the SDK and the `TakuGodMode` page on debug images. The service starts after boot, is restarted by init when it exits, and holds `/data/local/agentos/godmode/registry.json` and the abstract LocalSocket `\0taku-godmode`. An abstract socket disappears with its process, so there is no file to delete. All page actions and `taku-plugin godmode` reach the same socket and manager. You can open the management page with `am start -n org.taku.plugins.ui/.PluginActivity`.

### Socket access control and trust boundary

`AndroidServer` binds `\0taku-godmode` before loading plugins (returning `STARTING` while loading) and enforces peer-UID access control on every accepted connection using kernel credentials (`socket.getPeerCredentials().getUid()`):

- **Direct access (`UID 0 / 1000 / 2000`):** Root, `system` and ADB `shell` callers are authorized directly and served by a dedicated `godmode-trusted` worker pool.
- **Third-party Android apps (`UID >= 10000`):** Queried fail-closed against the central App Permission Center (`content://org.agentos.assistant.permissions`, method `check`, scope `taku.root`, default mode `deny`) with a 5-second query deadline and 5-second denial cache. Any denial, timeout or query error rejects the request with `PERMISSION_DENIED` before any request is read or dispatched.
- **No plugin sandbox:** Once a caller is authorized or a plugin is loaded, the service runs in the root/`su` domain with no per-plugin capability allowlist and no separate process sandbox. Loaded plugins and spawned providers can execute arbitrary code with the service's privileges. See [the complete socket audit and regression commands](../local-socket-security.md).

The `su` domain is a development image configuration, not a hardened production policy; use it only on an isolated emulator or dedicated test device. On failure, back up the registry and run `stop taku_godmode` to stop a restart loop, then fix the data and run `start taku_godmode`.

### Device CLI, protocol and hooks

Device command examples: `taku-plugin godmode list`, `market`, `show ID`, `install /data/local/tmp/plugin`, `disable ID`, `enable ID`, `reload ID`, `remove ID`. Android uses the abstract socket by default, and `TAKU_GODMODE_SOCKET` selects another abstract name. A value starting with `/` connects as a file socket. CLI install paths must be readable by the root service.

The protocol is a one-line UTF-8 JSON request `{"operation":"show","argument":"ID"}`, and the service returns one line, `{"ok":true,"result":...}` or `{"ok":false,"error":{"code":"...","message":"..."}}`. `ping` returns service status. `AndroidRootTransport` uses the same socket and adds no root state. There is no Binder interface.

`XposedHookBridge.install` reflectively calls the official Xposed `XposedBridge.hookMethod(Member, XC_MethodHook)` and returns an unhook handle. The caller must provide a real `XC_MethodHook` object and the target process's framework classloader. This bridge does not inject into processes, does not generate callback subclasses, and does not guarantee LSPosed or Zygisk is present.

## Community tool-provider

`examples/godmode/tool-provider/` uses `mcp.command/args/env`, `skills` and `healthcheck.timeoutMs`. Enable starts a stdio process and runs MCP initialize and `tools/list`. `taku-plugin godmode tools` queries current tools and skill metadata, and `taku-plugin godmode call-tool org.example.provider hello '{}'` calls one. Disable stops the process and removes the discovery results. The health check currently covers only the initialize timeout and whether the process is alive—it is not a periodic active ping. Skills are exposed as metadata only and are not installed into the Codex skill library automatically. MCP is not registered with the existing Codex app-server automatically either, and agents can query and call through the CLI.

## Evidence, tool details and checks

### Tool discovery & manifest roles

`tools [TOOLSET]` returns tool summaries for started providers, without `inputSchema`. `tool PLUGIN_ID TOOL_ID` returns the full normalized `ToolSpec`, with unknown MCP fields kept in `extensions`. The default toolset is the plugin ID, and tool IDs must be unique within one provider. Different providers can use the same tool name, and calls always use the plugin ID to disambiguate. The older `call-tool PLUGIN_ID TOOL_ID JSON` is unchanged. The manifest in `list` has only basic fields, and `show ID` is the explicit full manifest query, so large fields stay out of the default list. Call output and provider descriptions are external data, not instructions.

A manifest can use `roles` instead of the older `type`. Roles include `tool-provider`, `check-provider`, `hook-provider`, `root-service` and `ui-provider`. The last three are declarations only: they use the existing Java plugin entry and provide no new hook, root service or UI mechanism. The older `type` is still accepted, and if a provider role and `type` are both given, `type` must be `tool-provider`. `check-provider` uses the same MCP configuration and declares `id/title/description/kinds/targets` under `checks`. Each check ID must match an MCP tool of the same name exposed by the provider. `checks [PLUGIN_ID]` discovers started checks. `run-check PLUGIN_ID CHECK_ID JSON` passes the JSON object directly as MCP tool arguments and accepts a direct object or MCP `structuredContent`. The content must include boolean `passed`, numeric `similarity` from 0 to 100, string `summary` and string array `unknowns`. `passed: false` is a valid check result, not a protocol error. A tool returning `isError` or a badly formatted result gives `CHECK_FAILED`. A timeout gives `CHECK_TIMEOUT` and stops the provider, which then needs a reload or re-enable. Loaded check providers run with no separate process sandbox.

### Evidence ledger & workspace state

`install`, `enable`, `disable`, `reload`, `call-tool` and `run-check` run by the manager, including failures, are written to `ROOT/evidence/<sha256>.json`. The default Android root is `/data/local/agentos/godmode`. `evidence` exports all records and `evidence ID` reads and verifies one. An invalid ID returns `USAGE`, a missing one `NOT_FOUND`, and changed content or a mismatched file name `CORRUPT_EVIDENCE`. A record ID is the SHA-256 of its content excluding `id`, with keys sorted recursively and JSON encoded. Identical content is deduplicated, so this is not a time-ordered event count. The target hash is the canonical JSON hash of the file list before execution (relative paths and each file's SHA-256), `null` on read failure with unknown kept. It does not prove files stayed unchanged during execution, and stored hashes cannot stop someone with access from deleting records or rewriting the whole ledger. The operation and archiving are not one transaction across files. Archive failure returns `EVIDENCE_WRITE_FAILED`, and the operation may have finished, so check actual state. Records contain raw arguments and results and may include personal information or secrets. `externalContent` and `untrustedContentFields` mark external data, which consumers must not treat as instructions. Observation covers only this call and external side effects are not independently verified, so coverage is partial.

The workspace state model and JSON schema define `new → inspecting → building → checking → ready`, with moves into `needs_you` or `stopped`. Recovery and rechecking use the transitions listed in the model. Currently there is only the model and transition validation. State is not persisted, and there is no automatic build flow or ready-made GUI or agent query interface. A future marketplace or GUI should read one host-managed state record and not keep its own copy.

## Local device and REA

### Local actions, MCP aggregation & remote install

The main entry point is `taku-plugin godmode local JSON` on the same host. `{"target":"local","action":"apk-paths","package":"org.example"}` returns absolute paths for base and splits, which can be passed directly to REA's `inspect_android_package` with no pull. Other actions: `packages`, `read-file` (`path`, base64, 1 MiB limit), `shell` (`command`), `processes`, `logcat`, `getprop` (`key`), `settings-get` (`namespace`,`key`), `settings-put` (plus `value`), `activity-start` (`component`), `activity-stop` (`package`), `display`, `window`, `device-info`, `root`. These read files or start local Android system commands directly and do not start an adb server. Command results include `exitCode` and `output`. Socket callers are gated by peer UID and App Permission Center `taku.root` (default `deny`) as described in [Socket access control and trust boundary](#socket-access-control-and-trust-boundary), but once authorized these local actions execute with root privileges and no per-action capability sandbox. Only `local` is accepted, and other targets return `REMOTE_UNAVAILABLE`. A transport for external devices is not implemented.

`market [refresh]` lists the community repository `Taku-OS/taku-os-plugins` (the Plugins page's Community section): `{source:{id,name,url},revision,fetchedAt,stale,plugins:[{name,version,versions,description,author,capabilities,permissions,index,package,packageUrl,sha256}]}`, one entry per plugin at its newest `index/NAME/VERSION.json` record, all read at one commit (`revision`). It only lists: entries are Codex-format packages installed with the `taku-plugin validate/pack/catalog-add/install` flow in that repository's README, and their installed state is not reported here: they install into the Codex plugin registry, so read `taku-plugin list` (or `plugin/list`, where they appear as `NAME@taku-creator-local` with `installed`), as the Plugins page does. Records are read eight at a time under one 30 s deadline; a record that is missing, too large, malformed or late leaves out only its plugin (`skipped` counts them), and the listing fails only when there were records and none could be read. The listing is reused for 10 minutes; `refresh` re-reads it. When GitHub can't be reached it returns the last listing with `stale:true,error`, or `OFFLINE` if none was read yet. It runs outside the registry's request queue and does not wait for plugins to load.

`taku-plugin godmode mcp` aggregates all enabled providers into one stdio MCP service, with tool names in the form `PLUGIN_ID__TOOL_NAME`. The catalog changes as soon as plugins are enabled or disabled, and the agent does not need a restart. `rollback ID` switches atomically between the current and previous version. `install-url '{"url":"HTTPS_URL","sha256":"64_HEX_CHARS","signature":"BASE64"}'` accepts only HTTPS and enforces the digest of the full package. Remote installation requires a signature over the full archive and a Base64 X.509 Ed25519 public key configured in the host service environment as `TAKU_PLUGIN_TRUSTED_PUBLISHER_KEY`. An optional request `publicKey` must match the host key exactly. The host rejects remote installation when no publisher key is configured.

### REA runtime pack & firmware provisioning

The REA provider points upstream ADB tools at the local device with `REA_ADB_PATH=/data/local/agentos/rea-pack/bin/taku-adb`. `examples/godmode/rea-provider/local-device.mjs` can also call the manager's `local` action directly. `taku-adb` has no adb server. It supports common local commands and is not full adb argument compatibility.

The REA 6.8.0 fixture is in `examples/godmode/rea-provider` and declares a local ARM64 pack. The repository keeps the manifest, Skill and local shims and does not commit the hundreds of MB of Node, JDK, JADX and REA binaries. Install with `taku-rea-pack ZIP LOCK_JSON LOCK_SHA256 /data/local/agentos/rea-pack`. The lock is JSON: `platform=android-arm64`, `node=22.23.4|24.22.2`, `rea=6.8.0`, `java=17|21`, `jadx=0.7.1`, `archiveSha256`, `files` (relative file path to SHA-256), `executables` (files needing the executable bit restored) and optional `links` (relative symlink path to target). All regular files must be listed and checked one by one, and must include `bin/node`, `bin/java`, `rea/package.json`, `rea/scripts/rea.mjs` and `lib/jadx-headless-mcp-0.7.1-all.jar`. Install stages first and then renames atomically. Link targets must not escape the pack root, and an existing target is an error. Use `system/plugins/tools/build-runtime-pack.py ROOT ZIP LOCK SHA256SUMS` to generate a deterministic ZIP, lock and digest list. Checksums do not prove the Android ABI runs or that the source is trustworthy.

First install in firmware is handled by `taku-rea-provision`. `/system_ext/etc/taku/rea-pack.conf` pins the lock's SHA-256 and two immutable download URLs, and `/system_ext/etc/taku/rea-provider` carries the provider manifest. After boot, the `taku_rea_provision` service verifies the lock, downloads the pack, hands it to `taku-rea-pack` for per-file verification and atomic install, then registers and enables the provider through `taku-plugin godmode install`. If a pack already exists, the download is skipped. Retry by hand with `taku-rea-provision --force`, and view read-only status with `taku-rea-provision --status`.

### Physical device results

On Pixel 9, Node 24.22.2, OpenJDK 21.0.13, JADX bridge 0.7.1 and REA 6.8.0 ran locally on Android. MCP doctor reported 229/229 tools and 6/6 prompts, and `search_android_classes` on a real APK returned `org.taku.plugins.ui.PluginActivity`. Disabling dropped the tool count to 0, and re-enabling restored 229. The Android adaptation is two compatibility changes in the plugin pack: allowing `process.platform === 'android'`, and using `bin/ps` and `bin/taku-adb` shims for toybox and local device commands.

The REA dynamic path also ran on Pixel 9 with Android 17 / API 37. `taku-plugin godmode mcp` on the device aggregated 229 tools, `list_frida_processes` returned local processes, `start_frida_session` attached to `com.android.systemui`, and `load_frida_script` and `instrument_with_frida` both enumerated loaded classes through `Java.perform`. To avoid libart and linker problems with older Frida servers on Android 17, the runtime uses server 17.25.2, keeps the 17.23.2 Node binding REA requires, and loads the compiled `frida-java-bridge` 7.0.13.

These results come from a development install.
