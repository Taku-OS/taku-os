# Taku Memory 0.18.0 baseline

## Source snapshot

Memory reports version 0.18.0 (code 22). At the start of this run, main was
`a53742f8b624f72a8a830ed13bbbf2215771a0c3`. [#181](https://github.com/Taku-OS/taku-os/pull/181)
was open against main at `d8194006c4680ea76941aed44d8b8a798cfd5ffc`.
There were seven commits on the candidate side and one on main (the app-kit lock update)
since `e4d3b4997e0a0f006dfb1dfe5738772cef602b13`.
[#184](https://github.com/Taku-OS/taku-os/pull/184) merged into the #181 branch
at `37d3f7cdeb88bfb0a0ae8fa1414cf49ad15924cf`, an ancestor of the candidate.
The earlier baseline `8a4ec873` predates the two follow-ups `01a57e48` and `d8194006`.

The [review record](../taku-memory-review-fixes-2026-12-07/README.md) covers the original fixes.

| Area | Already in the candidate | Device evidence still needed |
| --- | --- | --- |
| Origin | Signed UI mark, peer UID and SELinux domain checks | Compare UI and open-access submissions on the ROM |
| Languages | Sensitive text policy and multilingual weights | ICU tokenization and date examples |
| Reminder cache | Serialized access and refresh after save | Concurrent handoff and save |
| Switch | Ordered, retried notices and stale result rejection | Immediate first message, restart and GUI agreement |
| Vectors | Tokenizer stamp validation and mapped table | Verify the packaged table on Android |

## Reproduction

Hold one provider call open, enqueue a second message, turn recording off and on,
enqueue a fresh message, then release the first call. On `d8194006` the provider
received all three. The host regression expects only the first and fresh calls.
A provider call that has already started can still reach Memory. Memory checks the
recording epoch under the same lock as the write. A completed write stays in history.

## Component checks

From a clean checkout with the [Android build prerequisites](../../../CONTRIBUTING.md)
and the Agent app's locked npm dependencies installed, run the following commands.

```sh
npm --prefix system/agent-app ci --ignore-scripts --no-fund --no-audit
bash system/memory/check-baseline.sh --serial emulator-5554
```

Use a freshly booted, disposable Android 36 emulator. Omit the serial for builds and
host checks only. The script writes the commit and hashes of Memory, Broker, Assistant
and the test APK under `out/memory-baseline/`. With a serial it installs only the test APK,
records the OS and model, and runs the isolated `chatSwitches` case against SQLite.
The test uses synthetic text and resets only the test package's data.

## Taku image acceptance

The full StoreTests suite needs the signed Memory and Assistant providers. On an isolated
Taku image with the matching four components installed, run the following command.

```sh
adb -s emulator-5554 shell am instrument -w org.agentos.memorytests/org.agentos.memory.StoreTests
```

For the end-to-end check, send synthetic messages through the signed Agent UI.
Record each send time, the two settings in Memory and the status returned by
`content call --uri content://org.agentos.memory --method status`.

1. Send A with capture off, then a different A with conversation recording off. Neither appears in the library.
2. Enable both and immediately send B. Confirm one B in the library and through Agent search with queries enabled.
3. Disable Agent queries. The Agent cannot retrieve B by ID. Local history still shows B.
4. Repeat across a Broker restart with fresh messages. Verify one record per accepted message.

Host results and the isolated SQLite test alone do not establish the signed UI, Binder
or restart behavior. Record those results separately with the image fingerprint.
