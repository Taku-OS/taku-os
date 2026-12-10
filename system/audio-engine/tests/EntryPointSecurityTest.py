#!/usr/bin/env python3
"""Manifest authorization regression tests; Android enforcement still needs a device."""
from pathlib import Path
import re
import unittest
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[3]
ANDROID = '{http://schemas.android.com/apk/res/android}'
PERMISSION = 'org.agentos.audio.USE_AUDIO'


def manifest(path):
    return ET.parse(ROOT / path).getroot()


class EntryPointSecurityTest(unittest.TestCase):
    def setUp(self):
        self.engine = manifest('system/audio-engine/AndroidManifest.xml')

    def component(self, kind, name):
        return next(node for node in self.engine.findall('application/' + kind)
                    if node.get(ANDROID + 'name') == name)

    def test_engine_start_bind_and_stop_require_signature_permission(self):
        # An action check or onStartCommand token is too late to protect the
        # framework's started-service / FGS timeout state. Gate the component.
        service = self.component('service', '.AudioEngineService')
        self.assertEqual(service.get(ANDROID + 'exported'), 'true')
        self.assertEqual(service.get(ANDROID + 'permission'), PERMISSION)
        permission = next(p for p in self.engine.findall('permission')
                          if p.get(ANDROID + 'name') == PERMISSION)
        self.assertEqual(permission.get(ANDROID + 'protectionLevel'), 'signature')

    def test_both_external_native_clients_request_access(self):
        # Signing alone is insufficient: permission must also be requested.
        for path in ('system/assistant/AndroidManifest.xml',
                     'system/agent-app/modules/taku-home/android/src/main/AndroidManifest.xml'):
            with self.subTest(path=path):
                requested = {p.get(ANDROID + 'name') for p in manifest(path).findall('uses-permission')}
                self.assertIn(PERMISSION, requested)

    def test_shell_keeps_its_separate_protected_bootstrap(self):
        receiver = self.component('receiver', '.AudioBridgeReceiver')
        self.assertEqual(receiver.get(ANDROID + 'exported'), 'true')
        self.assertEqual(receiver.get(ANDROID + 'permission'), 'android.permission.DUMP')

    def test_boot_receiver_is_private_and_only_reminds(self):
        # Decision B: a reboot never re-arms the microphone; the receiver only posts a reminder.
        receiver = self.component('receiver', '.EarBootReceiver')
        self.assertEqual(receiver.get(ANDROID + 'exported'), 'false')
        actions = {a.get(ANDROID + 'name') for a in receiver.iter('action')}
        self.assertEqual(actions, {'android.intent.action.BOOT_COMPLETED'})
        source = (ROOT / 'system/audio-engine/src/org/agentos/audio/EarStore.kt').read_text()
        body = source.split('class EarBootReceiver', 1)[1].split('internal object WakeCue', 1)[0]
        for forbidden in ('startForegroundService', 'startService', 'AudioRecord', 'StandbyVadEngine'):
            self.assertNotIn(forbidden, body)

    def test_engine_camera_entry_is_complete(self):
        # The Live camera needs the runtime permission, the foreground type and its permission together.
        requested = {p.get(ANDROID + 'name') for p in self.engine.findall('uses-permission')}
        self.assertIn('android.permission.CAMERA', requested)
        self.assertIn('android.permission.FOREGROUND_SERVICE_CAMERA', requested)
        self.assertIn('camera', self.component('service', '.AudioEngineService').get(ANDROID + 'foregroundServiceType').split('|'))
        granted = ET.parse(ROOT / 'system/audio-engine/permissions/default-permissions-org.agentos.audio.xml').getroot()
        self.assertIn('android.permission.CAMERA', {p.get('name') for p in granted.iter('permission')})

    def test_capture_bridges_are_not_an_unprotected_promotion_entry(self):
        for name in ('.LiveCameraBridgeActivity', '.LiveProjectionActivity'):
            with self.subTest(name=name):
                self.assertEqual(self.component('activity', name).get(ANDROID + 'exported'), 'false')

    def test_cleartext_is_only_ever_the_robot_gateway(self):
        # usesCleartextTraffic is process-wide (a network security config cannot express private
        # address ranges), so the sources carry the rule: no cleartext URL is written anywhere, and
        # the bare "http" scheme is named in one file only, RobotSettings.kt, whose
        # RobotEndpoint.normalize admits plain http for loopback, RFC 1918, link-local and .local
        # hosts and nothing else. A new http:// or ws:// address fails here.
        application = self.engine.find('application')
        self.assertEqual(application.get(ANDROID + 'usesCleartextTraffic'), 'true')
        self.assertIsNone(application.get(ANDROID + 'networkSecurityConfig'))
        url = re.compile(r'\b(?:http|ws)://', re.IGNORECASE)
        scheme = re.compile(r'["\'](?:http|ws)["\':]', re.IGNORECASE)
        allowed_scheme = {'system/audio-engine/src/org/agentos/audio/RobotSettings.kt'}
        found = []
        scanned = 0
        for folder in ('src', 'client', 'contract'):
            for path in sorted((ROOT / 'system/audio-engine' / folder).rglob('*')):
                if not path.is_file() or path.suffix not in ('.kt', '.java'):
                    continue
                scanned += 1
                name = path.relative_to(ROOT).as_posix()
                for number, line in enumerate(path.read_text(encoding='utf-8').splitlines(), 1):
                    if url.search(line) or (name not in allowed_scheme and scheme.search(line)):
                        found.append(f'{name}:{number}: {line.strip()}')
        self.assertGreater(scanned, 60)
        self.assertEqual(found, [], 'cleartext URL or scheme outside the robot endpoint rule')
        rule = (ROOT / 'system/audio-engine/src/org/agentos/audio/RobotSettings.kt').read_text(encoding='utf-8')
        self.assertIn('if(scheme == "http" && !local(host)) return null', rule)
        # The scan itself: it must see what it is there to refuse.
        for bad in ('val u = "http://203.0.113.9/x"', 'Request.Builder().url("ws://example.com")', '.scheme("http")', 'HTTP://EXAMPLE.COM'):
            self.assertTrue(url.search(bad) or scheme.search(bad), bad)
        for fine in ('"https://api.mosi.cn"', 'wss://example.com/live', 'plain http for loopback', '"$scheme://$host"'):
            self.assertFalse(url.search(fine) or scheme.search(fine), fine)


if __name__ == '__main__':
    unittest.main()
