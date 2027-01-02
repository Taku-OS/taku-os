#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""taku-ui is one thing in several files: its package, source, declarations, guide, theme, and the
versions the compiler and the cache keys use. These tests fail when one of them moves alone."""
import base64
import json
import re
import struct
import subprocess
import unittest
from pathlib import Path
from unittest.mock import patch

import stage_render

ROOT = Path(__file__).resolve().parents[3]
MODULE = ROOT / 'system/nsh-genui'
LIBRARY = MODULE / 'assets/taku-ui'
KOTLIN = MODULE / 'src/org/agentos/nshgenui'
TOOLCHAIN = ROOT / 'system/agent-app/contract/genui/org/agentos/genui/GenUiToolchain.kt'
COORDINATOR = ROOT / 'system/assistant/src/org/agentos/assistant/GenUiCoordinator.kt'


def read(path):
    return path.read_text(encoding='utf-8')


def constant(name):
    return re.search(r'const val %s = "([^"]+)"' % name, read(TOOLCHAIN)).group(1)


def exports(source):
    return set(re.findall(r'^export (?:declare )?(?:const|function|interface|type) (\w+)', source, re.M))


class DedicatedWindowTest(unittest.TestCase):
    @patch.object(stage_render.time, "sleep")
    @patch.object(stage_render, "adb")
    def test_open_the_submitted_build_and_wait_for_its_visible_frame(self, adb, sleep):
        def reply(**result):
            return "Result: Bundle[{result=" + json.dumps({"ok": True, "result": result}) + "}]"

        ref = "chat:stage-a:turn"
        frame = dict(mountOutcome="mounted", stateRevision=1, firstFrameMs=0)
        adb.side_effect = [
            reply(state="compiled", presentationRef=ref, buildId="current"),
            reply(status="opening", presentationRef=ref, buildId="current"),
            reply(mountOutcome="unmounted", visible=False),
            reply(**frame, buildId="previous", visible=True),
            reply(**frame, buildId="current", visible=False),
            reply(**frame, buildId="current", visible=True),
        ]
        params = {"initialNote": "ARM64 Live"}
        build = stage_render.submit_example("stage-a-multifile", "chat:stage-a", params, cold=True)
        view = stage_render.open_and_wait(build)
        submit, opened, *reads = adb.call_args_list
        self.assertIn("content://org.agentos.assistant.open-access --method genui/builds/submit", submit.args[-1])
        request = json.loads(submit.kwargs["stdin"])
        self.assertEqual(request["params"], params)
        self.assertIn("assets/taku-mark.svg", request["project"]["assets"])
        self.assertIn("content://org.agentos.assistant.open-access --method genui/builds/open", opened.args[-1])
        self.assertEqual(json.loads(opened.kwargs["stdin"]), {"buildId": "current"})
        for read in reads:
            self.assertIn("content://org.agentos.nshgenui.host --method view/get", read.args[-1])
            self.assertEqual(json.loads(read.kwargs["stdin"]), {"presentationRef": ref})
        self.assertEqual(view["buildId"], "current")
        self.assertTrue(view["visible"])

    @patch.object(stage_render, "call_provider")
    def test_mount_failure_is_reported_without_waiting_for_timeout(self, call):
        build = {"buildId": "editor", "presentationRef": "dedicated:editor"}
        call.side_effect = [dict(build, status="opening"), dict(build, mountOutcome="failed", error="load failed")]
        with self.assertRaisesRegex(RuntimeError, "load failed"):
            stage_render.open_and_wait(build)

    @patch.object(stage_render, "call_provider")
    def test_the_device_scripts_name_the_build_they_send_to(self, call):
        build = dict(presentationRef="dedicated:a", projectId="p", projectRevision=1, artifactKey="art", buildId="bld", state="compiled")
        stage_render.send(build, "view/dispatchV2", {"requestId": "r"})
        call.assert_called_once_with(stage_render.HOST, "view/dispatchV2",
                                     dict(presentationRef="dedicated:a", projectId="p", projectRevision=1, artifactKey="art", buildId="bld", requestId="r"))
        host = read(KOTLIN / 'RenderHostProvider.kt')
        for path in (COORDINATOR, *(MODULE / 'tests').glob('verify-*.py')):
            for method in re.findall(r'"(view/(?:dispatch|pushData)\w*)"', read(path)):
                self.assertIn('"%s" ->' % method, host, '%s calls a method the render host has' % path.name)


class VersionTest(unittest.TestCase):
    def test_the_toolchain_names_the_library_and_the_bundler_that_ship(self):
        self.assertEqual(json.loads(read(LIBRARY / 'package.json'))['version'], constant('TAKU_UI_VERSION'))
        bundler = re.findall(r'longbridge/nsh", tag = "v([^"]+)"', read(MODULE / 'compiler-jni/Cargo.toml'))
        self.assertEqual(set(bundler), {constant('NSH_VERSION')})
        lock = json.dumps(json.loads(read(ROOT / 'image/runtime-assets.lock.json')))
        self.assertIn('longbridge/nsh/releases/download/v%s/nsh-embed-android.zip' % constant('NSH_VERSION'), lock)

    def test_no_other_file_writes_a_version(self):
        """A second constant keeps old bundles in use; a version in a prompt goes stale."""
        guides = [ROOT / 'system/agent-app/src/feed/feedGeneration.ts', ROOT / 'system/assistant/assets/skills/taku-open-access/references/genui.md']
        sources = [path for folder, pattern in ((KOTLIN, '**/*.kt'), (MODULE, '*.md'), (MODULE, '*.sh'), (LIBRARY, '*.md'), (LIBRARY, '*.tsx'),
                   (MODULE / 'tests', '*.py'), (ROOT / 'system/assistant/broker/org/agentos/lab', '*.java')) for path in folder.glob(pattern)]
        for path in [COORDINATOR, *guides, *sources]:
            for number, line in enumerate(read(path).splitlines(), 1):
                self.assertNotRegex(line, r'(?i)taku-?_?ui\b.{0,24}\b\d+\.\d+\.\d+|(?:TAKU_UI|NSH)_VERSION\s*=\s*"\d', '%s:%d' % (path.relative_to(ROOT), number))

    def test_every_cache_check_uses_the_toolchain(self):
        self.assertIn('takeIf(GenUiToolchain::compiled)', read(KOTLIN / 'CompiledArtifacts.kt'))
        compiler = read(KOTLIN / 'CompilerProvider.kt')
        self.assertIn('GenUiToolchain.stamp(JSONObject())', compiler)
        self.assertIn('CompiledArtifacts.answered(', compiler)
        coordinator = read(COORDINATOR)
        for use in ('.put("takuUi", GenUiToolchain.TAKU_UI_VERSION)', '.put("nsh", GenUiToolchain.NSH_VERSION)', '!GenUiToolchain.compiled(project)', 'GenUiToolchain.compiled(manifest)'):
            self.assertIn(use, coordinator)
        for path in KOTLIN.glob('**/*.kt'):
            if path.name != 'CompiledArtifacts.kt':
                self.assertNotIn('"genui-artifacts"', read(path), '%s finds bundles without the version check' % path.name)


class FontTest(unittest.TestCase):
    """The theme names families; the render host registers files. Text falls back in silence when they differ."""
    faces = [ROOT / 'system/design-system/res/font' / name for name in (
        'hanken_grotesk_medium.ttf', 'hanken_grotesk_regular.ttf', 'hanken_grotesk_semibold.ttf', 'jetbrains_mono_regular.ttf', 'space_grotesk_regular.ttf')]
    # Android has it as Noto Sans CJK. Every card on screen would hold 2.4 MB more with a copy of its own.
    system_family = 'Noto Sans SC'

    @staticmethod
    def family(path):
        """The typographic family in a font's name table, by which NSH finds it."""
        data = path.read_bytes()
        tables = {data[at:at + 4]: struct.unpack('>I', data[at + 8:at + 12])[0] for at in range(12, 12 + 16 * struct.unpack('>H', data[4:6])[0], 16)}
        start = tables[b'name']
        _, count, strings = struct.unpack('>3H', data[start:start + 6])
        names = {}
        for at in range(start + 6, start + 6 + 12 * count, 12):
            platform, _, _, name, length, offset = struct.unpack('>6H', data[at:at + 12])
            if platform == 3:
                names[name] = data[start + strings + offset:start + strings + offset + length].decode('utf-16-be')
        return names.get(16, names[1])

    def test_every_family_of_the_theme_is_bundled_or_the_systems(self):
        theme = json.loads(read(LIBRARY / 'tokens.json'))['cssVars']['theme']
        fonts = {key: re.findall(r"'([^']+)'", value) for key, value in theme.items() if key.startswith('font-')}
        self.assertEqual(set(fonts), {'font-sans', 'font-display', 'font-mono'})
        self.assertEqual({family for families in fonts.values() for family in families}, {self.family(path) for path in self.faces} | {self.system_family})

    def test_an_example_gets_the_font_it_imports_from_the_design_system(self):
        _, assets = stage_render.load_example('stage-b-expressiveness')
        face = next(path for path in self.faces if path.name == 'space_grotesk_regular.ttf')
        self.assertEqual(base64.b64decode(assets['fonts/' + face.name]), face.read_bytes())
        self.assertEqual(list((MODULE / 'examples').rglob('*.ttf')), [], 'the design system keeps the only copy')

    def test_both_builds_ship_the_files_the_host_reads(self):
        directory = re.search(r'DIRECTORY = "([^"]+)"', read(KOTLIN / 'CardFonts.kt')).group(1)
        copied = re.search(r'^cp system/design-system/res/font/(\S+) "\$work/assets/%s/"$' % directory, read(MODULE / 'build.sh'), re.M).group(1)
        shipped = subprocess.run(['bash', '-c', 'printf "%s\\n" ' + copied], text=True, capture_output=True, check=True).stdout.split()
        self.assertEqual(shipped, [path.name for path in self.faces])
        soong = read(MODULE / 'Android.bp')
        self.assertEqual(re.findall(r'"(%s/[^"]+)"' % directory, soong), ['%s/%s' % (directory, path.name) for path in self.faces])
        self.assertRegex(soong, r'assets: \[[^\]]*":taku-nsh-genui-fonts"')
        self.assertFalse((LIBRARY / 'fonts').exists(), 'the design system keeps the only copy')


class MediaTest(unittest.TestCase):
    sky = 'system/agent-app/modules/taku-home/android/src/main/assets/feed/presets/flight-sky.jpg'

    def test_both_builds_ship_the_picture_the_library_imports(self):
        self.assertTrue((ROOT / self.sky).is_file())
        self.assertIn('from "./media/flight-sky.jpg"', read(LIBRARY / 'index.tsx'))
        self.assertIn('cp %s "$work/assets/taku-ui/media/"' % self.sky, read(MODULE / 'build.sh'))
        soong = read(MODULE / 'Android.bp')
        self.assertRegex(soong, r'assets: \[[^\]]*":taku-nsh-genui-media"')
        self.assertIn('out: ["taku-ui/media/flight-sky.jpg"]', soong)
        self.assertIn('srcs: ["%s"]' % self.sky.removeprefix('system/agent-app/'), read(ROOT / 'system/agent-app/Android.bp'))
        self.assertEqual([path.name for path in (LIBRARY / 'media').iterdir()], ['plane.svg'], 'the Feed presets keep the only copy of the sky')


class PrivacyTest(unittest.TestCase):
    def test_the_render_host_has_no_way_out(self):
        """Pictures come to it as open files; it holds no permission at all, and no identity that has one."""
        manifest = read(MODULE / 'AndroidManifest.xml')
        self.assertNotRegex(manifest, r'<uses-permission|sharedUserId')
        for path in KOTLIN.glob('**/*.kt'):
            self.assertNotRegex(read(path), r'\bjava\.net\.|HttpURLConnection|\bSocket\(', path.name)

    def test_both_sides_name_the_files_beside_a_build_alike(self):
        name = r'ASSET_FILES = "([^"]+)"'
        self.assertEqual(re.search(name, read(KOTLIN / 'CompilerProvider.kt')).group(1), re.search(name, read(COORDINATOR.with_name('GenUiImages.kt'))).group(1))

    def test_reminders_cards_are_the_same_to_both_sides(self):
        """What such a card says may not outlive it, neither as a binding nor as a saved state."""
        name = r'REMINDER_CARDS = "([^"]+)"'
        self.assertEqual(re.search(name, read(KOTLIN / 'CardStates.kt')).group(1), re.search(name, read(COORDINATOR)).group(1))


class NoTemplatesTest(unittest.TestCase):
    """Every body is a project the Agent composed. A card may only name a bundle that a build on the device gave it."""

    def test_the_render_host_ships_no_card(self):
        self.assertEqual(sorted(path.name for path in (MODULE / 'assets').iterdir()), ['taku-ui'])
        self.assertNotRegex(read(MODULE / 'build.sh'), r'\$(?:work|module)/assets/(?!taku-ui)')

    def test_no_publisher_names_a_bundle(self):
        folders = [KOTLIN, ROOT / 'system/memory/src', ROOT / 'system/assistant/src', ROOT / 'system/assistant/broker',
                   ROOT / 'system/agent-app/src', ROOT / 'system/agent-app/modules/taku-home/android/src/main']
        for folder in folders:
            for path in folder.rglob('*'):
                if path.suffix in ('.java', '.kt', '.ts', '.tsx', '.json'):
                    self.assertNotRegex(read(path), r'taku-(?:memory|dining|sample)-[a-z-]+-v\d', path.relative_to(ROOT))


class LibraryTest(unittest.TestCase):
    source = read(LIBRARY / 'index.tsx')
    theme = json.loads(read(LIBRARY / 'tokens.json'))['cssVars']

    def test_declarations_and_guide_name_what_the_source_exports(self):
        """check-tsx.py compares the declarations in full; this needs no NSH."""
        self.assertEqual(exports(read(LIBRARY / 'index.d.ts')), exports(self.source))
        components = set(re.findall(r'^export function (Taku\w+)', self.source, re.M))
        table = read(LIBRARY / 'README.md').split('## Styling')[0]
        self.assertEqual({name for row in re.findall(r'^\| (`Taku.*?) \|', table, re.M) for name in re.findall(r'`(Taku\w+)`', row)}, components)
        skill = read(ROOT / 'system/assistant/assets/skills/taku-open-access/references/genui.md')
        self.assertEqual(components - set(re.findall(r'\bTaku\w+', skill)), set(), 'genui.md lists every component')

    def test_the_reference_offers_a_route_action_only_where_the_prompt_does(self):
        """`genui capabilities` hands a model the README beside the prompt: the two must not ask for different cards."""
        step = 'When there is a real next step, offer it:'
        for guide in ('system/assistant/broker/org/agentos/lab/GenUiGuide.java', 'system/assistant/assets/skills/taku-open-access/references/genui.md'):
            self.assertIn(step + ' times=', read(ROOT / guide), guide)
        route = re.search(r'^\| `TakuRoute` \|.*$', read(LIBRARY / 'README.md'), re.M).group(0)
        self.assertIn(step + ' `times` for real departures to choose from, else an `action`. An itinerary that only informs has neither', route)
        self.assertNotRegex(route, r'\balways\b', 'a route card that only informs has nothing to press')

    def test_the_compiler_gives_a_project_what_the_library_imports(self):
        given = set(re.findall(r'"([^"]+)"', re.search(r'TAKU_UI_FILES = listOf\((.*?)\)', read(KOTLIN / 'CompilerProvider.kt')).group(1)))
        self.assertEqual(given, {'index.tsx', 'tokens.json', *(name if '.' in name else name + '.ts' for name in re.findall(r'from "\./([^"]+)"', self.source))})

    def test_no_color_or_length_is_written_in_the_library(self):
        self.assertNotRegex(self.source, r'#[0-9A-Fa-f]{3,8}\b|\brgba?\(|\bhsla?\(')
        self.assertNotRegex(self.source, r'[\s"`:](?:-?[pm][trblxy]?|gap|[wh]|size|min-[wh]|max-[wh]|inset|top|left|right|bottom|rounded|border|text(?!-\dxl\b)|leading|tracking)-(?:\d|\[)', 'a length of its own instead of a token')
        self.assertNotRegex(self.source, r'(?:padding|margin|gap|width|height|radius|fontSize|lineHeight)\w*: *\d')

    def test_every_token_the_library_names_is_in_the_theme(self):
        lengths, light = set(self.theme['theme']), set(self.theme['light'])
        self.assertEqual(light, set(self.theme['dark']))
        named = set(re.findall(r'\(--([\w-]+)\)|\(length:--([\w-]+)\)', self.source))
        named = {a or b for a, b in named} | set(re.findall(r'token\((?:[^()"]*\? *)?"([\w-]+)"(?: *: *"[\w-]+")?', self.source)) \
            | set(re.findall(r'token\([^)]*: *"([\w-]+)"', self.source))
        self.assertGreater(len(named), 20)
        self.assertEqual(named - lengths - light, set())
        utilities = {'text-center', 'text-right'} | lengths
        colors = {full for full in re.findall(r'\b(?:bg|text|border|ring|caret)-[a-z0-9][\w-]*', self.source)} - utilities
        self.assertEqual({full for full in colors if full.split('-', 1)[1] not in light}, set())


if __name__ == '__main__':
    unittest.main()
