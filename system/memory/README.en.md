# Taku Memory 0.19.0

## Timeline

Memory opens on the timeline: today at a glance, filters (All, Saved, Notes, Seen, Chats) and cards by day, read from the saved library and the memory store, in Android's light or dark mode. The top-left button or a right swipe opens the drawer with Memories, Saved, Saved memories, Suggestions and Settings. The search button opens the combined search in Memories.

`MemoryActivity` keeps its `page` extra (`saved`, `explicit`, `settings`, `sources`, `decisions`) and adds `memory` for the previous list; without it the timeline opens. Agents read the same data: saves and notes through `queryEntries` on `content://org.agentos.notebook`, captures and conversations through `browse` on `content://org.agentos.memory.open-access` once Agent queries are allowed in Settings.

## Synced saves

Saving something in a browser, Xiaohongshu, Instagram or YouTube also keeps its title, and in a browser the link, in the saved library's inbox. Each app has its own switch, all off by default and independent of page capture. Both use the accessibility grant of `ObservationService`.

- **Switches**: `saveSyncBrowser`, `saveSyncXiaohongshu`, `saveSyncInstagram` and `saveSyncYoutube` in `configure`. **Status**: `saveSync` on `content://org.agentos.memory.open-access` reports whether accessibility is granted, whether the service is connected, and each app's switch and count for the last 7 days.
- **Recognition** (`SaveApp`): only a button whose whole label or view id matches. Within 2 seconds of the click the button has to change from not saved to saved, or one of the notice controls listed in `notices` has to appear or change its words after the click; otherwise the click is dropped. A notice already on screen at the click does not count, even with the same words, and neither does a toast, which names no window. When the app changes the button before it sends the click, only the notice counts. Chrome closes its menu with the tap on the star, so no click is ever reported; there the browser's own bookmark panel (`bottom_sheet`) starts the save as it opens. When it appears or changes its title it has to be visible and its title has to say "Bookmark saved", and the panel has to name the folder. The reading list does not count, because that may be a link in the page. Every other app and every other notice needs a click first. After two saves within 2 seconds a notice could belong to either, so the second needs its button.
- **Extraction** (`SaveSync`): a window that refuses capture is ruled out first, then the save has to be confirmed, and only then is the title read by view id, or in a browser from the page's document node without entering the page. When that node has no title, as in Chrome 159, the window's title is used without the browser's name in front: "Chrome: Example Domains" is kept as "Example Domains". If only the browser's name is left, or it is a blank new tab, nothing is saved. Every node is fetched alone, without its surroundings, and the screen is never searched by text. A browser's address is kept only while its field is out of focus and shows a complete `http://` or `https://` address; when the browser hides the scheme there is only a title.
- **Withdrawal**: a click anywhere else (removing the save included), a scroll, leaving the window even if the user is back, a lock or any settings change since the click voids the save, also while it waits to be written. One check (`stands`) is asked before and after reading and again inside the library's lock: the button is still in place and still saved, and a browser still shows the same document, window title and address text (an address bar scrolled out of sight does not count). A window title that changed after the click, or a web view reporting new content, voids the save too. The one exception is the first such report within 0.25 seconds of the window regaining focus: it comes from the menu closing, so the page is compared instead. A page scrolling by itself does not count. Also dropped when the title is missing or not the only one, or a password is being entered.
- **Storage**: numbers in the title are masked; a credential, or a link with a number in it, refuses the whole item. One entry per user, app and link (`capture_key`), with `kind` `saved`. A title alone does not identify an item, so without a link only a repeat from the same app with the same author and title within a minute is left out. The author is compared, not kept.
- **Limits**: labels, ids and messages for Xiaohongshu, Instagram and YouTube come from public sources and earlier records in this repository and have not been checked on a device. A redesign can stop recognition; what is not recognized is not saved. In these three only the Material library's `snackbar_text` is known as a notice; one an app draws itself is not recognized. A single-page site that changes page before the title is read goes unnoticed if only its address changes and its window title does not, so the new page's link may be saved. When a page changes its own title after the save, such as an unread count, that item is not kept.

## Event sources

In **Settings → Event sources**, select one occurrence in the next seven days. It appears here by default. Optionally request a reminder 15 minutes before it starts. Android may defer delivery. A local or default calendar alert takes priority. Email-only reminders do not. If a task proposal for that occurrence is already visible, Memory skips its own alert. A blocked alert can retry while the meeting is still upcoming. A moved, cancelled, hidden or declined event drops out on revalidation. Select the new occurrence to follow it.

Link a shared plan for the exact same interval and an authorized notebook excerpt if relevant. A matching time alone never links records. The link follows the selected revision and disappears when the grant is withdrawn or the original is deleted. The system calendar stays separate from the Memory library.

Enable delegated tasks to follow terminal outcomes of suggestions and reminders handed off from Memory. Tap the entry to view that exact task result. The original task notification stays in charge of delivery. Arrivals show the configured place ID without its coordinates. Optional community hints show presentation and acceptance receipts from existing sources without starting new location watches or reading images. These switches default to off and apply to new activity. No event-source decision uses a model call.

## Personal reminders

Choose a notification app and opt into review in Memory or conflict cards on Home. The local example uses no quota. New checks require explicit model consent and leave existing subscriptions intact. The model extracts the invitation time, then local retrieval checks shared plans. Turning the preset off withdraws pending results and cards. Inspect current reasons, evidence and the daily allowance on the same page. See [trusted controls](../assistant/assets/skills/taku-open-access/references/assistant.md#personal-reminders).

Consent applies to the current model connection. Changing provider, runtime or organizer model requires confirmation again. Adjusting the daily limit preserves current decisions and ordinary reminders. The bundled Claude and DSH adapters cannot confirm temporary, read-only, tool-free sessions, so personal reminders withhold notification text from them.

Use **Add a plan** here or in Saved memories. Check the times before saving. Plans default to private. Allow use for each plan you want to compare. Editing a plan updates Memory and leaves the calendar unchanged.

Personal presets screen messages on device for times and invitation cues. Locally skipped posts cost no personal checks. This can miss informal invitations or admit unrelated timed messages. When only the start is known, a plan covering that instant gives a busy-start reminder. Taku cannot determine the overlap duration or conclude you are free from an unmatched start.

## 0.19.0 · Memories and saved items

Choose **Remember excerpt** on a text note in Saved. Keep one continuous passage from the title or body and decide whether Taku may use it in relevant replies. The default is private. Memories shows the latest shared entries. Open Saved memories to filter by permission, inspect the original note, correct an entry, withdraw permission or forget it.

Editing or deleting the original note removes the linked excerpt on the next read. Editing the excerpt itself makes it an independent memory. Withdrawing the excerpt leaves the original note available through saved-item tools. Existing messages remain in their conversations. Saving a note alone does not add it to the personal profile.

Taku Memory now includes Notebook collections, screenshots, source links, notes and arrival reminders. Search both stores in Memories. Create and edit notes in Saved, manage folders and open original posts in Manage lists. Configure screenshot capture and arrival reminders separately. Saved items do not expire with automatic memories.

Full access permits direct Agent reads and writes. Ask mode requires approval for writes and read-only mode blocks them. Letting the assistant use something, clearing automatic records and switching a setting on ask the user in every mode. Saved items, notes and automatic records can each give an excerpt to remember: it stays as taken when the original is edited, and stops being used when the original is deleted. Private memories remain local. The UI labels Agent-created memories. [Agent operations](../assistant/assets/skills/taku-open-access/references/assistant.md#personal-library) · [Upgrade from separate apps](../notebook/transfer/README.md)


[中文](README.md) · [Content-aware titles and suggestions](../../docs/reviews/taku-memory-content-2026-10-22/README.en.md) · [Daily-app acceptance](../../docs/reviews/taku-memory-daily-apps-2026-10-22/README.md)

One standalone Android APK, `org.agentos.memory`, combines automatic local memory, a native library, and proactive suggestions. It has its own UID and private SQLite database. Existing on-device Magpie owns models and credentials; the existing Assistant and TaskBroker own Agent execution.

Across `0.8.0`–`0.16.0`, Taku Memory adds quantized on-device vector search (~37 MB APK) with parallelized recall (`0.16.0`), English privacy rules, selectable low-cost nightly consolidation, experimental proactive bedtime/message reminders with deadline/attendance conflict checks and pre-delivery recheck, "Hand to Agent" read-only tasks, and optional Home Feed cards (`feed/publish` and `feed/generate`) with lifecycle retraction and reaction read-back (`nudges`). Build and install the matching Broker from the same commit (`agentos-task-broker`: `MemoryGen` and `HarnessContext`); updating only the Memory APK leaves nightly organizing retrying every 30 minutes without affecting capture, retrieval, or per-record analysis. Before ROM builds, run `python3 scripts/prepare-memory-vectors.py` to fetch the pinned vector dependencies.

## Saved memories (in development)

Open **Saved memories** from the library or run `adb shell am start -n org.agentos.memory/.MemoryActivity --es page explicit`. Entries you add on the phone may be used by the assistant unless you turn that off. You can edit, allow use, stop use or forget an entry. Forgetting removes the body and keeps identifiers to prevent replay. Original conversations and previous answers stay in the chat app. The retention period clears automatic records and what was derived from them. It never removes saved memories.

Both stores are encrypted (AES-256-GCM) with a key held by the phone's secure hardware and usable only while it is unlocked. Without such hardware writing is refused; nothing falls back to plain text. A plain library from an older version is copied into an encrypted one after the first unlock, compared row by row and replaced in one step, and an interrupted copy starts over. An existing `memories.db` that is empty, not a database or has no version is kept and reported as `MEMORY_LIBRARY_DAMAGED`; an empty library never takes its place. While the phone is locked every read returns `DEVICE_LOCKED`. Only turning switches off and withdrawing permission still work then. They take effect at once and are completed before the first reading after the unlock. Passwords, verification codes and tokens are not stored, and identity, bank card and phone numbers are masked. Links are decoded layer by layer before they are checked. Deleted screen records, conversations and saved items can be restored for 24 hours, then they are erased. Text inside screenshots is not read on the phone, so a screenshot is not checked for sensitive content before a model files it.

An excerpt keeps the words as they were saved. It is marked when the original note changes and stops being used when the note is deleted.

In chat, try “Please remember that I prefer quiet restaurants.” The `memory_remember` tool takes an exact excerpt from your current message, up to 96 UTF-16 units. In ask mode, choose **Save and allow use**, **Save privately** or **Cancel** in the conversation. A successful receipt contains `id`, `revision`, `source` and `allowUse`. Retrying the same request returns the existing entry. In ask mode, `memory_manage` asks before editing, stopping use or forgetting a shared entry. Manage private entries and longer text in the local editor. The chat flow requires a matching Assistant and Broker.

You can confirm several distinct excerpts from one message and choose a different permission for each. Saves and edits preserve internal spaces. Trusted manual `explicitSave` calls require `allowUse:false`. Manual entries can be shared in the local editor. Trusted callers can use `explicitRevokeAll` to withdraw all individual grants in one operation. It returns the count and preserves local entries and the general history setting.

Individual consent allows first-party Agent retrieval and may share that entry with your chosen model for relevant answers. It leaves automatic capture, conversation recording and general history access unchanged. Switching off general access also revokes current individual grants. Switching it on keeps private entries private. Saved entries stay outside automatic organization. First-party search returns literal matches first and adds semantically related shared entries. The [preinstalled Agent guide](../assistant/assets/skills/taku-open-access/references/assistant.md#memory) documents commands, parameters and errors.

### Confirmed plans and incoming invitations

Ask Taku to remember your timed commitment and specify the date, interval and time zone. Sharing a plan lets it participate immediately, even without a profile. Private entries stay out. A reschedule requires an explicit new interval. Editing just the text clears the time. Calendar remains unchanged.

Under Memory settings choose one app for **Compare invitations** and grant Android notification access. When a shared plan is active, eligible notification text may go to the selected model and use quota. This permission does not enable recording. Existing capture settings, message reminders and independent event subscriptions continue to apply. Before sending notification text, Taku checks the current version, access and whether a shared plan is still current.

The model identifies the invitee and interval. The phone compares absolute times. Ambiguous times, other people's plans and adjacent intervals create no conflicts. The correlation lasts for the active notification in the current process. Removal, disabling the source or disconnecting the listener clears it. The [Agent guide](../assistant/assets/skills/taku-open-access/references/assistant.md#confirmed-plans-and-invitation-checks) covers reads and version checks.

Update Memory and Taku Home together. Turn on **Schedule conflicts on Home** separately. This switch starts off and applies to new notification versions. Turning it off withdraws current cards and actions. An ordinary suggestion waits up to two seconds at delivery for a comparison. A late conflict cannot add a card after a regular reminder has claimed this version. Explicit event subscriptions remain independent.

The hint under the switch and the trusted `invitationStatus.home.state` field use the same setup check. The `ready` state means local setup is complete. Model availability, quota and actual presentation depend on the next notification and its comparison. See [settings and integration checks](../../docs/reviews/memory-schedule-conflicts/README.md).

Multiple shared plans overlapping a single invitation appear on one card. Overlap minutes count each minute once. Choose **View plan** to inspect the individual citations. **Correct memory** saves the text and times together and rechecks the conflict. **Ignore this conflict** hides this revision without changing the plan or its grant. **Draft reply** prepares editable wording locally from the invitation time. Copy it to use in a conversation. Taku never sends it automatically.

Consumers can observe decision changes and revalidate a stable decision ID and current revision. Home stores only opaque placement and removal preferences for these transient cards. Restart withdraws previous decisions. The [structured session API](../../docs/schedule-decisions.md) accepts final observations from trusted Live Mode and Skydive adapters. No live calls or screen capture are connected yet.

On a disposable emulator with the default deny policy and an ungranted fixture app, install Memory, Assistant and the test APK and start the Broker. Run `python3 system/memory/tests/test-invitation-access.py --serial emulator-5594` with the actual serial. The test temporarily selects the stock messaging app, checks all six trusted invitation methods before and after granting ordinary Memory read/write access, then restores the fixture settings.

Ordinary reminders track the Android notification version even for apps outside invitation comparison. Removal or replacement cancels queued work. A repeated receipt for the same version lets the original job resume once. A missing plan, a changed comparison model or expiry of a replay marker does not cancel an ordinary reminder. Revoking source access invalidates existing work permanently. System hints, Android notifications and Home writes recheck eligibility at publication and request withdrawal if cancellation races a write. Clearing automatic records cancels reminders still being written or queued. On a locked phone, a reminder that has not been sent waits for the unlock and one that has been sent is never sent again. A raw notification event that has not been passed on by then is dropped. A bedtime brief is not sent after its day.

Run `bash system/memory/tests/home-conflicts/run.sh emulator-5594` with the isolated emulator serial and the existing SDK and Kotlin compiler. The test package runs the production Feed code. It checks the state collected by the UI, migration, revocation, late responses, retry, pinning, expiry and dismissal across restart.

Install the matching Memory build with the same development signature first. The Home checks also read a real cross-process snapshot and cover cold start, reset, partial expiry and revocation during draft handoff. Ask Taku pre-fills only the time summary including its zone. The test uses Assistant's request validation and draft storage in a private test directory, then checks the draft and revision in a new process. Thread creation and transport are simulated. No message is sent. For notification listener integration, pass `--live-feed` after the serial on a disposable AVD without the launcher or Feed stub. This registers the test package under the real Feed authority.

On an isolated emulator without the full Home app, build with `bash system/memory/build.sh` and `bash system/memory/build-tests.sh`, install the matching Memory APK and run `bash system/memory/tests/notification-delivery/run.sh emulator-5594`. The fixture occupies the Home provider authority. It controls the timing of fixed and generated card writes to verify cancellation and late acknowledgements.

### Current facts, history and cross-source forgetting

Search defaults to `view=current`. For previous values, cancellations or changes, the model can request `view=history` on `memory_search`. Date limits still refer to capture time. Neither view expands access. See the [on-device commands](../assistant/assets/skills/taku-open-access/references/assistant.md).

- The organizer reports full provenance in `evidence` and the subset supporting the final value in `currentEvidence`. Older multi-source inputs without the subset retain the final node and keep the ambiguous observations available in history.
- At a transition, match existing copies by device-local day, observation text and source. Two notification sources also need a matching sender. New invitations rely on notification identity and revision for replay checks. Another sender can send the same message after an earlier event ends.
- Forgetting removes matching lines from existing captures and preserves unrelated lines. Original mixed versions remain in local management history only. Editing a copy does not restore its prior excluded revisions. The board and graph match dismissed occurrences by date and start time. If another board row matches the same rule, only the selected row is dismissed and no ambiguous rule is saved.
- Current search removes cancelled, completed and superseded nodes and exclusively historical evidence before keyword ranking, vector ranking and relation expansion. Each new revision keeps current support separately from its full deletion lineage. Forgetting a cancellation leaves the original invitation historical. Forgetting a room preserves a separately confirmed time. When only part of a previous version is still supported, only the surviving current sources go back to the organizer. Shared evidence survives while it supports an active fact. Legacy nodes without a separate support list use their original evidence.
- Capture time alone cannot establish truth. Raw observations carry `observed`, retired evidence `historical`. Confirmed plans remain readable in history when they end. Even previously issued citations expire at the end time. Automatic context and chat citation operations recheck eligibility. Matching stale entries are filtered from the board and profile supplied to the assistant.
- Forgetting removes matching automatic copies from model retrieval, citations and later organization while keeping the other documents in local management. Automatic recapture of the same content is suppressed for 30 days across sources. Matching normalizes case, whitespace, character width and terminal punctuation. A notification sender is separate from its message. Promotion, revocation, retention expiry and deliberate new saves have independent semantics.
- An organizer output that reproduces the same forgotten structured fact is suppressed, including each observation that only supports it. Other facts sharing the source can still use it. Similar topics, time changes and arbitrary paraphrases are not treated as equivalent. A reworded observation may remain visible before organization. Board and card deletion rules also apply to graph entries without deleting the source document.

On an isolated emulator build with `TAKU_TEST_VECTORS=1 bash system/memory/build-tests.sh`, install the test APK and run `adb shell am instrument -w -e suite validity org.agentos.memorytests/org.agentos.memory.StoreTests`. The suite uses the test package's own database.

### Immediate recall before a reply

The Broker reads the current `context` over Binder without launching a command process per turn. A timeout is recorded separately and never reuses earlier excerpts. A new conversation can use individually shared entries immediately. With general history and the assistant card both enabled, the selector also considers card preferences and up to 400 user chat records from the past seven days after the last card update. Without a card it uses the same time window. Capture and conversation recording still govern new writes. The board has its own sharing switch.

Questions about saved facts can retrieve individually authorized entries and current note excerpts even outside the recommendation classifier. This lookup combines semantic similarity with matching terms, giving more weight to words specific to a candidate. It does not expand chat or profile access. Recognized requests to skip preferences suppress immediate excerpts. When the user says “don't use my memory”, automatic context also omits the board and profile for this turn without changing sharing settings.

Selected preferences and verbatim evidence share a limit of two whole entries and 300 Unicode code points. Board duplicates are skipped. Unrelated requests may receive no evidence. People, upcoming plans and the board retain their separate budgets. After an edit, withdrawal or deletion, the next turn replaces or clears the affected modules, including in an existing thread. Previously delivered messages cannot be recalled. Selection alone does not establish use in the answer.

The source line under a reply opens the original quote, origin and capture time. You can edit or forget a cited entry there, or stop sharing an individually saved entry. The reply remains after an edit. Old references become unavailable. Sources can come from automatic selection or eligible tool results in the same turn. With the assistant card off, history search can still find your messages if allowed, but those messages cannot be cited. Individually shared entries remain eligible. Opening a quote requires current access to its original revision. The context audit retains selection metadata and revisions. Upgrading removes memory excerpts from earlier snapshots and injection receipts. The [preinstalled Agent guide](../assistant/assets/skills/taku-open-access/references/assistant.md#memory-cited-by-a-reply) documents the corresponding commands.

After installing the test APK below, run `adb shell am instrument -w -e suite immediate org.agentos.memorytests/org.agentos.memory.StoreTests` for this path. See [training and evaluation](tools/recall/README.md) for the data and limitations.

[Emulator screenshots and citation checks](../../docs/reviews/taku-memory-citations-2026-12-16/README.md)

From the repository root, run the following against an isolated emulator. The test uses a separate app data directory.

The explicit suite checks that an ordinary caller cannot write or revoke grants through the installed Memory provider. Install the matching app before the test APK. Set `ANDROID_SERIAL` to the disposable emulator. The default suite also requires the matching Assistant APK for its gateway check.

```bash
: "${ANDROID_SERIAL:?Select the isolated emulator}"
bash system/memory/build.sh
adb -s "$ANDROID_SERIAL" install -r system/memory/out/TakuMemory.apk
TAKU_TEST_VECTORS=1 bash system/memory/build-tests.sh
adb -s "$ANDROID_SERIAL" install -r system/memory/out/tests/TakuMemoryTests.apk
adb -s "$ANDROID_SERIAL" shell am instrument -w -e suite explicit org.agentos.memorytests/org.agentos.memory.StoreTests
```

## On-device intent classification (in development)

Short user messages, questions about earlier Taku replies and requests in notifications use three heads on the existing local encoder. Explicit `takuReplies` settings take precedence. Home cards reuse the notification decision. Privacy, permission checks, date parsing and notification review remain separate.

See [training and evaluation](tools/intents/README.md) for the synthetic test results. The LongMemEval and LoCoMo scores below apply to the original 0.18.0 build.

## 0.18.0: remembering Taku conversations, and searches that reach further

Memory recorded what other apps showed but never what the user told Taku itself, and an Agent's search returned at most 10 records (20 through the API), which was too few for questions that count or order things across many days.

- **Taku conversations.** A new switch, **Remember Taku conversations** (`takuChats`, off by default, also needs Auto capture), keeps each turn of the main Taku chat. The Broker sends the user's message when the turn starts (the composer's or Live Talk's text, without attachments or panel context), a message sent while Taku is still replying once the runtime accepts it, and Taku's reply when the turn completes (the readable text of the reply card). Steps the app composes itself (dining), background screen suggestions and the Broker's own screen-interaction turns and notes are not sent. The user's messages are ordinary evidence: searched, organized into the graph, quoted on the user card. Taku's replies are stored with speaker `assistant`, but search reads them only when the query asks what Taku said ("the restaurant you recommended", "our previous conversation", "你上次推荐的") or the caller passes `takuReplies:true`, and the organizer and the card never read them, so memory does not feed on its own output. Messages memory itself handed to Taku (home-feed prompts, recent reminders), turns with a password or one-time code and turns sent while the switch was off are dropped with their replies; card-like numbers are masked. The organizer and the card attribute a chat message to the user, not to Taku. Only a steer the Taku app marks as the user's own words counts (the Broker honours the mark only from the Taku app's UID 1000); text agents or ADB steer into the turn is not kept, and neither are tasks memory itself starts (a reminder handed to the Agent, an accepted organization suggestion). A local classifier now distinguishes brief user updates such as “paid” from acknowledgments such as “ok”. Memory tells the Broker whenever the switch changes, and its maintenance job tells it again periodically, so turning it on takes effect from the next message; while it is off the Broker sends nothing and no longer starts a process a minute. An "off" not repeated for half an hour expires and the next message asks again, so with an older memory turning the switch on takes effect within half an hour. A question about what Taku said also finds a reply through the user's question in the same turn ("the deli near the Vatican" finds "Try Pizzarium on Via della Meloria"). Screen capture of the Taku app stays off (`neverObserved`). The library shows such records as "You: …" and "Taku: …".
- **Searches reach further.** `search` returns up to 50 records (20 before), and each ranked list is as deep as the limit. Optional `from`/`to` (`YYYY-MM-DD`) search only records first seen on those days (evidence only). Items carry `seenAt`, the local date and time, and `speaker` for conversation turns. The phone tool `memory_search` takes `limit` (default 20, was fixed at 10), `from`, `to` and `takuReplies`. Its description and the harness policy ask the Agent to search several times with specific words for questions that count or order things and to list items with their dates before totalling, to pass dates for questions tied to a time, to read cut excerpts with `memory_get`, and to say so when memory holds nothing about the question or contradicts it.
- **Longer excerpts for the user's messages.** Search items for the user's own messages hold up to 800 characters (400 for pages and Taku's replies); items that continue are marked `cut`. The guidance also says that the latest record is the current state when records disagree, and that advice should build on what the user said about the subject.
- **LongMemEval_S.** With each haystack stored as Taku conversations and Sonnet 5.5 searching memory itself through the new tool, 469 of 500 questions are answered correctly (93.8%, judged by Sonnet with LongMemEval's prompts). 0.17's single top-20 search scored 86.0%. Temporal questions rise from 82.7% to 94.7%, multi-session ones from 74.4% to 88.7%, knowledge updates from 93.6% to 97.4%, and abstention from 76.7% to 96.7%. All of a question's evidence reached the reader in 96.0% of questions. The guidance was tuned over three runs on this same set, so the figure is optimistic. On LoCoMo, which nothing was tuned on, the same setup scores 88.3% with the Mem0 paper's judge and 93.2% with Mem0's 2026 judge (1,540 questions). Giving Sonnet each chat's whole history instead (about 26k tokens, no memory) scores 93.8% and 96.1%: at that size, search still misses scattered evidence, mostly on multi-hop questions. The search ran in a Python mirror of `Recall.search`, not on a phone.
- **Costs.** The keyword index is rebuilt with the speaker column (`memory_kw2`) by the maintenance job. Each kept turn is one record with one vector.

Not yet run on a device or emulator; the assistant APK, which carries the harness policy, was not rebuilt. See the [0.18.0 acceptance record](../../docs/reviews/taku-memory-0.18.0-2026-11-27/README.md).

## 0.17.0: Chinese and English, and search across them

Memory was built for Chinese: its vector model read only Chinese, and the local rules for reminders and priorities knew only Chinese words. 0.17.0 supports Chinese and English, and a language counts as supported only when the privacy rules can read it.

- **Multilingual vector model.** bekko-embedding-v1-a8m (MIT, 100+ languages, 384 dimensions) replaces bge-small-zh-v1.5. Its tokenizer is ported to Java (`Bpe`) and reads a compact table built from `tokenizer.json`. Token ids matched the reference tokenizer on 603 of 603 texts, and the Java vectors matched the Python pipeline (lowest cosine 1.000000 over 208 texts). On a phone-style test set of 76 records and 72 questions, the right record comes first for 89% of questions (43% before) and within the first five for all of them (62% before). A question in Chinese now finds an English record, and the reverse. On 300 Chinese MMarco queries, MRR@10 is 0.911 against 0.802 for the old model. Stored vectors are recomputed by the maintenance job, as the model id changed. The user card's relevance floor is recalibrated for the new score scale (0.45 → 0.30).
- **English local rules.** The reminder check reads English day words (tomorrow, Friday, next Monday, the 22nd, Dec 5), times (7pm, at 7 tonight, noon) and requests (can you, let's, a question mark), and English words count toward topic overlap. Recall reads English priority words (late fee, due, booked, birthday, daily) and month-name dates in card notes. Each rule table is kept per language.
- **Questions in search.** A question never appears verbatim in a record ("期中论文明天要带什么材料", "when is my dental cleaning"), so keyword search now uses its content words instead: Chinese is cut by Android's ICU dictionary, function words are dropped, and every remaining word must be present. This applies only when at least two content words remain; in testing, requiring a single broad word put lookalike records first.
- **Languages gated on privacy.** `Privacy.RULES` holds the sensitive-topic rules per language, and `Lang.SUPPORTED` is its key set (`zh`, `en`). Text in any other language (detected by script, and for Latin script by telltale words and accents) fails closed: it is treated as sensitive, so it stays out of the user card, the agenda lists and the context a reminder is written from. It is still stored and searchable. Supporting a new language starts with its privacy rules; StoreTests checks that every per-language table covers exactly the supported languages. `status.languages` and `status.vectorModel` report both to Agents.
- **Costs.** The APK grows from about 37 MB to about 152 MB, with the model. Release builds map the uncompressed model and tokenizer directly from the APK. Encoding a Chinese passage took 11 ms against 8 ms for the old model on a desktop CPU.

Not yet run on a device or emulator. See the [0.17.0 acceptance record](../../docs/reviews/taku-memory-0.17.0-2026-11-27/README.md).

## 0.16.0: faster recall, same results

Search, shared by Agents (`memory_search`, open-access `search`), the Suggestions page and the user card, now returns the same ranked results in less time. On a cloud test machine a whole-sentence question took about 12 ms instead of 29 ms at 10k memories, and about 55 ms instead of 159 ms at 50k.

- **Vectors run alongside the keyword scan.** The query vector and the evidence top 30 run on a `memory-query` thread while the caller scans keywords and node text. The last 64 query vectors are cached. The model's first load takes its own lock, so a cold start no longer blocks other searches.
- **Only the top 30 are kept.** Evidence vectors live in plain arrays, and scoring keeps the best 30 as it goes. Equal scores keep the earlier row, as the previous stable sort did.
- **Nodes are prepared once.** Lowercased node text and `related` sets are computed when nodes load; the one-hop expansion builds its reverse map once per search.
- **Cheaper keyword SQL.** A covering index `memory_kw(first_seen,id,title,head,fresh)` lets the newest-first scan read the index alone. Existing databases get it from the 15-minute maintenance job. Terms without cased letters use `instr()` instead of `LIKE`; terms with letters stay case-insensitive.
- **Pruning is throttled.** Search prunes at most once a minute instead of every time; changing settings makes the next search prune first.

Rankings match the previous code entry by entry on 16 queries at 1k, 10k and 50k memories. Debug builds add a read-only, root-only `benchSearch` hook for timing each stage on a device. Not yet measured on a device. See the [0.16.0 acceptance record](../../docs/reviews/taku-memory-0.16.0-2026-11-20/README.md).

## Current Feed event protocol

Feed no longer caps publications at 100 or evicts old cards. Memory consumes finite `/events` replay and stores the processed checkpoint in kv `feedFeedbackCursor`. Disconnects keep the previous cursor; replay deduplicates by event cursor. Reminders retain their latest 20 feedback entries. Accepted actions show `selected`, without claiming an external effect completed. The GUI suggestions page, public Agent `nudges`, and existing root/Broker `nudge` read the same feedback. Legacy launchers without `eventCursor` still use `recentActions`. The 0.15.0 notes below describe that older contract.

A reminder's notification, system hint and Home card stay in step. When read-back finds that the user removed the card, chose one of its buttons or handed it to Taku on Home, memory clears that reminder's notification and hint; pinning alone keeps them. When the user hands a reminder to Taku from the notification or the Suggestions page, memory clears the hint and the old notification (the notification then shows the hand-off status) and retracts a message reminder's Home card unless the user pinned it. The evening brief card stays up until the next brief replaces it.

## 0.15.1: five bugs fixed

After #38 and #33 landed on main, memory was checked again against the home feed's real code:

- **Agents could not list reminders**: `nudges` was not on the `org.agentos.memory.open-access` allowlist. It is now, and the agent docs show the command.
- **An emoji could stop the whole card**: the home feed counts the pin label (≤24) and detail (≤32) in UTF-16 units, where an emoji takes two. Memory cut by characters, so a name or reminder with emoji could run over and the card was refused. Cuts now count UTF-16 units and never split an emoji.
- **Cards the home feed's AI made could stay up**: they have no expiry of their own, and memory only retracted them after a successful nightly organize or with the next reminder. The 15-minute maintenance job now checks too: it retracts cards that are due, reads reactions back when recent reminders have cards, and takes everything down when the feed cards are off, deciding locally before it calls the home feed. Reading back more often also keeps reactions from being pushed out of the home feed's shared 50-entry log.
- **The new Taku home could become a recording source**: memory never recorded itself or the Taku assistant (`org.agentos.assistant`), but the new home and Taku chat moved to `org.agentos.agent`, which was not excluded. Selected under "Apps to record", it would feed memory its own reminder cards and what Taku said. Memory itself, both Taku apps, the system display and System UI are now never recorded, even when selected, and are left out of the app list; `status` lists them as `neverObserved`.
- **The newest reminder of a kind sat at the bottom**: the home feed keeps equal ranks in publishing order. Ranks now add a tiny share of the time (about 0.018 now, 0.0003 a year), so the newest of a kind comes first and the three kinds keep their order.

Five new component checks; `cut` and `rank` pass 9 checks on the JVM; the emulator run is still outstanding. See the [0.15.1 acceptance record](../../docs/reviews/taku-memory-0.15.1-2026-11-10/README.md).

## AI-designed card bodies (`feedDescribe`, off by default)

`feedDescribe` is the one AI design switch for every card memory puts on Home, reminders and invitations alike: Let the home feed's AI design cards, shown once Show on the home feed or invitation cards are on.

- **Off**: cards carry `ui.body:"summary"`: the summary, and the buttons Home draws. No model is called. The bedtime brief puts every item into its summary of at most 200 characters (`FeedCards.briefSummary`), shortening the long ones alike when they do not fit.
- **On**: cards carry `ui.brief` (fixed text that quotes no reminder) and `ui.params`. The card is on Home at once with its summary and buttons, and Home has Taku Assistant design the body afterwards; see the [Home contract](../agent-app/modules/taku-home/CONTRACT.md#card-bodies).
- **Generation**: each turn of the switch adds one to `feedDescribeGeneration`. A card carries its own `ui.designGeneration`; Home compares it with `designs` in the invitation snapshot before it asks for a design and before it attaches one, and does neither when they differ.
- **Turning it off**: `ProactiveNotice.undesign` publishes the cards still on Home again as their summary. Home refuses one the user removed with `CARD_REMOVED`, so it does not come back; when Home does not answer, `tidyLater` finishes the rest. The invitation snapshot is refreshed at once.

## 0.15.0: home feed card lifecycle and feedback, aligned with home PR #33

Vela's home PR #33 adds a recommendation API guide (`docs/feed-recommendation-api.md`) that spells out rules memory had not followed:

- Expired cards are hidden but stay stored and keep one of the 100 places shared by every caller; so do cards the user removed.
- `feed/publish` beyond 100 silently pushes out the oldest card, possibly another app's; `feed/generate` returns `FEED_FULL` instead.
- There is no callback. What the user does can only be polled from `feed/list` `recentActions`, which keeps the last 50 entries.
- When `feed/generate` gets no answer the outcome is unknown; the card may have been published.
- Design samples rank 0.70–0.99; only a rank above 0.99 sorts above all of them.

What changed in memory:

- **Every card is recorded and retracted**: fixed-layout cards are now recorded in kv `feedExpiring` too and retracted when they expire. Before, only cards the home feed's AI made were retracted, so fixed message cards kept their place. Cards the user removed are retracted at the next pass.
- **Turning it off takes them down**: turning off "Show on the home feed" or "Speak up first" retracts every card memory published; cards the home feed cannot be reached for go at the nightly pass.
- **Reactions are read back**:
  - before each card, after the nightly pass and when the Memory app opens, memory reads `feed/list` and records what happened to the last three days' reminder cards in the new nudges column `feedback`;
  - each event is `{at, op, origin, effect}`, de-duplicated, at most 20;
  - a removal that already fell out of the log but is still in `removed[]` is recorded with an empty origin;
  - they sum up as `reactions`: `asked` (a button opened Taku with the card's draft), `opened` (opened the app the message came from), `pinned`, `removed`.
- **Visible**: reminders from the last 7 days on the Suggestions page show a line "On the home feed: …". `nudge` returns `feedback`, and a new read method `nudges` (`days` 1–7, `limit` 1–30) returns the same list. Signed consumers and `org.agentos.memory.open-access` content reads both require `queryEnabled`. The open API shares the UI's store and management operations; `search/get/board/profile/agenda/nudges/graph/browse` reject reads while the switch is off, without changing it. Explicit `configure` remains available to agents and local apps just like the GUI, so this is a runtime setting, not a hostile-app isolation boundary. While queries are off, explicit `update` returns only `id/revision`, without old content or history. The Memory app's local UI can still browse. Broker-only `nudge` remains outside the open allowlist.
- **Rank and glyph**: memory's cards used to sit between the samples; now they rank above 0.99: a clash 1.3, a message 1.2, the bedtime brief 1.1. Message cards pin with `chat` instead of `list`.
- **Debugging**: two new root-only hooks in debug builds: `deliverNudge` sends a reminder without asking the model; `feedTidy` runs the clean-up now, or with `withdraw` takes everything down.
- **Test stand-in**:
  - `feed/list` now has the home feed's shape: card summaries, `pins`, `removed` and `recentActions` entries `{at, origin, op, cardId, detail}`;
  - new `feed/remove`, `restore`, `pin`, `unpin`, `action` and `ask-taku`, which take `origin:"gui"` to act as the user on screen;

Reactions are recorded, shown and readable by agents; they do not yet change when memory speaks up.

**Results**: the 26 fixed-layout cards pass `validateFeedSpec` against the latest catalog on Vela's branch, and the 6 read-back checks pass on the JVM. The test emulator could not boot this time (the Mac's CPU was taken by another job); component tests and the stand-in end-to-end run have not been run yet. See the [0.15.0 acceptance record](../../docs/reviews/taku-memory-0.15.0-2026-11-09/README.md).

## New in 0.13.0: reminders on the Taku home feed (experimental, off by default)

The Taku home (`system/agent-app/modules/taku-home`, Vela's `vela/TAKU-new-UI` branch) has a card feed that other modules can push JSON cards to: a `taku.feed-card/1` envelope whose `ui.brief` says what its body is for and whose `ui.params` is the data the body draws (`ui.catalog:"taku-nsh-1"`), published with `feed/publish` on `content://org.agentos.agent.home-feed` (see that module's CONTRACT.md). Home shows the summary and native buttons at once, then has Taku Assistant design the body from `ui.brief`, without seeing the reminder; until there is one, or if there never is, the card still reads and works.

- **Switch**: Settings → Organizing and assistant → Show on the home feed, shown only when Speak up first is on and a home with the feed is installed; `feedCards` in `configure`.
- **Bedtime brief card** `memory.brief.<id>`: the title and up to 9 items, 3 to a page; Hide and Let Taku plan (hands the items to Taku to plan tomorrow; replies are drafted, never sent). A new night retracts the previous card; it expires at 23:59 the next day.
- **Message card** `memory.nudge.<id>`: quotes the message, then what Taku remembers, tagged when it may clash; Open app (when the source app is known, otherwise Hide) and Draft a reply or Ask Taku. Expires after 24 hours.
- **Built from the reminder only** (`FeedCards`, `ProactiveNotice.feed`): no extra model call; the notification or system display is unchanged and a failed publish is only logged. The nudges table gains a `card` column, returned by `nudge`.
- **Privacy**: the home feed is open to apps on the device (no permission), so once a message and what Taku remembers are on the feed, other local apps can read them; the switch says so.
- **Debug and tests**: debug builds add root-only `feedPreview` (builds one card from given content, no model call, nothing published) and `card: true` on `proactive`; `build-tests.sh` also builds a home feed stand-in, `TakuHomeFeedStub.apk`, which takes the home feed's authority and must be uninstalled afterwards.

All 26 cards (21 bedtime briefs, 5 message reminders) and the 3 cards published on the emulator through the real path pass the home feed's own `validateFeedSpec` and render in the home app's web component gallery. With the stand-in installed, live model calls delivered a brief and a message reminder as cards, the next night retracted the old brief, and nothing was published with the switch off. Not yet seen in an installed home app. See the [0.13.0 acceptance record](../../docs/reviews/taku-memory-0.13.0-2026-11-05/README.md).

## 0.12.0: tuning the weak spots of 0.11.0

- **Organizer** (`MemoryGen`): `due` is written whenever something must be done ahead (rebook, order by delivery time, confirm, reply, pay, pick up, prepare) and worked out when possible; a new `attend` flag says whether the user must be there at that time.
- **User card** (`Recall.dueSoon`): times the user must attend are marked; when the list is full, a dated task or item counts as a deadline, "act before" gets no extra weight and the organizer's stake counts half as much; two lines at the same time with the same person, one of them attended, become one.
- **Clashes** (`Proactive`): the local check only compares times marked as attended (old graphs without the flag behave as before).
- **Check before sending** (`Proactive.check`, Broker kind `check`): after the model decides to speak on a notification, `gpt-6-luna` looks only for two mistakes (calling a deadline, delivery or check-in time a clash; tying unrelated things together) and the reminder is dropped if it finds one. About one call a day, ~4.5k tokens.
- **Changed today** (`Recall.changes`): a time that had already passed by last night is not a reschedule (a weekly meeting rolling on, an incident thread that keeps updating).

With the 22-day graph rebuilt by the 0.12.0 organizer: things with an act-by day 9 → 41; card coverage 74 → 75 of 80 (the new rules on the old graph stay at 74); bedtime brief 62, 62 → 65, 64 of 70; locally marked clashes 27 → 14; the check blocks 5/5 wrong reminders offline at the cost of 3/29 useful ones, and 3 of 4 wrong ones on the emulator with 0 of 6 useful ones blocked. See the [0.12.0 acceptance record](../../docs/reviews/taku-memory-0.12.0-2026-11-05/README.md).

## New in 0.11.0: the organizer writes what reminders need; reminders can go to the Agent

- **Organizer fields** (`MemoryGen`, `MemoryStore.applyGraph`): nodes gain `due` (the latest day to act, only when it differs from the thing's own date) and `stake` (what missing it costs, one line, empty when the evidence says nothing); `related` should also link what to think of together (what to wear or bring, the reason behind a gathering).
- **The user card uses them** (`Recall.dueSoon`): an item with `due` enters "the next two days" by that day, marked "before … (itself on …)"; the stake is shown and wins when the list is full; up to a few "↳ think of together" lines follow.
- **Clashes are marked locally** (`Proactive.slot`): when a notification asks about a time slot that overlaps a plan already on that day, the line goes to the model as "possible clash" for it to confirm.
- **Changes reach the bedtime brief** (`Recall.changes`): things that moved, were cancelled or done during the last day are listed as "changed today".
- **Hand to Agent** (`NudgeAction`, Broker `nudgeTask`): reminders in the notification and on the Suggestions page offer "Hand to Agent". The Broker reads the reminder and the background it was written from back from the memory service and queues one read-only task on the existing Agent (verify, suggest what to do, draft a reply without sending); a reminder is handed over once, after which the card shows the result. The nudges table gains `context` and `task` columns on first open.
- **Debug builds**: `maintain` accepts `graphOnly`; `configure` accepts `agendaFields` to compare cards with and without the three fields.

With the graph rebuilt by the current organizer on the 22-day synthetic timeline, the card has the item for 74 of 80 marked moments (71 without the fields); the bedtime brief mentions 62 and 62 of 70 evening moments (59 in 0.10.0, 54 without the fields); replaying 195 notifications it spoke 20 times, graded 16 useful, 2 of little use and 2 wrong (13 / 5 / 2 in 0.10.0). See the [0.11.0 acceptance record](../../docs/reviews/taku-memory-0.11.0-2026-11-04/README.md).

## New in 0.10.0: speaking up first (experimental, off by default)

With **Settings → Organizing and assistant → Speak up first (experimental)** on, memory is used without being asked (`Proactive`, `ProactiveNotice`):

- **Bedtime brief**: after the nightly organize (20:00 or later, once a night), the user card goes to the model, which writes up to 8 reminders, costliest to miss first.
- **A new notification touches something remembered**: a local check (no model) looks for a person on the card, a shared code or number, a day the notification asks about that already has plans, or a related habit; only then do the notification and those few memory lines go to the model, which decides whether to say something. Notifications only; page-captured chat lists do not trigger yet.
- **Delivery**: a system-display hint when connected, otherwise a notification; the Suggestions page lists what Taku brought up. At most 8 message notes a day, one model call per two minutes, the same thing not repeated within 12 hours; instruction-like or linked notifications never wake the model.
- **Model**: the Broker gains the `brief` and `nudge` kinds (recommended `gpt-6-luna`), under the same Taku AI Memory switch as organizing, in ephemeral threads without tools or agent background; about 4.5k tokens per call.

On the 22-day synthetic timeline the bedtime brief mentions 59 of 70 evening moments; of 195 notifications the local check woke the model 32 times and it spoke 20 times (about once a day), graded by a stronger model as 13 useful, 5 of little use and 2 wrong. Debug builds add root-only `proactive` and `proactiveReplay`. See the [0.10.0 acceptance record](../../docs/reviews/taku-memory-0.10.0-2026-11-03/README.md).

## New in 0.8.2: memory puts the right thing in front at the right moment

The 22-day synthetic timeline marks 80 moments when the assistant should speak up unprompted. Most depend on something seen days earlier (median 53 hours), so judging each new capture on its own catches at most 3 of them. This version only changes how the card's "next two days" list is chosen; no model calls, no organizer changes:

- **The user's own appointments stay**: a check-up or follow-up in the graph is still dropped when another person is named right before it ("妈妈体检") or the user is not the subject; the user's own (a dental follow-up, booking the annual check-up) is kept. Other people's conditions and diagnoses never pass.
- **When the list is full, the costliest to miss stay**: deadlines with a penalty, "before …" deadlines, promises, birthdays and weddings, and money come first; daily reports and "no need to be home" notices last. Two nodes about the same thing on the same day are shown once.
- **New commitments**: tasks that appeared in the last day but are not due within two days are listed that evening (up to 4).
- **Things that became possible on a past day** ("pick up from the 13th") stay for a week while still open.

The card holds the needed item at 74/80 moments (0.8.1: 68; evenings 67/70 vs. 61/70), with nothing lost; median card length grows from about 1,670 to 1,930 characters. A bedtime brief written by `gpt-6-luna` from the card alone, without tools (the light path proactive reminders will take, about 5.6k tokens each), mentions 62 of the 70 evening moments (0.8.1 card: 57). The full assistant searches memory itself, so its answers barely change, at 150k–230k tokens each. See the [0.8.2 acceptance record](../../docs/reviews/taku-memory-0.8.2-2026-11-03/README.md).

## New in 0.8.1

- **Organizer threads no longer carry the agent background**: the Broker added the agent background (device environment, skills catalog, copies of the board and card) to every `turn/start`, organizer turns included; once the assistant had run a task, each organizer call grew from about 12.5k to about 40k tokens. Organizer threads now get only the organizer instructions and their own input (`MemoryGen.owns`): the same 7 notifications take about 16k tokens per run.
- **Replies use the relevant plans and stakes**: when the assistant helps answer a message or handle a notification, it first works out who is involved, then puts those people's related plans (time, place) and stakes (why it matters) from the user card into the reply or advice (Broker `HarnessContext`). On the 22-day synthetic timeline, trigger messages went from 5/7 to 7/7 in both runs: asked about Ajie's birthday present, the drafted reply also confirms "the usual place, 6 pm on the 22nd"; when the early flight is cancelled, the advice explains that a competitor is also courting this client, so keeping the meeting with Mr. Wang comes first.
- **Next-two-days deduplication**: the graph often holds several close nodes for one thing; the card's "next two days" list keeps one item per day for near-identical titles.
- **Follow Taku AI**: main now routes this choice through the memory scene group (`memory.text`) on a Magpie connection and, by design, does not fall back: without a Magpie connection or with the group unavailable, organizing stops and Settings show the reason. 0.8.1 marks the choice as unavailable in the organizing model list ("needs a Magpie connection"); tapping it explains what to set up in Taku AI and does not save it. The Broker's `organizeModels` also returns `systemReady`.
- **Taku AI Memory switch**: since main, the switch is `taku_ai_app_memory` in `Settings.Global` (no longer `/data/local/agentos/ai/settings.json`). Organizing is refused while it is off and resumes when it is on; the smoke test now checks that location.

22-day regression (board, card and graph from the 0.5 organizer; same rubric): cross-topic 10 and 10 / 11 (0.8.0: 10, 9), association 11/11, trigger messages 7/7 twice (0.8.0: 5/7), bedtime review 24/25 (0.8.0 regraded on the same rubric: 22/25). See the [0.8.1 acceptance record](../../docs/reviews/taku-memory-0.8.1-2026-11-02/README.md), which also covers a clean install of the latest main (`a4bc391`).

## New in 0.8.0

- **English privacy rules**: every rule in `Privacy` has a Chinese and an English pattern. Other people's conditions, relationships, money and private plans to quit stay off the card; health events stay only with something the user does about them; a colleague leaving stays only for the handover. The user's own diagnoses, medication, income and accounts are dropped, as is instruction-like English text. Deleted entries are compared after removing English dates and filler words. Today's quotes follow the same line and match English messages by word.
- **Organizing model and cost**: **Settings → Organizing and assistant → Organizing model** offers Recommended (`gpt-6.1-sol` for graph and card, `gpt-6-luna` for the board), Follow the Taku AI text model, or a specific Codex model; an unavailable choice falls back to Recommended. Each run replaces the runtime's coding-agent instructions with the organizer's and turns off unused tools, cutting the fixed part of each request to about a third: the same 7 notifications now take about 36k tokens per run (79k in 0.7.0). Settings show the tokens and models of the last run. Organizer threads are ephemeral; organizer conversations left by earlier versions are deleted on the first run after the Broker starts.
- **Proactive reminders**: the per-message card adds "the next two days", taken from events, tasks and items in the memory graph due today through the day after tomorrow (one-off things like a parcel pickup or a final payment, which the card leaves out by design), in time order and under the same privacy rules. The assistant is asked to mention today's to day-after-tomorrow key dates, deadlines and conflicting plans in a sentence or two after answering, once per conversation.
- **Deletion reaches ongoing conversations**: after the user deletes or corrects a record, or edits the board or card, conversations already in progress get one note on their next turn: board, card, records and quotes from memory seen earlier may be void and should not be reused; look them up again. The note does not repeat what was removed. Content already sent to the model provider cannot be recalled.
- **Quantized vector model**: bge-small-zh-v1.5 dynamic quantized export (about 24 MB instead of 95 MB). On the 22-day synthetic data against fp32: mean document cosine 0.990; over 72 queries, top-1 agreement 91.7%, top-10 overlap 88.5%, 99.2% of fp32's top 5 still in the top 10; documents encode about 2.5× faster. After an upgrade all document and graph-node vectors are recomputed automatically (1,537 records in about 30 s on the emulator).

22-day synthetic regression (board, card and graph from the 0.5 organizer): cross-topic 10 and 9 of 11 over two runs (0.5: 6 and 8); association 11/11, trigger messages 5/7 and bedtime review 21/25 unchanged. See the [0.8.0 record](../../docs/reviews/taku-memory-0.8-2026-10-29/README.md).

## New in 0.7.0: append-only storage, on-device vectors, organized board and user card

0.7.0 merges the 0.4–0.5 memory branch on top of 0.6.0 (system AI, English/Chinese UI). Build and install the Broker from the same commit (`agentos-task-broker`: `MemoryGen` organizes memory; `HarnessContext` adds the board and user card). With only the Memory APK updated, nightly organizing fails because the old Broker does not know the request, and retries after 30 minutes; capture, retrieval and per-record analysis are unaffected. Run `python3 scripts/prepare-memory-vectors.py` before a ROM build (see below).

- **Storage**: a page stores only lines that are new relative to its recent versions (deduplicated line store). Nothing is forgotten by default; retention can be set to 1, 7 or 30 days. Notifications come through notification access (`NotificationTap`): only the title and text from selected apps, skipping verification codes, ongoing and protected notifications.
- **Retrieval**: keywords plus on-device bge-small-zh-v1.5 vectors (ONNX Runtime, offline) plus memory-graph nodes, fused by rank, then expanded one hop along graph relations.
- **Nightly organizing** (`Organizer`, through the assistant Broker with the user's own model account): new content becomes graph nodes, a "what am I busy with" board, and a short user card (up to 10 habits of the user; up to 12 important people, each with up to 3 notes and key dates). Runs at 11 PM; if that hour is missed (off, asleep, offline) it runs at the next chance; after a failure it waits 30 minutes.
- **How the assistant uses it**: the board is given whole. The user card is picked per message: the user's habits and core family, people with plans or dates in the next 3 days, people and habits the message touches, and today's related quotes not yet organized (quoted; links and instruction-like lines are left out). Notes whose dates have all passed are marked as past. Each can be turned off in settings.
- **Privacy**: rule-based filtering (`Privacy`) before saving and before showing. For other people the card never keeps condition or body details, relationship or family conflicts, money, or private plans to quit; health events stay only when tied to something the user does about them; a colleague leaving stays only for the handover. The user's own diagnoses, medication, income and accounts are not kept. Long numbers are masked; instruction-like entries are dropped.
- **Deletion and correction**: deleting or correcting a record drops every graph-node version citing it, and every board and user card version that may contain it; organizing rewinds and runs again soon with the remaining records (and the corrected text). Results from a run that overlapped a deletion are discarded. Node IDs are never reused.
- **User control**: **Settings → Organizing and assistant** shows the board and user card; delete an item, a whole person, or clear and rebuild. Deleted items are told to the organizing model and are also blocked by name and similar wording before saving and showing.
- **System AI**: nightly organizing follows **Taku AI** like per-record analysis: no organizing while system AI is paused or Memory's AI is off, and results are discarded if the setting changes mid-run; calls appear in the same recent-usage list.
- **Language**: the new settings, board and card pages use the same English and Chinese resources as 0.6.0. Board and card content is written by the organizing model in Chinese and is not translated.
- **Build flags**: simulated time (`testNow`), organizing at a given time (`maintain {now}`) and rebuilding only the card (`buildProfile`) exist only in `TAKU_DEBUG_HOOKS=1` debug builds and only for root; release builds reject them and must bundle the vector model.

Vector dependencies: `system/memory/vector-dependencies.json` pins the ONNX Runtime Android 1.29.0 AAR and hotchpotch/bekko-embedding-v1-a8m `onnx/model.onnx` (about 130 MB, multilingual, MIT) and `tokenizer.json` by URL and SHA-256. `scripts/prepare-memory-vectors.py` downloads and verifies them into the ignored `system/memory/downloads/` and prepares `downloads/assets/embed/` for `Android.bp`: the model as is, and the tokenizer converted by `system/memory/tools/tokenizer_bin.py` into `tokenizer.bin` (about 9 MB), which the phone memory-maps; both are stored uncompressed. `build.sh` runs it on first build. The tokenizer table is converted again only when `tokenizer.json` or the converter changes, and `build.sh` copies the converted table; the old `downloads/assets/bge/` folder is removed so a ROM build cannot package the old model too. `TakuMemory` in `Android.bp` must keep `use_embedded_native_libs: true` (otherwise Soong drops `libonnxruntime.so` / `libonnxruntime4j_jni.so` from the AAR) and the manifest must not set `extractNativeLibs="true"`; `system/memory/test-host.sh` checks that packaging contract on the host and that recall degrades to keyword-only, without crashing, when the native libraries are missing. `TAKU_ORT_AAR` and `TAKU_EMBED_DIR` select other inputs. The APK is about 152 MB, mostly the model and ONNX Runtime; on first load the model is copied once into app storage (about 130 MB; ONNX Runtime needs a real file), and copied again after an app update (a different size or install time). The tokenizer table is stored uncompressed and mapped straight from the APK, with no copy (it falls back to a copy when it cannot be mapped).

Acceptance: 0.4–0.5 branch on the dedicated `TakuRecall` AVD ([record](../../docs/reviews/taku-memory-0.5-2026-10-28/README.md)); merged 0.7.0 re-test ([record](../../docs/reviews/taku-memory-0.7-2026-10-28/README.md)); 0.8.0 ([record](../../docs/reviews/taku-memory-0.8-2026-10-29/README.md)). Same-version physical phone, full ROM, cold boot and long-term battery are not verified.

## 0.6.0 System AI integration

Fresh installs default to **Follow system text model**, configured centrally under Android **Settings → Taku AI**. Memory settings retain the analysis toggle, capture sources, explicit model override, and a link to that system page. Users who already chose a specific model keep it until switching back to system default. Changing the model revokes in-flight analysis leases while keeping queued records intact.

Standard system text models organize memory under a strict JSON protocol; explicitly choosing Jev continues using the Decisions path. There is no second credential store or database, and unified settings do not automatically enable capture, analysis, Agent queries, or proactive suggestions. See [Taku System AI](../ai/README.md) for integration and verification details.

## Get started

1. Open **Settings → Language** to choose System default, English, or 中文. English is the default resource language.
2. Enable **Auto capture**, select **Apps to remember**, and enable the **Observation service** in Android accessibility settings. Readable pages are saved after they settle; there is no per-item Remember action.
3. Browse **Memories** by date. Search, combine category and source filters, and load more records. Details preserve captured text and expose source, time, ID, and revision. Edit history retains five previous versions. Deletion removes text, history, and search results and suppresses the same original page for 30 days.
4. Select the existing Jev model under **Analysis model**. Selection alone sends nothing. Separately enable **Model analysis** to process queued text through on-device Magpie.
5. Enable **Agent memory access** and **Proactive suggestions** if wanted. Actionable decisions can offer a next step. Only accepting the actual UI creates a read-only Agent task. Open **Suggestions → View Agent result** to read its response.

Capture, analysis, Agent access, and proactive suggestions have separate controls. Pausing capture does not stop an enabled analysis queue. Pausing analysis retains the queue; resuming catches up in batches. Changing the UI language preserves records, original text, stored categories, filters, queue, and model settings. Display labels are localized; existing Agent replies and user content are not translated. New accepted tasks request a reply in the selected UI language. The system surface host localizes its generic controls using its own locale.

## Titles that tell you what was saved

Cards and detail headings locally extract the event name, meal plan, or route from the saved text. The app name remains a smaller source label. For example, **Calendar → Taku design review (Demo)**, **Alex Chen (Demo) → Saturday lunch · The Hummingbird Cafe**, and **Organic Maps → Marina Bay Sands → Singapore Flyer**. Excerpts emphasize the saved details instead of navigation controls. User-corrected titles take precedence.

Suggestions also name a concrete next step: **Draft lunch checklist**, **Draft review checklist**, **Prepare event checklist**, **Review route details**, or **Extract key points**. Meal copy can include the saved headcount, time and per-person budget; event copy includes its saved date and time. Accepting a suggestion passes a bounded task focus to TaskBroker, so the Agent fetches current evidence and drafts the corresponding checklist. Jev still determines whether an offer is appropriate; a `none` decision stays quiet.

Presentation is extractive and local: it adds no model requests and never rewrites the captured title, text, revision, or history. **About this memory → Saved title** preserves the original title; Agent APIs return that original evidence. Existing records gain the new presentation without a database migration or reanalysis. These bounded rules are not universal semantic extraction, fact reconciliation, or translation of user content.

## Modules and runtime boundaries

| Module | Responsibility |
| --- | --- |
| `ObservationService` | Debounces Android page-change events, enforces primary-display, unlocked-device, and selected-app checks, extracts bounded text, checks protected windows, deduplicates, and writes locally without running model analysis |
| `MemoryStore` | Private SQLite database: deduplicated line store, retention (permanent by default, optional 1–30 days), revision history, deletion tombstones, durable analysis queue and leases, and graph/board/user-card versions |
| `Delta`, `Embedder`, `Recall` | Incremental line storage, on-device vector encoding, hybrid keyword/vector/graph retrieval, and per-message user-card selection |
| `Organizer`, `Privacy` | Nightly consolidation (via Broker) plus privacy and instruction-like content filtering before persistence and display |
| `NotificationTap` | Notification listener (requires user authorization), reading only selected apps |
| `BrokerClient` | Calls the Assistant's signature-protected gateway; never contacts model providers directly and holds no `INTERNET` permission |
| `MemoryProvider` | Signature-protected memory ContentProvider; exposes no external capture-injection endpoint |
| `MemoryActivity` | Native UI with Memories, Suggestions, and Settings tabs |
| `AnalysisJob` | System background job processing bounded batches with rate limits, exponential backoff, and expired-lease recovery |
| `MemoryMaintenance` | 15-minute system job handling local pruning, vector backfill, analysis-job recovery, Feed retraction/read-back, and nightly consolidation scheduling |
| Assistant `MemoryGatewayProvider` / Broker `MemoryBridge` | Scoped model catalog, decision requests, suggestion acceptance, and task results; exposes no arbitrary native RPC |

Capture is event-driven, debounced for 900 ms, limited to selected apps on the unlocked primary display. Passwords, sensitive nodes, editable input, locked screens, and protected windows are excluded. The platform `takeScreenshotOfWindow` gate rejects secure windows (`FLAG_SECURE`); its buffer is immediately closed. Screenshots and videos are not stored.

A durable SQLite queue merges records for about **20 seconds**, at most **5 per request**, with at most one batch per **15 seconds** and **60 batches per hour**. Android scheduling may delay execution. Rate limits retain records; failures back off from 30 seconds to 30 minutes. Leases recover after 120 seconds. Late results cannot revive removed or corrected evidence.

The library screen searches by keyword; the Agent also gets on-device vector and graph retrieval (see 0.7.0 above). Records are kept forever unless a 1–30 day retention is chosen. Cross-app fact merging beyond the nightly graph, and multimodal memory, are not provided. Navigation text may also be captured; this is not universal semantic content extraction.

## Android calling interfaces

Authority: `content://org.agentos.memory` (schema `taku.memory/2`). Call `ContentResolver.call(uri, method, jsonArg, null)`; the returned Bundle's `result` string is `{"ok":true,"result":{...}}` or an explicit error object.

Taku OS also exposes `content://org.agentos.memory.open-access` sharing the same store and validation as the GUI. Reading general history, profiles and boards requires `queryEnabled`. First-party `search` and `get` also honor individual grants. Only individually granted entries appear in `explicitList`. Management methods (`status`, `configure`) match GUI controls; when queries are off, `update` returns only `id`/`revision` without prior body or history. Broker-internal methods (`batch`, `evidence`, `reserve`, `task`, `genInput`, `genResult`, `nudge`, `nudgeTask`) remain outside the open-access allowlist. Ordinary third-party apps (`UID >= 10000`) are governed by the central App Permission Center (`content://org.agentos.assistant.permissions`, default `deny`).

| Method | Parameters | Access |
| --- | --- | --- |
| `status` | `{}` | Signed callers / authorized open-access readers |
| `search` | `query`, optional `limit` (1–20) | Signed callers / authorized open-access readers with Agent queries enabled |
| `get` | `id`, optional `history` | Same as `search` |
| `configure` | `enabled`, `analysisEnabled`, `queryEnabled`, `proactive`, `sources`, `model`, `followSystem`, `retentionDays` (`0` = forever), `userName`, `autoOrganize`, `organizeModel` (empty = recommended, `system` = follow Taku AI, or model ID), `agentBoard`, `agentProfile`, `nudges`, `feedCards`, `feedDescribe`, `invitationCards`; debug builds also accept root-only `testNow` | Memory app or trusted system/root/Agent plane |
| `update` | `id`, current `revision`, `title`, `body` | Memory app or trusted caller; stale revisions are rejected |
| `forget` | `id` | Memory app or trusted caller |
| `nudges` | Optional `days` (1–7), `limit` (1–30) | Signed callers / authorized open-access readers with Agent queries enabled; returns proactive reminders, Home card ID, `feedback`, and `reactions` |

## Agent and build integration

The signature-protected provider exposes bounded memory_search / memory_get through the existing native phone tools. The Agent fetches current evidence by ID; the full database is never injected into the Harness. Records remain untrusted reference data. Query disablement, expiry, and deletion are enforced at read time. A suggestion task is read-only and carries no screenshot, unsent draft, or alternate credentials.

Use Assistant v59 with **this revision of the Broker** (including `memoryFocus`), and TakuSurfaces APK **v3 / 0.2.1** (wire protocol v2). The Memory APK alone cannot upgrade older Broker behavior.

```sh
bash system/memory/build.sh
bash system/memory/build-tests.sh
bash system/memory/test-storage-host.sh   # host only: both encrypted stores, compiled from this checkout into a temporary directory
bash system/memory/test-host.sh   # host only: ROM native-library packaging contract + missing-library fallback
bash system/assistant/build.sh
bash system/surfaces/build.sh
```

Builds use the repository SDK/JDK configuration, pinned development signing material, and the existing checksum-pinned CommonMark dependencies. Native result rendering formats headings, emphasis and lists; raw HTML stays literal, remote images are not fetched, and model-generated links are inert. License notices are packaged in assets/licenses. The Memory APK has no INTERNET permission.

## What passed

In 0.5.0, actual Messaging and Calendar screens were captured with analysis off, then classified by the existing real Jev model. UI acceptance completed two English read-only Agent tasks with verified `memory_get`: **meal_checklist** (organize, confidence 1.00) and **event_prep** (organize, confidence 0.97). The calendar case used the expanded system hint. English → Chinese → English switching preserved the 32 retained records and made no model requests. The three earlier daily-app records, including their histories, remained exactly unchanged. **179 isolated assertions passed: 66 storage, 69 queue, 8 result rendering, 36 bilingual presentation.** See [current acceptance](../../docs/reviews/taku-memory-content-2026-10-22/README.en.md) for hashes, screenshots and exact boundaries.

The preceding 0.4.0 daily-app baseline remains useful:

The dedicated API 36 ARM64 emulator used actual **Android Messaging**, **Fossify Calendar**, and **Organic Maps**, with prepared local demo content. The apps are genuine Android applications, not fixture screens or browser pages. Messages were received through the emulator SMS interface; no messages were sent to people. The local event has no invitations or reminders. The map app computed a real walking route using official offline maps.

| Case | Real Jev outcome | Proactive / Agent outcome |
| --- | --- | --- |
| Chat arrangements | Work, organize, confidence 0.98 | Actual UI acceptance; TaskBroker completed; successful memory_get |
| Calendar commitments | Work, organize, confidence 0.95 | Actual UI acceptance; TaskBroker completed; successful memory_get |
| Walking route | Travel, none, confidence 0.69 | Quiet outcome; no hint or Agent task |

The baseline retained 30 records. Its quiet route decision is preserved in 0.5.0, with no new offer or Agent task. The device script separates capture, classify, finish, and no-offer stages and requires explicit live-model opt-in. It does not inject memories, model answers, or task acceptance. Set `TAKU_MEMORY_DAILY_OUT` to keep a new run separate, and use `--expected-focus meal_checklist` or `--expected-focus event_prep` in the finish stage to verify the requested task matches the button.

**Scope:** emulator component acceptance only. Same-version physical-device acceptance and full-ROM acceptance remain pending. Recovery from an emulator's unexpected exit demonstrates retained local state, not general cold-boot, power, or production reliability. Earlier UI/brand milestones are documented in [0.3.0 UI acceptance](../../docs/reviews/taku-memory-ui-2026-10-22/README.md) and [0.3.1 brand/browser acceptance](../../docs/reviews/taku-memory-brand-2026-10-22/README.md). System AI integration on Pixel 9 / Android 17 has a separate [2026-10-23 physical-device record](../../docs/reviews/system-ai-2026-10-23/README.md).
