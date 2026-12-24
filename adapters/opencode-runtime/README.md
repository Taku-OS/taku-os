# OpenCode on Taku OS

This adapter runs OpenCode 2.6.6 on the phone over ACP stdio. It sends model requests through the phone's existing Magpie gateway. Inference needs a working Magpie model route.

## Pixel Nightly with on-demand runtimes

In Taku Agent open **Settings → Account → Agent runtimes → OpenCode**.
Confirm the displayed download size. Pause or resume on the same page. OpenCode
downloads one pinned ARM64 executable (about 248 MiB for 2.6.6). No Node or
Claude files are required. Select it in **Agent → Runtime** and start a new
conversation. Existing conversations keep their runtime. Switch away before
removing the download. Removal keeps account settings and conversation data.

The built-in profile `opencode` is present only on images with the on-demand
host and its OpenCode launcher. Existing `acp:opencode` development or TCP
profiles remain independent. The built-in entry appears as **OpenCode (Nightly)**
if that ID is already registered. Neither installation nor a failed download
changes the selected runtime. See the [ROM staging and publication instructions](../multi-runtime/README.md)
and [runtime commands](../../system/assistant/assets/skills/taku-open-access/references/assistant.md).

## Manual installation on development builds

Use an ARM64 userdebug development build with root adbd, a running **root** Taku broker, compatible Taku Assistant and Taku Agent components, and an already connected Magpie assistant route. The Pixel test used TakuOS 1.4.4 with locally updated components and compatibility changes for that build. The broker must include the loopback, tool discovery and permission changes in this branch. The installer does not replace the OS or the broker.

The manual installer refuses installation when the broker runs as the system user. Use the built-in download on supported images. Keep the existing broker identity and SELinux enforcement.

### Install

Run from the operating system repository root with Python 3.11+ and Android platform tools. Select the test device explicitly.

```sh
export TAKU_SERIAL='YOUR_DEVELOPMENT_DEVICE_SERIAL'
python3 adapters/opencode-runtime/bootstrap.py
python3 adapters/opencode-runtime/install.py --serial "$TAKU_SERIAL" --register
python3 adapters/opencode-runtime/install.py --serial "$TAKU_SERIAL" --check
```

The bootstrapper verifies the locked archive hashes and AArch64 binaries. It changes the executable's ELF interpreter path so the OpenCode child process can start on Android. It then checks the complete staged tree against the lock. Use `--offline` for a verified cache or `--verify` for an existing stage. See [third-party notices](THIRD_PARTY_NOTICES.md).

Installation stages new files under `/data/local/agentos`, verifies device hashes, and publishes the launcher last. The launcher lives at `bin/opencode`, the loader at `oc-ld`, the executable and libraries at `runtimes/opencode-2.6.6`, and private state at `runtimes/acp_opencode`. Preserve that state when updating other runtimes. Treat it as private conversation data.

If installation stops mid-transfer or during publication, reconnect the same device and rerun the same install command. The installer can resume from the verified runtime directory alone or the directory and loader together. It transfers only missing components and refuses conflicting files. `--check` reports incomplete installations without modifying them. The executable and library directories must be owned by root, with no group or other write access. Check any ownership, mode or hash mismatch before retrying. If a disconnect prevents cleanup, a private staging directory may remain at the exact path printed in the warning.

With `--register`, the installer uses the assistant's runtime API to register `acp:opencode`, use the Magpie route and check ACP initialization. It leaves the selected runtime unchanged. Registration never writes the account. An empty model uses the launcher default `group/route-assistant`. Direct provider keys and remote bridges are outside this adapter. The launcher only accepts the local Magpie endpoint and obtains its credential from the broker at startup. Never pass credentials on the command line or include the private state in a report.

## Connection and recovery

Open **Settings → Account → OpenCode → Magpie** in Taku Agent. Choose **Automatic (Magpie)** or a model from the Magpie catalog. The local adapter uses Magpie only. Existing remote bridge profiles keep their own connection options.

If a previous build saved a Direct connection or an invalid model, the card shows **Set up Magpie**. Tap **Magpie** and choose a route. Selecting a route preserves any old key in local storage without sending it to OpenCode. **Reset connection** removes that key and restores automatic routing. The broker rejects unsupported saves before writing any changes. A successful connection test checks local ACP startup only. Send a short prompt to verify model access.

The earlier Kotlin settings [setup prompt](screenshots/setup-required.png) and [active profile](screenshots/active.png) show the same development adapter before and after choosing Magpie on an isolated Android 16 emulator. Other runtimes were absent on that emulator.

## Verify on the phone

1. Open **Settings → Agent → Runtime → OpenCode**. Start a **new** conversation and leave it empty for 30 seconds. On an otherwise idle Pixel, verify that `adb shell pidof opencode oc-ld` prints no PIDs before sending a message. Ask for a short code and ask for it again without including it in the second message.
2. Ask for the installed calculator's exact package name. Then ask the agent to reserve the calculator workspace, read the phone model and Android version and release the workspace without opening the app.
3. In a test conversation with the permission setting **Ask**, request the calculator workspace and decline the one-time approval. Verify that no workspace is allocated. Send the identical request again, grant it once, and check that a third request asks again. Decline the third request and release the test workspace. In **Full** mode eligible phone tools can run without a card. The local adapter refuses generic ACP action requests in every mode. This preview permits only `apps`, `request_apps`, `device_info`, and `release_apps` on the phone bridge. Native OpenCode shell, file and other tools are denied by the launcher policy. These controls do not constitute OS process isolation.
4. Start a long answer, tap Stop while text is arriving, and send a short follow-up. Check for a cancelled task, an interrupted turn and no stale text in the follow-up.
5. Choose **Settings → Agent → Runtime → Codex** to restore the default for new chats. Open the earlier OpenCode chat and ask it for the code again. This exercises session loading after the OpenCode process was closed. Keep the profile and data directory if those conversations should remain resumable.
6. Alternate between two OpenCode chats, then ask again in the same chat. Verify that each keeps its own context and can still find the calculator. Repeat each tool, approval and stop case three times on both engines. Record build IDs, route, timing, terminal states and uncut screen videos using only test conversations.

### Session boundaries

Opening an empty local OpenCode chat checks installation and account settings without starting the engine. The first message starts the process and performs the handshake. Each subsequent local turn launches a fresh process and restores the persisted session. Custom TCP profiles reuse their live session and renew the tool lease on each prompt. After a disconnect, the peer must support `loadSession` to resume a saved chat. OpenCode shares named MCP servers, and session updates do not uniquely identify a turn. Closing the previous transport prevents stale approvals or tool credentials from reaching the next prompt. Duplicate terminal updates for one tool are ignored. A stop during approval dismisses the card and marks unfinished tool entries as interrupted. A stopped local process that disconnects or ignores cancellation is closed. An unexpected disconnect without a stop remains a failure. A failed restore leaves the conversation intact. The next prompt may take longer to start. An idle profile can show as installed without a running process.

### Permission and timeout behavior

The broker exposes four authenticated RPCs to OpenCode. The ROM launcher is reserved for `opencode` and the development launcher for `acp:opencode`. The launcher receives its Magpie route from the broker without inheriting other providers’ credentials. A malformed argument container or an undeclared field in a closed schema returns `INVALID_TOOL_ARGUMENTS`. The broker checks the turn again before returning tool results. If it has already been revoked, the response reports `TURN_CHANGED`. The native Taku broker owns per-call approval of the actual workspace arguments. In **Ask** mode the card shows the apps and any task title. A one-time grant is consumed by exactly one request. Releasing a workspace is a separate operation. In **Read-only** mode app discovery can succeed while reservation and release return a tool error. An explicit refusal or read-only denial can be explained in the conversation without cancelling the whole turn.

OpenCode through Magpie has a 60-second limit for the first meaningful progress after a prompt is sent. Text, reasoning, tool activity or an approval request ends that initial wait. Later execution uses the normal turn budget. A timeout closes the stalled transport. Check the outcome before retrying a task that could have side effects. No user action is replayed automatically.

A successful `runtime/test` only proves the ACP handshake. Verify actual replies, tool calls and thread identity separately. Development validation uses `python3 tests/multi-runtime.test.py`, `bash system/assistant/test-multi-runtime-host.sh --mock-only`, `bash system/assistant/test-native-routing-host.sh` and `python3 -m unittest discover -s adapters/opencode-runtime`.


### Rollback and updates

For a functional rollback, select Codex, start a new chat and verify a reply. Keep the OpenCode profile and private home for existing conversations. Do not reset shared runtime storage. To revert the broker itself, use the previous verified build for the same development device.

When maintaining this adapter, review each new upstream release and its licenses, update the locked archive and staged-file hashes, and repeat the checks above on a clean ARM64 development target before changing the pin. Keep the prior build available until chat restore, cancellation and native approvals pass. Bootstrap and registration are separate from ROM distribution.
