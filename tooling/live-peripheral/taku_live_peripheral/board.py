# SPDX-FileCopyrightText: 2026 Taku AI Inc.
# SPDX-License-Identifier: Apache-2.0
"""Board daemon: serves the camera, microphone and speaker of one device to a Taku Live hub.

Run on the board (or on any computer, with the hardware-free backends):

    python3 -m taku_live_peripheral.board --token <pairing token> --mic device --speaker device --camera device

The hub (the phone, or `mock_hub`) connects to ``ws://<board>:8765/live`` with
``Authorization: Bearer <pairing token>``. One hub is served at a time.
"""
import argparse
import asyncio
import collections
import hmac
import http
import logging
import os
import socket
import time

from websockets.asyncio.server import serve
from websockets.exceptions import ConnectionClosed

from . import media, protocol

log = logging.getLogger("live-peripheral.board")
# The speaker may hold this much unplayed audio; more means the hub is not pacing its replies.
PLAYBACK_BOUND_SECONDS = 8
# Without echo cancellation the microphone stays closed this long after the speaker goes quiet.
ECHO_TAIL_SECONDS = 0.3


class Playback:
    """Tracks which reply chunks have actually left the speaker.

    Frame positions come from the speaker, so receipts mean "the user heard this", which is what
    the provider's barge-in accounting needs.
    """

    def __init__(self, speaker, send):
        self.speaker = speaker
        self._send = send  # called with one control message
        self._chunks = collections.deque()  # (turn, chunk, start_frame, end_frame)
        self._written = 0
        self._turn = None
        self._ended = False
        self._expect = None  # (turn, chunk, bytes) announced by playback.chunk
        self.quiet_since = time.monotonic()

    @property
    def busy(self):
        return self._turn is not None

    def begin(self, turn):
        if self._turn is not None and self._turn != turn:
            self.stop(self._turn)
        self._turn, self._ended = turn, False

    def announce(self, turn, chunk, size):
        if turn != self._turn:
            self.begin(turn)
        self._expect = (turn, chunk, size)

    def audio(self, pcm):
        if self._expect is None:
            raise protocol.ProtocolError("audio without playback.chunk")
        turn, chunk, size = self._expect
        self._expect = None
        if len(pcm) != size or len(pcm) % 2:
            raise protocol.ProtocolError("playback.chunk announced %d bytes, received %d" % (size, len(pcm)))
        pending = self._written - self.speaker.played_frames()
        if pending + len(pcm) // 2 > self.speaker.rate * PLAYBACK_BOUND_SECONDS:
            raise media.MediaError("QUEUE_BACKLOG", "playback exceeds eight seconds")
        start = self._written
        self._written += len(pcm) // 2
        self._chunks.append((turn, chunk, start, self._written))
        if pcm:
            self.speaker.write(pcm)

    def end(self, turn):
        if turn == self._turn:
            self._ended = True

    def tick(self):
        """Sends receipts for everything that has finished playing."""
        if self._turn is None:
            return
        played = self.speaker.played_frames()
        while self._chunks and played >= self._chunks[0][3]:
            turn, chunk, _, _ = self._chunks.popleft()
            self._send(protocol.chunk_played(turn, chunk))
        if self._ended and not self._chunks:
            self._send(protocol.playback_done(self._turn))
            self._reset()

    def stop(self, turn):
        """Barge-in: finished chunks are acknowledged, the rest is dropped."""
        if turn != self._turn:
            self._send(protocol.playback_stopped(turn, 0))
            return
        played = self.speaker.played_frames()
        while self._chunks and played >= self._chunks[0][3]:
            done_turn, chunk, _, _ = self._chunks.popleft()
            self._send(protocol.chunk_played(done_turn, chunk))
        played_ms = 0
        if self._chunks:
            start, end = self._chunks[0][2], self._chunks[0][3]
            played_ms = max(0, min(played, end) - start) * 1000 // self.speaker.rate
        self._send(protocol.playback_stopped(turn, played_ms))
        self._reset()

    def _reset(self):
        self.speaker.flush()
        self._chunks.clear()
        self._written = 0
        self._turn, self._ended, self._expect = None, False, None
        self.quiet_since = time.monotonic()


class Session:
    def __init__(self, connection, options):
        self.connection = connection
        self.options = options
        self.mic = None
        self.speaker = None
        self.camera = None
        self.encoder = None
        self.playback = None
        self.mic_enabled = False
        self.video_enabled = False
        self.video_stream = None
        self.samples_sent = 0
        self._outbox = asyncio.Queue()

    def send(self, text):
        self._outbox.put_nowait(text)

    async def run(self):
        options = self.options
        hello = protocol.parse(await asyncio.wait_for(self.connection.recv(), 10), ("hello",))
        if hello.get("protocol") != protocol.VERSION:
            await self.connection.send(protocol.error("PROTOCOL_VERSION", "board speaks protocol %d" % protocol.VERSION))
            return
        rate = hello.get("output_sample_rate")
        if rate not in protocol.OUTPUT_SAMPLE_RATES:
            await self.connection.send(protocol.error("PROTOCOL_ERROR", "output sample rate"))
            return
        try:
            self.mic = media.open_mic(options.mic)
            self.speaker = media.open_speaker(options.speaker)
            self.speaker.start(rate)
        except media.MediaError as error:
            await self.connection.send(protocol.error(error.code, str(error)))
            return
        camera_reason = ""
        self.video_stream = hello.get("video")
        if options.camera != "none" and self.video_stream is not None and self.video_stream.get("codec") in protocol.VIDEO_CODECS:
            try:
                self.camera = media.open_camera(options.camera)
            except media.MediaError as error:  # the voice session goes on without video
                camera_reason = error.code
                log.warning("camera unavailable: %s", error)
        self.playback = Playback(self.speaker, self.send)
        await self.connection.send(protocol.ready(options.name, options.aec, self.camera is not None))
        if camera_reason:
            self.send(protocol.video_state(False, camera_reason))
        log.info("hub connected output_rate=%d camera=%s aec=%s", rate, self.camera is not None, options.aec)
        tasks = [asyncio.ensure_future(step()) for step in (self._receive, self._capture, self._video, self._ticker, self._sender)]
        try:
            done, _ = await asyncio.wait(tasks, return_when=asyncio.FIRST_COMPLETED)
            for task in done:
                error = task.exception()
                if isinstance(error, media.MediaError):
                    await self._fail(error.code, str(error))
                elif isinstance(error, protocol.ProtocolError):
                    await self._fail("PROTOCOL_ERROR", str(error))
                elif error is not None and not isinstance(error, ConnectionClosed):
                    raise error
        finally:
            for task in tasks:
                task.cancel()
            await asyncio.gather(*tasks, return_exceptions=True)
            self.close()

    async def _fail(self, code, text):
        log.error("%s: %s", code, text)
        try:
            await self.connection.send(protocol.error(code, text))
        except ConnectionClosed:
            pass

    def close(self):
        for device in (self.mic, self.speaker, self.camera):
            if device is not None:
                try:
                    device.close()
                except Exception:
                    log.exception("closing a device failed")
        log.info("hub disconnected samples_sent=%d", self.samples_sent)

    async def _sender(self):
        while True:
            await self.connection.send(await self._outbox.get())

    async def _receive(self):
        async for item in self.connection:
            if isinstance(item, (bytes, bytearray)):
                self.playback.audio(bytes(item))
                continue
            message = protocol.parse(item, protocol.HUB_TYPES)
            kind = message["type"]
            if kind == "mic":
                self.mic_enabled = bool(message.get("enabled"))
            elif kind == "video":
                self._set_video(bool(message.get("enabled")))
            elif kind == "keyframe":
                if self.encoder is not None:
                    self.encoder.request_keyframe()
            elif kind == "playback.begin":
                self.playback.begin(str(message.get("turn", "")))
            elif kind == "playback.chunk":
                self.playback.announce(str(message.get("turn", "")), str(message.get("chunk", "")), int(message.get("bytes", -1)))
            elif kind == "playback.end":
                self.playback.end(str(message.get("turn", "")))
            elif kind == "playback.stop":
                self.playback.stop(str(message.get("turn", "")))
            elif kind == "ping":
                self.send(protocol.pong(message.get("t", 0)))
            else:
                raise protocol.ProtocolError("unexpected %s" % kind)

    def _set_video(self, enabled):
        if enabled and self.camera is None:
            self.send(protocol.video_state(False, "CAMERA_UNAVAILABLE"))
            return
        self.video_enabled = enabled
        if enabled and self.encoder is not None:
            self.encoder.request_keyframe()
        self.send(protocol.video_state(enabled))

    def _echo_guard(self):
        """True while the microphone must stay closed so the model does not hear itself."""
        if self.options.aec:
            return False
        return self.playback.busy or time.monotonic() - self.playback.quiet_since < ECHO_TAIL_SECONDS

    async def _capture(self):
        silence = bytes(protocol.AUDIO_BLOCK_BYTES)
        while True:
            block = await self.mic.read()
            if not self.mic_enabled:
                continue
            # Silence keeps the sample clock continuous, which the video timestamps rely on.
            await self.connection.send(protocol.encode_audio(silence if self._echo_guard() else block))
            self.samples_sent += len(block) // 2

    async def _video(self):
        if self.camera is None:
            await asyncio.Event().wait()
        interval = 1.0 / max(1, int(self.video_stream.get("fps", 2)))
        loop = asyncio.get_event_loop()
        while True:
            await asyncio.sleep(interval)
            if not self.video_enabled:
                continue
            frame = self.camera.read()
            if frame is None:
                continue
            if self.encoder is None:
                self.encoder = media.H264Encoder(frame.width, frame.height, self.video_stream)
                log.info("video %dx%d -> %dx%d", frame.width, frame.height, self.encoder.width, self.encoder.height)
            samples = self.samples_sent  # the frame was captured at this point of the microphone clock
            for key, data in await loop.run_in_executor(None, self.encoder.encode, frame):
                await self.connection.send(protocol.encode_video(samples, key, data))

    async def _ticker(self):
        while True:
            await asyncio.sleep(0.02)
            self.playback.tick()


class Board:
    def __init__(self, options):
        self.options = options
        self._busy = False

    def authorize(self, connection, request):
        if request.path.split("?")[0] != "/live":
            return connection.respond(http.HTTPStatus.NOT_FOUND, "not found\n")
        offered = request.headers.get("Authorization", "")
        if not hmac.compare_digest(offered.encode(), ("Bearer " + self.options.token).encode()):
            return connection.respond(http.HTTPStatus.UNAUTHORIZED, "pairing token required\n")
        return None

    async def handle(self, connection):
        if self._busy:
            await connection.send(protocol.error("RESOURCE_BUSY", "another hub is connected"))
            return
        self._busy = True
        try:
            await Session(connection, self.options).run()
        except (ConnectionClosed, asyncio.TimeoutError):
            pass
        except protocol.ProtocolError as error:
            log.error("protocol error: %s", error)
        finally:
            self._busy = False

    def serve(self):
        return serve(self.handle, self.options.host, self.options.port, process_request=self.authorize,
                     subprotocols=[protocol.SUBPROTOCOL], max_size=4 * 1024 * 1024, ping_interval=20)


def parser():
    args = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    args.add_argument("--host", default="0.0.0.0")
    args.add_argument("--port", type=int, default=8765)
    args.add_argument("--token", default=os.environ.get("TAKU_LIVE_PERIPHERAL_TOKEN"),
                      help="pairing token the hub must present (or TAKU_LIVE_PERIPHERAL_TOKEN)")
    args.add_argument("--name", default=socket.gethostname())
    args.add_argument("--mic", default="device", help="synthetic | wav:<file> | device[:<name>]")
    args.add_argument("--speaker", default="device", help="null | wav:<file> | device[:<name>]")
    args.add_argument("--camera", default="device", help="none | synthetic | device[:<path>]")
    args.add_argument("--aec", action="store_true",
                      help="the audio device cancels echo itself (speakerphone, PipeWire echo-cancel); "
                           "without it the microphone is closed while the speaker plays")
    return args


async def main(argv=None):
    options = parser().parse_args(argv)
    if not options.token:
        raise SystemExit("A pairing token is required: --token or TAKU_LIVE_PERIPHERAL_TOKEN")
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(name)s %(message)s")
    async with Board(options).serve():
        log.info("listening on ws://%s:%d/live mic=%s speaker=%s camera=%s", options.host, options.port,
                 options.mic, options.speaker, options.camera)
        await asyncio.get_running_loop().create_future()


if __name__ == "__main__":
    try:
        asyncio.run(main())
    except KeyboardInterrupt:
        pass
