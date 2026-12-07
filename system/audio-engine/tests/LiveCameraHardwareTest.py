#!/usr/bin/env python3
"""Live Talk takes camera frames from the hardware broker and never opens the camera itself."""
from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[3]
VIDEO = (ROOT / 'system/audio-engine/src/org/agentos/audio/LiveVideoIo.kt').read_text()


def body(name):
    start = VIDEO.index('private fun ' + name + '(')
    end = VIDEO.index('\n    }\n', start)
    return VIDEO[start:end]


class LiveCameraHardwareTest(unittest.TestCase):
    def test_no_direct_camera_access(self):
        for direct in ('openCamera', 'CameraManager', 'CameraDevice', 'createCaptureSession', 'LiveCameraBridge'):
            with self.subTest(direct=direct):
                self.assertNotIn(direct, VIDEO)
        manifest = (ROOT / 'system/audio-engine/AndroidManifest.xml').read_text()
        self.assertNotIn('LiveCameraBridgeActivity', manifest)

    def test_camera_attaches_the_encoder_surface_to_the_broker(self):
        start = body('startCamera')
        self.assertIn('HardwareCameraClient(context)', start)
        self.assertIn('client.consumerSizes()', start)
        self.assertIn('client.attach(surface)', start)
        # A broker drop (ESTOP, DEVICE_LOCKED, CONSUMER_STALLED, camera loss) ends this capture generation.
        self.assertRegex(start, r'client\.attach\(surface\) \{ reason -> handler\.post \{ fail\(current, reason\) \} \}')
        # The encoder is created at an offered consumer size before attaching.
        self.assertLess(start.index('encoder(current'), start.index('client.attach'))
        # No camera foreground type is requested: the broker owns the camera.
        self.assertIn('declare(camera = false, projection = false)', start)

    def test_stop_detaches_before_the_encoder_surface_is_released(self):
        stop = body('stopNow')
        detach = stop.index('hardwareCamera?.let { runCatching { it.detach() } }')
        self.assertLess(detach, stop.index('codec?.release()'))
        self.assertLess(detach, stop.index('input?.release()'))

    def test_broker_refusals_keep_their_contract_code(self):
        self.assertRegex(VIDEO, r'catch\(refused: HardwareCameraClient\.Refused\) \{ throw AudioFailure\(refused\.code,')

    def test_engine_build_and_rom_lock_include_the_client(self):
        build = (ROOT / 'system/audio-engine/build.sh').read_text()
        self.assertIn('system/hardware/client/org/agentos/hardware/client/*.java', build)
        self.assertRegex(build, r'd8".*"\$MODULE/out/hardware-client\.jar"')
        rom = (ROOT / 'system/audio-engine/prepare-rom.py').read_text()
        self.assertIn("'system/hardware/client'", rom)
        record = (ROOT / 'system/audio-engine/record-build.py').read_text()
        self.assertIn("'system/hardware/client'", record)


if __name__ == '__main__':
    unittest.main()
