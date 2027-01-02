#!/usr/bin/env python3
"""Where the native peer may appear: its own process, its own package, no vendor and no recorder."""
from pathlib import Path
import re
import unittest
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[3]
ENGINE = ROOT / 'system/audio-engine'
REALTIME = ENGINE / 'src/org/agentos/audio/realtime'
ANDROID = '{http://schemas.android.com/apk/res/android}'


def sources(folder):
    return [path for path in folder.rglob('*') if path.suffix in ('.kt', '.java')]


class RealtimeBoundaryTest(unittest.TestCase):
    def test_native_peer_runs_in_a_private_bound_process(self):
        service = next(node for node in ET.parse(ENGINE / 'AndroidManifest.xml').getroot().iter('service')
                       if node.get(ANDROID + 'name') == '.realtime.LiveRtcService')
        self.assertEqual(service.get(ANDROID + 'process'), ':live_rtc')
        self.assertEqual(service.get(ANDROID + 'exported'), 'false')
        self.assertIsNone(service.get(ANDROID + 'foregroundServiceType'))
        self.assertEqual(len(service), 0)

    def test_webrtc_is_used_only_by_the_isolated_peer(self):
        folders = [ENGINE / name for name in ('src', 'client', 'contract')] + [ROOT / 'system/agent-app/modules']
        users = {path.name for folder in folders for path in sources(folder)
                 if 'node_modules' not in path.parts and 'org.webrtc' in path.read_text()}
        self.assertEqual(users, {'RtcPeer.kt'})
        creators = {path.name for path in sources(ENGINE / 'src') if re.search(r'\bRtcPeer\(', path.read_text())}
        self.assertEqual(creators, {'RtcPeer.kt', 'LiveRtcService.kt'})

    def test_transport_knows_no_vendor_endpoint_or_screen(self):
        forbidden = re.compile(r'https?://|wss?://|openai|chatgpt|skydive|gemini|grok|qwen|moss|fal\b|AgentGateway'
                               r'|android\.app\.Activity|AudioRecord\(|startForeground', re.IGNORECASE)
        for path in sources(REALTIME):
            with self.subTest(path=path.name):
                self.assertIsNone(forbidden.search(path.read_text()))


if __name__ == '__main__':
    unittest.main()
