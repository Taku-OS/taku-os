# Public speech correction evaluation, 21 December 2026

**Recommendation**. Use local X-ASR with the more sensitive Silero cut.
Leave cloud audio off. None of the unguarded outputs are acceptable as
a record of what people actually said. Retain evidence under the cap
even when a model agrees. Journal 4 now defaults to ordinary oldest-first rotation at the cap.
Immediate deletion is optional. Agreement can preserve a shared error
and deletion prevents review.

## Same 400 clips

See [selection, attribution and scoring](../../audio-engine/tests/asr/README.md).
AISHELL-4 test, two far-field meetings, 200 intervals, 953.77 s, Apache-2.0.
ASCEND test, 200 Mandarin-English mixed clips, 828.86 s, CC BY-SA 4.0.
One channel, 16 kHz WAV. References never entered the prompts.
All hints were the actual Pixel v6 hypotheses, including empty drafts.
These are tests on whole public clips, including overlap and silence.
Production sends individual VAD spans decoded from AAC. The two inputs
are different. No owner material was evaluated.

OpenRouter's [catalog](https://openrouter.ai/api/v1/models) listed audio input
for Gemini Helium, 4 Neon, Hydrogen, Carbon and Argon, 3.8/3.7/3.6 Flash,
3.5 Flash and Flash Lite, 3.1 Flash Lite and its preview, 3.1 Pro previews
including customtools, 3 Flash preview, 2.5 Flash Lite and 2.5 Pro preview.
Excluding aliases and batch routes, I sampled the requested
[Helium](https://openrouter.ai/google/gemini-helium), lower-cost
[Flash Lite](https://openrouter.ai/google/gemini-3.1-flash-lite) and frontier
[Carbon](https://openrouter.ai/google/gemini-4-carbon). All three accepted
[WAV input](https://openrouter.ai/docs/guides/overview/multimodal/audio)
through the owner's route. This does not rank the entire catalog.

Lower error is better. CER is character error rate on meetings and MER
uses Han characters plus English words on ASCEND. Punct counts clips with
a common mark or comma, regardless of placement. Costs use reported
usage.cost divided by actual public speech-set duration. Latency is median
and 95th percentile in seconds per successful API response from the host.
Text latency is per batch of up to 16 nonempty drafts in a separate repeat.
Four malformed Flash Lite speech replies score as empty.

| Input | CER % | MER % | Punct /400 | USD/h | p50 / p95 s | New A / B | Large A / B |
|---|---:|---:|---:|---:|---:|---:|---:|
| Pixel X-ASR v6 | 47.37 | 12.84 | 314 | 0 | local RTF .1004 | 138 / 115¹ | 11 / 1¹ |
| Emulator X-ASR v7 | 31.77 | 12.64 | 336 | 0 | — | 91 / 6 | 3 / 0 |
| Helium text | 48.19 | 14.15 | 331 | .1005 | 2.51 / 4.13 | 7 / 15 | 0 / 0 |
| Helium audio | 32.80 | 13.98 | 283 | .6778 | 2.72 / 9.89 | 152 / 78 | 16 / 1 |
| Helium audio + hint | 29.94 | 11.10 | 326 | .6950 | 2.59 / 11.02 | 77 / 27 | 6 / 1 |
| 3.1 Flash Lite audio | 36.41 | 16.59 | 302 | .1167 | 2.11 / 10.20 | 158 / 91 | 16 / 2 |
| 3.1 Flash Lite + hint | 32.67 | 12.57 | 321 | .1154 | 1.97 / 10.72 | 71 / 29 | 7 / 0 |
| 4 Carbon audio | 33.00 | 15.76 | 327 | 1.8267 | 4.59 / 18.52 | 154 / 98 | 16 / 5 |
| 4 Carbon + hint | 28.91 | 10.69 | 347 | 1.8734 | 4.57 / 15.77 | 119 / 48 | 8 / 0 |

A and B are counts out of 200 meetings and 200 mixed clips respectively.
New flags at least one normalized Han character, English word or digit
group absent from both reference and draft. Large flags outputs of four
or more units with at least 60% of positions new by that rule.
¹ For raw v6 the comparison is to the reference alone. This is a proxy
for added content, **not a human-adjudicated hallucination rate**.
Substitutions, spellings, region variants and other people speaking can
trigger it. A fabricated statement rearranging existing words may evade
it. Missing audio in v6's cuts also leaves more opportunities for additions.
A precise semantic hallucination rate cannot be inferred from CER.

The Kotlin acceptance check with raw fallback left **zero newly absent
units** on these 400 clips for each tested cloud variant. Text-only still
worsened CER/MER to 47.57/13.01 (124 changed lines). Helium audio alone
accepted 59, changed 54, covered 11.59% of source duration, and scored
47.37/12.84. Carbon + hint accepted 112, changed 96 and also scored
47.37/12.84. The implementation uses Helium without the draft for an
independent check, preserving the local text on disagreement. It offers
little demonstrated benefit beyond formatting. This mechanical replay
uses a whole clip as a single line. It cannot validate speaker attribution,
punctuation semantics or truth.

## No-speech and background controls

Ten digital silences and ten deterministic Gaussian noise clips, 2–6 s,
plus ten consecutive five-second excerpts from the start of Kevin MacLeod's
[Vibe Ace](https://freemusicarchive.org/music/Kevin_MacLeod/Jazz_Sampler/Vibe_Ace)
([CC BY 3.0](https://creativecommons.org/licenses/by/3.0/)). Hint controls
alternate two deliberately false drafts. Counts are nonempty valid text.
Every such return is a false positive.

| Model | Silence /10 | Noise /10 | Music /10 | Invalid /30 | Media labels on speech /400 |
|---|---:|---:|---:|---:|---:|
| Helium | 8 | 0 | 0 | 0 | 0 |
| Helium + hint | 5 | 0 | 0 | 0 | 0 |
| Flash Lite | unknown | 0 | 5 | 10 | 1 |
| Flash Lite + hint | 10 | 10 | 10 | 0 | 4 |
| Carbon | 10 | 0 | 0 | 0 | 5 |
| Carbon + hint | 2 | 0 | 0 | 0 | 5 |

Flash Lite's ten invalid silence responses are failures, never evidence of
silence. All 30 controls had zero eligible VAD plus nonblank X-ASR pairs
at .2. Testing VAD first matters more than trusting a model's confidence.

As a background-media proxy, the first complete non-overlapping 3 s blocks
of two [LibriSpeech](https://www.openslr.org/12/) English audiobook recordings
(CC BY 4.0, 198-209-0000 and 3436-172162-0000, via librosa)
gave 5/9, 9/9 and 8/9 media labels for Helium, Flash Lite and Carbon
without hints. These clean files cannot establish performance on TV
bleed, music with vocals or a podcast beside a live speaker. Android's
isMusicActive was checked with a scripted playback state. No audible
playback was permitted. Its accuracy as a detector of recorded background
speech is unknown. Headphones and external speakers confound it in opposite
directions. Keep tags and fold, never delete because of a tag.

## Speech retention and cost

Same shared Silero and SpeechSlices on an isolated arm64 emulator. Retained
duration is the share of annotated intervals, including pauses and padding.
There are no word boundaries for measuring exact phonetic loss.

| Threshold | Fully missed A / B | Duration kept A / B % | Controls retained /30 |
|---|---:|---:|---:|
| .5 | 27 / 0 | 66.82 / 99.61 | 3 |
| .3 | 12 / 0 | 79.17 / 99.71 | 3 |
| .2 | 6 / 0 | 85.79 / 99.78 | 5 |
| .1 | 0 / 0 | 94.07 / 99.81 | 17 |

Use .2 with up to 256 ms lead and 480 ms hangover. All five controls
were instrumental and decoded blank. More representative continuous
room recordings would be needed to price accidental storage at .1.

Current 32 kbit/s AAC is 14.4 decimal MB/hour, 345.6 MB per continuous
day. Eight emulator AAC files from four short ASCEND excerpts repeated
twice totaled 180230 bytes over 37.12 s, about 17.48 MB/h before sidecars,
filesystem allocation and VAD padding. Budget actual disk space separately.
A hypothetical 16 kbit/s codec halves payload, but has no measured
quality or re-transcription advantage here. Keep the existing codec.

| Retained speech h/day | AAC payload MB/day | Uncapped GB/year | Example small files MB/day | Helium audio USD/day | Carbon + hint USD/day | Text clean USD/day |
|---|---:|---:|---:|---:|---:|---:|
| 1 | 14.4 | 5.26 | 17.5 | .68 | 1.87 | .10 |
| 2 | 28.8 | 10.51 | 35.0 | 1.36 | 3.75 | .20 |
| 4 | 57.6 | 21.02 | 69.9 | 2.71 | 7.49 | .40 |

Estimates assume the same span lengths and all speech submitted. The
default audio budget stops new work near USD 1/day. Text features are
separate. With 100% validation immediate leaves zero corrected audio
after processing. N days retains roughly N times daily volume, e.g. seven
days of short files cost 122/245/489 MB. Cap-only fills the engine's 500
MiB budget, roughly 30/15/7.5 days at these example sizes before metadata.
Every policy may fill the cap because failed and uncorrected audio
continues accumulating. At 11.59% validation by duration, immediate
would still leave about 15.5/30.9/61.8 MB per day pending normal eviction.
Actual yield on new cuts is unknown.

## Reproduction

Prepare the [local fixtures and Pixel baseline](../../audio-engine/tests/asr/README.md)
under the ignored engine out/bench directory. The paid scripts verify the
ordered WAV bytes, input music and public hypothesis ID/text digest before
upload. Timing columns may differ. Keep the known key outside the worktree.
From system/suiji, with Python 3.12, ffmpeg, JAVA_HOME and TAKU_KOTLINC set,
run the following only when authorized to incur charges.

```sh
mkdir -p out/public-audio-v1
curl -fsSL https://librosa.org/data/audio/Kevin_MacLeod_-_Vibe_Ace.ogg -o out/public-audio-v1/Kevin_MacLeod_-_Vibe_Ace.ogg
for name in 198-209-0000 3436-172162-0000; do
  curl -fsSL "https://librosa.org/data/audio/$name.ogg" -o "out/$name.ogg"
done
python3 -B bench/listen.py controls
python3 -B bench/clean.py
python3 -B bench/listen.py
python3 -B bench/narration.py
bash bench/score.sh
```

The controls command only writes WAV files under out/controls. Add those
to a separate copy of the 400 device fixtures for the VAD sweep and
sensitive X-ASR pass. Save the TSVs as vad.tsv and sensitive.tsv in the
engine benchmark directory. Keep the original 400-file data directory
unchanged. Network runs cache successes. Run sequentially and check
coverage (400 speech and 30 controls per condition) before interpreting
scores. Missing or invalid speech answers count as deletions. Retry only
with remaining budget. Never redirect these scripts to a private archive.

Known usage for 2,580 audio responses was USD 2.804158, plus USD 0.049760
for 25 text batches, USD 0.047862 for the latency repeat and USD 0.026228
for narration. Dropped connections may still be billed. The entire run
logged about 160 transport failures. Even reserving USD .012 per failure
and a few cents for emulator checks keeps the estimate below USD 5.
This is an estimate from usage responses, not an account statement.

## End-to-end check on a disposable Android 36 emulator

Two runs used the same four public ASCEND files twice per run. Each run
had six eligible spans, one device-media flag and one simulated call.
The latter two never entered the upload queue. A forced screen-on job
used zero budget. The first screen-off request failed after about 20 s.
The next job resumed, with four accepted corrections and one rejected
answer. All eight files remained under two-day retention. Switching to
immediate removed only those four after the correction files were readable.
Two successive local X-ASR requests on a retained span gave versions 1 and 2.

With immediate deletion from the start, the second run accepted six and
removed six. The journal retained all 16 raw lines. All ten accepted
results still linked to raw IDs, times, segment IDs and WAV hashes.
The remaining six had available audio. The daily counter read 14,444
microdollars including the failed reservation, below the test cap of
20,000. Exhaustion, actual multi-day expiry and thermal transitions were
not exercised end-to-end. No playback was used. The test key was removed
and both upload flags were false before the disposable emulator was retired.
