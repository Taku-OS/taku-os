# Pixel 9 speaker evaluation · 21 December 2026

**Treat labels as hints.** Call sides are useful when the platform provides
a clean direction. A close solo voice is the next best case. A far-field
meeting with interruptions cannot be turned into a dependable record of
who said each sentence. Use the raw line and retained audio to check.
No automatic identification of other people across conversations is staged.

## Native clustering over continuous files

Each cell is a percent of reference speaker time. Miss, FA (extra speaker
time) and confusion break down the pooled far-field DER. Phone shows
the synthetic narrowband control.

| Embedding / clustering threshold | AISHELL-4 | AliMeeting | Far miss | Far FA | Far confusion | Far DER | Phone DER |
|---|---:|---:|---:|---:|---:|---:|---:|
| CAM++ .7 | 24.20 | 28.50 | 3.71 | 4.12 | 18.06 | 25.89 | 16.40 |
| ERes2Net Base .7 | 11.25 | 40.31 | 3.67 | 4.00 | 14.98 | 22.65 | 16.40 |
| WeSpeaker ResNet34 LM .7 | 10.45 | 24.53 | 3.72 | 4.08 | 8.18 | 15.97 | 16.40 |
| ERes2NetV2 .7 | 16.31 | 25.76 | 3.70 | 4.04 | 12.28 | 20.02 | 16.40 |
| CAM++ .5 | 8.18 | 40.66 | 3.71 | 4.09 | 13.13 | 20.93 | 16.40 |

For all four .7 runs, the phone breakdown was 5.14% missed speech,
10.61% false alarm and 0.66% confusion. Totals use unrounded values.
The two readers took longer, nonoverlapping turns.

### Far-field turn length and overlap

Cells show DER / speaker confusion in percent. Last three columns use
only solo frames classified by the duration of their reference turn.

| Model | Solo | Overlap | Under 1 s | 1 to under 3 s | At least 3 s |
|---|---:|---:|---:|---:|---:|
| CAM++ .7 | 19.70 / 16.74 | 43.77 / 25.26 | 68.70 / 50.87 | 32.99 / 23.10 | 17.64 / 15.53 |
| Base .7 | 14.59 / 11.73 | 50.88 / 32.70 | 80.08 / 62.18 | 26.81 / 17.46 | 12.26 / 10.22 |
| WeSpeaker .7 | 8.95 / 6.00 | 38.54 / 20.08 | 74.32 / 56.49 | 25.13 / 15.78 | 6.31 / 4.17 |
| V2 .7 | 13.87 / 10.97 | 37.75 / 19.40 | 72.94 / 55.10 | 30.23 / 20.87 | 11.35 / 9.27 |
| CAM++ .5 | 12.22 / 9.30 | 52.64 / 33.98 | 80.43 / 62.60 | 34.69 / 25.28 | 9.03 / 6.93 |

## Verification using reference turns

Far-field cells show true accept / false accept / balanced accuracy
percent at cosine ≥0.5. Balanced accuracy averages true accept and
true reject. The final column shows narrowband true accept for 10, 30,
60 s respectively. All observed narrowband false accepts were zero
at that threshold, with only one other voice per reader.

| Model | 10 s | 30 s | 60 s | Phone TAR |
|---|---:|---:|---:|---:|
| CAM++ | 73.27 / 4.61 / 84.33 | 76.24 / 5.42 / 85.41 | 76.73 / 5.96 / 85.39 | 98.51 / 98.51 / 98.51 |
| Base | 69.31 / 1.36 / 83.98 | 71.78 / 1.49 / 85.15 | 72.77 / 1.63 / 85.57 | 97.01 / 97.01 / 98.51 |
| WeSpeaker | 72.28 / 2.85 / 84.72 | 75.25 / 4.07 / 85.59 | 76.73 / 4.34 / 86.20 | 62.69 / 79.10 / 80.60 |
| ERes2NetV2 | 75.25 / 2.98 / 86.13 | 77.23 / 3.52 / 86.85 | 77.72 / 4.07 / 86.83 | 98.51 / 98.51 / 98.51 |

For CAM++ with 60 s, true accept was 91.43% on solo turns and 60.82%
on turns with overlap. Solo probes under 1 s, 1–3 s and 3+ s yielded
2/9, 19/21 and 75/75 hits. Long solo probes also had 30/298 false
accepts. A higher .7 threshold with 30 s cut meeting false accepts to
1/738, at the price of 113/202 true accepts and only 16/67 phone hits.
This is why the journal does not use .5 cosine as identity.

## Sustained cost

Each entry contains RTF, peak process MiB and battery °C start → peak → end.
Native clustering covers 1200 s. Verification uses 1064.03 s of probes,
excluding enrolment and initialization from RTF. Both runs include
enrolment or initialization in memory and temperature where applicable.

| Model | Native diarization | Verification |
|---|---|---|
| CAM++ .7 | .1144 · 350 · 29.7 → 30.2 → 30.2 | .0549 · 310 · 30.2 → 30.4 → 30.4 |
| Base | .2708 · 476 · 30.4 → 31.2 → 31.2 | .1441 · 387 · 31.2 → 31.6 → 31.6 |
| WeSpeaker | .3142 · 325 · 31.6 → 32.4 → 32.4 | .1714 · 297 · 32.4 → 32.7 → 32.7 |
| V2 | .5878 · 722 · 32.7 → 33.8 → 33.8 | .3287 · 529 · 33.8 → 34.6 → 34.6 |
| CAM++ .5 | .1146 · 348 · 34.4 → 34.5 → 34.5 | Same extractor as CAM++ .7 |

No thermal escalation or guard stops. Charge counter held at 4,625,000
µAh on external power. The extra five-minute full-band control at .7
had 11.89% DER (5.31 missed, 5.96 extra, 0.62 confusion), .1057 RTF
and 288 MiB peak. At all three enrolment lengths, CAM++ matched 56/56
and falsely accepted 0/56 with reference turn boundaries (.0552 RTF,
274 MiB). This does not carry over to VAD boundaries.


## From a score to a line

**The reference-turn numbers overstate the experience in the recorder.**
We replayed the same public PCM through RecordingVad.active at 0.2 and
SpeechSlices, the same frame size, pre-roll, quiet tail and eight-second
limit as engine 7. The benchmark uses raw PCM and reference labels.
Shipping code can only work with retained AAC and transcribed lines.
Overlapping speakers, zero-filled gaps, compression and missing lines
all matter. DER measured on continuous files is not the error rate users
will see in the journal.

### Owner trial

A line is attributed to one reference person only when they account for
at least 90% of reference speaker time in it. Any match on a mixed line
counts as wrong. We tested each enrolled profile separately against each
cut of at least 3 s. Reject cuts hitting the 8 s ceiling. Require cosine
≥.65 between halves, ≥.65 to the enrolled profile for each half and ≥.75
for the whole cut. All three gates have to pass. These thresholds were
selected on this small sample. The observed zero errors are not a
guarantee, especially under a change of room or microphone.

| Pixel CAM++ with 30 s profile | VAD cuts | ≥3 s | 3 to under 8 s | Correct / positive trials | False / other or mixed trials |
|---|---:|---:|---:|---:|---:|
| AISHELL-4 | 126 | 63 | 41 | 13 / 53 | 0 / 262 |
| AliMeeting | 40 | 37 | 4 | 1 / 3 | 0 / 145 |
| Far combined | 166 | 100 | 45 | 14 / 56 | 0 / 407 |
| Narrowband | 47 | 40 | 13 | 0 / 5 | 0 / 75 |
| Full-band control | 39 | 38 | 5 | 2 / 6 | 0 / 70 |

For perspective, relaxing the three gates to .35 / .4 / .55 gave 35/56
true and 16/407 false accepts on meetings. At the strict setting on an
emulator cross-check, Base had 3/56 and 1/407, WeSpeaker 5/56 and 1/407,
V2 11/56 and 2/407. The same gates are not calibrated separately for
those models. We prefer the lighter [CAM++ export](https://www.modelscope.cn/models/iic/speech_campplus_sv_zh-cn_16k-common)
(Apache-2.0 on the upstream card) for the limited trial. No evidence here
supports identifying a person across different meetings and devices.
Leave other-person recognition unavailable. Manual names apply to a
single conversation.

### Anonymous groups

Simple complete-link clustering of gated embeddings failed on mixed cuts.
At cosine .75, four of seven assigned narrowband lines were mixed or
wrong. Instead, the optional pass reconstructs one short talk, fills
missing audio with silence and uses pyannote plus CAM++ at .5. To check
this we repeated native clustering with silence replacing all gaps,
projected onto the same cuts and used the best speaker permutation per
recording. This is an optimistic diagnostic using all VAD spans, even
if X-ASR would have returned blank. For a group label require ≥3 s,
half agreement ≥.65, one cluster covering ≥50% of the line and ≥97.5%
of speaker time detected on it, and at least two accepted appearances
of that cluster. The app also withholds groups containing a definite
owner match. It never promotes a cluster member to owner by association.

On the Pixel this accepted 26 of 63 AISHELL-4 cuts ≥3 s (14 and 12),
zero of 37 AliMeeting cuts and 3 of 40 narrowband cuts. All 29 accepted
labels agreed with the dominant reference person under optimal mapping.
No guarantee follows from this tiny selected subset. Removing half
agreement increased AISHELL-4 coverage to 46/63 with two wrong labels.
Without any line filtering the reconstructed audio scored **28.56% far
DER** (10.92 miss, 3.38 extra, 14.26 confusion), 50.24% on overlap and
88.55% on solo turns under one second. Narrowband scored 16.64% DER
(5.37 / 10.61 / 0.66). The .5 clustering threshold inferred 19 people
in the four-person continuous AliMeeting excerpt. This is unsuitable for
automatic meeting minutes. Independent estimates cannot establish who
said a contested phrase.

### Incremental cost and scope

- The 1,079.46 s retained by VAD from 1,200 s of public inputs cost .0957
  RTF and 320 MiB peak process RSS when extracting three embeddings on
  every ≥3 s span. Battery 34.6 → 34.5°C. In the actual 3–8 s eligibility
  window, 58 spans totalling 307.712 s used 34.14 s of inference. That
  is about 6.7 minutes of computation per hour of eligible speech or
  1.9 minutes per retained hour at this mix. The implementation can skip
  the third embedding. AAC decoding and repeated batch startup add cost.
  The [X-ASR](../asr/RESULTS.md) reference is about six minutes per
  input hour before speaker processing. These costs are separate.
- The extra 20-minute reconstructed run used .1174 RTF, 542 MiB peak
  and 34.5°C throughout. This includes VAD reconstruction, excluding
  the separate embedding gate. Budget roughly 35 s for the clustering
  part of a five-minute conversation, plus decoding and speaker checks.
  The app limits this to an explicit request on a closed ambient talk
  of at most five minutes with 2–128 retained, eligible segments. It
  does not continuously cluster the microphone feed.
- Model assets add 34,274,052 bytes. Enrolment produces a 768-byte mean
  embedding before encryption and base64. The 60 s enrolment benchmark
  averaged 3.22 s for CAM++. Only an explicitly enrolled owner vector is
  persisted, encrypted in the engine. Journal labels and local aliases
  take hundreds of bytes per labelled line. No anonymous profile store.
- The isolated emulator used public S0002 and S0003 samples encoded as
  5 s AAC files, six for enrolment, six held-out same-reader and six other
  probes. Six of six held-out samples matched, zero of six other samples
  matched, and all six other samples shared one anonymous group. In a fresh
  timed conversation no labels appeared while open and six of twelve
  lines matched after closure. Removal, invalid consent, call-side metadata,
  manual overrides, renaming and raw immutability passed. These scripted
  routes are not physical calls. No real owner, production-room, named
  cross-session, spoof resistance or biometric authentication test was run.

## What the numbers mean

One Pixel 9, Android arm64, sherpa-onnx 1.13.8, a single background
worker and one CPU inference thread. Files only. The recorder remained
active. No user conversations, microphones or playback in this benchmark.
The same four 300 s files went through each native diarization system.
Processing 20 minutes of material is shorter than a 20-minute wall-clock
run for these models. Battery measurements are sequential on external
power with a charged battery. They show heating under sustained work,
not energy use on battery or simultaneous peak memory with ASR. RTF is
elapsed inference time / input time, excluding cold initialization.
RSS is the process high-water mark, including native libraries and Java.
The [ASR reference run](../asr/RESULTS.md) measured X-ASR at .1004 RTF
and 594 MiB on different audio. Do not add process high-water marks.

The test runner is [here](README.md), including pinned input hashes and
reproduction commands. The datasets were only used as benchmark inputs.

- [AISHELL-4](https://huggingface.co/datasets/AISHELL/AISHELL-4) test
  L_R003S01C02 and L_R004S01C01, first channel and first five minutes
  of each with TextGrid tier identities. Six and seven active speakers.
  The card lists Apache-2.0.
- [AliMeeting](https://www.openslr.org/119/) test
  R8002_M8002_MS802.wav from the [CC BY-SA 4.0 mirror](https://huggingface.co/datasets/argmaxinc/ali-meetings),
  first five minutes, first channel of the far-field array, four speakers.
  This is a difficult excerpt with 128.47 of 350.04 reference speaker
  seconds in overlap. AISHELL-4 had only 9.96 of 541.97 s in overlap.
- [AISHELL-1](https://huggingface.co/datasets/AISHELL/AISHELL-1)
  readers S0002 and S0003 in archive order. The card lists Apache-2.0
  and also describes free academic use. No data are distributed here.
  The first 60 s per reader supplied full-band enrolment. Remaining
  utterances alternate with 300 ms gaps through a 300–3400 Hz band
  and an 8 kHz round trip. A separate full-band control uses 1.2 s gaps.
  Both are synthetic two-person conversations with read speech. Neither
  is an actual telephone or in-person interaction. They share speakers
  and utterances and do not provide independent evidence.

Native diarization uses sherpa's [pyannote segmentation 3.0 export](https://k2-fsa.github.io/sherpa/onnx/speaker-diarization/models.html)
(MIT, CNRS), 0.5 window shift, minimum speech 0.2 s, minimum silence
0.3 s, automatic speaker count and fast clustering. Four embedding
exports are pinned by [digest](models.sha256). The shared 0.7 clustering
threshold allows comparison at one operating point. Different models
have different score scales. The additional CAM++ 0.5 run tests
sensitivity on this same sample, without independent validation.

DER counts missed, extra and wrong speaker time divided by reference
speaker time. A 10 ms grid, no boundary forgiveness, overlap included,
optimal one-to-one speaker mapping per recording. Overall DER includes
false alarms in silence. Solo and overlap subsets omit silence. Solo
length refers to the enclosing annotated turn. Short solo evidence is
limited to 14.41 s under one second and 53.56 s at 1–3 s.

Enrolment uses solo reference regions beginning at or after 301 s of
the same meetings, concatenating intervals of at least one second.
Only speakers with 60 s available were enrolled (5, 5, 4 and 2 readers).
Normalize each five-second vector and normalize the mean of the first
2, 6 or 12 vectors. Probe each reference turn of at least 320 ms, using
up to its first eight seconds. Score every enrolled speaker in that
file. Positive means the reference speaker for that turn, negatives
include other speakers who may be audible during overlap. The 202
positives and 738 negatives on meetings are correlated trials, not
940 people. The phone control has 67 positives and 67 negatives.
Same-room acoustics and reference cuts favour matching. These trials
do not test identification across days or rooms.
