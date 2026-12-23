#!/usr/bin/env python3
"""scripts/check_soong_deps.py on synthetic trees, and on this tree with the #335 dependency removed.

Synthetic sources and Android.bp files only; no Soong, compiler or ROM build.
"""
import importlib.util
import io
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
import sys
import tempfile
import textwrap
import unittest

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location('check_soong_deps', ROOT / 'scripts/check_soong_deps.py')
deps = importlib.util.module_from_spec(spec)
sys.modules['check_soong_deps'] = deps
spec.loader.exec_module(deps)


class Tree:
    """A temporary source tree: write(path, text) and check() it."""

    def __init__(self, test):
        self.directory = tempfile.TemporaryDirectory()
        test.addCleanup(self.directory.cleanup)
        self.root = Path(self.directory.name)

    def write(self, path, text):
        target = self.root / path
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(textwrap.dedent(text), encoding='utf-8')
        return self

    def problems(self):
        return deps.find_problems(deps.load_modules(self.root))

    def run(self):
        out, err = io.StringIO(), io.StringIO()
        with redirect_stdout(out), redirect_stderr(err):
            code = deps.main(['check_soong_deps', str(self.root)])
        return code, out.getvalue() + err.getvalue()


def design_library(tree, directory='design'):
    tree.write(f'{directory}/Android.bp', '''
        android_library {
            name: "taku-design-system",
            srcs: ["src/**/*.kt"],
        }
    ''')
    tree.write(f'{directory}/src/org/agentos/design/TakuButton.kt', '''
        package org.agentos.design

        class TakuButton
        object TakuTheme { fun dpInt(value: Float): Int = value.toInt() }
        fun takuSpace(): Int = 16
    ''')


CARD = '''
    package org.agentos.assistant;

    import org.agentos.design.TakuButton;
    import static org.agentos.design.TakuTheme.dpInt;

    final class Card {}
'''


class SoongDependencyTest(unittest.TestCase):
    def test_the_335_incident_fails_until_the_library_is_declared(self):
        tree = Tree(self)
        design_library(tree)
        tree.write('Android.bp', '''
            android_app {
                name: "TakuAssistant",
                srcs: ["assistant/src/**/*.java"],
                static_libs: ["taku-surfaces-client"],
            }
        ''').write('assistant/src/org/agentos/assistant/Card.java', CARD)
        code, output = tree.run()
        self.assertEqual(code, 1)
        self.assertIn('TakuAssistant (Android.bp:2) imports org.agentos.design.TakuButton at '
                      'assistant/src/org/agentos/assistant/Card.java:4, which only taku-design-system provides', output)
        self.assertIn('org.agentos.design.TakuTheme.dpInt', output, 'a static import of a member')
        self.assertIn('2 undeclared module dependencies', output)

        tree.write('Android.bp', '''
            android_app {
                name: "TakuAssistant",
                srcs: ["assistant/src/**/*.java"],
                static_libs: ["taku-surfaces-client", "taku-design-system"],
            }
        ''')
        code, output = tree.run()
        self.assertEqual(code, 0, output)

    def test_static_libs_are_transitive_and_libs_are_direct(self):
        tree = Tree(self)
        design_library(tree)
        tree.write('Android.bp', '''
            java_library { name: "widgets", srcs: ["widgets/**/*.java"], static_libs: ["taku-design-system"] }
            java_library { name: "headers", srcs: ["headers/**/*.java"], libs: ["taku-design-system"] }
            android_app { name: "Through", srcs: ["through/**/*.java"], static_libs: ["widgets"] }
            android_app { name: "NotExported", srcs: ["exported/**/*.java"], static_libs: ["headers"] }
        ''')
        tree.write('widgets/org/agentos/widgets/Widget.java', 'package org.agentos.widgets;\nfinal class Widget {}\n')
        tree.write('headers/org/agentos/headers/Header.java', 'package org.agentos.headers;\nfinal class Header {}\n')
        tree.write('through/org/agentos/through/A.java', CARD.replace('org.agentos.assistant', 'org.agentos.through'))
        tree.write('exported/org/agentos/exported/A.java', CARD.replace('org.agentos.assistant', 'org.agentos.exported'))
        self.assertEqual(sorted({problem.module.name for problem in tree.problems()}), ['NotExported'])

    def test_a_dependencys_libs_are_not_exported(self):
        tree = Tree(self)
        design_library(tree)
        tree.write('Android.bp', '''
            java_library { name: "headers", srcs: ["headers/**/*.java"], libs: ["taku-design-system"] }
            java_library { name: "bundle", srcs: ["bundle/**/*.java"], static_libs: ["taku-design-system"] }
            android_app { name: "LibsOfLibs", srcs: ["libs/**/*.java"], libs: ["headers"] }
            android_app { name: "StaticOfLibs", srcs: ["static/**/*.java"], libs: ["bundle"] }
        ''')
        tree.write('headers/org/agentos/headers/Header.java', 'package org.agentos.headers;\nfinal class Header {}\n')
        tree.write('bundle/org/agentos/bundle/Bundle.java', 'package org.agentos.bundle;\nfinal class Bundle {}\n')
        tree.write('libs/org/agentos/libs/A.java', CARD.replace('org.agentos.assistant', 'org.agentos.libs'))
        tree.write('static/org/agentos/static_/A.java', CARD.replace('org.agentos.assistant', 'org.agentos.static_'))
        self.assertEqual(sorted({problem.module.name for problem in tree.problems()}), ['LibsOfLibs'])
        tree.write('Android.bp', '''
            java_library { name: "headers", srcs: ["headers/**/*.java"], libs: ["taku-design-system"] }
            android_app { name: "LibsOfLibs", srcs: ["libs/**/*.java"], libs: ["headers", "taku-design-system"] }
        ''')
        self.assertEqual(tree.problems(), [])

    def test_filegroups_exclusions_and_soong_config_types(self):
        tree = Tree(self)
        design_library(tree)
        tree.write('contract/Android.bp', 'filegroup { name: "contract-sources", srcs: ["**/*.java"] }\n')
        tree.write('contract/org/agentos/contract/Wire.java', 'package org.agentos.contract;\npublic final class Wire {}\n')
        tree.write('Android.bp', '''
            soong_config_module_type {
                name: "custom_app",
                module_type: "android_app",
                config_namespace: "taku",
                bool_variables: ["preinstall"],
                properties: ["enabled"],
            }
            // A filegroup brings its sources (and their packages) into the module itself.
            custom_app {
                name: "Custom",
                srcs: ["app/**/*.java", ":contract-sources"],
                exclude_srcs: ["app/org/agentos/app/Excluded.java"],
                soong_config_variables: { preinstall: { enabled: true, conditions_default: { enabled: false } } },
            }
        ''')
        tree.write('app/org/agentos/app/Main.java', 'package org.agentos.app;\nimport org.agentos.contract.Wire;\nfinal class Main {}\n')
        tree.write('app/org/agentos/app/Excluded.java', CARD.replace('org.agentos.assistant', 'org.agentos.app'))
        self.assertEqual(tree.problems(), [], 'the filegroup provides Wire; the excluded file is not compiled')

        tree.write('app/org/agentos/app/Uses.java', CARD.replace('org.agentos.assistant', 'org.agentos.app'))
        problems = tree.problems()
        self.assertEqual([(problem.module.name, problem.module.kind) for problem in problems], [('Custom', 'android_app')] * 2)

    def test_kotlin_imports_and_out_of_tree_classes(self):
        tree = Tree(self)
        design_library(tree)
        tree.write('Android.bp', 'android_app { name: "Vault", srcs: ["vault/**/*.kt"] }\n')
        tree.write('vault/org/agentos/vault/Main.kt', '''
            package org.agentos.vault

            import android.app.Activity
            import androidx.core.view.WindowCompat
            import org.agentos.vault.R
            // import org.agentos.design.TakuButton
            /* import org.agentos.design.TakuTheme */
            import org.agentos.design.takuSpace as space

            class Main : Activity()
        ''')
        problems = tree.problems()
        self.assertEqual([problem.symbol for problem in problems], ['org.agentos.design.takuSpace'],
                         'AOSP, AndroidX and the generated R are out of scope; comments are not imports')

    def test_a_split_package_resolves_by_class(self):
        # TakuAssistant and agentos-task-broker both declare org.agentos.assistant; each class has one owner.
        tree = Tree(self)
        tree.write('Android.bp', '''
            java_library { name: "broker", srcs: ["broker/**/*.java"] }
            android_app { name: "App", srcs: ["app/**/*.java"] }
        ''')
        tree.write('broker/org/agentos/assistant/ClawJobs.java', 'package org.agentos.assistant;\nfinal class ClawJobs {}\n')
        tree.write('app/org/agentos/assistant/Own.java', 'package org.agentos.assistant;\nfinal class Own {}\n')
        tree.write('app/org/agentos/other/Uses.java',
                   'package org.agentos.other;\nimport org.agentos.assistant.Own;\nimport org.agentos.assistant.ClawJobs;\nfinal class Uses {}\n')
        self.assertEqual([(problem.symbol, problem.providers) for problem in tree.problems()],
                         [('org.agentos.assistant.ClawJobs', ['broker'])])

    def test_a_listed_source_that_does_not_exist_fails(self):
        tree = Tree(self)
        tree.write('Android.bp', 'java_library { name: "client", srcs: ["client/Contract.kt"] }\n')
        code, output = tree.run()
        self.assertEqual(code, 1)
        self.assertIn('client (Android.bp:1) lists srcs "client/Contract.kt", which does not exist', output)

    def test_blueprint_syntax(self):
        modules = deps.parse_blueprint(textwrap.dedent('''
            common = ["a.java"]
            common += ["b.java"]
            java_library {
                name: "lib",   // trailing comment
                srcs: common + ["c.java"],
                /* block
                   comment */
                optimize: { enabled: false, },
                min_sdk_version: "33",
                stem: `raw`,
            }
        '''))
        kind, properties, line = modules[0]
        self.assertEqual((kind, line), ('java_library', 4))
        self.assertEqual(properties['srcs'], ['a.java', 'b.java', 'c.java'])
        self.assertEqual(properties['optimize'], {'enabled': False})
        self.assertEqual(properties['stem'], 'raw')
        with self.assertRaises(deps.BlueprintError):
            deps.parse_blueprint('java_library { name: "x" srcs: [] }')

    def test_this_tree_passes_and_fails_without_taku_design_system(self):
        modules = deps.load_modules(ROOT)
        self.assertEqual(deps.find_problems(modules), [])
        assistant = modules['TakuAssistant']
        self.assertIn('taku-design-system', assistant.deps('static_libs'))
        assistant.properties['static_libs'] = [name for name in assistant.properties['static_libs'] if name != 'taku-design-system']
        problems = deps.find_problems(modules)
        self.assertTrue(problems, 'TakuAssistant imports org.agentos.design')
        self.assertEqual({(problem.module.name, tuple(problem.providers)) for problem in problems},
                         {('TakuAssistant', ('taku-design-system',))})


if __name__ == '__main__':
    unittest.main()
