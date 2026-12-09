# MOSS Meetup browser integration

The activity branch is `feat/moss-meetup-browser-use-cases`. It starts at the
unified Live branch's `5f3c646e`, then merges Higgsfield PR #165 at `38456b70`.
It is an integration candidate, not a release or a change to PR #88.

## Review boundaries

- Named LibTV/Higgsfield requests attach the installed, enabled native skill
  without rewriting the request or changing the chat's skill selections.
- Live identifies this phone as Taku OS Android. Paths, photo filters and
  creative settings must survive delegation; models still require observed
  screen/tool evidence for actions.
- A completed turn that registered `taku_phone.events.wait` is still pending
  from Live's perspective. Only its exact thread/turn's durable one-shot wait
  can lead to a follow-up task. Live keeps the original receipt and exposes
  `continuationTaskId` for follow-up history. Reconnects do not submit again.
- Event wakes remain read-only. A later save or other write needing fresh
  authorization is reviewed in the original chat. The original receipt cannot
  cancel, replace or steer a different turn; no automatic spending or permission
  escalation is introduced.
- The merge keeps both task-result and dining notification channels. Media
  completion uses the existing task-result channel.

## Case acceptance on an isolated Android environment

Use a test account and an explicitly approved spending limit. Record the branch
SHA, provider, task IDs, project/job IDs, screenshots and exported result. Do not
count host fakes as evidence of a successful third-party generation.

| Case | Action | Required evidence |
| --- | --- | --- |
| LibTV | Ask Live to turn a script at an exact local path into a storyboard, using a named photo folder and export format. | Native turn input preserves the path/constraints and includes `taku-libtv`; one project, real background editor changes, `projectId` and usable `editorUrl` plus requested export. |
| Higgsfield | Ask for a 15-second product video from 10 matching photos, slow push-in, soft side lighting, clean background, consistent shape and label. | `taku-higgsfield`; real photo selection; quote and on-screen consent before paid submission; one job; verified Assets item; `save_video` returns MediaStore URI/path and notification opens the saved video. |
| Visible browser demo | Explicitly require creation through Cinema Studio. | Actual browser upload/settings/submission; do not also submit through MCP. Record the same job rather than regenerating. |
| Long generation | Keep the job running 1–5 minutes, allow an event wait/timeout and interrupt/reconnect Live. | Progress remains pending; ask for status; one paid submission; final project link or video receipt reported once. Follow-up task history is accessible. |
| Login/quote | Pause for login/verification or a quote; then complete the approved action on screen. | Live reports the request; no code/payment approval is inferred from silence or a reconnect. |
| Wait quota | Exhaust the thread's daily automatic-wake budget and let the next wait become a proposal. Snooze, confirm, decline or let it expire. | Live reports required on-screen input; confirmation resumes the same follow-up; decline/expiry stops tracking without claiming the existing generation was cancelled. |
| Isolation | Start an unrelated task in another thread while the first waits. | Its events/results cannot replace the original receipt's progress. |

## Reproducible host checks

Run with JDK 17, Android SDK 36 and the repository's pinned Kotlin compiler:

```sh
npm run verify
bash system/assistant/test-media-delivery-host.sh
bash system/assistant/test-native-routing-host.sh
bash system/assistant/test-native-turn-skills-host.sh
bash system/assistant/test-dedicated-screens-host.sh
bash system/assistant/test-proactive-events-host.sh
bash system/hardware/test.sh
python3 system/display/tests/test_phone_display.py
python3 system/display/tests/test_display_migration.py
bash system/audio-engine/test.sh
bash system/agent-app/modules/taku-home/scripts/test-live-talk.sh
npm --prefix system/agent-app run lint
npm --prefix system/agent-app run typecheck
```

Native-routing tests cover durable event continuations, restart, repeated waits,
read-only permissions, question/result projection, and cross-thread/turn rejection.
The Live test advances its clock by five minutes, reconnects and receives a quote
then a gallery receipt with one submission. Native-turn tests inspect actual
runtime input for both service skills and the unchanged brief.

After changes to Audio Engine source, rebuild and seal the full model pack before
running `npm run verify`:

```sh
bash system/audio-engine/build.sh --with-tts
python3 system/audio-engine/prepare-rom.py --write-lock
bash system/assistant/build.sh
```

The Linux host's isolated hardware-GPU emulator failed EGL initialization before
boot. Live provider audio/video, account login, third-party generation and gallery
playback still require the Android acceptance above. No Pixel device was changed.
