# Shortcut Engine acceptance — 2026-12-08

## Versions and scope

- **Device-tested source:** `4e43e4120a33df53edb2bf2f3606ba7dc1f4d52d`, branch `vela/shortcut-engine`.
- **Device:** existing Taku OS Android 17 ARM64 emulator `emulator-5596`, AVD `Taku_GUI_Presets_20261207`.
- Locally built and installed Action Recorder, Assistant and task-broker. No ROM rebuild or image replacement. Artifact hashes and the installed broker hash are in [build-install.json](evidence/build-install.json).
- **Later source changes:** `2eb67eb98` hardens storage, runtime and device signals; `22f63f6b5` fixes SC-01. Neither has been rebuilt/installed or reaccepted on the emulator in this report. Screenshots below are historical evidence from the tested source, not proof that the latest source passes device acceptance.

## Latest source host verification

On `22f63f6b5`, `bash system/assistant/test-shortcut-engine-host.sh` passed all **23 tests**, including SC-01 error propagation/no unrelated draft and runtime/store hardening. [Test output](evidence/host-tests-22f63f6b5.log). `git diff --check` and the offline structure gate also passed. These checks do not compile both Android APKs or establish device acceptance of the latest changes.

## Device results

| Scenario | Observed result | Evidence |
| --- | --- | --- |
| Single protocol and typed inputs | `taku.shortcut/1`; default number 21 multiplied by 2 returns 42 | [Receipt](evidence/typed-default-status.json) |
| Child flow, condition, loop, parallel and persistent state | Combined result `HIGH:GAMMA:AB` | [Receipt](evidence/control-flow-status.json) |
| Cancellation | Cancels the delayed flow, skips later steps and releases resources | [Receipt](evidence/cancel-final.json) |
| Application actions and confirmation | Test wallet refresh requires confirmation; confirmed run reads `$127.40` | [Receipt](evidence/wallet-refresh-status.json) |
| Cross-app values | Reads 7 from Calculator, switches to the fixture and receives a successful setText acknowledgement for `QA copied 7`; resources released | [Receipt](evidence/multi-app-status.json) |
| Background recording and replay | Recorded balance read; three consecutive clean replays succeeded | [Last receipt](evidence/recorded-retest-2-final.json) |
| Foreground recording and replay | Actual refresh tap recorded with a resource-ID selector; confirmed replay succeeded | [Receipt](evidence/live-playback-final.json) |
| Autonomous trigger | Enabled trigger fired; immediate reevaluation respected cooldown; disabled and deleted afterwards | [Run](evidence/trigger-run.json), [empty final list](evidence/final-shortcuts-triggers-list.json) |
| Template GUI | Template editing, default input and Test run work; Smart Battery Guard reports healthy battery at 100% | Screenshots below |

Additional observed checks: invalid options were rejected, repeated identical request IDs reused the run, conflicting request IDs were rejected, export/import created a draft, device state/settings reads succeeded, and pure flows used no background screen.

The wallet is a repository fixture with synthetic data, not a real account. The cross-app recipient was checked through the execution acknowledgement, not a separate screenshot of the final memo value. No real payment or message was sent. The Battery Guard test took its healthy-battery branch and did not change brightness.

## Screenshots

### Template editor and conditional steps

<img src="screenshots/04-template-editor.png" width="320" alt="Smart Battery Guard editor with input and conditional branches">

### Parameter entry

<img src="screenshots/05-test-inputs.png" width="320" alt="Template test input dialog">

### Successful template execution

<img src="screenshots/06-template-test-result.png" width="320" alt="Successful template execution showing battery 100 percent and trace">

## SC-01: unrelated successful draft when AI compilation fails

**Observed on `4e43e4120`; source fix in `22f63f6b5`; device retest pending.**

Reproduction goal:

> Create a flow with a number input named amount, default 21. Multiply amount by 2 and return the result. Do not open apps, send notifications, or change any settings.

The compile call returned `ok:true`, `compiledBy:deterministic`, no inputs, and `deviceEnv → memorySearch → aiTransform → notify`. The draft was marked valid despite omitting the requested arithmetic and adding a forbidden notification. We opened the draft but did not execute it. See the [original response](evidence/ai-compile-goal.json).

The device had a connected model but the assistant's System AI consumer was not enabled. The earlier code swallowed that failure and synthesized an unrelated keyword/default template. The fix removes that fallback, returns `AI_UNAVAILABLE` with reason/message or `COMPILE_FAILED` for invalid model output, and carries error details through the provider and GUI. The assistant switch remains off by default.

<img src="screenshots/10-ai-goal-mismatch.png" width="320" alt="Historical SC-01 failure: no inputs and unrelated steps, before the source fix">

Required device retest on the fixed source:

1. Assistant AI off: original goal returns `AI_UNAVAILABLE` / `assistant_off`, shows an actionable explanation, and creates no draft.
2. Enable the assistant consumer and bind its text model: compile the original goal; inspect the number input, multiplication and return, with no notification or other unrequested effect.
3. Rebuild/install Assistant, Action Recorder and broker before checking the above, then rerun affected storage/runtime/recording paths from `2eb67eb98`.

## Limits and final state

The initial UI read/replay attempts were affected by concurrent `uiautomator dump` from the acceptance harness. After stopping that competing UI Automation connection, three cold reads and three recorded replays passed. Those initial failures were not classified as product bugs.

Real third-party services, external HTTP, successful real-model compilation, all media/clipboard operations, full ROM integration and naturally elapsed daily schedules were not device-accepted. Host coverage is not a substitute for those checks. Natural-language constraints on successful AI compilation remain prompt-level; drafts do not auto-run.

At the end of the device run, broker was running, SELinux was Enforcing, no background screens or active recordings remained, and all test triggers had been removed. QA samples and drafts were retained for inspection.
