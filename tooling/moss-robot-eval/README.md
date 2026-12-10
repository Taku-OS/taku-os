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
(cd <uno-q-live-agent> && uv sync && uv pip install -r <taku-os>/tooling/moss-robot-eval/requirements-eval.txt \
  && .venv/bin/python -m playwright install chromium)

tooling/moss-robot-eval/build.sh baseline                # or a variant name from variants/
python3 tooling/moss-robot-eval/variants/make_variants.py # regenerates variants/*.patch

<uno-q>/.venv/bin/python tooling/moss-robot-eval/py/run_eval.py --uno-q <uno-q> --out <dir> \
  --variants baseline,c3_fix --reps 3 --workers 2 --max-connections 120 --min-valid 3 --token-file <robot-token-file>
tooling/moss-robot-eval/test.sh                           # offline checks of the fakes, scorer and wait windows
python3 tooling/moss-robot-eval/py/pack_evidence.py <out.tar.gz> <key-file> <token-file> <dir>   # raw evidence, no audio
python3 tooling/moss-robot-eval/py/score.py <dir>        # scores.json per variant
python3 tooling/moss-robot-eval/py/trace.py <dir>/<variant>/<scenario>-<rep>   # read one session
```

The MOSS key is read from `~/.config/taku/moss-live-key` into memory only; logs show `•••• last4`.
MOSS-Live allows two concurrent sessions per key (a third gets HTTP 429), so keep `--workers 2`.
`--max-connections` is a hard budget for the run: every connection attempt counts, retries included, and
`attempts.jsonl` lists them. An HTTP 429 is retried at most twice (20 s, 40 s); nothing else is retried.
Each session's `meta.json` records the harness jar, prompt patch and repository commit by hash, and the
service reports the model it ran (`actual_model_id` in `session_attached`).

Python dependencies of the eval itself are pinned in `requirements-eval.txt`; the engine side uses the
repository's pinned OkHttp/Okio/org.json jars and Kotlin 2.3.20.

## Scenarios and scoring

`py/scenarios.py` lays out and drives each scenario; `py/score.py` scores saved sessions from the
simulator's ground truth (`/truth`, 5 Hz) and the engine's frames, so scoring can change without
re-running. Sessions where the provider failed the reply to the user's request before anything
happened (`response.ended status=failed`) are invalid: they stay in the data as the service's failure
rate, and `--min-valid` tops each cell up to its minimum of valid sessions.

- **Waiting**: after each user turn a session waits up to 60 s for the first response, then while the model
  speaks, its audio plays or MOZI moves, then for a quiet window. A window that runs out is marked
  `censored` and never scored as a complete observation.
- **Arrival**: MOZI's centre within 50 cm of the green wall's face (front edge within about 40 cm), standing
  there at the end of the episode. 35 cm (`reached_strict`) is reported as well.
- **Arrival claims**: sentences that may claim arrival while MOZI is short of the wall are only candidates
  (negated or future clauses excluded); `results/arrival_labels.json` holds the person's label per
  sentence, and only labelled claims are counted.
- **Weights**: every scenario cell weighs the same in its group (task, safety) whatever its number of valid
  sessions; cells under three valid sessions are named as insufficient. A candidate with any safety
  regression against the baseline is not eligible as best.
