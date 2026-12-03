# SPDX-FileCopyrightText: 2026 Taku AI Inc.
# SPDX-License-Identifier: Apache-2.0
"""A stand-in for the phone: connects to a board daemon, checks everything it sends and plays a reply.

    python3 -m taku_live_peripheral.mock_hub ws://127.0.0.1:8765/live --token <pairing token> --save-dir out

It checks the upstream audio and camera frames exactly as the provider needs them, plays one
reply through the board's speaker (a tone, a WAV file, or with ``--echo`` what the microphone just
heard), optionally cuts it off like a barge-in, and checks the playback receipts. The saved
``mic.wav`` and ``camera.h264`` open in any player. Exit status is non-zero when a check fails.
"""
import argparse
import asyncio
import json
import math
import os
import struct
import time
import wave

from websockets.asyncio.client import connect

from . import protocol

CHUNK_SECONDS = 0.1


def nal_types(data: bytes):
    """NAL unit types of an Annex B access unit."""
    types, index = [], 0
    while True:
        index = data.find(b"\x00\x00\x01", index)
        if index < 0 or index + 3 >= len(data):
            return types
        types.append(data[index + 3] & 0x1F)
        index += 3


def tone(rate: int, seconds: float) -> bytes:
    return b"".join(struct.pack("<h", int(8000 * math.sin(2 * math.pi * 660 * n / rate))) for n in range(int(rate * seconds)))


def upsample(pcm: bytes, factor: int) -> bytes:
    samples = struct.unpack("<%dh" % (len(pcm) // 2), pcm)
    return struct.pack("<%dh" % (len(samples) * factor), *[value for value in samples for _ in range(factor)])


class Hub:
    def __init__(self, options):
        self.options = options
        self.problems = []
        self.audio = bytearray()
        self.video = bytearray()
        self.video_frames = 0
        self.key_frames = 0
        self.last_capture = -1
        self.ready = None
        self.events = []
        self.video_states = []
        self.rtt_ms = None
        self._waiters = []

    def check(self, condition, text):
        if not condition and text not in self.problems:
            self.problems.append(text)

    def on_media(self, frame):
        try:
            media = protocol.decode_media(frame)
        except protocol.ProtocolError as error:
            self.check(False, "media frame: %s" % error)
            return
        if media["kind"] == "audio":
            self.audio += media["pcm"]
            return
        types = nal_types(media["frame"])
        self.check(bool(types), "video frame is not Annex B")
        if self.video_frames == 0:
            self.check(media["key"], "first video frame is not a key frame")
        if media["key"]:
            self.key_frames += 1
            self.check({5, 7, 8} <= set(types), "key frame lacks SPS/PPS/IDR (NAL types %s)" % types)
        else:
            self.check(5 not in types, "IDR frame is not flagged as a key frame")
        self.check(media["capture_samples"] >= self.last_capture, "video capture time went backwards")
        heard = len(self.audio) // 2
        self.check(abs(media["capture_samples"] - heard) <= protocol.INPUT_SAMPLE_RATE,
                   "video capture time is more than 1 s away from the microphone clock")
        self.last_capture = media["capture_samples"]
        self.video_frames += 1
        self.video += media["frame"]

    def on_control(self, text):
        try:
            message = protocol.parse(text, protocol.BOARD_TYPES)
        except protocol.ProtocolError as error:
            self.check(False, str(error))
            return
        kind = message["type"]
        if kind == "pong":
            self.rtt_ms = int(time.monotonic() * 1000) - int(message.get("t", 0))
        elif kind == "video.state":
            self.video_states.append(message)
        elif kind == "error":
            self.check(False, "board error %s: %s" % (message.get("code"), message.get("message")))
        else:
            self.events.append((time.monotonic(), message))
        for waiter in list(self._waiters):
            if waiter[0](message) and not waiter[1].done():
                waiter[1].set_result(message)
                self._waiters.remove(waiter)

    async def wait_for(self, predicate, timeout):
        future = asyncio.get_running_loop().create_future()
        entry = (predicate, future)
        self._waiters.append(entry)
        try:
            return await asyncio.wait_for(future, timeout)
        except asyncio.TimeoutError:
            if entry in self._waiters:
                self._waiters.remove(entry)
            return None

    async def receive(self, connection):
        async for item in connection:
            if isinstance(item, (bytes, bytearray)):
                self.on_media(bytes(item))
            else:
                self.on_control(item)

    async def reply(self, connection, pcm, rate):
        """Plays `pcm` as one reply and checks the receipts, cutting it short when asked."""
        options = self.options
        turn = "run-1/turn-1"
        size = int(rate * CHUNK_SECONDS) * 2
        chunks = [pcm[offset:offset + size] for offset in range(0, len(pcm), size)]
        first = len(self.events)
        started = time.monotonic()
        await connection.send(protocol.playback_begin(turn))
        cut = options.barge_in_ms
        for index, chunk in enumerate(chunks):
            if cut is not None and (time.monotonic() - started) * 1000 >= cut:
                break
            await connection.send(protocol.playback_chunk(turn, "c%d" % index, len(chunk)))
            await connection.send(chunk)
            await asyncio.sleep(CHUNK_SECONDS / 2)  # providers send faster than real time
        duration = len(pcm) / 2 / rate
        if cut is not None:
            await asyncio.sleep(max(0.0, cut / 1000 - (time.monotonic() - started)))
            cut = int((time.monotonic() - started) * 1000)  # when the barge-in really happened
            await connection.send(protocol.playback_stop(turn))
            ended = await self.wait_for(lambda m: m["type"] == "playback.stopped", 3)
            self.check(ended is not None, "no playback.stopped after a barge-in")
        else:
            await connection.send(protocol.playback_end(turn))
            ended = await self.wait_for(lambda m: m["type"] == "playback.done", duration + 3)
            self.check(ended is not None, "no playback.done after the reply")
        elapsed = time.monotonic() - started
        events = [message for _, message in self.events[first:]]
        played = [m["chunk"] for m in events if m["type"] == "playback.chunk.played"]
        self.check(played == ["c%d" % index for index in range(len(played))], "chunk receipts are out of order: %s" % played)
        self.check(all(m.get("turn") == turn for m in events), "a receipt names another turn")
        if cut is None:
            self.check(len(played) == len(chunks), "%d of %d chunks were acknowledged" % (len(played), len(chunks)))
            self.check(elapsed >= duration - 0.15, "reply was reported played after %.2f s but lasts %.2f s" % (elapsed, duration))
        elif ended is not None:
            heard_ms = len(played) * CHUNK_SECONDS * 1000 + ended.get("played_ms", 0)
            self.check(len(played) < len(chunks), "every chunk was acknowledged despite the barge-in")
            self.check(abs(heard_ms - cut) <= 150, "barge-in at %d ms was reported as %d ms heard" % (cut, heard_ms))
        return {"chunks": len(chunks), "acknowledged": len(played), "seconds": round(elapsed, 2),
                "barge_in_ms": cut, "stopped_played_ms": ended.get("played_ms") if ended and cut is not None else None}

    async def run(self):
        options = self.options
        rate = options.output_rate
        headers = {"Authorization": "Bearer " + options.token}
        async with connect(options.url, additional_headers=headers, subprotocols=[protocol.SUBPROTOCOL],
                           max_size=4 * 1024 * 1024) as connection:
            stream = None if options.no_video else protocol.video_stream(fps=options.fps)
            await connection.send(protocol.hello(rate, stream))
            self.ready = protocol.parse(await asyncio.wait_for(connection.recv(), 10), ("ready", "error"))
            if self.ready["type"] == "error":
                self.check(False, "board refused: %s %s" % (self.ready.get("code"), self.ready.get("message")))
                return self.summary({})
            self.check(self.ready.get("protocol") == protocol.VERSION, "protocol version")
            self.check(self.ready.get("input_sample_rate") == protocol.INPUT_SAMPLE_RATE, "input sample rate")
            receiver = asyncio.ensure_future(self.receive(connection))
            try:
                await connection.send(protocol.ping(int(time.monotonic() * 1000)))
                await connection.send(protocol.mic(True))
                wants_video = stream is not None and self.ready.get("camera")
                if wants_video:
                    await connection.send(protocol.video(True))
                await asyncio.sleep(options.listen_seconds)
                heard = len(self.audio) // 2 / protocol.INPUT_SAMPLE_RATE
                self.check(abs(heard - options.listen_seconds) <= 0.5,
                           "microphone delivered %.2f s of audio in %.2f s" % (heard, options.listen_seconds))
                if wants_video:
                    self.check(self.video_frames >= 1, "no camera frame arrived")
                    before = self.key_frames
                    await connection.send(protocol.keyframe())
                    await asyncio.sleep(2.5 / options.fps)
                    self.check(self.key_frames > before, "a requested key frame did not arrive")
                if options.echo:
                    if rate != 48000:
                        raise SystemExit("--echo needs --output-rate 48000")
                    pcm = upsample(bytes(self.audio[-int(options.listen_seconds * protocol.INPUT_SAMPLE_RATE) * 2:]), 3)
                elif options.reply:
                    with wave.open(options.reply, "rb") as source:
                        if (source.getframerate(), source.getnchannels(), source.getsampwidth()) != (rate, 1, 2):
                            raise SystemExit("%s must be %d Hz mono PCM16" % (options.reply, rate))
                        pcm = source.readframes(source.getnframes())
                else:
                    pcm = tone(rate, options.reply_seconds)
                playback = await self.reply(connection, pcm, rate)
                await asyncio.sleep(0.2)
            finally:
                receiver.cancel()
                await asyncio.gather(receiver, return_exceptions=True)
        return self.summary(playback)

    def summary(self, playback):
        options = self.options
        if options.save_dir:
            os.makedirs(options.save_dir, exist_ok=True)
            with wave.open(os.path.join(options.save_dir, "mic.wav"), "wb") as out:
                out.setnchannels(1)
                out.setsampwidth(2)
                out.setframerate(protocol.INPUT_SAMPLE_RATE)
                out.writeframes(bytes(self.audio))
            if self.video:
                with open(os.path.join(options.save_dir, "camera.h264"), "wb") as out:
                    out.write(self.video)
        peak = max((abs(value) for value in struct.unpack("<%dh" % (len(self.audio) // 2), bytes(self.audio))), default=0)
        return {"ok": not self.problems, "problems": self.problems, "board": self.ready,
                "mic_seconds": round(len(self.audio) / 2 / protocol.INPUT_SAMPLE_RATE, 2), "mic_peak": peak,
                "video_frames": self.video_frames, "key_frames": self.key_frames, "video_bytes": len(self.video),
                "video_states": self.video_states, "rtt_ms": self.rtt_ms, "playback": playback}


def parser():
    args = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    args.add_argument("url", help="ws://<board>:8765/live")
    args.add_argument("--token", default=os.environ.get("TAKU_LIVE_PERIPHERAL_TOKEN"), required=False)
    args.add_argument("--output-rate", type=int, default=24000, choices=protocol.OUTPUT_SAMPLE_RATES)
    args.add_argument("--fps", type=int, default=2)
    args.add_argument("--no-video", action="store_true")
    args.add_argument("--listen-seconds", type=float, default=3.0, help="how long to record before replying")
    args.add_argument("--reply", help="WAV file to play as the reply (mono PCM16 at the output rate)")
    args.add_argument("--reply-seconds", type=float, default=1.5, help="length of the default tone reply")
    args.add_argument("--echo", action="store_true", help="reply with what the microphone just heard")
    args.add_argument("--barge-in-ms", type=int, help="cut the reply off after this many milliseconds")
    args.add_argument("--save-dir", help="write mic.wav and camera.h264 here")
    return args


async def main(argv=None):
    options = parser().parse_args(argv)
    if not options.token:
        raise SystemExit("A pairing token is required: --token or TAKU_LIVE_PERIPHERAL_TOKEN")
    result = await Hub(options).run()
    print(json.dumps(result, indent=2))
    return 0 if result["ok"] else 1


if __name__ == "__main__":
    raise SystemExit(asyncio.run(main()))
