#!/usr/bin/env python3
"""System AI settings reach running voice sessions through the assistant's Settings observer, not a poll."""
import pathlib
import re
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
OBSERVER = (ROOT / 'system/assistant/src/org/agentos/assistant/MagpieSettingsObserverService.java').read_text(encoding='utf-8')
BRIDGE = (ROOT / 'system/assistant/broker/org/agentos/lab/NativeBridge.java').read_text(encoding='utf-8')
AUDIO = (ROOT / 'system/assistant/broker/org/agentos/lab/AudioConfigBridge.java').read_text(encoding='utf-8')


def method(source, signature):
    start = source.index(signature)
    return source[start:source.index('\n @Override', start + 1)]


class SystemAiObserverTest(unittest.TestCase):
    def test_recreated_observer_resyncs_and_periodic_start_does_not(self):
        self.assertIn('notifySystemAi();', method(OBSERVER, '@Override public void onCreate()'))
        self.assertNotIn('notifySystemAi', method(OBSERVER, '@Override public int onStartCommand('))

    def test_changes_to_system_ai_keys_and_the_shared_config_are_reported(self):
        on_change = method(OBSERVER, '@Override public void onChange(boolean self,Uri uri)')
        self.assertIn('key.startsWith("taku_ai_"))notifySystemAi();', on_change)
        self.assertRegex(on_change, r'taku_system_ai_config"\)\)\{notifyBroker\(\);notifySystemAi\(\);\}')

    def test_broker_rereads_only_on_reported_changes(self):
        self.assertIn('case "systemAiSettingsChanged":SystemAi.settingsChanged();', BRIDGE)
        magpie = re.search(r'case "magpieSettingsChanged":[^\n]*', BRIDGE).group(0)
        self.assertNotIn('SystemAi.settingsChanged', magpie, 'the minute-by-minute observer start must not re-read')
        self.assertNotRegex(AUDIO, r'RESYNC|resyncIfDue')


if __name__ == '__main__':
    unittest.main()
