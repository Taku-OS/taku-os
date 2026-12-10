# MOSS-Live robot-mode eval

Runs the engine's **real** MOSS-Live robot mode on a Mac and scores how well the model drives MOZI.
It exists to tune the robot-mode prompt (`RobotProtocol.kt`) against the real MOSS-Live service
without a phone, with the model seeing the same context a Pixel 9 would give it.

## What is real and what is replaced

| Part | In this harness |
|---|---|
| `MossLiveDriver`, `MossWireProtocol`, `LiveAudioIo`, `LiveRobotBridge`, `RobotFastPath`, `RobotProtocol`, `RobotControlBridge`, stall guard, local voice stop | The engine's own sources, compiled unchanged (`build.sh`) |
| MOSS-Live | The real service, `wss://api.mosi.cn/v1/realtime?model=moss-live-1.0` |
| Robot | uno-q-live-agent's simulator as `virtual_mcu.py --stage-only` runs it, real `/api/robot/*` gateway (`py/sim_launcher.py` only adds a loopback admin port to lay out scenarios and push MOZI over) |
| Camera | Headless Chromium shows `/stage` at 1280×720; frames are cropped to 720×400 and encoded like the engine's camera path (H.264 Baseline L3.1, 400 kbps, 4 fps, key frame every 10 s, SPS/PPS before key frames). Optional `--camera recapture` adds perspective, hand shake, glare, moiré and noise |
| Microphone | `say -o` renders each spoken command to a file; the fake `AudioRecord` plays it as 16 kHz PCM in real time between stretches of quiet noise. No sound is ever played |
| Speaker | The fake `AudioTrack` consumes the model's PCM in real time (so playback ACKs are real) and archives it |
| Android (`Context`, clock, `Log`, keyguard …) | Small fakes in `kt/fakes` |

Not covered: echo and the phone's AEC, the Pixel 9 lens and sensor rotation, mobile networks, and the
Live Talk UI layer above the engine (the model's context is fully produced by the engine).

## Run

```bash
# once: JDK 21, uv, ffmpeg (brew), Kotlin 2.3.20 in out/toolchains (see scripts/kotlin-env.sh)
python3 system/audio-engine/network/prepare.py           # OkHttp / Okio jars
(cd <uno-q-live-agent> && uv sync && uv pip install playwright && .venv/bin/python -m playwright install chromium)

tooling/moss-robot-eval/build.sh baseline                # or a variant name from variants/
python3 tooling/moss-robot-eval/variants/make_variants.py # regenerates variants/*.patch

<uno-q>/.venv/bin/python tooling/moss-robot-eval/py/run_eval.py --uno-q <uno-q> --out <dir> \
  --variants baseline,v1_goal --reps 3 --workers 2 --token-file <robot-token-file>
python3 tooling/moss-robot-eval/py/score.py <dir>        # scores.json per variant
python3 tooling/moss-robot-eval/py/trace.py <dir>/<variant>/<scenario>-<rep>   # read one session
```

The MOSS key is read from `~/.config/taku/moss-live-key` into memory only; logs show `•••• last4`.
MOSS-Live allows two concurrent sessions per key (a third gets HTTP 429), so keep `--workers 2`.

## Scenarios and scoring

`py/scenarios.py` lays out and drives each scenario; `py/score.py` scores saved sessions from the
simulator's ground truth (`/truth`, 5 Hz) and the engine's frames, so scoring can change without
re-running. Sessions where the provider failed the reply to the user's request before anything
happened (`response.ended status=failed`) are marked invalid and re-run.
