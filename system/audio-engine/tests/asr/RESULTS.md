# Pixel 9 recording ASR comparison, 2026-12-21

**Use X-ASR zh-en offline int8 with punctuation, without a hotword list.**
Against Zipformer it removes 873 of 2,762 meeting character errors and
955 of 1,338 mixed unit errors. The error rates are still substantial.
This comparison estimates performance on the two public samples only.

[Fixtures, licenses and scoring](README.md) cover 200 AISHELL-4 far-field
clips (953.77 s, 3,988 reference characters) and 200 ASCEND mixed clips
(828.86 s, 5,007 characters or 2,983 mixed units). Silero produced 519
slices. In 27 files it produced none. Those references still count as
deletions. X-ASR returned blank results on 17 slices versus 63 for
Zipformer. Longest combined X-ASR hypothesis was 149 characters, well
below the existing 512 per-slice limit. The next useful investigation is
missed speech and segmentation on distant, overlapping voices.

The same Pixel ran sherpa-onnx 1.13.8 throughout. Each row covers 29 min
43 s of files on one background worker. Lower is better for errors, RTF
and peak process RSS. Punctuation counts clips containing a common sentence
mark or comma, without judging its correctness. RTF excludes model load.
X-ASR cold initialization including VAD took 9.83 s in this CLI versus
1.14 s for Zipformer. The recorder loads lazily on a separate worker.

| Model | Meeting CER % | Mixed CER % | Mixed MER % | RTF | Peak MiB | Punctuated / 400 | Battery °C start / peak / end | Δ mAh |
|---|---:|---:|---:|---:|---:|---:|---|---:|
| Zipformer zh 14M | 69.26 | 64.11 | 44.85 | .0610 | 261 | 0 | 28.7 / 29.5 / 29.5 | 0 |
| Paraformer-large | 47.09 | 16.08 | 15.12 | .1211 | 477 | 0 | 29.5 / 30.3 / 30.3 | 0 |
| X-ASR | 47.37 | 12.10 | 12.84 | .1004 | 594 | 314 | 30.3 / 31.2 / 31.2 | 0 |
| X-ASR + hotwords | 47.37 | 12.08 | 12.84 | .1033 | 595 | 314 | 31.2 / 32.8 / 32.8 | −2.5 |
| FireRedASR2 CTC | 47.89 | 26.86 | 19.61 | .5564 | 992 | 0 | 32.8 / 33.1 / 33.0 | 0 |
| SenseVoiceSmall ITN | 48.47 | 17.99 | 17.06 | .1135 | 498 | 373 | 33.0 / 33.0 / 32.8 | 0 |
| FireRedASR2 AED | 43.05 | 13.28 | 13.17 | .9274 | 1,568 | 0 | 32.8 / 34.9 / 34.1 | −2.5 |
| Qwen3-ASR 0.6B | 47.52 | 16.24 | 14.85 | .9310 | ≥1,829 | 372 | 34.1 / 40.4 / 36.3 | −7.5 |

Trials ran serially in table order on a working phone with the v5 recorder
active. It was externally powered at 100% throughout. The charge counter
drift includes all phone activity. Neither it nor the temperature deltas
is a controlled energy estimate. Initial temperatures varied. No Android
thermal elevation was sampled in the first seven rows. A one-clip X-ASR
initialization check briefly overlapped Paraformer and some file transfers
overlapped inference. No reference or hypothesis came from the owner.

Qwen was stopped by the host temperature guard at 40.4 °C, Android
thermal status 1. Its first pass processed 334 files (1,497.0 s, RTF .9103).
After cooling to 36.9 °C the other 66 ran in a fresh process (285.6 s,
RTF 1.0394). The table combines disjoint files, excluding cooldown and
both cold starts. Only the second process reached the final VmHWM read.
The first peak is unknown. Live use overlapped the hot interval, so the
temperature rise cannot be attributed solely to Qwen. The test runner now
checks temperature on the phone itself. The other seven trials completed
in one process each.

## Decision

Paraformer has 11 fewer meeting errors than X-ASR, but 68 more mixed
errors, no punctuation and higher RTF. The hotword list changed only one
mixed character error, leaving MER unchanged. These public clips cannot
establish brand-name recall. FireRed AED improves meetings by 4.32 points
but costs 9.2 times as much processing and over 2.6 times the peak RSS.
It loses punctuation and does slightly worse on mixed speech. With the
existing on-battery rest policy, continuous speech could outrun that worker.
No unconditional charging-time second pass is warranted. Reconsider only
for identified meeting segments if a larger meeting test justifies storing
and reconciling alternative lines, time spans and derived journal summaries.

[X-ASR weights](https://huggingface.co/GilgameshWind/X-ASR-zh-en) are
Apache-2.0. The build includes the upstream license with the converted
weights. [SenseVoiceSmall](https://huggingface.co/FunAudioLLM/SenseVoiceSmall)
points to the [FunASR model agreement v1.1](https://github.com/modelscope/FunASR/blob/main/MODEL_LICENSE).
It grants use, copying, modification and sharing subject to attribution
and retention of model names. It has no explicit commercial-use ban, but
section 3 describes reference and learning only. It also has conduct-based
forfeiture, automatic termination and automatically effective revisions.
Do not assume that gives clear permission to distribute in a commercial
phone OS. Obtain written clarification before shipping that alternative.
