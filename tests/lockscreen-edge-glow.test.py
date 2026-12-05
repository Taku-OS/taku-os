#!/usr/bin/env python3
"""The lock screen's AI edge glow is Taku Home's agent working glow, ported into SystemUI.

SystemUI cannot depend on Taku Home, so system/lockscreen keeps a copy (TakuEdgeGlow*.kt). This test
fails when the copies drift: the AGSL source, the uniforms, LiveEdgeGlowSpec's constants, the fade
clock and the view's frame loop and drawing must stay identical, names aside. Source text only; no
ROM or device claim.
"""
from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[1]
HOME = ROOT / 'system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/ui/effects'
LOCK = ROOT / 'system/lockscreen/src/com/android/systemui/taku/lockscreen'
# Taku Home name -> lock-screen name.
RENAMES = {
    'ScreenEdgeGlow': 'TakuEdgeGlowShader',
    'LiveEdgeGlowSpec': 'TakuEdgeGlowSpec',
    'WorkingGlowClock': 'TakuEdgeGlowClock',
    'WorkingGlowView': 'TakuEdgeGlowView',
}


def renamed(text):
    for home, lock in RENAMES.items():
        text = re.sub(rf'\b{home}\b', lock, text)
    return text


def block(text, header):
    """The braces-balanced block that starts at the line containing [header] (header included)."""
    start = text.index(header)
    depth = 0
    opened = False
    for i in range(text.index('{', start), len(text)):
        if text[i] == '{':
            depth += 1
            opened = True
        elif text[i] == '}':
            depth -= 1
            if opened and depth == 0:
                return text[start:i + 1]
    raise AssertionError(f'unbalanced block: {header}')


def shader_source(text):
    match = re.search(r'private const val SOURCE = """(.*?)"""', text, re.S)
    if not match:
        raise AssertionError('SOURCE not found')
    return match.group(1)


class EdgeGlowPort(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.home_shader = (HOME / 'ScreenEdgeGlow.kt').read_text()
        cls.lock_shader = (LOCK / 'TakuEdgeGlowShader.kt').read_text()
        cls.home_clock = (HOME / 'WorkingGlowClock.kt').read_text()
        cls.lock_clock = (LOCK / 'TakuEdgeGlowClock.kt').read_text()
        cls.home_view = (HOME / 'WorkingGlowView.kt').read_text()
        cls.lock_view = (LOCK / 'TakuEdgeGlowView.kt').read_text()

    def test_shader_source_is_byte_identical(self):
        home = shader_source(self.home_shader)
        self.assertIn('half4 main(float2 position)', home)
        self.assertEqual(shader_source(self.lock_shader).encode(), home.encode())

    def test_uniforms_update_and_normaliser_are_identical(self):
        self.assertEqual(block(self.lock_shader, 'class TakuEdgeGlowShader'),
                         renamed(block(self.home_shader, 'class ScreenEdgeGlow')))

    def test_spec_constants_are_identical(self):
        home = renamed(block(self.home_clock, 'object LiveEdgeGlowSpec'))
        self.assertIn('INTENSITY', home)
        self.assertIn('PACKETS', home)
        self.assertEqual(block(self.lock_clock, 'object TakuEdgeGlowSpec'), home)

    def test_fade_clock_is_identical(self):
        self.assertEqual(block(self.lock_clock, 'class TakuEdgeGlowClock'),
                         renamed(block(self.home_clock, 'class WorkingGlowClock')))

    def test_view_frame_loop_reduced_motion_and_drawing_are_identical(self):
        for header in ('fun setWorking(', 'private fun schedule()', 'private fun stop()',
                       'override fun doFrame(', 'override fun onAttachedToWindow()',
                       'override fun onDetachedFromWindow()', 'override fun onWindowVisibilityChanged(',
                       'override fun onDraw('):
            with self.subTest(header=header):
                self.assertEqual(block(self.lock_view, header), renamed(block(self.home_view, header)))

    def test_ports_name_their_origin(self):
        for name, origin in (('TakuEdgeGlowShader.kt', 'ScreenEdgeGlow.kt'),
                             ('TakuEdgeGlowClock.kt', 'WorkingGlowClock.kt'),
                             ('TakuEdgeGlowView.kt', 'WorkingGlowView.kt')):
            with self.subTest(name=name):
                self.assertIn('home/ui/effects/' + origin, (LOCK / name).read_text())

    def test_glow_sits_over_the_content_and_under_the_taku_button_and_island(self):
        blueprint = (LOCK / 'TakuKeyguardBlueprint.kt').read_text()
        order = re.search(r'listOf\((edgeGlowSection, [^)]*)\)', blueprint)
        self.assertIsNotNone(order, 'edge glow section not in the blueprint')
        sections = [name.strip() for name in order.group(1).split(',')]
        self.assertLess(sections.index('edgeGlowSection'), sections.index('assistantSection'))
        self.assertLess(sections.index('edgeGlowSection'), sections.index('lockStatusSection'))
        self.assertIn('defaultBlueprint.sections +\n            listOf(edgeGlowSection', blueprint)
        view = self.lock_view
        self.assertIn('IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS', view)
        self.assertIn('isClickable = false', view)


if __name__ == '__main__':
    unittest.main()
