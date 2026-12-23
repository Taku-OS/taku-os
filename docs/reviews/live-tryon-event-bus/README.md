# LIVE try-on event-bus device verification

PASS on 2026-12-23 for PR #337's grant synchronization and pending Island revocation check. Tested feature HEAD `388da920693ccbad88144ccc3c387f927828de03` against the actual installed Assistant, broker, Taku Agent and Taku SystemUI on an isolated ARM64 emulator. [Sanitized readbacks](result.json) record the mutable binding revisions, real Island state, callback types and absence of model tasks.

## Tested device and components

The isolated `ReviewLive337` AVD used a fresh userdata image from TakuOS 1.4.4 (`TakuOS1.4.4-20261222131916`, ROM source `a76d32795bd8aef509927bbdb8d0cd8bea1ab5bd`), product `lineage_taku_emu_arm64`, userdebug, Island protocol 2 and SELinux Enforcing. The ROM was an archived build whose artifact hashes were verified before boot. The relevant feature components were then upgraded in place.

| Installed component | SHA-256 |
| --- | --- |
| Assistant APK | `0df64eb4aa7b590472a868892957629d4a29af2660733a745bae1c6ea468bbd8` |
| TaskBroker JAR | `eeb9cb4a3fb7665ceeaf661dcd4eacc7f963a0df041d6ff042d0bf09681f0961` |
| TakuAgent 0.5.81 code94 arm64 | `07a71a8c7a0192d0d27c20a0cf939515a6ff9499ebd69585622ec28a08bd8d2a` |
| Production Pixel-target shopping Observer | `6df44aa6977d447d25fda6cc3a6a7099b3bd764a9038a8d5cb1e4a2b5ba4805a` |
| No-capture Observer fixture | `6991b80399d58a3b75b24e0171a2f91ae84b630c89abfd726c5bdd22f735ed50` |

The Agent APK was the pinned release at source commit `268235119760889f7b44ac9a05ed3acf71c2894f`. All 853 pinned source input files matched the tested feature HEAD. The Assistant was rebuilt; the broker and Observer builds were from unchanged source inputs, including the generated reply contract. APKs used the platform certificate (SHA-256 `c8a2e9bccf597c2fb6dc66bee293fc13f2fc47ec77bc6b2b0d52c11f51192ab8`). Package Manager paths and the running broker's mounted JAR were checked on the guest against the host hashes.

The checked-in [component deployment pattern](../../../system/assistant/tests/system-ai/deploy.py) was used for the low-storage Enforcing guest: same-signer APK updates; stage the broker with mode 444 and the `system_file` label; stop the broker; bind-mount its existing system JAR path; restart the service. No legacy standalone Proactivity APK was installed. One empty conversation was created through the production interface and selected as the main conversation. The production Observer was used for the grant UI test, with notifications allowed and accessibility disconnected.

## Grant round trip

1. The real Observer [initial reminder row](observer-before-grant.png) showed Not allowed. Tapping it opened `taku-agent://proactive-events?source=live_tryon`. The Agent switch opened an [explicit consent dialog](grant-confirmation.png).
2. Accepting the dialog produced the [checked switch](agent-after-gui-enable.png), `events/status.liveTryOn` allowed/eligible true and `events/list` enabled true at revision 1. Reopening the real Observer [showed Allowed](observer-after-gui-enable.png).
3. Switching off in Agent's GUI produced [unchecked UI](agent-after-gui-disable.png), allowed/eligible false (`not_authorized`) and `events/list` disabled at revision 2.
4. An Agent-facing `events/set` request enabled the same binding, with the following [GUI readback](gui-after-agent-enable.png) checked and both API readbacks enabled at revision 3.

The binding policy was `source=live_tryon`, wildcard match, immediate delivery, proposal authorization, read-only permission and user ownership throughout.

To reproduce the API readbacks on the named isolated guest, use the existing Assistant Open Access provider. Substitute the binding ID and current revision returned by `events/list` when setting a binding. For example:

```sh
adb -s <device> shell content call --uri content://org.agentos.assistant.open-access \
  --method events/status --arg '{}'
adb -s <device> shell content call --uri content://org.agentos.assistant.open-access \
  --method events/list --arg '{}'
# Supply the actual current binding ID and revision as JSON, via the normal privileged caller.
adb -s <device> shell content call --uri content://org.agentos.assistant.open-access \
  --method events/set --arg '<json-with-id-expectedRevision-enabled>'
```

## Pending Island revocation and explicit receipts

A standalone, platform-signed test-only Observer replacement used the unchanged production `ReminderConnection`, `LiveChoiceIsland` and `IslandPayloadV2` classes. Its emit button supplied a synthetic invitation ID and page revision through the real event-source provider, then displayed the real Island choice. Its callbacks recorded only the receipt type/action and elapsed time. The fixture had no accessibility service, network permission, screen capture, classification, camera, RTC or native handoff. The production broker, Assistant and SystemUI remained installed.

1. With revision 3 enabled, the fixture emitted a synthetic invitation; the real `cmd statusbar island state` contained an active custom Island entry with `Not now` / `Try on` actions. Publication occurred at elapsed 476029 ms, and SystemUI recorded first-seen 476244 ms and expiry 536244 ms. A tap on the compact capsule displayed the [expanded choice over Settings](island-expanded-before-revoke.png).
2. While the same entry was expanded, `events/set` disabled the binding at expected revision 3. The callback reported `revoked` at elapsed 500496 ms, 24.467 seconds after publication and before the 60-second deadline. The fixture's notification was absent, `cmd statusbar island state` contained no activities and expanded was false, and the [same foreground Settings screen](island-after-revoke.png) no longer had the choice. The same event identity was verified locally against the event log and callbacks. The broker showed revision 4, allowed/eligible false (`not_authorized`), and the binding disabled.
3. Regranting and observing the cooldown before separate synthetic invitations allowed both actual expanded Island buttons to be exercised. Try on produced `accepted` / `choice` / `accept` and `isTryOnAcceptance=true`; Not now produced `dismissed` / `choice` / `cancel` and `isTryOnAcceptance=false`. Each removed its notification and Island entry.
4. All three deliveries were `surfaced` without task IDs or tokens, no pending deliveries, proposals or wakes remained, and the original empty thread was idle. The broker task spool contained seven `agent_control` records for thread and account metadata, with zero model-task requests. The final API disable at revision 6 was reflected by the [unchecked Agent GUI](gui-after-agent-disable.png).

The grant and receipt checks ran with airplane mode enabled and Wi-Fi disabled. This run covers the grant synchronization, real pending Island removal on revocation, and choice receipt portion of [Observer device verification](../../../system/shopping-observer/TESTING.md). It used a real Taku ROM with matching feature components and synthetic invitation inputs. No physical device, real TikTok/Lucy session, real image classification, camera, RTC, cloud generation or full feature-head ROM/Soong rebuild was performed. The disposable AVD was shut down after restoring the original broker mount.
