# Recording ASR benchmark

The CLI is built separately from the APK. It opens only public WAV files and
models. No Android recording, player, engine session or network inference is
involved. Use an arm64 phone with the v5 ROM speech pack. The process reads
Silero and the original Chinese Zipformer directly from that pack.

## Inputs

* [AISHELL-4](https://huggingface.co/datasets/AISHELL/AISHELL-4)
  (AISHELL, Apache-2.0 per dataset card), test meetings L_R003S01C02
  and L_R004S01C01, FLAC channel zero. All TextGrid speaker tiers merged
  by interval start, 2–10 s with Han characters, angle-bracket annotations
  removed. Select 100 evenly spaced eligible intervals per meeting.
  Overlap is retained and scored against the annotated target speaker,
  so this also penalizes recognition of audible non-target speech.
* [ASCEND](https://huggingface.co/datasets/CAiRE/ASCEND)
  (CAiRE, CC BY-SA 4.0), main test split, 200 evenly spaced mixed rows
  containing both Han and Latin letters in file order. No training data.
  Both selections take floor(i × eligible / count) for i starting at zero.
  The preparation script records IDs, timestamps, samples and references
  locally. No recordings or adapted dataset are distributed here.

From system/audio-engine with the usual build environment, adb on PATH and
ANDROID_SERIAL set to the target, run

```sh
python3 models/prepare.py --with-tts
bash tests/asr/build.sh
cd out/bench
python3 -m venv env
. env/bin/activate
pip install pyarrow==26.0.1 soundfile==0.14.0 praatio==6.2.2 numpy==2.5.5 sentencepiece==0.2.3
bash ../../tests/asr/fixtures.sh
adb shell df -h /data
D=/data/local/tmp/taku-asr-0f8d
adb shell "mkdir $D"
adb push cli.zip ../sdk/lib/arm64-v8a/*.so data "$D/"
adb shell "chmod 444 $D/cli.zip"
```

Use a fresh staging directory. Run models serially, allowing the phone
to cool if needed. Each model subdirectory needs only the listed files.
The host TSVs contain public hypotheses. Never point this tool at private audio.

## Scoring

Each mono PCM16 16 kHz canonical WAV is one independent segment. Reset
Silero, zero-pad the final 512-sample frame, use the v6 recorder's 0.5
threshold and production SpeechSlices including pre-roll, minimum activity,
hangover, 8 s bound and final flush. Join decodes with a space for scoring.
Empty hypotheses and missed intervals count. Compute corpus Levenshtein
errors divided by reference units after NFKC and case folding. Ignore
punctuation and whitespace, with Latin runs and digit runs counted as one
unit each for MER. CER splits these runs into characters. No script conversion,
number expansion, filler deletion or manual correction.

RTF sums elapsed VAD and decoding time divided by original audio duration,
excluding file I/O, one-time model load (init nanoseconds), scoring and the
service's intentional sleeps. One background-priority worker, one CPU
inference thread, fresh process per model. VmHWM covers the whole process
including model load. Battery temperature (tenths °C), charge counter,
level and Android thermal status are sampled about every 10 s, including
a final reading within one interval of completion. This is back-to-back
processing of 1,782.626 s of audio, not an all-day battery test.

## Staging and execution

From the same directory and shell, with about 4 GB available, run

```sh
adb shell "cd $D && mkdir x para sense ctc aed qwen"
adb push *x-asr*/*.onnx *x-asr*/tokens.txt hotwords.txt bpe.vocab "$D/x/"
adb push *paraformer*/model.int8.onnx *paraformer*/tokens.txt "$D/para/"
adb push *sense-voice*/model.int8.onnx *sense-voice*/tokens.txt "$D/sense/"
adb push *asr2-ctc*/*.onnx *asr2-ctc*/tokens.txt "$D/ctc/"
adb push *asr2-zh*/*.onnx *asr2-zh*/tokens.txt "$D/aed/"
adb push *qwen3*/*.onnx *qwen3*/tokenizer "$D/qwen/"
bash ../../tests/asr/run.sh base para x hot ctc sense aed qwen
python3 ../../tests/asr/score.py base para x hot ctc sense aed qwen
adb shell rm -rf /data/local/tmp/taku-asr-0f8d
```

Use a single argument to repeat one model. Require 400 distinct clips
and a non-null peak RSS before treating a report as complete. The two
X-ASR runs both use modified beam search. The hot run supplies the
model's SentencePiece vocabulary and Taku, 随 记, Skydive, panel, demo,
build and OKR. The two simplified Han characters are separate word
pieces in this vocabulary. No test labels informed the list.

On a disposable emulator with the engine, private speech pack and test
APK installed, copy data/001a0.wav to the engine files directory as the
app UID and run `adb shell am instrument -w org.agentos.audio.tests/.RecordingModelProbe`.
Instrumentation restarts the target process. Never use it on a running recorder.

The runner marks its own decoder as expendable under memory pressure and
stops it at a battery reading of 40 °C or thermal status 3. These are
conservative test cutoffs. A stopped run is incomplete. Retain its cost
and TSV files separately before restarting on any remaining clips.
On an emulator without ROM weights, stage manifest.json, asr-zh and vad
from out/model-pack in the CLI working directory under models/.

### VAD sweep

Use `vad` as the CLI model and a placeholder model directory for per-clip
threshold, total samples and retained samples at .5, .3, .2 and .1. Set
`VAD_THRESHOLD=0.2` in the device process for the v7 X-ASR pass. The CLI
defaults to .5 to reproduce the v6 results. Public controls and scoring
are described in [the correction benchmark](../../../suiji/bench/CORRECTION.md).
