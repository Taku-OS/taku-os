<!--
SPDX-FileCopyrightText: 2026 Taku AI Inc.
SPDX-License-Identifier: Apache-2.0
-->
# Live peripheral link

Lets an external board — the first target is an Arduino UNO Q (Debian on a QRB2210, with a USB camera and USB audio) — act as the camera, microphone and speaker of a Taku Live Talk session. The phone keeps the session: provider connection, credentials, conversation history, the `taku_agent` tool and standby all stay in `system/audio-engine`. The board only moves media.

**Status: the board side and a simulated phone are implemented and tested here. The phone side has the wire format only; `MossLiveDriver` does not use the link yet** (see [Phone-side work](#phone-side-work)).

```
 board (this directory)                         phone (system/audio-engine)                provider
 ┌───────────────────────────┐  WebSocket       ┌──────────────────────────┐  WebSocket   ┌───────────┐
 │ USB camera ─ H.264 ─┐     │  /live           │  LivePeripheralProtocol  │              │           │
 │ USB mic ─ PCM16 16k ┼─────┼── tagged-v1 ────▶│  validate, forward as is ├─────────────▶│ MOSS-Live │
 │ USB speaker ◀───────┼─────┼── PCM16 + turns ─│  MossLiveDriver          │◀─────────────│           │
 │ playback receipts ──┴────▶│                  │  receipts -> provider    │              │           │
 └───────────────────────────┘                  └──────────────────────────┘              └───────────┘
```

## Wire format (`taku-live-peripheral/1`)

The board is the WebSocket server (`ws://<board>:8765/live`, subprotocol `taku-live-peripheral.v1`); the phone connects with `Authorization: Bearer <pairing token>`. The phone opens no listening port. One hub is served at a time.

| Direction | Frame | Meaning |
| --- | --- | --- |
| phone → board | `hello {protocol, output_sample_rate, video}` | Opens the session with the output rate (48000 or 24000) and video stream the provider negotiated; `video: null` is audio only. |
| board → phone | `ready {protocol, device, input_sample_rate, aec, camera, video_codecs}` | Devices are open. `aec: false` means the board closes its microphone while its speaker plays. |
| phone → board | `mic {enabled}`, `video {enabled}`, `keyframe` | Microphone gate, camera on/off, key frame request. |
| board → phone | binary `0x00` + PCM16 LE, 16 kHz mono | Microphone. Identical to MOSS-Live `tagged-v1` audio. |
| board → phone | binary `0x05` + u64 LE capture time + key flag + one frame | Camera. Baseline H.264, Annex B, SPS/PPS on key frames, no B-frames. Capture time is in microphone samples, so audio and video share the board's clock. Identical to MOSS-Live `tagged-v1` camera video. |
| phone → board | `playback.begin {turn}`, `playback.chunk {turn, chunk, bytes}` + binary PCM16, `playback.end {turn}` | One reply. Each binary frame belongs to the `playback.chunk` before it. |
| phone → board | `playback.stop {turn}` | Barge-in: drop everything not yet played. |
| board → phone | `playback.chunk.played {turn, chunk}`, `playback.done {turn}`, `playback.stopped {turn, played_ms}` | Receipts, sent when the audio has left the speaker. They map one to one onto MOSS-Live `playback.chunk.completed`, `playback.completed` and `playback.stopped`. |
| both | `ping {t}` / `pong {t}`, `error {code, message}`, `video.state {enabled, reason}` | Round-trip time, failures, camera state. |

`vectors.json` pins the format for both implementations: `taku_live_peripheral/protocol.py` here and `system/audio-engine/src/org/agentos/audio/LivePeripheralProtocol.kt` on the phone.

## Run it without a board

Everything below runs on one computer. The synthetic devices need no camera, microphone or speaker.

```bash
python3 -m venv out/live-peripheral-venv && out/live-peripheral-venv/bin/pip install 'websockets>=13' av numpy   # sounddevice too, for real audio devices
cd tooling/live-peripheral

# Terminal 1: the board daemon with hardware-free devices
../../out/live-peripheral-venv/bin/python -m taku_live_peripheral.board --token pair --mic synthetic --speaker null --camera synthetic

# Terminal 2: the simulated phone. Checks the media, plays a reply, prints a JSON report.
../../out/live-peripheral-venv/bin/python -m taku_live_peripheral.mock_hub ws://127.0.0.1:8765/live --token pair --save-dir out
../../out/live-peripheral-venv/bin/python -m taku_live_peripheral.mock_hub ws://127.0.0.1:8765/live --token pair --barge-in-ms 600
```

`out/mic.wav` and `out/camera.h264` are what the provider would receive; open them in any player. The report is `"ok": true` only when every check passes, and the exit status follows it.

To use a computer's own camera, microphone and speakers in place of the board, switch the backends:

```bash
../../out/live-peripheral-venv/bin/python -m taku_live_peripheral.board --token pair --mic device --speaker device --camera device
../../out/live-peripheral-venv/bin/python -m taku_live_peripheral.mock_hub ws://127.0.0.1:8765/live --token pair --echo --output-rate 48000 --listen-seconds 4
```

`--echo` plays back what the microphone just heard, which exercises capture, the network, playback and the receipts by ear.

| Backend | Microphone `--mic` | Speaker `--speaker` | Camera `--camera` |
| --- | --- | --- | --- |
| No hardware | `synthetic` (tone bursts), `wav:<file>` | `null` (keeps real time), `wav:<file>` | `none`, `synthetic` (moving pattern) |
| Real device | `device[:<name>]` (PortAudio) | `device[:<name>]` | `device[:<path>]` (V4L2 on Linux, AVFoundation on macOS) |

Tests:

```bash
python3 -B -m unittest discover -s tooling/live-peripheral -p 'test_*.py'
```

`test_protocol.py` needs only the standard library and runs inside `system/audio-engine/test.sh`. `test_link.py` runs the daemon against the simulated phone over a local WebSocket; it is skipped when `websockets` is missing, and its camera case when `av` or `numpy` is missing.

## What each layer proves

| Layer | Without a board | Needs the board |
| --- | --- | --- |
| Wire format on both sides | Yes: shared vectors, Kotlin and Python tests | — |
| Board daemon: sessions, pairing token, playback receipts, barge-in, microphone gating | Yes: `test_link.py`, `mock_hub` | — |
| H.264 as the provider requires (baseline, no B-frames, SPS/PPS, key frame on request) | Yes: synthetic camera, decoded in the test | Encoder speed on the QRB2210 at 720p |
| Capture and playback on real devices | On a computer with a camera and microphone (`--mic device` …) | USB camera and USB audio on the board's Debian image: V4L2 formats, ALSA device names, latency |
| Echo | — | Acoustic echo between the board's speaker and microphone; whether a speakerphone with built-in cancellation allows `--aec` |
| Network | Loopback | Wi-Fi latency and loss between the board and the phone |
| Phone side end to end | No: not implemented yet | Also needs the work below |

Not run so far: the `device` backends (the machine this was written on has no camera or microphone) and anything on a UNO Q.

## On the board

The UNO Q runs Debian; treat it as a small Linux computer. A powered USB-C dock is needed for a USB camera plus USB audio.

```bash
sudo apt install python3-venv libportaudio2
python3 -m venv ~/live && ~/live/bin/pip install 'websockets>=13' av numpy sounddevice
TAKU_LIVE_PERIPHERAL_TOKEN=<token> ~/live/bin/python -m taku_live_peripheral.board --mic device --speaker device --camera device:/dev/video0
```

Then run `mock_hub` from a computer on the same network against `ws://<board>:8765/live` before involving the phone. These commands follow the vendor documentation and have not been run on a board.

The link is plain `ws://` protected by the pairing token; use it on a trusted network only. Without `--aec` the board closes its microphone while it speaks, so the user cannot interrupt a reply by voice.

## Phone-side work

In priority order; none of it is in this change.

1. **Use the link in `MossLiveDriver`.** The driver builds `LiveAudioIo` and `LiveVideoIo` directly. Add a peripheral implementation of the same calls: `capture()` forwards validated microphone frames (already in provider format, so no re-encoding and no `captureSamples` mapping); `enqueue()` becomes `playback.chunk` + PCM; `stopPlayback()` becomes `playback.stop` and returns the board's `played_ms`; board receipts drive `chunkPlayed` / `turnPlayed`. `LiveAudioIo` currently refuses to start without the phone's own echo canceller and audio route, so the peripheral path must not go through it.
2. **A `camera` source served by the board.** `LiveVideoIo.startCamera` opens the phone's back camera through Camera2 and a hardware encoder. With a board attached, `video camera` should mean the board's camera, while `screen` stays on the phone (`0x06` frames are never accepted from a board).
3. **Pairing and settings.** Store the board address and pairing token with the Live settings, and expose them through the engine's existing settings commands so the GUI and an Agent read and write the same values, as `AGENTS.md` requires. Document the commands in the preinstalled agent documentation.
4. **Failure and standby behaviour.** Decide what a lost link does (fall back to the phone's microphone, or end the session), and how hot/cold standby treats a board: cold standby listens with an on-phone VAD model today.
5. **Echo and barge-in.** When the board reports `aec: false`, tell the provider the microphone is muted while a reply plays, or require a board with echo cancellation.
6. **Transport security.** Cleartext `ws://` to a LAN address needs an explicit network-security allowance in the engine, or the board must serve TLS. Add discovery (mDNS) only if typing an address proves too awkward.
7. **Device verification** on a phone with a board, per the repository's emulator/device rules.
