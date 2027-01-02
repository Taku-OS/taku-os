#!/usr/bin/env python3
"""One list of Live models for the whole phone, and no way from one of them to another."""
from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[3]
ENGINE = ROOT / 'system/audio-engine'
SRC = ENGINE / 'src/org/agentos/audio'
CONTRACT = (ENGINE / 'contract/org/agentos/audio/AudioContract.kt').read_text()
BRIDGE = (ROOT / 'system/assistant/broker/org/agentos/lab/AudioConfigBridge.java').read_text()
SERVICE = (SRC / 'AudioEngineService.kt').read_text()
VOICE_DOC = (ROOT / 'system/assistant/assets/skills/taku-open-access/references/voice.md').read_text()
LIVE_SETUP = (ROOT / 'system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/assistant/LiveTalkSetup.kt').read_text()
IDS = dict(re.findall(r'const val (LIVE_\w+) = "([^"]+)"', CONTRACT))


class LiveProfileRegistryTest(unittest.TestCase):
    def test_broker_and_engine_know_the_same_models(self):
        registered = re.findall(r'LiveProfile\((LIVE_\w+),', CONTRACT)
        self.assertEqual(sorted(registered), sorted(IDS))
        constants = dict(re.findall(r'(\w+_PROFILE)\s*=\s*"([^"]+)"', BRIDGE))
        listed = re.search(r'LIVE_PROFILES\s*=\s*[\w.]+\(([^)]*)\)', BRIDGE).group(1)
        broker = {constants.get(name.strip(), name.strip().strip('"')) for name in listed.split(',')}
        self.assertEqual(broker, set(IDS.values()))
        self.assertEqual(broker, {'skydive', 'qwen-omni', 'moss-live', 'gemini-live', 'fal-grok', 'local'})

    def test_every_model_has_a_driver_and_none_stands_in(self):
        factory = SERVICE[SERVICE.index('"LIVE_TALK" -> when'):SERVICE.index('"SPEAK" -> KokoroDriver')]
        self.assertEqual(sorted(re.findall(r'AudioProfiles\.(LIVE_\w+) ->', factory)), sorted(IDS))
        self.assertIn('else -> throw AudioFailure("UNSUPPORTED_PROFILE"', factory)
        for path in [*SRC.glob('*.kt'), *(ENGINE / 'contract/org/agentos/audio').glob('*.kt'), *(ENGINE / 'client/org/agentos/audio').glob('*.kt')]:
            with self.subTest(path=path.name):
                self.assertIsNone(re.search(r'(\?:|else)\s*(AudioProfiles\.)?LIVE_', path.read_text()))

    def test_the_agent_guide_names_what_the_phone_publishes(self):
        capabilities = re.findall(r'^    [A-Z_]+\("(\w+)"\),', CONTRACT, re.M)
        self.assertEqual(len(capabilities), 8)
        remedies = set(re.findall(r'LiveRemediation\("([\w-]+)"', LIVE_SETUP))
        self.assertEqual(remedies, {'account', 'voice-key', 'local-endpoint', 'provider', 'permission', 'screen-consent', 'retry'})
        actions = re.findall(r'"((?:save|remove)\w+)" ->', (SRC / 'AudioSettings.kt').read_text())
        for name in [*IDS.values(), *capabilities, *remedies, *actions]:
            with self.subTest(name=name):
                self.assertIn(f'`{name}`', VOICE_DOC)

    def test_plain_http_and_webrtc_have_one_user_each(self):
        for path in SRC.glob('*.kt'):
            text = path.read_text()
            with self.subTest(path=path.name):
                self.assertIsNone(re.search(r'"(http|ws)://', text))
                if path.name not in ('SkydiveDriver.kt', 'AudioEngineService.kt'):
                    self.assertNotIn('org.agentos.audio.realtime.', re.sub(r'\[org\.agentos\.audio\.realtime\.[\w.]+\]', '', text))


if __name__ == '__main__':
    unittest.main()
