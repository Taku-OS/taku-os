# Fixes for the #115 and #116 review comments (2026-12-07)

PR #115 (Taku Memory 0.17.0, Chinese and English) and PR #116 (0.18.0, Taku conversations) were merged with QuantVela's review comments still open. #181 addresses all 20 of them, on top of `main` 3c16d8aa; a follow-up PR finishes the five it left partial (see [Follow-up](#follow-up)). The tables describe the state after both.

## #115

| # | Comment | Fix |
|---|---|---|
| 1 | Ordinary English is read as another language ("Standup 9 am" → `de`, "Buy Mi Band strap" → `es`) | `Lang.latin` never counts words that are also English words, names or time marks (`COLLIDE`: `am`, `die`, `mi`, `la`, `de`, …). Another language wins only with more telltale words than English function words, and needs two of them, or one plus a non-English accent, or one in text with no English word at all. |
| 2 | One letter of another script makes the text unsupported ("Nguyễn Văn Anh", "β版", one "の") | For choosing date and reminder rules (`Lang.of`), a script without rules counts only when it makes up a third of the letters, in a run of at least two. Accents in capitalised words (mostly names) are ignored. Kana counts as Japanese only with two or more kana, or a quarter of the Han and kana letters. Privacy coverage (`Lang.covered`) fails closed instead: any word of two or more letters in a script without rules makes the text unreadable unless it is a capitalised name ("Владимир"), so "Remember у меня ВИЧ, appointment tomorrow" stays sensitive. Single letters ("β版", "10μg") are symbols. |
| 3 | English hours 8–11 without am/pm are read as morning; only the first time is read | `Proactive.slot` looks for an explicit am/pm or named hour anywhere in the message first. With `late` set, a bare hour from 1 to 11 moves to the evening. |
| 4 | `DATE_EN` / `DAYWORD_EN` false matches ("for 4 may be", "Jan 5 of us", "the 3rd floor", "C'mon") | `may`, `jan`, `mar`, `june` count as months only capitalised (`May`, `MAY`) or written out; a date followed by a head count (`of us`, `people`, `guests`, …) is not a date. A bare ordinal needs `on (the)` or `the` before it and is rejected before a noun. Weekday abbreviations no longer match after an apostrophe. |
| 5 | `overlap()` matches substrings ("art" in "start") | Han pieces still use `contains`; other words match whole words only (plus plural `s`/`es`). |
| 6 | Old `downloads/assets/bge/` still packaged | `prepare-memory-vectors.py` removes it. |
| 7 | `applies`, `name`, `relation` not language-checked | `cleanProfile` drops a habit whose `applies` and a person whose `relation` the rules cannot read. A name written as a name (up to four words, each capitalised or in a script without capitals, at most two of those) is a label in whatever script the person writes it ("Nguyễn Văn Anh", "Владимир", "김민수"); anything else in the name field ("mi madre con cáncer") is read like the relation. |
| 8 | Tokenizer converted twice per build | The prepare script converts only when the SHA-256 of `tokenizer.json` plus the converter changes (stamp file); `build.sh` copies the result only when that stamp matches the `tokenizer.json` it packages, and converts otherwise. The copy is byte-identical to a fresh conversion; a second prepare run took 0.28 s. |
| 9 | Model copies refreshed by size only | The model copy keeps a stamp of size and the package's `lastUpdateTime`; an app update recopies. `tokenizer.bin` is no longer copied: it is mapped straight from the APK (stored uncompressed), its header check catches a wrong mapping, and a copy is used only when it cannot be mapped. The model stays a file, since ONNX Runtime needs one. |
| 10 | Unused `query` flag, duplicate caches, duplicate comment | `Embedder.encode(text)` has no flag; `queryVecs` and `cardVecs` are one cache (`textVecs`, 576 entries); the stale comment is gone. |

## #116

| # | Comment | Fix |
|---|---|---|
| 1 | Memory's own tasks recorded as the user's words | `TakuChatMemory.userWords` excludes tasks with `memoryId` or `memoryNudge`, the dining steps, and background screen suggestions (screenshot without a composer request). |
| 2 | Short Chinese messages dropped | The minimum is a weight of 8, where Han, kana and Hangul count 2 and other letters and digits 1. "我对花生过敏" is kept; "好的" is not. |
| 3 | Taku-reply keyword list requires the trigger words | The list for Taku's replies is built only from subject terms; words that ask about the answer (`TAKU_ASK_WORDS`: "recommended", "name", "推荐", "名字", …) are left out. A reply also matches through its turn's question: when the user's message in the same turn holds the subject terms, so "Try Pizzarium on Via della Meloria" is found for "the deli you recommended near the Vatican" when the user had asked about a deli near the Vatican. With no subject term the list is skipped and only vectors are used. |
| 4 | A steer registers excluded turns | A steer is sent only into a turn whose own message was sent. |
| 5 | `fromClient` covers every rpc caller | Only messages from the signed Agent UI are marked as the user's words. `ComposerDelivery.call` takes the origin from its provider: `AgentGatewayProvider` (which pins the Agent UI package) passes `userWords = true`, `AgentOpenAccessProvider` (agents, ADB, apps with `taku.root`) does not. The mark is a system-built submission option, so a caller cannot set it, and it travels to the steer (`NativeClient.rpcSyncUserWords`) and to the chat task (`userWords` in `request.json`); `TakuChatMemory.userWords` requires it on tasks too. The Broker honours the rpc mark only from UID 1000 **in the assistant's SELinux domain** (`taku_system_app`, read with `SO_PEERSEC`): on the ROM every agent command is UID 1000 as well. Other callers' steers and messages still work but are never recorded as the user's words. |
| 6 | Off-state probe: one process a minute, `chatSkipped` writes, 60 s blind window | Taku Memory tells the Broker when the switch changes (`chatsSwitch` through MemoryBridge), and the maintenance job tells it again. One sender thread sends in order, reads the switch when it sends (so quick toggles end with the current value) and retries a failed send after 2, 10 and 60 seconds. While off, the Broker sends nothing. Turning it on takes effect from the next message. An "off" holds for half an hour unless repeated, so an older memory that never tells is asked again by one message, not one a minute. A minute's pause remains only when memory cannot be reached at all. |
| 7 | `readable()` on the event thread | The reply is parsed on the recorder's own thread. |
| 8 | `handoff()` under the lock, costly | It runs before `chat()` takes the lock. The prompt pieces are computed once per install, and the last week's reminder lines are read once and then kept up to date as reminders are saved, so a message no longer queries the reminders table. The cache is guarded by the store's own monitor (a second lock around `getReadableDatabase()` would invert the order `saveNudge` takes and could deadlock the store). |
| 9 | Bench-only overloads in production | Removed from `Recall`; the 0.16 benches use [BenchShims.java](../taku-memory-0.16.0-2026-11-20/BenchShims.java), which passes `taku=false` explicitly. |
| 10 | AGENTS.md emulator verification; agent docs | `takuChats` was already in the preinstalled open-access skill; it now also says which turns count, the short-message rule and the switch notice. **The emulator run was not done** (see below). |

## Checks run

- **Broker recorder (JVM).** [TakuChatMemoryCheck.java](TakuChatMemoryCheck.java) with [ChatStubs.java](ChatStubs.java): 24/24 passed ([broker-chat-checks.txt](broker-chat-checks.txt)). It covers the new cases: memory's own tasks and screen suggestions not sent, a steer into a dining or unseen turn not kept, unmarked steers ignored, an unmarked chat task (an open-access composer message) not sent, reply parsing off the event thread, nothing sent while memory keeps saying off, one message after half an hour of silence, the next message sent right after the switch turns on, and a minute's pause when memory cannot be reached. It replaces the 0.18 check, which used the removed probe.
- **Language rules (JVM).** The 0.17 [LangChecks](../taku-memory-0.17.0-2026-11-27/LangChecks.java) still pass on the new rules: 25/25 ([jvm-language-checks.txt](jvm-language-checks.txt)). `VectorParity.java` compiles against the new `encode`.
- **Component tests.** StoreTests adds: `TAKU_ASK_WORDS` covers exactly the supported languages; ask words told apart from subject words; a short Chinese statement kept and "好的" dropped; a question about what Taku recommended finds a reply that repeats neither "recommended" nor "name"; a reply found through its turn's question; a reminder saved after the reminder lines were read is still recognised when handed to Taku. The test APK compiles; it has not run.
- **Tokenizer mapping (JVM).** [TableMapCheck.java](TableMapCheck.java) maps `tokenizer.bin` from the built APK at the entry's data offset, as `AssetFileDescriptor` gives it, and gets the same tokens as the table file; a wrong offset fails the header check ([table-map-check.txt](table-map-check.txt)).
- **Bridge (host).** `NativeBridgeSocketTest` checks that the user's-words mark counts from UID 1000 in the assistant's domain and is ignored from 0, 2000, an allowed app, and UID 1000 in the worker, Broker or an unreadable domain. `ComposerDeliveryTest` checks that an Agent UI submission marks its steer and published task and an open-access one marks neither.
- **Privacy coverage (host).** `system/memory/tests/host/LangPrivacyHostTests` (run by `test-host.sh`): 9 checks, including the HIV example from the #181 review, an all-capitals word, Devanagari with vowel signs, a Hangul name, and names and symbols that stay readable.
- **Assistant app sources.** All of the app's Kotlin and Java sources, `AgentGatewayProvider.kt` included, compile with the same `compile_jvm` call as `build.sh`; the APK itself was not packaged.
- **Builds and host suites.** Memory release and test APKs build; `test-host.sh` passes. The Broker compiles and the Android API check finds no missing references. Host suites pass: agent gateway (now checking that the composer's steer carries `userWords`), native turn skills, builtin skill, execution screens, ride review, session stream, system AI, Taku account, workspace execution, workspace return. Native routing fails only on `CodexTaskOwnershipTest.readingImageHistoryKeepsTheStdioConnection`, which fails the same way on unmodified `main`.

## Not covered

- **No emulator run.** AGENTS.md asks for reads and writes to be verified against the GUI on an isolated emulator. No emulator was reachable, so StoreTests, the GUI toggle, the `chatsSwitch` notice and real conversation writes have not run on a device.
- **Reviewer examples.** The individual examples from the #115 comments (dates, times, overlap, Lang samples) are not in a dedicated check here; the fixes were checked only by the existing language checks and by reading.
- **Assistant APK not packaged.** Its build runs a Node script, which this change did not run; the app's sources were compiled without it.
- **Tokenizer mapping on a phone.** The host check maps the real APK layout; whether ART's `FileChannel` maps an asset descriptor the same way is unverified until a device run (on failure the copy is used, as before).
- **Mixed versions.** With an older memory, which never sends `chatsSwitch`, turning the switch on is noticed within half an hour instead of at once.

## #181 review (2026-12-11)

| # | Finding | Fix |
|---|---|---|
| 1 | `uid == 1000` does not identify the Taku app: agent commands are UID 1000 on the ROM, the assistant marked open-access `composer/submit` steers, and new-message tasks were judged by content | See #116-5: the mark comes from the Agent UI provider only, is carried on the steer and the task, and the Broker also checks the peer's SELinux domain. |
| 2 | The relaxed `Lang.of` let `Lang.covered` approve sensitive phrases in other scripts | See #115-2: `covered` fails closed for any non-name word in a script without rules. |
| 3 | `nudgeLines()` and `saveNudge()` took two locks in opposite orders | See #116-8: one lock, the store's monitor. |
| 4 | `chatsSwitch` notices could arrive out of order and were not retried | See #116-6: one ordered sender that reads the current value and retries. |
| 5 | `build.sh` copied the prepared tokenizer without checking its stamp | See #115-8. |

Not run for these fixes: an isolated emulator (SELinux peer context, Agent UI vs open-access submissions, the switch notice) and the memory StoreTests on a device.

## Follow-up

The second PR finishes what #181 left partial:

- #116-5: the user's-words mark is honoured only from UID 1000, so an agent or ADB caller cannot set it itself.
- #116-8: the reminder lines `handoff()` compares against are cached and updated on save, not queried per message.
- #115-7: a name that is not written as a name is language-checked.
- #115-9: the tokenizer table is mapped from the APK instead of copied.
- #116-3: a Taku reply is found through the question it answered.
- #116-6 (from the #181 review record): an "off" expires after half an hour, so mixed versions recover.
