# Taku Memory 0.19.0: lasting memory in the single main conversation

Date: 2026-12-02. Builds on 0.18.0 ([record](../taku-memory-0.18.0-2026-11-27/README.md)). Memory versionCode 23 / 0.19.0; assistant versionCode 82 / 20261202-assistant.

## Why

Taku now keeps one main conversation. The conversation goes on indefinitely, but the model sees only what is in its context, and once the runtime compacts older history, what the user said earlier comes back only through memory. 0.18.0 could keep each conversation turn and organize the user's messages into the user card at night. Four gaps remained:

1. **Off by default.** Conversation memory (`takuChats`) was off by default and needed Auto capture. Taku also needed "Agent access" (`queryEnabled`, off by default, set only in the Memory app) to read any memory, so a new phone remembered nothing.
2. **Nothing from before.** Conversations held before the switch was on were never kept, though the chat tasks are still on disk.
3. **No explicit memory.** The user could not ask Taku to remember or forget something.
4. **A day late.** The card changed only at the nightly organize.

## What changed

### On by default, and readable by Taku itself

`takuChats` defaults to on and no longer depends on Auto capture (`MemoryStore.chatsOn`).

What Taku (the Broker, calling as root) may read is decided by `MemoryStore.agentScope`:

| State | Taku reads |
| --- | --- |
| "Agent access" on | everything (as before) |
| "Agent access" off, conversation memory on, memory holds only Taku conversations | everything: the records, and the card, graph and board organized from them |
| "Agent access" off, conversation memory on, other apps were recorded | Taku conversation records (search and `get`) and remembered facts; no captured records, graph nodes, board, agenda, reminders or organized card |
| "Agent access" and conversation memory off | nothing |

Other apps reading memory through the signed or open-access APIs still need "Agent access"; `query` takes the Taku exception only when the caller is root (`MemoryProvider`).

"Memory holds other sources" is a stored flag (`otherSources`). On an existing store it is worked out once on open: captured records, or a board, card or graph with no conversation records (all from before 0.18). After that, the first captured record sets it for good.

The chats-only search (`Recall.Scope.chats`) adds `speaker<>''` to the keyword list, keeps only conversation vectors (`Recall.vecChat`), and skips graph nodes.

### Earlier conversations read back once

`MemoryMaintenance.readBackChats` runs in the 15-minute maintenance job. While conversation memory is on and the read-back is neither done nor refused, it asks the Broker (`BrokerClient` → `MemoryBridge` `importChats`) at most once an hour.

`TakuChatMemory.readBack` (Broker) works through the chat task directories:

- **Which tasks.** Those with `runtime-info.json` showing a started turn, whose request carries the user's words (`userWords`, below).
- **What it keeps.** The user's message (the task prompt) at the task's `createdAt`, and Taku's reply (`result.txt`, the readable turn) when `done` is `completed`, timed at the completion.
- **How much.** The newest 400 turns, sent in batches that stay under 90 KB and 100 items: one `content call` argument is limited to 128 KiB. The last batch is marked `last`.

`MemoryStore.chatImport` (memory) stores each item:

- **Filters.** Each item goes through the same `chatAt` filters as a live turn: hand-offs, secrets with their replies, short turns, forgotten digests.
- **Times.** Each item keeps its original time.
- **Duplicates.** Turns the live recorder already kept (same page) are skipped.
- **Organizing.** The user's messages that the graph's or card's cursor has already passed are queued (`graphRedo`, `cardBackfill`), so the next runs organize them once. The card's backfill segments do not move its cursor (`Organizer.profileSegment`).
- **Closing.** The last batch marks the read-back done and schedules a card pass.

If the user turns conversation memory off before the read-back has happened, it is marked refused and never runs, even after the switch is turned on again. Conversations held while the switch was off are not read back.

### Remembering and forgetting on request

- **`taku_phone.memory_remember`** `{text}` → `remember`:
  - Stores one sentence the user asked Taku to remember, or a lasting preference or instruction they stated.
  - At most 100 facts of 200 characters.
  - Secrets (`Privacy.SECRET`, `CHAT_SECRET`) are refused, card-like numbers are masked, and the same text is kept once.
  - Refused while conversation memory is off.
- **`taku_phone.memory_forget`** `{id | aboutYou | person}` → `agentForget`, exactly one target:
  - A remembered fact (`r12`).
  - A record Taku may read in its scope (in the chats scope, only conversation records).
  - An "About you" entry exactly as the card shows it, or a person on the card. These two go through the app's own delete (`deleteProfileItem`, kept suppressed).
- **On the card.** Remembered facts head the agent card on every turn, with their ids and dates (`agentProfileFor`). They are sent even with the card switched off for the assistant, and they are the whole card in the chats scope.
- **Organizer.** The card's organizer is told about them so it neither copies nor contradicts them (`Organizer.remembered`).
- **Memory app.** The user card page lists them, with delete (`forgetRemembered`). Forgetting marks memory revoked, so threads that saw the old card are told.
- **Permissions.** Both tools are phone operations: blocked in read-only conversations, and approved per call in "ask" mode, with their own approval texts.
- **Harness.** The memory policy in `taku_harness.json` says when to use them.

### The card catches up after a pause

Each live user message schedules job 4104 (`MemoryMaintenance.cardSoon`) with a five-minute minimum latency; the next message replaces it, so a long conversation waits until it pauses.

When the job runs, `cardDue` checks three things: organizing is on, the last run did not fail within 30 minutes, and there is new content past the card's cursor or a backfill. If so, `Organizer.startCard` runs the card step alone, on the nightly cursor. The graph and board stay nightly.

### Only the user's words are recorded as the user's

`TakuChatMemory.userWords` is shared by live recording and the read-back. It rejects four kinds of chat task:

- dining ride and booking steps;
- tasks Taku Memory started (`memoryNudge`, `memoryId`): the reminder and suggestion hand-offs, which 0.18's recorder would have kept as user messages;
- background screen suggestions, which attach the screen without a composer request;
- tasks on threads started with their own developer instructions, which live recording also skips.

## Checks run

- Memory release APK and component test APK build. `test-host.sh` passes (13 checks).
- Broker compiles; Android API check clean (0 missing).
- Broker host suites, all compiling the changed code:
  - `test-native-turn-skills-host.sh`: 123 checks.
  - `test-native-routing-host.sh`: 148 + 54 + 17. In this suite, `CodexTaskOwnershipTest.readingImageHistoryKeepsTheStdioConnection` fails on unchanged `main` too.
  - `test-builtin-skill-host.sh`: 69. `test-execution-screens-host.sh`: 49 + 99. `test-ride-review-host.sh`: 13 + 27 + 13. `test-session-stream-host.sh`: 116 + 36.
  - `test-system-ai-host.sh`, `test-taku-account-host.sh`: pass.
  - `test-workspace-execution-host.sh`: 102. `test-workspace-return-host.sh`: 28.
- Broker recorder on the JVM ([TakuChatMemoryCheck.java](TakuChatMemoryCheck.java), [ChatStubs.java](ChatStubs.java), [broker-chat-checks.txt](broker-chat-checks.txt)): 21/21 checks with the real `MainReplyStream`. The 0.18.0 copy (16 checks) still passes against this code. New in 0.19:
  - Tasks Taku Memory started and background screen suggestions are not sent; a composer message with a screenshot is.
  - The read-back keeps chat tasks that carry the user's words and started a turn, in time order, each at its time, with the completed turn's reply.
  - A turn that did not complete keeps only the user's message.
  - The read-back sends the newest 400 messages in batches that fit one argument, the last marked.
- Component tests (`StoreTests.persistentChats`) are compiled but not run. They cover:
  - on by default and without Auto capture; a message making the card pass due;
  - the chats scope: search returns only conversation turns, no board or agenda, captured records unreadable, other apps still refused;
  - remember: kept once, secrets refused, the length limit, ids on the card, chats-scope card holding only facts, facts first with Agent access, the organizer told;
  - forget: exactly one target, a remembered fact, a conversation record, captured records refused in the chats scope;
  - read-back: live turns skipped, a secret and its reply dropped, original day kept, queued for graph and card, closed by the last batch, refused after the switch was turned off and not resumed when turned on again.

## Not covered and risks

- **No device run.** The emulator relay is still down, and the linked Mac's shell has no adb, so `StoreTests` did not run. Nothing ran on a phone: the default switch, the scope rules, the read-back from real task directories, the card pass job, or the new tools in a real conversation.
- **The assistant APK was not rebuilt.** Its build runs a Node script from `system/agent-app`, which was not run here. The changed `taku_harness.json` was only checked to parse.
- **The organizer's new input was not evaluated with a model.** That input is the remembered facts in the card step, and the read-back backfill. Neither did a model see how often Taku calls `memory_remember` or `memory_forget`.
- **Scope cliff.** Turning on Auto capture without "Agent access" narrows what Taku reads: once the first captured record arrives, it loses the organized card and keeps only conversation records and remembered facts. This is deliberate (the card mixes sources), but users may notice.
- **Heuristics.** Background screen suggestions are recognised in the read-back by a screenshot without a composer request; live recording also recognises their threads. A future composer path that attaches a screenshot without a composer request id would be left out.
- **Costs not measured.** One card call after each pause, plus organizing up to 400 read-back messages once.
