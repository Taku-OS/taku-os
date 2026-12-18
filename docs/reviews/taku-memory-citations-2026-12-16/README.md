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
