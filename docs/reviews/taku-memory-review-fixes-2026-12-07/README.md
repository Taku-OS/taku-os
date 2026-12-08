# Fixes for the #115 and #116 review comments (2026-12-07)

PR #115 (Taku Memory 0.17.0, Chinese and English) and PR #116 (0.18.0, Taku conversations) were merged with QuantVela's review comments still open. This change addresses all 20 of them, on top of `main` 3c16d8aa.

## #115

| # | Comment | Fix |
|---|---|---|
| 1 | Ordinary English is read as another language ("Standup 9 am" → `de`, "Buy Mi Band strap" → `es`) | `Lang.latin` never counts words that are also English words, names or time marks (`COLLIDE`: `am`, `die`, `mi`, `la`, `de`, …). Another language wins only with more telltale words than English function words, and needs two of them, or one plus a non-English accent, or one in text with no English word at all. |
| 2 | One letter of another script makes the text unsupported ("Nguyễn Văn Anh", "β版", one "の") | A script without rules counts only when it makes up a third of the letters, in a run of at least two. Accents in capitalised words (mostly names) are ignored. Kana counts as Japanese only with two or more kana, or a quarter of the Han and kana letters. |
| 3 | English hours 8–11 without am/pm are read as morning; only the first time is read | `Proactive.slot` looks for an explicit am/pm or named hour anywhere in the message first. With `late` set, a bare hour from 1 to 11 moves to the evening. |
| 4 | `DATE_EN` / `DAYWORD_EN` false matches ("for 4 may be", "Jan 5 of us", "the 3rd floor", "C'mon") | `may`, `jan`, `mar`, `june` count as months only capitalised (`May`, `MAY`) or written out; a date followed by a head count (`of us`, `people`, `guests`, …) is not a date. A bare ordinal needs `on (the)` or `the` before it and is rejected before a noun. Weekday abbreviations no longer match after an apostrophe. |
| 5 | `overlap()` matches substrings ("art" in "start") | Han pieces still use `contains`; other words match whole words only (plus plural `s`/`es`). |
| 6 | Old `downloads/assets/bge/` still packaged | `prepare-memory-vectors.py` removes it. |
| 7 | `applies`, `name`, `relation` not language-checked | `cleanProfile` drops a habit whose `applies` and a person whose `relation` the rules cannot read. The name is left alone: it is a label in whatever script the person writes it. |
| 8 | Tokenizer converted twice per build | The prepare script converts only when the SHA-256 of `tokenizer.json` plus the converter changes (stamp file); `build.sh` copies the result. The copy is byte-identical to a fresh conversion; a second prepare run took 0.28 s. |
| 9 | Model copies refreshed by size only | Each copy keeps a stamp of size and the package's `lastUpdateTime`; an app update recopies. Mapping `tokenizer.bin` straight from the APK was not done. |
| 10 | Unused `query` flag, duplicate caches, duplicate comment | `Embedder.encode(text)` has no flag; `queryVecs` and `cardVecs` are one cache (`textVecs`, 576 entries); the stale comment is gone. |

## #116

| # | Comment | Fix |
|---|---|---|
| 1 | Memory's own tasks recorded as the user's words | `TakuChatMemory.userWords` excludes tasks with `memoryId` or `memoryNudge`, the dining steps, and background screen suggestions (screenshot without a composer request). |
| 2 | Short Chinese messages dropped | The minimum is a weight of 8, where Han, kana and Hangul count 2 and other letters and digits 1. "我对花生过敏" is kept; "好的" is not. |
| 3 | Taku-reply keyword list requires the trigger words | The list for Taku's replies is built only from subject terms; words that ask about the answer (`TAKU_ASK_WORDS`: "recommended", "name", "推荐", "名字", …) are left out. With no subject term the list is skipped and only vectors are used. |
| 4 | A steer registers excluded turns | A steer is sent only into a turn whose own message was sent. |
| 5 | `fromClient` covers every rpc caller | The Taku app marks its own steers with `userWords:true` on the rpc envelope (`NativeClient.rpcSyncUserWords`, used by the composer and the gateway steer). Unmarked steers from agents, ADB or other bridge callers are ignored. |
| 6 | Off-state probe: one process a minute, `chatSkipped` writes, 60 s blind window | Taku Memory tells the Broker when the switch changes (`chatsSwitch` through MemoryBridge), and the maintenance job tells it again. While off, the Broker sends nothing. Turning it on takes effect from the next message. A minute's pause remains only when memory cannot be reached at all. |
| 7 | `readable()` on the event thread | The reply is parsed on the recorder's own thread. |
| 8 | `handoff()` under the lock, costly | It runs before `chat()` takes the lock, and the prompt pieces are computed once per install and cached. |
| 9 | Bench-only overloads in production | Removed from `Recall`; the 0.16 benches use [BenchShims.java](../taku-memory-0.16.0-2026-11-20/BenchShims.java), which passes `taku=false` explicitly. |
| 10 | AGENTS.md emulator verification; agent docs | `takuChats` was already in the preinstalled open-access skill; it now also says which turns count, the short-message rule and the switch notice. **The emulator run was not done** (see below). |

## Checks run

- **Broker recorder (JVM).** [TakuChatMemoryCheck.java](TakuChatMemoryCheck.java) with [ChatStubs.java](ChatStubs.java): 22/22 passed ([broker-chat-checks.txt](broker-chat-checks.txt)). It covers the new cases: memory's own tasks and screen suggestions not sent, a steer into a dining or unseen turn not kept, unmarked steers ignored, reply parsing off the event thread, nothing sent while off, the next message sent right after the switch turns on, and a minute's pause when memory cannot be reached. It replaces the 0.18 check, which used the removed probe.
- **Language rules (JVM).** The 0.17 [LangChecks](../taku-memory-0.17.0-2026-11-27/LangChecks.java) still pass on the new rules: 25/25 ([jvm-language-checks.txt](jvm-language-checks.txt)). `VectorParity.java` compiles against the new `encode`.
- **Component tests.** StoreTests adds: `TAKU_ASK_WORDS` covers exactly the supported languages; ask words told apart from subject words; a short Chinese statement kept and "好的" dropped; a question about what Taku recommended finds a reply that repeats neither "recommended" nor "name". The test APK compiles; it has not run.
- **Builds and host suites.** Memory release and test APKs build; `test-host.sh` passes. The Broker compiles and the Android API check finds no missing references. Host suites pass: agent gateway (now checking that the composer's steer carries `userWords`), native turn skills, builtin skill, execution screens, ride review, session stream, system AI, Taku account, workspace execution, workspace return. Native routing fails only on `CodexTaskOwnershipTest.readingImageHistoryKeepsTheStdioConnection`, which fails the same way on unmodified `main`.

## Not covered

- **No emulator run.** AGENTS.md asks for reads and writes to be verified against the GUI on an isolated emulator. No emulator was reachable, so StoreTests, the GUI toggle, the `chatsSwitch` notice and real conversation writes have not run on a device.
- **Reviewer examples.** The individual examples from the #115 comments (dates, times, overlap, Lang samples) are not in a dedicated check here; the fixes were checked only by the existing language checks and by reading.
- **Assistant APK not rebuilt.** Its build runs a Node script, which this change did not run. `AgentGatewayProvider.kt` is not compiled by any host suite, so its steer change is checked only by reading; `ComposerDelivery.kt` is compiled and tested by the gateway suite.
- **Mixed versions.** The Broker and memory must come from the same build. An older memory never sends `chatsSwitch`: once it answers that the switch is off, a new Broker stops sending until the Broker restarts, even after the user turns the switch on.
