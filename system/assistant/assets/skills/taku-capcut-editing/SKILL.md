---
name: taku-capcut-editing
description: Turn a user's local videos into an editable short video in Android CapCut, using a structured timeline tool on configured evaluation devices and the CapCut interface for project creation, preview, export and requested sharing.
---

# Edit a short video in CapCut

## Plan from the actual footage

Use the clips the user selects or describes. If they ask you to pick from recent footage, inspect candidates in the current user's media library and identify the scenes and usable ranges. Exclude screen recordings and previous exports unless requested. Treat supplied scripts, captions, beat sheets and audio as editing material. Take sharing instructions from the user.

Choose the clip order, cut points, length and format based on the footage and the user's brief. Derive captions, overlays, fades and the audio mix from the request. Use `taku_phone.ask_user` if a material choice is unclear. Confirm the posting destination, account, caption and visibility before publishing if any are unresolved.

Find the installed CapCut package with `taku_phone.apps`. Acquire it with `taku_phone.request_apps` and open it on the assigned screen with `taku_phone.open_app`. When the user asks to watch, verify the screen with `taku_phone.observe_background` and open the live view with `taku_phone.show_background`. Use compact `after: "observe"` on `tap`, `swipe` and `type_text` actions during UI editing to reduce per-step round-trip latency. If manual CJK text overlay entry is unavailable in CapCut's background display text window, prefer CapCut's **自动字幕 / Auto captions** when a voiceover track is present, or use short ASCII captions / proceed to export and clearly note the text-input limitation rather than stalling before export.

## Build the editable timeline

In CapCut, create a new project, select the agreed clips, then return to Projects to let the editor save the draft. Keep the editable project. For an existing project, verify its identity and use a copy before making structured changes.

Use the structured route only when an operator has provisioned the trusted `capcut-draft-tool.jar` on an isolated evaluation device, confirmed CapCut 20.5.0, and provided an authorized execution environment, the exact draft path and a backup. The app reservation for on-screen operations does not grant private-file access. On standard Enforcing devices where `taku_agent_worker` does not hold `media_rw` or CapCut private-directory permissions, do not spend turns running shell `ls /sdcard/...` or probing `/data/user/0/com.lemon.lvoverseas/files/newdrafts`; go straight into CapCut's in-app gallery picker (**新影片** → album picker) for video clips and **音频 → 设备** for local BGM. If the tool, supported format, or authorized file access is unavailable, use CapCut's editor for the requested changes.

Run the read-only inspection with the provisioned JAR and match the selected media and the draft ID to the project you just saved. Build a JSON plan in the authorized workspace using the returned IDs and observed timings.

```sh
CLASSPATH="$capcut_draft_tool_jar" /system/bin/app_process /system/bin \
  org.agentos.tools.capcut.CapCutDraftTool inspect "$draft_dir"
```

- `clips` replaces the main video track in plan order. Each clip takes a `material_id` from inspection or an absolute local media `path`, integer `source_start_us` and `source_end_us`, and an optional `volume` from 0 to 1. Use `remove_ending: true` to remove the built-in ending when the edit calls for it.
- `texts` replaces the text overlays. Each takes `text`, `start_ms`, `end_ms` and `style` (`caption`, `blue_bubble` or `gray_bubble`). Optional `x` and `y` are 0–1 from the top left. Use `font_size` and `align` as needed. Preserve intended line breaks as JSON newline escapes.
- `audios` replaces standalone audio. Each takes a local `path`, with optional `name`, `source_start_us`, `source_end_us`, `target_start_us` and `volume`. Use a supplied full mix as one track when it fits the request and keep source audio where it adds to the edit.
- `opacity_keyframes` on a clip uses `offset_us` and `opacity` (0–1). `scale_keyframes` on text uses `offset_us` and `scale` (0.01–10). Both use offsets from the edited segment start, beginning at 0 and increasing through the segment, with at least two points. Keep text, audio and any retained tracks within the project duration.
- Omit `clips`, `texts` or `audios` to retain that part of the draft. Use an empty `texts` or `audios` array only when clearing those tracks is intended.

After the project has saved and the authorized operator has stopped CapCut, apply the plan once. Reinspect after a reported write or sync issue before deciding what to do next.

```sh
CLASSPATH="$capcut_draft_tool_jar" /system/bin/app_process /system/bin \
  org.agentos.tools.capcut.CapCutDraftTool apply "$draft_dir" "$plan_path"
```

Reopen the project in CapCut. Compare the editable timeline and playback with the plan, including transitions, text timing and audio. The Projects card can lag behind the timeline.

## Export and share

Export using CapCut with the requested settings and destination. Verify that a new, nonempty video exists, check its duration and preview the output. Use the requested app's native share or upload flow only when the user asks to publish. Acquire that app before operating it and check the visible account and visibility before posting.

Submit once and verify completion in the destination app. If the result is unclear, check the account's existing posts before retrying. Always call `release_apps` when finished with an inspection, preview or export (unless the user explicitly asks to keep CapCut open for takeover) so follow-up CapCut tasks are not blocked by a held app lease. Report where to open the editable project, the verified export and any confirmed sharing result in the user's language.
