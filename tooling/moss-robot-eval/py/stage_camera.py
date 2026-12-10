"""The phone camera stand-in: headless Chromium shows the simulator's /stage (1280x720, like a full-screen
monitor), and every 1/fps seconds the picture is taken, optionally made to look filmed off a screen,
cropped to the phone's encoded size and encoded like the engine's camera path: H.264 Baseline L3.1,
400 kbps, one key frame every 10 s, SPS/PPS in front of each key frame (Annex B).

The encoded frames go to the harness JVM over a loopback socket: [u32 length][u8 key][bytes].
"""
from __future__ import annotations

import math
import socket
import struct
import threading
import time
from fractions import Fraction

import av
import cv2
import numpy as np

ENC_W, ENC_H = 720, 400  # Pixel 9 rear 1280x720 through LiveCameraPolicy.encodedSize(..., 720)
BIT_RATE = 400_000
KEY_INTERVAL_S = 10


class Effects:
    """`clean`: the stage as rendered. `recapture`: a phone filming the monitor. `blind`: a covered or smeared lens."""

    def __init__(self, mode: str = "clean", seed: int = 0):
        self.mode = mode
        self.rng = np.random.default_rng(seed)
        self.t0 = time.monotonic()
        # Per-session hand pose: the monitor seen a little from the side and below.
        self.tilt = self.rng.uniform(-0.06, 0.06, size=4)
        self.glare = (self.rng.uniform(0.25, 0.75), self.rng.uniform(0.15, 0.5))

    def apply(self, img: np.ndarray) -> np.ndarray:
        if self.mode == "clean":
            return img
        h, w = img.shape[:2]
        if self.mode == "blind":
            out = cv2.GaussianBlur(img, (0, 0), 25)
            return (out * 0.18).astype(np.uint8)
        t = time.monotonic() - self.t0
        # The screen fills ~85% of the frame, seen in perspective, with the room around it dark.
        m = 0.075
        jx = 4 * math.sin(t * 2.1) + 2 * math.sin(t * 5.3)
        jy = 3 * math.sin(t * 1.7 + 1) + 2 * math.sin(t * 4.1)
        src = np.float32([[0, 0], [w, 0], [w, h], [0, h]])
        dst = np.float32([
            [w * (m + self.tilt[0]) + jx, h * (m + self.tilt[1]) + jy],
            [w * (1 - m + self.tilt[2]) + jx, h * (m - self.tilt[1] * 0.5) + jy],
            [w * (1 - m - self.tilt[2] * 0.5) + jx, h * (1 - m + self.tilt[3]) + jy],
            [w * (m - self.tilt[0] * 0.5) + jx, h * (1 - m) + jy],
        ])
        warped = cv2.warpPerspective(img, cv2.getPerspectiveTransform(src, dst), (w, h), borderValue=(18, 16, 14))
        f = warped.astype(np.float32)
        # Monitor pixel grid against the sensor: faint moire bands.
        yy, xx = np.mgrid[0:h, 0:w].astype(np.float32)
        f *= (1 + 0.035 * np.sin((xx * 0.9 + yy * 0.35) * 0.55))[..., None]
        # A window reflected in the glass.
        gx, gy = self.glare
        f += 70 * np.exp(-(((xx - gx * w) / (0.18 * w)) ** 2 + ((yy - gy * h) / (0.12 * h)) ** 2))[..., None]
        # Phone white balance and a little sensor noise; the edges are darker.
        f *= np.array([1.04, 1.0, 0.93], np.float32)
        vign = 1 - 0.25 * (((xx - w / 2) / (w / 2)) ** 2 + ((yy - h / 2) / (h / 2)) ** 2)
        f *= vign[..., None]
        f += self.rng.normal(0, 4, f.shape)
        out = np.clip(f, 0, 255).astype(np.uint8)
        return cv2.GaussianBlur(out, (3, 3), 0.8)


def fit(img: np.ndarray) -> np.ndarray:
    """Centre-crop to the encoder's aspect and scale, as the camera renderer does."""
    h, w = img.shape[:2]
    target = ENC_W / ENC_H
    if w / h > target:
        cw = int(h * target)
        img = img[:, (w - cw) // 2:(w - cw) // 2 + cw]
    else:
        ch = int(w / target)
        img = img[(h - ch) // 2:(h - ch) // 2 + ch]
    return cv2.resize(img, (ENC_W, ENC_H), interpolation=cv2.INTER_AREA)


class StageCamera:
    def __init__(self, stage_url: str, port: int):
        self.stage_url = stage_url
        self.port = port
        self.effects = Effects()
        self.client: socket.socket | None = None
        self.fps = 4
        self.want_key = False
        self.lock = threading.Lock()
        self.ready = threading.Event()
        self.frames_sent = 0
        self.last_jpeg: bytes | None = None       # the stage as rendered
        self.last_sent_jpeg: bytes | None = None  # what the model got: effects applied, cropped, before H.264
        self.stopped = threading.Event()
        self.srv = None
        self._server = threading.Thread(target=self._serve, daemon=True)
        self._capturer = threading.Thread(target=self._capture, daemon=True)
        self._server.start()
        self._capturer.start()

    def stop(self) -> None:
        """Closes the camera's port and ends its capture loop, so a later camera can take the port."""
        self.stopped.set()
        srv = getattr(self, "srv", None)
        if srv:
            try:
                srv.close()
            except OSError:
                pass
        with self.lock:
            if self.client:
                try:
                    self.client.close()
                except OSError:
                    pass

    def set_effects(self, mode: str, seed: int) -> None:
        self.effects = Effects(mode, seed)

    def _serve(self) -> None:
        srv = socket.socket()
        srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        srv.bind(("127.0.0.1", self.port))
        srv.listen(2)
        srv.settimeout(0.5)   # accept wakes up to see a stop, on every platform
        self.srv = srv
        try:
            self._accept_loop(srv)
        finally:
            # The port is free once this thread has ended, whoever closed the socket first (stop() or here).
            try:
                srv.close()
            except OSError:
                pass

    def _accept_loop(self, srv: socket.socket) -> None:
        while not self.stopped.is_set():
            try:
                conn, _ = srv.accept()
            except socket.timeout:
                continue
            except OSError:
                return
            conn.settimeout(None)
            conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            with self.lock:
                if self.client:
                    try:
                        self.client.close()
                    except OSError:
                        pass
                self.client = conn
                self.want_key = True
            threading.Thread(target=self._read, args=(conn,), daemon=True).start()

    def _read(self, conn: socket.socket) -> None:
        buf = b""
        try:
            while True:
                data = conn.recv(256)
                if not data:
                    break
                buf += data
                while b"\n" in buf:
                    line, buf = buf.split(b"\n", 1)
                    if line.startswith(b"F"):
                        self.fps = max(1, min(5, int(line[1:] or 4)))
                    elif line == b"K":
                        self.want_key = True
        except OSError:
            pass
        with self.lock:
            if self.client is conn:
                self.client = None

    def _encoder(self):
        ctx = av.CodecContext.create("libx264", "w")
        ctx.width, ctx.height = ENC_W, ENC_H
        ctx.pix_fmt = "yuv420p"
        ctx.bit_rate = BIT_RATE
        ctx.framerate = Fraction(self.fps, 1)
        ctx.time_base = Fraction(1, self.fps)
        ctx.gop_size = self.fps * KEY_INTERVAL_S
        ctx.max_b_frames = 0
        ctx.options = {"profile": "baseline", "level": "3.1", "preset": "veryfast", "tune": "zerolatency",
                       "x264-params": f"keyint={self.fps * KEY_INTERVAL_S}:min-keyint={self.fps * KEY_INTERVAL_S}:scenecut=0:repeat-headers=1"}
        return ctx

    def _capture(self) -> None:
        from playwright.sync_api import sync_playwright
        with sync_playwright() as p:
            browser = p.chromium.launch(args=["--use-angle=metal", "--enable-gpu", "--ignore-gpu-blocklist"])
            page = browser.new_page(viewport={"width": 1280, "height": 720})
            page.goto(self.stage_url)
            time.sleep(2.5)
            self.ready.set()
            enc = None
            enc_client = None
            pts = 0
            next_t = time.monotonic()
            while not self.stopped.is_set():
                jpeg = page.screenshot(type="jpeg", quality=92)
                self.last_jpeg = jpeg
                with self.lock:
                    client = self.client
                if client is None:
                    enc = None
                    time.sleep(0.1)
                    next_t = time.monotonic()
                    continue
                if enc is None or enc_client is not client:
                    enc, enc_client, pts = self._encoder(), client, 0
                    self.want_key = True
                img = cv2.imdecode(np.frombuffer(jpeg, np.uint8), cv2.IMREAD_COLOR)
                img = fit(self.effects.apply(img))
                self.last_sent_jpeg = cv2.imencode(".jpg", img, [cv2.IMWRITE_JPEG_QUALITY, 90])[1].tobytes()
                frame = av.VideoFrame.from_ndarray(cv2.cvtColor(img, cv2.COLOR_BGR2RGB), format="rgb24").reformat(format="yuv420p")
                frame.pts = pts
                pts += 1
                if self.want_key:
                    frame.pict_type = av.video.frame.PictureType.I
                    self.want_key = False
                try:
                    for pkt in enc.encode(frame):
                        data = bytes(pkt)
                        client.sendall(struct.pack(">IB", len(data), 1 if pkt.is_keyframe else 0) + data)
                        self.frames_sent += 1
                except OSError:
                    with self.lock:
                        if self.client is client:
                            self.client = None
                next_t += 1.0 / self.fps
                delay = next_t - time.monotonic()
                if delay > 0:
                    time.sleep(delay)
                else:
                    next_t = time.monotonic()
