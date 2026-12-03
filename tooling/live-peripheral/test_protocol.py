# SPDX-FileCopyrightText: 2026 Taku AI Inc.
# SPDX-License-Identifier: Apache-2.0
"""Wire format against the vectors shared with the Kotlin twin, and playback receipts. Standard library only."""
import json
import pathlib
import sys
import types
import unittest

sys.path.insert(0, str(pathlib.Path(__file__).parent))
from taku_live_peripheral import protocol  # noqa: E402

VECTORS = json.loads((pathlib.Path(__file__).parent / "vectors.json").read_text())


class WireFormat(unittest.TestCase):
    def test_media_frames(self):
        audio, video = VECTORS["audio"], VECTORS["video"]
        self.assertEqual(protocol.encode_audio(bytes.fromhex(audio["pcm_hex"])).hex(), audio["frame_hex"])
        self.assertEqual(protocol.decode_media(bytes.fromhex(audio["frame_hex"])),
                         {"kind": "audio", "pcm": bytes.fromhex(audio["pcm_hex"])})
        frame = protocol.encode_video(video["capture_samples"], video["key"], bytes.fromhex(video["payload_hex"]))
        self.assertEqual(frame.hex(), video["frame_hex"])
        self.assertEqual(protocol.decode_media(frame), {"kind": "video", "capture_samples": video["capture_samples"],
                                                        "key": True, "frame": bytes.fromhex(video["payload_hex"])})

    def test_rejects_malformed_media(self):
        for bad in (b"", b"\x00\x01", b"\x07abc", bytes([5]) + bytes(9), bytes([5]) + bytes(8) + b"\x02x"):
            with self.assertRaises(protocol.ProtocolError):
                protocol.decode_media(bad)
        with self.assertRaises(protocol.ProtocolError):
            protocol.encode_audio(b"\x00")

    def test_control_messages(self):
        built = {
            "hello": protocol.hello(24000, protocol.video_stream()),
            "hello_audio_only": protocol.hello(48000),
            "mic": protocol.mic(True),
            "video": protocol.video(False),
            "keyframe": protocol.keyframe(),
            "playback_begin": protocol.playback_begin("r1/t1"),
            "playback_chunk": protocol.playback_chunk("r1/t1", "c1", 960),
            "playback_end": protocol.playback_end("r1/t1"),
            "playback_stop": protocol.playback_stop("r1/t1"),
            "ping": protocol.ping(1234),
            "ready": protocol.ready("uno-q", False, True),
            "video_state": protocol.video_state(False, "CAMERA_UNAVAILABLE"),
            "chunk_played": protocol.chunk_played("r1/t1", "c1"),
            "playback_done": protocol.playback_done("r1/t1"),
            "playback_stopped": protocol.playback_stopped("r1/t1", 120),
            "pong": protocol.pong(1234),
            "error": protocol.error("CAPTURE_FAILED", "microphone"),
        }
        expected = {entry["name"]: entry["json"] for entry in VECTORS["hub"] + VECTORS["board"]}
        self.assertEqual(set(built), set(expected))
        for name, text in built.items():
            self.assertEqual(json.loads(text), expected[name], name)
        for entry in VECTORS["hub"]:
            protocol.parse(json.dumps(entry["json"]), protocol.HUB_TYPES)
            with self.assertRaises(protocol.ProtocolError):
                protocol.parse(json.dumps(entry["json"]), protocol.BOARD_TYPES)
        with self.assertRaises(protocol.ProtocolError):
            protocol.hello(44100)


class FakeSpeaker:
    rate = 24000

    def __init__(self):
        self.played = 0
        self.written = 0
        self.flushed = 0

    def write(self, pcm):
        self.written += len(pcm) // 2

    def played_frames(self):
        return min(self.played, self.written)

    def flush(self):
        self.flushed += 1
        self.played = self.written = 0


class PlaybackReceipts(unittest.TestCase):
    """`board.Playback` without a socket; websockets is stubbed so only the standard library is needed."""

    def setUp(self):
        for name in ("websockets", "websockets.asyncio", "websockets.asyncio.server", "websockets.exceptions"):
            sys.modules.setdefault(name, types.ModuleType(name))
        sys.modules["websockets.asyncio.server"].__dict__.setdefault("serve", None)
        sys.modules["websockets.exceptions"].__dict__.setdefault("ConnectionClosed", Exception)
        from taku_live_peripheral import board
        self.board = board
        self.sent = []
        self.speaker = FakeSpeaker()
        self.playback = board.Playback(self.speaker, lambda text: self.sent.append(json.loads(text)))

    def feed(self, turn, chunk, frames):
        self.playback.announce(turn, chunk, frames * 2)
        self.playback.audio(bytes(frames * 2))

    def test_receipts_follow_the_speaker(self):
        self.playback.begin("t")
        self.feed("t", "a", 2400)
        self.feed("t", "b", 2400)
        self.playback.end("t")
        self.playback.tick()
        self.assertEqual(self.sent, [])
        self.speaker.played = 2400
        self.playback.tick()
        self.assertEqual([m["chunk"] for m in self.sent], ["a"])
        self.speaker.played = 4800
        self.playback.tick()
        self.assertEqual([m["type"] for m in self.sent], ["playback.chunk.played", "playback.chunk.played", "playback.done"])
        self.assertFalse(self.playback.busy)

    def test_barge_in_reports_the_unfinished_chunk(self):
        self.playback.begin("t")
        self.feed("t", "a", 2400)
        self.feed("t", "b", 2400)
        self.speaker.played = 3600  # all of a, half of b
        self.playback.stop("t")
        self.assertEqual(self.sent, [{"type": "playback.chunk.played", "turn": "t", "chunk": "a"},
                                     {"type": "playback.stopped", "turn": "t", "played_ms": 50}])
        self.assertEqual(self.speaker.flushed, 1)
        self.playback.tick()
        self.assertEqual(len(self.sent), 2)

    def test_stop_for_an_unknown_turn_and_misuse(self):
        self.playback.stop("gone")
        self.assertEqual(self.sent, [{"type": "playback.stopped", "turn": "gone", "played_ms": 0}])
        with self.assertRaises(protocol.ProtocolError):
            self.playback.audio(bytes(4))
        self.playback.announce("t", "a", 8)
        with self.assertRaises(protocol.ProtocolError):
            self.playback.audio(bytes(6))
        self.playback.announce("t", "big", self.speaker.rate * 2 * 9)
        with self.assertRaises(self.board.media.MediaError):
            self.playback.audio(bytes(self.speaker.rate * 2 * 9))


if __name__ == "__main__":
    unittest.main()
