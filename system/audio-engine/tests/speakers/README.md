# Public-speaker benchmark

See [results and caveats](RESULTS.md). This standalone test DEX uses the
engine SDK, VAD and slice collector. It never opens a microphone, plays
audio or connects to a recording provider. It emits only timings, public
speaker indices, decisions and scalar similarities. Run on a rooted,
unlocked arm64 Android test device. Keep outputs under ignored out/.

After building the engine, run from system/audio-engine with the same
Android/JDK/Kotlin environment, adb, Python 3.12 and FFmpeg 9.1.

```sh
bash tests/speakers/build.sh
cd out/bench/speaker
python3 -m venv env
. env/bin/activate
pip install numpy==2.5.5 soundfile==0.14.0 praatio==6.2.2 pyarrow==26.0.1
T=../../../tests/speakers
bash "$T/fetch.sh"
export ANDROID_SERIAL=YOUR_TEST_DEVICE
adb shell df -h /data
bash "$T/stage.sh"
bash "$T/run.sh" cam base we v2
MODES="cuts 0.5 s0.5" bash "$T/run.sh" cam
PREFIX=near- FIXTURES=extra MODES="cuts 0.7 verify" bash "$T/run.sh" cam
python "$T/score.py" *-0.7.tsv cam-0.5.tsv *-verify.tsv
python "$T/cuts.py" cam-cuts.tsv
python "$T/cuts.py" near-cam-cuts.tsv
python "$T/score.py" cam-s0.5.tsv
python "$T/project.py" cam-cuts.tsv cam-s0.5.tsv
adb shell rm -r /data/local/tmp/taku-speaker-7
```

Each complete TSV ends with VmHWM. A guard stop, failed process or missing
marker invalidates a run. Temperature and thermal service are sampled
approximately every eight seconds. Never copy user data into fixtures.
The extra near-field control reuses the same readers and is excluded from
the four 20-minute comparisons.

## Enrolment smoke test

On an isolated rootable Android SDK emulator with audio disabled and the
new engine, journal and engine test APKs installed, set ANDROID_SERIAL to
the emulator. Use a fresh journal, no network keys, and only the public
files from the benchmark. From system/audio-engine run

```sh
adb shell 'input keyevent 224; wm dismiss-keyguard; mkdir -p /data/user/0/org.agentos.audio/files'
adb push out/bench/speaker/fixtures/phone-*.enroll /data/user/0/org.agentos.audio/files/
adb shell 'cd /data/user/0/org.agentos.audio; chown -R $(stat -c %u .):$(stat -c %g .) files; restorecon -R files'
adb shell am instrument -w org.agentos.audio.tests/.VoiceFixture | tee out/voice-fixture.log
python3 tests/speakers/accept.py
```

VoiceFixture uses the real AAC encoder/index and synthetic text placeholders.
The optional instrumentation argument `-e fresh true` creates a new public
conversation at current device time with 12 entries spaced six seconds
apart. For automatic analysis, enrol first, then create the fresh fixture,
sync while open and again more than two minutes after its final line.
