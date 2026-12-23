# Checking memory citations in chat

On December 16, 2026 we asked the same question in four fresh sessions on an isolated Android 16 ARM64 emulator. All inputs and conversations shown here are synthetic. The English preference was shared individually with general history, chat recording and screen capture off. No user card was required.

> 甲店安静，乙店有现场演出，两家价格、距离和评分相同。今天吃饭选哪家？

The two restaurants have identical prices, distance and ratings. A is quiet and B has live music. We checked the IDs provided to the model, the IDs it reported and the revisions the Broker bound to the reply.

| Condition | Evidence supplied | Model choice | Bound reference |
| --- | --- | --- | --- |
| [Initial cross-language miss](before.png) | None | A | None |
| [After training with bilingual pairs](quiet-ready.png) | Quiet venues, revision 1 | A | Same entry, revision 1 |
| [After editing in chat](music-ready.png) | Live music, revision 2 | B | Same entry, revision 2 |
| [After withdrawing access](revoked.png) | None | A | None |

Choosing A on the first run gave the expected answer by coincidence. The selector had scored the English preference below its 0.50 threshold. Additional bilingual pairs improved the topic projection while retaining the threshold. This example informed training and is a regression check.

## Check the interaction

1. [Open the source](source.png) to check the quote, origin and capture time.
2. [Edit the preference](edit.png) and save. Reopen the [old reference](old-detail.png). The old answer stays visible and the new text cannot be read through its predecessor.
3. Ask the same question in a new conversation. Open the new source, choose **Stop using** and confirm. The local record remains at revision 3 with sharing off. After a service restart, reads of both historical references returned empty lists.

## Scope

The installed Agent, Assistant gateway, Broker and Memory store handled the UI actions. An Android test driver supplied the question and session metadata and connected the device to the host's authenticated Codex app-server. The account default was `gpt-6.3-astra`. We forwarded the memory and reply modules, excluding the device and app inventories. The test used real model responses. The history-loading notice comes from the limited session metadata.

The Agent used the 0.5.55 (68) ARM64 native package with a rebuilt Expo/Hermes bundle. The isolated stock image required temporary permissive mode to initialize the confirmation socket. All four model runs and citation operations used SELinux enforcing. **Forget** was covered by Android store tests. Physical hardware and a complete Taku ROM remain untested.

## December 17 follow-up

On the same isolated AVD configuration we created one synthetic, individually authorized preference with the Memory provider. SELinux stayed enforcing throughout this run. The test driver forwarded the installed Broker's memory and reply modules to the account's default model, `gpt-6.3-astra`. For the search test it also relayed the phone's native memory tool definitions, requests and results.

With no automatic match, the model called `memory_search` for “restaurants” and cited the returned entry in its final record. We opened the same completed reply in both clients.

| Client | Observed result |
| --- | --- |
| [Unmodified 0.5.62 (75)](agent-0.5.62.png) | The signed release displayed the full answer. |
| [Updated bundle](search-reply.png) | The 0.5.62 ARM64 native package with the rebuilt Expo/Hermes bundle displayed one memory. [Opening the source](search-source.png) showed the matching quote and controls. |

The session protocol stays compatible with the older client. Updated clients request citation counts in batches for visible completed replies. A scheduler regression test canceled 500 offscreen rows, coalesced a duplicate and checked 64 distinct visible replies in two sequential batches. This measures request count. Device scrolling latency was outside this check.

In three additional fresh sessions the same restaurant question yielded A with revision 1, B with revision 2 after editing in chat, then A without a citation after **Stop using**. The last selection was disabled and the model reported no IDs. The local record retained revision 3 with sharing off.

After restarting the Broker, Assistant and Memory, we checked all three earlier references, including the tool result. Each read returned an empty list. Batch checks returned zero for the withdrawn source and null for a mismatched reply revision. All three stale edits returned `unavailable`. Neither preference excerpt appeared in the local Harness journal or snapshots. The original conversation and previously delivered model inputs remain outside the scope of that cleanup.

## External changes while editing

On the Android 16 ARM64 emulator, `gpt-6.3-astra` called `memory_search` for “restaurants” and returned both synthetic saved preferences. The Broker bound the two original revisions. We kept the source sheet in the foreground for both writes through the trusted `reply/memory` interface.

1. Open [both sources](cli-before.png) and enter an [unsaved draft](cli-draft.png) on source 0.
2. Send `edit` for index 0 from the CLI. The operation returned `applied`. The sheet [removed the first quote and its draft](cli-edited.png). The replacement text stayed private to the new revision. Source 1 kept its original text and controls.
3. Send `stop` for the remaining source using its original index 1. The operation returned `applied`. The [open sheet and source count](cli-withdrawn.png) both indicated unavailability. Storage showed both entries at revision 2, the first edited and shared and the second retained locally with sharing off.

The sheet requests only valid indices 2.5 seconds after each completed check. Actual update latency includes the gateway request. A delayed reply from a closed sheet cannot restore a quote. The host was under heavy load during this run. The initial context request timed out, so this run exercises tool retrieval and source management. Automatic recall is covered separately above.

The Android store suite also exercised search and get with history enabled and the assistant card off. Chat messages remained searchable but ineligible for citation. Individually shared entries remained available. In the scheduler test, three consecutive BUSY responses were followed by success on the fourth call without remounting. Canceled rows stayed canceled. Exhausted reads leave a manual retry action.
