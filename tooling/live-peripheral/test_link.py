# SPDX-FileCopyrightText: 2026 Taku AI Inc.
# SPDX-License-Identifier: Apache-2.0
"""The board daemon against the mock hub over a real local WebSocket, with hardware-free devices.

Needs `websockets`; the camera cases also need `av` and `numpy`. Missing packages skip, not fail.
"""
import asyncio
import importlib.util
import pathlib
import sys
import unittest

sys.path.insert(0, str(pathlib.Path(__file__).parent))
HAVE_SOCKETS = importlib.util.find_spec("websockets") is not None
HAVE_VIDEO = all(importlib.util.find_spec(name) is not None for name in ("av", "numpy"))


@unittest.skipUnless(HAVE_SOCKETS, "websockets is not installed")
class Link(unittest.TestCase):
    def run_pair(self, board_args, hub_args):
        from taku_live_peripheral import board, mock_hub

        async def scenario():
            options = board.parser().parse_args(["--host", "127.0.0.1", "--port", "0", "--token", "pair"] + board_args)
            async with board.Board(options).serve() as server:
                port = server.sockets[0].getsockname()[1]
                url = "ws://127.0.0.1:%d/live" % port
                hub = mock_hub.Hub(mock_hub.parser().parse_args([url, "--token", "pair"] + hub_args))
                return await hub.run(), url
        return asyncio.run(scenario())

    def test_audio_only_reply_is_acknowledged_in_real_time(self):
        result, _ = self.run_pair(["--mic", "synthetic", "--speaker", "null", "--camera", "none"],
                                  ["--listen-seconds", "1", "--reply-seconds", "0.6"])
        self.assertEqual(result["problems"], [])
        self.assertFalse(result["board"]["camera"])
        self.assertEqual(result["mic_peak"], 9000)
        self.assertEqual(result["playback"]["acknowledged"], result["playback"]["chunks"])

    def test_barge_in(self):
        result, _ = self.run_pair(["--mic", "synthetic", "--speaker", "null", "--camera", "none", "--aec"],
                                  ["--listen-seconds", "0.5", "--reply-seconds", "1.5", "--barge-in-ms", "500",
                                   "--output-rate", "48000"])
        self.assertEqual(result["problems"], [])
        self.assertLess(result["playback"]["acknowledged"], result["playback"]["chunks"])

    def test_microphone_is_closed_while_the_speaker_plays_without_aec(self):
        from taku_live_peripheral import protocol
        for aec, expect_silence in ((False, True), (True, False)):
            from taku_live_peripheral import board, mock_hub

            async def scenario():
                # A constant-tone microphone, so any silence heard is the echo guard.
                class Tone(board.media.PacedMic):
                    def fill(self, index):
                        return b"\x10\x27" * (protocol.AUDIO_BLOCK_BYTES // 2)
                original = board.media.open_mic
                board.media.open_mic = lambda spec: Tone()
                try:
                    args = ["--host", "127.0.0.1", "--port", "0", "--token", "pair", "--speaker", "null", "--camera", "none"]
                    async with board.Board(board.parser().parse_args(args + (["--aec"] if aec else []))).serve() as server:
                        url = "ws://127.0.0.1:%d/live" % server.sockets[0].getsockname()[1]
                        hub = mock_hub.Hub(mock_hub.parser().parse_args(
                            [url, "--token", "pair", "--listen-seconds", "0.5", "--reply-seconds", "0.8"]))
                        result = await hub.run()
                        return result, bytes(hub.audio)
                finally:
                    board.media.open_mic = original
            result, audio = asyncio.run(scenario())
            self.assertEqual(result["problems"], [])
            silent_blocks = sum(1 for offset in range(0, len(audio) - 1279, 1280) if not any(audio[offset:offset + 1280]))
            if expect_silence:
                self.assertGreaterEqual(silent_blocks, 15)  # 0.8 s reply = 20 blocks
            else:
                self.assertEqual(silent_blocks, 0)

    def test_wrong_token_and_second_hub_are_refused(self):
        from websockets.asyncio.client import connect
        from websockets.exceptions import InvalidStatus
        from taku_live_peripheral import board, protocol

        async def scenario():
            options = board.parser().parse_args(["--host", "127.0.0.1", "--port", "0", "--token", "pair",
                                                 "--mic", "synthetic", "--speaker", "null", "--camera", "none"])
            async with board.Board(options).serve() as server:
                url = "ws://127.0.0.1:%d/live" % server.sockets[0].getsockname()[1]
                statuses = []
                for target, token in ((url, "nope"), (url.replace("/live", "/other"), "pair")):
                    try:
                        async with connect(target, additional_headers={"Authorization": "Bearer " + token}):
                            statuses.append(101)
                    except InvalidStatus as error:
                        statuses.append(error.response.status_code)
                headers = {"Authorization": "Bearer pair"}
                async with connect(url, additional_headers=headers, subprotocols=[protocol.SUBPROTOCOL]) as first:
                    await first.send(protocol.hello(24000))
                    ready = protocol.parse(await first.recv(), protocol.BOARD_TYPES)
                    async with connect(url, additional_headers=headers, subprotocols=[protocol.SUBPROTOCOL]) as second:
                        busy = protocol.parse(await second.recv(), protocol.BOARD_TYPES)
                return statuses, ready, busy
        statuses, ready, busy = asyncio.run(scenario())
        self.assertEqual(statuses, [401, 404])
        self.assertEqual(ready["type"], "ready")
        self.assertEqual((busy["type"], busy["code"]), ("error", "RESOURCE_BUSY"))

    @unittest.skipUnless(HAVE_VIDEO, "av and numpy are not installed")
    def test_camera_frames_are_baseline_h264_on_the_microphone_clock(self):
        import io
        import av
        import tempfile
        with tempfile.TemporaryDirectory() as directory:
            result, _ = self.run_pair(["--mic", "synthetic", "--speaker", "null", "--camera", "synthetic"],
                                      ["--listen-seconds", "1.2", "--reply-seconds", "0.3", "--fps", "5", "--save-dir", directory])
            self.assertEqual(result["problems"], [])
            self.assertGreaterEqual(result["video_frames"], 4)
            self.assertGreaterEqual(result["key_frames"], 2)  # the first frame and the requested one
            data = (pathlib.Path(directory) / "camera.h264").read_bytes()
        with av.open(io.BytesIO(data), format="h264") as container:
            stream = container.streams.video[0]
            decoded = sum(1 for _ in container.decode(video=0))
            self.assertEqual((stream.codec_context.width, stream.codec_context.height), (640, 480))
            self.assertIn("Baseline", stream.codec_context.profile)
            self.assertFalse(stream.codec_context.has_b_frames)
        self.assertEqual(decoded, result["video_frames"])

    def test_no_camera_keeps_the_voice_session(self):
        result, _ = self.run_pair(["--mic", "synthetic", "--speaker", "null", "--camera", "device:/nonexistent"],
                                  ["--listen-seconds", "0.5", "--reply-seconds", "0.3"])
        self.assertEqual(result["problems"], [])
        self.assertFalse(result["board"]["camera"])
        self.assertEqual(result["video_states"][0]["reason"], "CAMERA_UNAVAILABLE")


if __name__ == "__main__":
    unittest.main()
