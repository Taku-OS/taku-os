# Android CapCut draft tool

CapCutDraftTool inspects and edits a saved CapCut project on a configured Android evaluation device. CapCut creates the project, renders the timeline and exports the video. The [CapCut editing skill](../../system/assistant/assets/skills/taku-capcut-editing/SKILL.md) guides the agent through those stages and uses the editor when the structured tool is unavailable.

The tool uses the local draft format observed in Android CapCut 20.5.0 (`com.lemon.lvoverseas`). The Android SDK floor is API 36. Provision the JAR separately on an isolated device where the operator already has access to the chosen draft and can preserve Android ownership, mode and SELinux context. The Assistant bundles the skill text. The JAR builds separately from the ROM and requires no new Android permission or SELinux rule.

## Build

Use JDK 17 or newer and the repo's Android SDK toolchain. The defaults are Android SDK 36 and Build Tools 36.0.0. If needed, set `ANDROID_SDK_ROOT`, `JAVA_HOME`, `TAKU_ANDROID_API` or `TAKU_BUILD_TOOLS` as described in the [development guide](../../docs/development.md).

```sh
bash tooling/capcut-draft-tool/build.sh
```

The script compiles Java, checks Android platform API references and packages the DEX and draft templates in `tooling/capcut-draft-tool/out/capcut-draft-tool.jar`.

## Inspect and apply

Create a CapCut project, add the source clips and return to Projects to save it. Back up the chosen draft and its index. Copy the JAR and a plan to paths in the operator's authorized device workspace. In the device shell, set `capcut_draft_tool_jar` and `plan_path` to those files, and `draft_dir` to the project's directory under the active Android user's `com.lemon.lvoverseas/files/newdrafts`.

```sh
CLASSPATH="$capcut_draft_tool_jar" /system/bin/app_process /system/bin \
  org.agentos.tools.capcut.CapCutDraftTool inspect "$draft_dir"
```

Inspection is read-only. The JSON result includes the draft ID, duration in microseconds, video material IDs and paths, and track segments with ranges, volume and text where present. Use it to match the project and selected media. Stop CapCut for that Android user before applying.

```sh
CLASSPATH="$capcut_draft_tool_jar" /system/bin/app_process /system/bin \
  org.agentos.tools.capcut.CapCutDraftTool apply "$draft_dir" "$plan_path"
```

Apply returns the same summary after saving. A rejected operation exits with status 1 and a message on stderr. If the replacement is already visible and the final directory sync fails, the result includes a warning. Reinspect before retrying. Reopen the project in CapCut and check the timeline in the editor. Project cards may still show cached duration and cover art.

## Plan format

The example assumes a source video of at least four seconds and an audio file of at least three seconds. Replace the material ID and media path with those for the selected project and Android user.

```json
{
  "remove_ending": true,
  "clips": [
    {
      "material_id": "<video-material-id>",
      "source_start_us": 1000000,
      "source_end_us": 4000000,
      "volume": 0,
      "opacity_keyframes": [
        {"offset_us": 0, "opacity": 1},
        {"offset_us": 2600000, "opacity": 1},
        {"offset_us": 3000000, "opacity": 0}
      ]
    }
  ],
  "texts": [
    {"text": "A day outside", "style": "caption", "start_ms": 100, "end_ms": 2200}
  ],
  "audios": [
    {"path": "/storage/emulated/0/Download/mix.mp3", "source_end_us": 3000000}
  ]
}
```

| Field | Behavior |
| --- | --- |
| `clips` | Replaces the main video track and joins clips from time 0. Each entry uses one of `material_id` or `path`. Source times are integers in microseconds. Ranges include the start and exclude the end. Omit `volume` to keep an existing segment's volume. New clip volume follows the template default. |
| `remove_ending` | Defaults to false. Set true to remove the CapCut ending. With no `clips` field, removes a trailing ending and preserves the other clips' positions. |
| `texts` | Replaces text while preserving non-text stickers. An empty array clears text. Each entry has `text`, `style` (`caption`, `blue_bubble` or `gray_bubble`), `start_ms` and `end_ms`. Optional `x` and `y` range from 0 to 1, measured from the top left. `font_size` ranges from 1 to 100 and `align` accepts `left`, `center` or `right`. Overlaps are put on separate tracks. |
| `audios` | Replaces standalone audio tracks and unlinks their removed text-to-speech segments. An empty array clears standalone audio. Each entry has an absolute local `path` and can specify `name`, `source_start_us`, `source_end_us`, `target_start_us` and `volume`. Starts default to 0, source end to the source duration, and volume to 1. Volume ranges from 0 to 1. |
| `clips[].opacity_keyframes` | Linear opacity from 0 to 1. Each point has integer `offset_us` and `opacity`. |
| `texts[].scale_keyframes` | Linear scale from 0.01 to 10. Each point has integer `offset_us` and `scale`. |

Omitted track fields keep existing content. Each keyframe list has at least two points, begins with offset 0 and increases strictly up to the edited segment duration. The tool rejects out-of-range edits, clip reuse with reverse or non-unit speed, and retained tracks that run beyond a shortened main track. The structured workflow targets ordinary linear projects using the supported draft format.

## Media and the write boundary

Imports use regular files from the draft user's shared media storage. Android reads the media duration and copies new media under the project into `materials/capcut_draft_tool/` using a content hash. The tool keeps previously imported media on disk so a backup can still refer to it.

The tool validates the edit before staging media. It checks owner, mode and SELinux context on staged files before publishing them. A per-project lock serializes tool writers. The main JSON is staged and synced in its own directory and atomically renamed after checking the original bytes and attributes. On a failed write before replacement, it attempts to remove staged files from that edit. The app must be stopped since its own saves do not use the tool's lock.
