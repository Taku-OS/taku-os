# Taku Memory review fixes (0.17.0 + 0.18.0), 2026-12-07

Date: 2026-12-07. Base: origin/main (after #115 and #116 were merged, including `ComposerInput` dedup #163). Branch: `fix/memory-review`.

[QuantVela](https://github.com/Taku-OS/taku-os/pull/115) left 10 comments on #115 and 10 on #116; both PRs were merged before any were addressed. This change resolves all 20. No version bump: these are fixes to the two merged features. The assistant APK is not rebuilt here (its build runs a Node script).

## #115 — language, dates, times, packaging

| # | Finding | Fix |
| --- | --- | --- |
| 1 | `Lang` classes ordinary English (and Chinese with an English time) as another language, so items are dropped from the agenda and card. | `latin()` ignores words shared with English or times (`SHARED`: "am", "la", "de", "mi", "die", …); another language needs two telltale words, one with a non-English accent, or one in a text of 3+ words with no English word. Shared words count only in pairs. |
| 2 | One letter from another script makes the whole text unsupported (a Vietnamese name, "β版", "10μg", one "の"). | `of()` counts letters per script and keeps a script only when it is the main one or has ≥2 letters and ≥30% of them; ties go to a script with rules. Accented names in English text (`foreign()`) do not flip the language unless most words carry such letters. |
| 3 | English evening hours 8–11 with no am/pm read as morning; only the first English time is used. | A bare hour moves to the evening when the message speaks of the evening and not the morning (`late && !morning`), for 1–11; an explicit am/pm or named hour anywhere in the message wins ("Leave at 6, dinner 7pm" → 19:00). |
| 4 | `DATE_EN`/`DAYWORD_EN` read "4 may", "Jan 5 of us", "3rd floor", "2nd attempt", "C'mon" as dates. | A month that is also an English word (may, march, mar) must be capitalised; a count of people after it is not a day (`dateEn`); a bare ordinal is a day only with a date word before and nothing like "floor" after (`ordinalDate`); weekday abbreviations after an apostrophe are excluded. |
| 5 | `overlap()` matches grams as substrings ("art" in "start", "pay" in "payment"). | English/Latin grams match whole words only; Chinese two-character pieces still match anywhere. |
| 6 | Only a habit's `item` is language-checked; its `applies`, and a person's `name`/`relation`, are not. | `cleanProfile` drops an `applies` that fails `selfSensitive`, drops a person whose `name` is in an unsupported script, and removes a `relation` that fails `thirdPartySensitive`. |
| 7 | The old `downloads/assets/bge/` model ships on top of the new one. | `prepare-memory-vectors.py` removes `downloads/assets/bge` before laying out the new model. |
| 8 | The 34 MB tokenizer is converted twice per build. | The prepare step converts it only when `tokenizer.json` or the converter changed (a hash stamp); `build.sh` copies that result instead of converting again. |
| 9 | Asset copies refresh by size alone, so a same-size update keeps the stale copy; the tokenizer has a needless on-disk copy. | `copied()` stamps each copy with the app's `lastUpdateTime` and size and recopies when either changes; the tokenizer is memory-mapped straight from the APK (`Bpe.open(AssetFileDescriptor)`), stored uncompressed (`-0 bin`), with no second copy. |
| 10 | `Embedder.encode`'s `query` flag is unused; `queryVecs` and `cardVecs` hold identical vectors; a duplicate `Lang` comment. | `encode(String)` takes no flag; one `textVecs` cache serves queries and card items; the duplicate comment is gone. |

## #116 — conversation recording

| # | Finding | Fix |
| --- | --- | --- |
| 1 | Memory's own chat tasks (accepted suggestions, handed-off reminders) are stored as the user's words. | `TakuChatMemory.userWords` rejects tasks carrying `memoryId` or `memoryNudge` (and the dining keys); recording and read-back share it. |
| 2 | `text.length()<8` drops complete Chinese statements ("我对花生过敏", "我住在杭州"). | `Lang.tooShort` keeps a turn with three or more Han/kana/Hangul characters; other turns keep the eight-character floor. |
| 3 | The Taku-reply keyword list requires the words that triggered `asksTaku`, so a real reply never matches. | `takuTerms()` strips the `ASKS_TAKU` phrases and filler ("name", "near", "那家") from the reply's terms; an empty result leaves the reply list to vectors. |
| 4 | An accepted steer registers reply capture even for turns the recorder excluded (dining, off-state). | `request()` sends a steer only when its turn is already in `replies` (its first message was recorded); excluded turns and their replies stay out. |
| 5 | `fromClient` is true for every rpc caller (uid 0/1000/2000, Permission Center apps, ADB), so any steer is stored as the user's words. | The bridge sets `userWords` only for a uid-1000 (system) caller that marked the request; the Taku app marks its composer and gateway steers (`NativeClient.rpcUserWords`). Agents and ADB never count. |
| 6 | The off-state is learned by sending and getting `off` back: a process per minute while off, a lost minute after turning on. | Taku Memory tells the Broker when the switch changes (`MemoryStore.tellBrokerChats` → `MemoryBridge` "chatMemory" → `TakuChatMemory.setOn`). Until told, the recorder asks `status` once; while off, nothing is sent and no process starts; turning on records the next message at once. An "off" the recorder learned itself is rechecked after 10 minutes. |
| 7 | `readable()` parses the whole framed reply on the runtime event thread, delaying later events. | Parsing and sending run on the recorder's `WORKER` thread. |
| 8 | `handoff()` rebuilds two Configuration contexts and re-splits six strings on every user message, under the store lock. | The prompt fragments are computed once per process (`handoffParts`, cached). |
| 9 | Bench-only `Recall` overloads (`topK(qv,now)`, `append(id,seen,v)`) let a future caller index a reply as user evidence. | Removed from `Recall`; the 0.16 benches call them through a new `BenchRecall` shim in the review sources. |
| 10 | AGENTS.md requires emulator verification of new settings; the PR ran none. | Still not run on a device (see below). `takuChats` was already documented in the preinstalled agent doc (`taku-open-access/SKILL.md`). |

## Checks run

- Memory release APK and test APK build; `test-host.sh` passes (13). The second memory build is ~15 s (tokenizer no longer reconverted).
- Broker compiles; Android API check clean (0 missing).
- Assistant app classes compile (app + broker + audio client), not packaged into an APK (the APK build runs a Node script).
- Broker/gateway host suites on the changed code: `test-native-turn-skills-host` 137, `test-native-routing-host` 148 + 54 + 17 (plus the pre-existing `CodexTaskOwnershipTest.readingImageHistoryKeepsTheStdioConnection` failure, which also fails on clean origin/main), `test-agent-gateway-host` (235 + ComposerState/InvocationGrant/Submission/PanelContext 333/Options/DiningPollSend/Connection/Delivery all pass), `test-execution-screens-host` 68 + 99, `test-workspace-execution-host` 135 + 606, `test-workspace-return-host` 28.
- [ReviewFixesCheck.java](ReviewFixesCheck.java): 36 JVM checks on language, dates, times, overlap, card rules, short turns and reply terms, each a reviewer example or its counterpart.
- [RecorderCheck.java](RecorderCheck.java) ([RecorderStubs.java](RecorderStubs.java)): 11 JVM checks with the real `MainReplyStream` on memory's own tasks, steer scope, the user-words flag, and the switch told vs. probed.
- `StoreTests.chats` gains a short-Chinese-statement case; compiled, not run (no emulator).

## Not covered

- **No device run.** The emulator relay is down and the linked Mac's shell has no adb, so `StoreTests` and the end-to-end flow (the GUI toggle, the `chatMemory` notice from the toggle, the `speaker` migration) did not run on a device, as AGENTS.md asks.
- **The assistant APK was not rebuilt** (its build runs `node ../agent-app/scripts/export-reply-contract.ts`). The Broker, bridge and app Kotlin/Java sources compile; the APK packaging and the agent-app side were not exercised.
- The `userWords` flag is read from the request only for a uid-1000 caller; this assumes the Taku app's gateway runs as system, as it does today (`android:sharedUserId="android.uid.system"`).
