# SPDX-FileCopyrightText: 2026 Taku AI Inc.
# SPDX-License-Identifier: Apache-2.0
"""Wire format of the Taku Live peripheral link (`taku-live-peripheral/1`).

The board (camera, microphone, speaker) serves one WebSocket; the hub (the phone's audio engine,
or `mock_hub` on a computer) connects to it. Upstream media uses the same `tagged-v1` binary
frames MOSS-Live expects, so the hub forwards them to the provider unchanged:

* audio: ``0x00`` + 16 kHz mono PCM16 LE
* camera: ``0x05`` + capture time (u64 LE, in 16 kHz microphone samples) + key flag + one encoded frame

Downstream audio is raw PCM16 LE at the negotiated output rate; each binary frame belongs to the
``playback.chunk`` text message right before it. Control messages are JSON text frames with a
``type``. The Kotlin twin is `system/audio-engine/src/org/agentos/audio/LivePeripheralProtocol.kt`;
`vectors.json` pins both.
"""
import json
import struct

VERSION = 1
SUBPROTOCOL = "taku-live-peripheral.v1"
TAG_AUDIO = 0x00
TAG_CAMERA = 0x05
INPUT_SAMPLE_RATE = 16000
OUTPUT_SAMPLE_RATES = (48000, 24000)
VIDEO_CODECS = ("h264",)
VIDEO_HEADER = 10
# One capture block: 40 ms of microphone audio, the same size the phone uploads.
AUDIO_BLOCK_BYTES = 1280

HUB_TYPES = ("hello", "mic", "video", "keyframe", "playback.begin", "playback.chunk", "playback.end",
             "playback.stop", "ping")
BOARD_TYPES = ("ready", "video.state", "playback.chunk.played", "playback.done", "playback.stopped",
               "pong", "error")


class ProtocolError(ValueError):
    pass


def encode_audio(pcm: bytes) -> bytes:
    if len(pcm) % 2:
        raise ProtocolError("PCM16 is not aligned")
    return bytes([TAG_AUDIO]) + pcm


def encode_video(capture_samples: int, key_frame: bool, frame: bytes) -> bytes:
    if capture_samples < 0:
        raise ProtocolError("capture time is negative")
    return struct.pack("<BQB", TAG_CAMERA, capture_samples, 1 if key_frame else 0) + frame


def decode_media(frame: bytes) -> dict:
    """Classifies one upstream binary frame."""
    if not frame:
        raise ProtocolError("empty media frame")
    if frame[0] == TAG_AUDIO:
        if (len(frame) - 1) % 2:
            raise ProtocolError("PCM16 is not aligned")
        return {"kind": "audio", "pcm": frame[1:]}
    if frame[0] == TAG_CAMERA:
        if len(frame) <= VIDEO_HEADER:
            raise ProtocolError("video frame has no payload")
        _, samples, key = struct.unpack_from("<BQB", frame)
        if key not in (0, 1):
            raise ProtocolError("video key flag")
        return {"kind": "video", "capture_samples": samples, "key": bool(key), "frame": frame[VIDEO_HEADER:]}
    raise ProtocolError("unknown media tag 0x%02x" % frame[0])


def message(kind: str, **fields) -> str:
    return json.dumps({"type": kind, **fields}, separators=(",", ":"))


def parse(text: str, allowed) -> dict:
    try:
        value = json.loads(text)
    except ValueError as error:
        raise ProtocolError("control message is not JSON") from error
    if not isinstance(value, dict) or value.get("type") not in allowed:
        raise ProtocolError("unexpected control message %r" % (value.get("type") if isinstance(value, dict) else value))
    return value


# Hub -> board ---------------------------------------------------------------------------------

def hello(output_sample_rate: int = 24000, video=None) -> str:
    """Opens a session. `video` is None (audio only) or the stream the provider negotiated."""
    if output_sample_rate not in OUTPUT_SAMPLE_RATES:
        raise ProtocolError("output sample rate")
    return message("hello", protocol=VERSION, output_sample_rate=output_sample_rate, video=video)


def video_stream(codec="h264", fps=2, bitrate_kbps=400, keyframe_interval_ms=10000, max_long_side=720) -> dict:
    return {"codec": codec, "fps": fps, "bitrate_kbps": bitrate_kbps,
            "keyframe_interval_ms": keyframe_interval_ms, "max_long_side": max_long_side}


def mic(enabled: bool) -> str:
    return message("mic", enabled=enabled)


def video(enabled: bool) -> str:
    return message("video", enabled=enabled)


def keyframe() -> str:
    return message("keyframe")


def playback_begin(turn: str) -> str:
    return message("playback.begin", turn=turn)


def playback_chunk(turn: str, chunk: str, byte_count: int) -> str:
    if byte_count < 0 or byte_count % 2:
        raise ProtocolError("PCM16 is not aligned")
    return message("playback.chunk", turn=turn, chunk=chunk, bytes=byte_count)


def playback_end(turn: str) -> str:
    return message("playback.end", turn=turn)


def playback_stop(turn: str) -> str:
    return message("playback.stop", turn=turn)


def ping(timestamp: int) -> str:
    return message("ping", t=timestamp)


# Board -> hub ---------------------------------------------------------------------------------

def ready(name: str, aec: bool, camera: bool, video_codecs=VIDEO_CODECS) -> str:
    return message("ready", protocol=VERSION, device=name, input_sample_rate=INPUT_SAMPLE_RATE, aec=aec,
                   camera=camera, video_codecs=list(video_codecs) if camera else [])


def video_state(enabled: bool, reason: str = "") -> str:
    return message("video.state", enabled=enabled, reason=reason)


def chunk_played(turn: str, chunk: str) -> str:
    return message("playback.chunk.played", turn=turn, chunk=chunk)


def playback_done(turn: str) -> str:
    return message("playback.done", turn=turn)


def playback_stopped(turn: str, played_ms: int) -> str:
    """`played_ms` covers only the unfinished head chunk; finished chunks are acknowledged first."""
    return message("playback.stopped", turn=turn, played_ms=max(0, played_ms))


def pong(timestamp: int) -> str:
    return message("pong", t=timestamp)


def error(code: str, text: str = "") -> str:
    return message("error", code=code, message=text)
