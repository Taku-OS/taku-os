#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""The token generator and the color hints. Each test works in its own temporary directory."""
import contextlib
import copy
import io
import json
import shutil
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'scripts'))
import generate  # noqa: E402
import importlib.util  # noqa: E402

spec = importlib.util.spec_from_file_location('check_colors', generate.ROOT / 'scripts/check-colors.py')
check_colors = importlib.util.module_from_spec(spec)
spec.loader.exec_module(check_colors)


def quiet(function, *args):
    out, err = io.StringIO(), io.StringIO()
    with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
        code = function(*args)
    return code, out.getvalue() + err.getvalue()


class GenerateTest(unittest.TestCase):
    def setUp(self):
        self.work = Path(tempfile.mkdtemp(prefix='taku-design-tokens-'))
        self.addCleanup(shutil.rmtree, self.work)
        self.document = generate.load()

    def write(self, document):
        path = self.work / 'tokens.json'
        path.write_text(json.dumps(document), encoding='utf-8')
        return str(path)

    def test_committed_code_matches_the_tokens(self):
        code, output = quiet(generate.main, ['--check'])
        self.assertEqual(code, 0, output)

    def run_generator(self, *args):
        """The generator writing below the test's directory instead of the tree."""
        return quiet(generate.main, [*args, '--out', str(self.work / 'generated'), '--system', str(self.work / 'system')])

    def test_check_fails_on_a_hand_edit_and_a_stale_file(self):
        out = self.work / 'generated'
        self.assertEqual(self.run_generator()[0], 0)
        self.assertEqual(self.run_generator('--check')[0], 0)
        target = out / 'tokens.ts'
        target.write_text(target.read_text() + '// edited\n')
        code, output = self.run_generator('--check')
        self.assertEqual(code, 1)
        self.assertIn('tokens.ts', output)
        self.run_generator()
        (out / 'android/res/values/extra.xml').write_text('<resources/>')
        self.assertEqual(self.run_generator('--check')[0], 1)

    def test_check_fails_on_a_hand_edit_of_the_nsh_theme(self):
        self.run_generator()
        theme = self.work / 'system' / generate.NSH_THEME
        theme.write_text(theme.read_text().replace('#FF5A1F', '#123456'))
        (theme.parent / 'index.tsx').write_text('// the component keeps its own files\n')
        code, output = self.run_generator('--check')
        self.assertEqual(code, 1)
        self.assertIn(generate.NSH_THEME, output)
        self.assertNotIn('index.tsx', output)
        self.run_generator()
        self.assertEqual(self.run_generator('--check')[0], 0)
        self.assertTrue((theme.parent / 'index.tsx').is_file())

    def test_a_token_change_reaches_nsh_cards_in_both_appearances(self):
        document = copy.deepcopy(self.document)
        document['palette']['accent']['brand']['$value'] = {'colorSpace': 'srgb', 'components': [0, 0.4, 1], 'hex': '#0066FF'}
        document['space']['standard']['$value']['value'] = 18
        theme = json.loads(generate.component_outputs(document)[generate.NSH_THEME])['cssVars']
        self.assertEqual({theme[mode][name] for mode in generate.MODES for name in ('ring', 'chart-1', 'accents-brand')}, {'#0066FF'})
        self.assertEqual(theme['theme']['space-standard'], '18px')
        tokens = generate.Tokens(self.document)
        theme = json.loads(generate.nsh_theme(tokens))['cssVars']
        self.assertEqual(set(theme['light']), set(theme['dark']))
        for mode in generate.MODES:
            for role, name in generate.NSH_ROLES.items():
                self.assertEqual(theme[mode][role], generate.css_color(tokens.get(name, mode)), role)
        self.assertNotEqual(theme['light']['card'], theme['dark']['card'])

    def test_a_token_change_reaches_every_platform(self):
        document = copy.deepcopy(self.document)
        document['palette']['accent']['brand']['$value'] = {'colorSpace': 'srgb', 'components': [0, 0.4, 1], 'hex': '#0066FF'}
        files = generate.outputs(document)
        self.assertIn('brand: "#0066FF"', files['tokens.ts'])
        self.assertIn('--taku-accents-brand: #0066FF;', files['tokens.css'])
        self.assertIn('<color name="taku_ds_accents_brand">#FF0066FF</color>', files['android/res/values/taku_ds_colors.xml'])
        self.assertIn('<color name="taku_ds_accents_brand">#FF0066FF</color>', files['android/res/values-night/taku_ds_colors.xml'])
        self.assertIn('0xFF0066FF.toInt()', files['android/src/org/agentos/design/TakuTokens.kt'])
        self.assertIn('0x0A000000,', files['android/src/org/agentos/design/TakuTokens.kt'], 'small ARGB values need no conversion')

    def test_floating_glass_uses_the_same_colors_and_geometry_on_both_platforms(self):
        control = self.document['glass']['floating-control']
        control['rim-width']['$value']['value'] = 0.725
        control['rim-fade']['$value'] = 0.31
        control['rim-start']['$extensions']['ai.taku.modes']['dark']['alpha'] = 0.37
        files = generate.outputs(self.document)
        kotlin = files['android/src/org/agentos/design/TakuTokens.kt']
        self.assertIn('FLOATING_CONTROL_RIM_WIDTH: Float = 0.725f', kotlin)
        self.assertIn('FLOATING_CONTROL_RIM_FADE: Float = 0.31f', kotlin)
        self.assertIn('glassFloatingControlRimStart: Int', kotlin)
        self.assertIn('0x5EFFFFFF,', kotlin.split('val DARK = TakuColors(')[1])
        self.assertIn('taku_ds_glass_floating_control_rim_start">#5EFFFFFF', files['android/res/values-night/taku_ds_colors.xml'])
        for mode in ('light', 'dark'):
            block = files['tokens.ts'].split('const ' + mode + 'Glass = {')[1].split('floatingControl: {')[1].split('}')[0]
            self.assertIn('rimWidth: 0.725,', block)
            self.assertIn('rimFade: 0.31,', block)
            self.assertIn('rimStart: "#FFFFFF"' if mode == 'light' else 'rimStart: "rgba(255, 255, 255, 0.37)"', block)

    def test_dark_values_come_from_the_mode_extension(self):
        tokens = generate.Tokens(self.document)
        self.assertEqual(generate.css_color(tokens.get('color.backgrounds.canvas')), '#E3E3E3')
        self.assertEqual(generate.css_color(tokens.get('color.backgrounds.canvas', 'dark')), '#121212')
        self.assertEqual(generate.argb(tokens.get('color.labels.primary', 'dark')), '#EBFFFFFF')
        self.assertEqual(tokens.get('color.accents.brand', 'dark'), tokens.get('color.accents.brand'))

    def test_invalid_tokens_are_rejected(self):
        broken = copy.deepcopy(self.document)
        broken['color']['labels']['primary']['$value'] = '{color.labels.primary}'
        with self.assertRaises(generate.TokenError):
            generate.outputs(broken)
        broken = copy.deepcopy(self.document)
        broken['palette']['accent']['red']['$value']['hex'] = '#000000'
        with self.assertRaises(generate.TokenError):
            generate.outputs(broken)
        broken = copy.deepcopy(self.document)
        broken['color']['labels']['primary']['$value'] = '{palette.missing}'
        with self.assertRaises(generate.TokenError):
            generate.outputs(broken)


class ColorHintTest(unittest.TestCase):
    def test_hints_name_the_token_and_never_fail(self):
        work = Path(tempfile.mkdtemp(prefix='taku-design-colors-'))
        self.addCleanup(shutil.rmtree, work)
        app = work / 'Screen.tsx'
        app.write_text("const a = '#FF5A1F';\nconst b = 'rgba(0, 0, 0, 0.92)';\nconst c = '#123456';\n")
        view = work / 'View.kt'
        view.write_text('val ink = 0xFF1B1B1B.toInt()\n')
        code, output = quiet(check_colors.main, [str(app), str(view)])
        self.assertEqual(code, 0)
        self.assertIn('color.accents.brand', output)
        self.assertIn('color.labels.primary', output)
        self.assertIn('color.labels.solid', output)
        self.assertNotIn('#123456', output)
        self.assertIn('Design-system color hints: 3', output)


if __name__ == '__main__':
    unittest.main()
