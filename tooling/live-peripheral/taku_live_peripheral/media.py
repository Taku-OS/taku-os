# SPDX-FileCopyrightText: 2026 Taku AI Inc.
# SPDX-License-Identifier: Apache-2.0
"""Microphone, speaker and camera backends for the board daemon.

Every backend has a hardware-free variant so the whole link runs on a computer with no board:

* microphone: ``synthetic`` (tone bursts), ``wav:<file>`` (16 kHz mono PCM16), ``device[:<name>]``
* speaker:    ``null`` (a clock that "plays" in real time), ``wav:<file>``, ``device[:<name>]``
* camera:     ``none``, ``synthetic`` (moving pattern), ``device[:<path>]``

``device`` backends need `sounddevice` (PortAudio/ALSA) and `av` (PyAV: V4L2 on Linux,
AVFoundation on macOS). ``synthetic`` camera needs `av` and `numpy` for the H.264 encoder.
"""
import asyncio
import fractions
import math
import struct
import sys
import threading
import time
import wave

from . import protocol

BLOCK = protocol.AUDIO_BLOCK_BYTES
BLOCK_SECONDS = BLOCK / 2 / protocol.INPUT_SAMPLE_RATE


class MediaError(RuntimeError):
    def __init__(self, code, text):
        super().__init__(text)
        self.code = code


# Microphone -----------------------------------------------------------------------------------

class PacedMic:
    """Delivers fixed blocks at real-time pace from `fill(index)`."""

    def __init__(self):
        self._index = 0
        self._start = None

    def fill(self, index: int) -> bytes:
        raise NotImplementedError

    async def read(self) -> bytes:
        if self._start is None:
            self._start = time.monotonic()
        due = self._start + (self._index + 1) * BLOCK_SECONDS
        delay = due - time.monotonic()
        if delay > 0:
            await asyncio.sleep(delay)
        block = self.fill(self._index)
        self._index += 1
        return block

    def close(self):
        pass


class SyntheticMic(PacedMic):
    """One second of a 440 Hz tone, then one second of silence, repeating."""

    def fill(self, index):
        first = index * (BLOCK // 2)
        out = bytearray()
        for n in range(first, first + BLOCK // 2):
            voiced = (n // protocol.INPUT_SAMPLE_RATE) % 2 == 0
            sample = int(9000 * math.sin(2 * math.pi * 440 * n / protocol.INPUT_SAMPLE_RATE)) if voiced else 0
            out += struct.pack("<h", sample)
        return bytes(out)


class WavMic(PacedMic):
    def __init__(self, path, loop=True):
        super().__init__()
        with wave.open(path, "rb") as source:
            if (source.getframerate(), source.getnchannels(), source.getsampwidth()) != (protocol.INPUT_SAMPLE_RATE, 1, 2):
                raise MediaError("CAPTURE_FAILED", "%s must be 16 kHz mono PCM16" % path)
            self._pcm = source.readframes(source.getnframes())
        self._loop = loop

    def fill(self, index):
        offset = index * BLOCK
        if self._loop and self._pcm:
            offset %= len(self._pcm)
        block = self._pcm[offset:offset + BLOCK]
        return block + bytes(BLOCK - len(block))


class DeviceMic:
    def __init__(self, name=None):
        try:
            import sounddevice
        except Exception as error:  # ImportError, or PortAudio missing
            raise MediaError("CAPTURE_FAILED", "sounddevice is unavailable: %s" % error)
        self._loop = asyncio.get_event_loop()
        self._queue = asyncio.Queue(maxsize=50)
        self._pending = bytearray()

        def callback(data, frames, when, status):
            self._loop.call_soon_threadsafe(self._offer, bytes(data))

        try:
            self._stream = sounddevice.RawInputStream(samplerate=protocol.INPUT_SAMPLE_RATE, channels=1, dtype="int16",
                                                      blocksize=BLOCK // 2, device=name, callback=callback)
            self._stream.start()
        except Exception as error:
            raise MediaError("CAPTURE_FAILED", "microphone could not start: %s" % error)

    def _offer(self, data):
        if self._queue.full():  # drop the oldest block rather than grow latency
            self._queue.get_nowait()
        self._queue.put_nowait(data)

    async def read(self):
        while len(self._pending) < BLOCK:
            self._pending += await self._queue.get()
        block = bytes(self._pending[:BLOCK])
        del self._pending[:BLOCK]
        return block

    def close(self):
        self._stream.stop()
        self._stream.close()


def open_mic(spec: str):
    kind, _, arg = spec.partition(":")
    if kind == "synthetic":
        return SyntheticMic()
    if kind == "wav":
        return WavMic(arg)
    if kind == "device":
        return DeviceMic(arg or None)
    raise MediaError("CAPTURE_FAILED", "unknown microphone backend %r" % spec)


# Speaker --------------------------------------------------------------------------------------

class NullSpeaker:
    """A speaker that only keeps time: queued audio is "played" at the sample rate."""

    def __init__(self):
        self.rate = 0
        self._written = 0
        self._played = 0.0
        self._last = 0.0

    def start(self, rate: int):
        self.rate = rate
        self._written = 0
        self._played = 0.0
        self._last = time.monotonic()

    def write(self, pcm: bytes):
        self.played_frames()  # an idle speaker does not earn credit for the time it was empty
        self._written += len(pcm) // 2

    def played_frames(self) -> int:
        now = time.monotonic()
        self._played = min(float(self._written), self._played + (now - self._last) * self.rate)
        self._last = now
        return int(self._played)

    def flush(self):
        """Drops everything not yet played and restarts the frame counter."""
        self._written = 0
        self._played = 0.0
        self._last = time.monotonic()

    def close(self):
        pass


class WavSpeaker(NullSpeaker):
    """Keeps time like [NullSpeaker] and also saves everything it was asked to play."""

    def __init__(self, path):
        super().__init__()
        self._path = path
        self._file = None

    def start(self, rate):
        super().start(rate)
        if self._file is None:
            self._file = wave.open(self._path, "wb")
            self._file.setnchannels(1)
            self._file.setsampwidth(2)
            self._file.setframerate(rate)

    def write(self, pcm):
        super().write(pcm)
        self._file.writeframes(pcm)

    def close(self):
        if self._file is not None:
            self._file.close()
            self._file = None


class DeviceSpeaker:
    def __init__(self, name=None):
        try:
            import sounddevice
        except Exception as error:
            raise MediaError("PLAYBACK_FAILED", "sounddevice is unavailable: %s" % error)
        self._sounddevice = sounddevice
        self._name = name
        self._lock = threading.Lock()
        self._buffer = bytearray()
        self._played = 0
        self._stream = None
        self.rate = 0

    def start(self, rate):
        if self._stream is not None and rate == self.rate:
            self.flush()
            return
        self.close()
        self.rate = rate

        def callback(data, frames, when, status):
            want = frames * 2
            with self._lock:
                take = min(want, len(self._buffer))
                data[:take] = self._buffer[:take]
                del self._buffer[:take]
                self._played += take // 2
            if take < want:
                data[take:want] = bytes(want - take)

        try:
            self._stream = self._sounddevice.RawOutputStream(samplerate=rate, channels=1, dtype="int16",
                                                             device=self._name, callback=callback)
            self._stream.start()
        except Exception as error:
            raise MediaError("PLAYBACK_FAILED", "speaker could not start: %s" % error)

    def write(self, pcm):
        with self._lock:
            self._buffer += pcm

    def played_frames(self):
        with self._lock:
            return self._played

    def flush(self):
        with self._lock:
            self._buffer.clear()
            self._played = 0

    def close(self):
        if self._stream is not None:
            self._stream.stop()
            self._stream.close()
            self._stream = None


def open_speaker(spec: str):
    kind, _, arg = spec.partition(":")
    if kind == "null":
        return NullSpeaker()
    if kind == "wav":
        return WavSpeaker(arg)
    if kind == "device":
        return DeviceSpeaker(arg or None)
    raise MediaError("PLAYBACK_FAILED", "unknown speaker backend %r" % spec)


# Camera ---------------------------------------------------------------------------------------

def scaled(width: int, height: int, long_side: int):
    """Fits inside `long_side`, aligned to 16 like the phone's encoder input."""
    factor = min(1.0, long_side / max(width, height))
    return tuple(max(16, int(value * factor) // 16 * 16) for value in (width, height))


class H264Encoder:
    """Baseline H.264 without B-frames; key frames carry SPS/PPS (Annex B), as the provider requires."""

    def __init__(self, width, height, stream):
        try:
            import av
        except Exception as error:
            raise MediaError("CAPTURE_FAILED", "PyAV is unavailable: %s" % error)
        self._av = av
        fps = max(1, int(stream.get("fps", 2)))
        self.width, self.height = scaled(width, height, int(stream.get("max_long_side", 720)))
        self._context = av.CodecContext.create("libx264", "w")
        self._context.width, self._context.height = self.width, self.height
        self._context.pix_fmt = "yuv420p"
        self._context.time_base = fractions.Fraction(1, 1000)
        self._context.bit_rate = int(stream.get("bitrate_kbps", 400)) * 1000
        self._context.gop_size = max(1, fps * int(stream.get("keyframe_interval_ms", 10000)) // 1000)
        self._context.max_b_frames = 0
        self._context.options = {"profile": "baseline", "preset": "ultrafast", "tune": "zerolatency",
                                 "x264-params": "repeat-headers=1:annexb=1:aud=0"}
        self._force_key = True
        self._start = time.monotonic()

    def request_keyframe(self):
        self._force_key = True

    def encode(self, frame):
        """Returns [(key_frame, annex_b_bytes)] for one raw frame."""
        av = self._av
        if frame.width != self.width or frame.height != self.height or frame.format.name != "yuv420p":
            frame = frame.reformat(width=self.width, height=self.height, format="yuv420p")
        frame.pts = int((time.monotonic() - self._start) * 1000)
        frame.time_base = self._context.time_base
        if self._force_key:
            frame.pict_type = av.video.frame.PictureType.I
            self._force_key = False
        else:
            frame.pict_type = av.video.frame.PictureType.NONE
        return [(bool(packet.is_keyframe), bytes(packet)) for packet in self._context.encode(frame) if packet.size]


class SyntheticCamera:
    """A 640x480 pattern with a bar that moves every frame, so motion is visible downstream."""
    width, height = 640, 480

    def __init__(self):
        try:
            import av
            import numpy
        except Exception as error:
            raise MediaError("CAMERA_UNAVAILABLE", "synthetic camera needs PyAV and numpy: %s" % error)
        self._av, self._numpy = av, numpy
        self._count = 0

    def read(self):
        numpy = self._numpy
        image = numpy.zeros((self.height, self.width, 3), dtype=numpy.uint8)
        image[:, :, 1] = numpy.linspace(40, 200, self.width, dtype=numpy.uint8)[None, :]
        left = (self._count * 40) % (self.width - 80)
        image[160:320, left:left + 80] = (255, 255, 255)
        self._count += 1
        return self._av.VideoFrame.from_ndarray(image, format="rgb24")

    def close(self):
        pass


class DeviceCamera:
    """A V4L2 (Linux) or AVFoundation (macOS) camera, decoded on a thread that keeps only the newest frame."""

    def __init__(self, path=None):
        try:
            import av
        except Exception as error:
            raise MediaError("CAMERA_UNAVAILABLE", "PyAV is unavailable: %s" % error)
        mac = sys.platform == "darwin"
        options = {"framerate": "30", "video_size": "1280x720"} if mac else {"video_size": "1280x720"}
        try:
            self._container = av.open(path or ("0:none" if mac else "/dev/video0"),
                                      format="avfoundation" if mac else "v4l2", options=options)
        except Exception as error:
            raise MediaError("CAMERA_UNAVAILABLE", "camera could not open: %s" % error)
        stream = self._container.streams.video[0]
        self.width, self.height = stream.width, stream.height
        self._latest = None
        self._failed = None
        self._closed = False
        self._thread = threading.Thread(target=self._pump, name="live-camera", daemon=True)
        self._thread.start()

    def _pump(self):
        try:
            for frame in self._container.decode(video=0):
                if self._closed:
                    return
                self._latest = frame
        except Exception as error:
            self._failed = error

    def read(self):
        if self._failed is not None:
            raise MediaError("CAMERA_UNAVAILABLE", "camera stopped: %s" % self._failed)
        return self._latest  # None until the first frame arrives

    def close(self):
        self._closed = True
        try:
            self._container.close()
        except Exception:
            pass


def open_camera(spec: str):
    kind, _, arg = spec.partition(":")
    if kind == "none":
        return None
    if kind == "synthetic":
        return SyntheticCamera()
    if kind == "device":
        return DeviceCamera(arg or None)
    raise MediaError("CAMERA_UNAVAILABLE", "unknown camera backend %r" % spec)
