#!/usr/bin/env python3
"""Main screen vs background screen routing (decided 2026-12-08) stays stated in every prompt surface."""
import json
import pathlib
import re
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
HARNESS = ROOT / 'system/assistant/res/raw/taku_harness.json'
TOOLS = ROOT / 'system/assistant/broker/org/agentos/lab/PhoneNativeTools.java'


def tool_description(source, name):
    match = re.search(r'tool\("' + re.escape(name) + r'",\s*"((?:[^"\\]|\\.)*)"', source)
    assert match, name
    return match.group(1).replace('\\"', '"')


class ForegroundRoutingTest(unittest.TestCase):
    def setUp(self):
        modules = {m['id']: m for m in json.loads(HARNESS.read_text(encoding='utf-8'))['modules']}
        self.execution = modules['execution']['content']
        self.tools = TOOLS.read_text(encoding='utf-8')
        namespace = re.search(r'put\("name","taku_phone"\)\.put\("description","((?:[^"\\]|\\.)*)"', self.tools)
        self.namespace = namespace.group(1).replace('\\"', '"')

    def test_user_facing_open_runs_on_the_main_screen_without_saying_so(self):
        for text in (self.execution, self.namespace, tool_description(self.tools, 'foreground_start')):
            self.assertIn('open Xiaohongshu', text)
        self.assertIn('is itself the explicit main-screen request', self.execution)
        self.assertIn('does not need to say "main screen"', self.execution)
        self.assertIn('foreground_start with explicit true', self.execution)
        self.assertIn('Pass explicit true when the user asked you to open, show or use an App for them',
                      tool_description(self.tools, 'foreground_start'))
        self.assertIn('Default for "open X"', tool_description(self.tools, 'open_foreground_app'))
        # The old rule required the user to explicitly ask for the main screen.
        for text in (self.execution, self.namespace):
            self.assertNotIn('Only when the user explicitly asks to operate the main screen', text)
            self.assertNotIn('Only an explicit user request to control the main screen', text)
            self.assertNotIn('Prefer BScreen', text)

    def test_agent_driven_work_runs_on_background_screens(self):
        self.assertRegex(self.execution, r'you yourself must operate Apps to reach a goal[^.]*request_apps, open_app')
        self.assertIn('work you do yourself to reach a goal', self.namespace)
        self.assertIn('for work you do yourself to reach a goal', tool_description(self.tools, 'open_app'))
        self.assertIn('use open_foreground_app on the main screen instead', tool_description(self.tools, 'open_app'))
        self.assertIn('If the user names the screen, follow the user.', self.execution)

    def test_app_left_on_a_background_screen_has_a_way_out(self):
        for text in (self.execution, tool_description(self.tools, 'open_foreground_app')):
            self.assertIn('APP_ON_BACKGROUND_DISPLAY', text)
            self.assertIn('release_apps', text)
            self.assertIn('screen_status', text)
        broker = (ROOT / 'system/assistant/broker/org/agentos/lab/ForegroundControl.java').read_text(encoding='utf-8')
        # Still refused rather than silently stolen from a background screen.
        self.assertIn('throw new IOException("APP_ON_BACKGROUND_DISPLAY")', broker)


if __name__ == '__main__':
    unittest.main()
