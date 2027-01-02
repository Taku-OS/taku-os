#!/usr/bin/env python3
"""Path-filtered CI workflows run whenever a file their checks run or read changes.

image-tooling.yml runs on a pull request only when one of its paths changes. Every file that
`npm run verify:image-tooling` runs, every repository file those load by path, and every
workflow file they read must match one of those paths; otherwise a pull request changing only
that file would skip the checks that cover it. Checks that depend on app source as a whole
(the Android bundle boundary) belong in source-check, which has no path filter.
"""
import importlib.util
import json
from pathlib import Path
import re
import shlex
import unittest

ROOT = Path(__file__).resolve().parents[1]
SPEC = importlib.util.spec_from_file_location('run_checks', ROOT / 'scripts/run-checks.py')
RUN_CHECKS = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(RUN_CHECKS)
SOURCE = re.compile(r"""['"]((?:\.github|adapters|core|image|scripts|system|tests|tooling)/[\w./-]+\.(?:py|sh|ya?ml|json))['"]""")


def trigger_paths(workflow, event):
    """The `paths:` list of one trigger event, read without a YAML dependency."""
    lines = (ROOT / '.github/workflows' / workflow).read_text(encoding='utf-8').splitlines()
    start = lines.index(f'  {event}:')
    paths, inside = [], False
    for line in lines[start + 1:]:
        if not line.startswith('    '):
            break
        if line.strip().startswith('#'):
            continue
        if line.strip() == 'paths:':
            inside = True
        elif inside and line.startswith('      - '):
            paths.append(line.split('- ', 1)[1].strip().strip('\'"'))
        else:
            inside = False
    return paths


def glob_regex(pattern):
    """GitHub's path filter syntax: `**` crosses directories, `*` stays within one."""
    out, i = '', 0
    while i < len(pattern):
        if pattern.startswith('**', i):
            out, i = out + '.*', i + 2
        elif pattern[i] == '*':
            out, i = out + '[^/]*', i + 1
        else:
            out, i = out + re.escape(pattern[i]), i + 1
    return re.compile(out + r'\Z')


def suite_files(script):
    """Repository files the suite's commands run, plus the files those load or read by path."""
    files = set()
    for _, command in RUN_CHECKS.commands([script], ROOT):
        for word in shlex.split(command):
            if (ROOT / word).is_file():
                files.add(word)
    todo = sorted(files)
    while todo:
        text = (ROOT / todo.pop()).read_text(encoding='utf-8', errors='replace')
        for found in SOURCE.findall(text):
            # A local Android build can leave a generated reply contract here.
            # check_structure.py forbids tracked files under any out/ directory.
            if 'out' in Path(found).parts:
                continue
            if (ROOT / found).is_file() and found not in files:
                files.add(found)
                if found.endswith(('.py', '.sh')):
                    todo.append(found)
    return files


class ImageToolingPathsTest(unittest.TestCase):
    def test_pull_request_paths_cover_every_file_the_suite_runs_or_reads(self):
        patterns = [glob_regex(p) for p in trigger_paths('image-tooling.yml', 'pull_request')]
        files = suite_files('verify:image-tooling')
        self.assertIn('.github/workflows/taku-nightly.yml', files)
        self.assertIn('.github/workflows/taku-cloud-control.yml', files)
        missed = sorted(f for f in files if not any(p.match(f) for p in patterns))
        self.assertEqual(missed, [], 'image-tooling.yml pull_request paths miss files its checks use')

    def test_a_change_to_only_the_nightly_workflow_runs_its_contract_test(self):
        patterns = [glob_regex(p) for p in trigger_paths('image-tooling.yml', 'pull_request')]
        self.assertTrue(any(p.match('.github/workflows/taku-nightly.yml') for p in patterns))
        scripts = json.loads((ROOT / 'package.json').read_text(encoding='utf-8'))['scripts']
        commands = [c for _, c in RUN_CHECKS.expand(['verify:image-tooling'], scripts)]
        self.assertIn('python3 tests/nightly-pipeline.test.py', commands)

    def test_glob_syntax(self):
        self.assertTrue(glob_regex('tests/**').match('tests/a/b.py'))
        self.assertFalse(glob_regex('tests/*').match('tests/a/b.py'))
        self.assertFalse(glob_regex('package.json').match('system/agent-app/package.json'))


class RequiredCheckTest(unittest.TestCase):
    def test_verify_includes_both_routing_suites_on_every_pull_request(self):
        self.assertEqual(trigger_paths('ci.yml', 'pull_request'), [])
        workflow = (ROOT / '.github/workflows/ci.yml').read_text(encoding='utf-8')
        self.assertRegex(workflow, r'run: python3 scripts/run-checks\.py --shard \$\{\{ matrix\.shard \}\}/\d+ verify\b')
        commands = [command for _, command in RUN_CHECKS.commands(['verify'], ROOT)]
        for suite in ('native-routing', 'agent-view-routing'):
            self.assertIn(f'bash system/assistant/test-{suite}-host.sh', commands)

    def test_core_reports_the_verify_matrix_even_on_failure(self):
        text = (ROOT / '.github/workflows/ci.yml').read_text(encoding='utf-8')
        core = re.split(r'^  [\w-]+:', text.split('\n  core:\n', 1)[1], maxsplit=1, flags=re.M)[0]
        self.assertIn('    needs: checks\n', core)
        self.assertIn('    if: always()\n', core)
        self.assertIn('run: test "${{ needs.checks.result }}" = success', core)


class AndroidBundleBoundaryTest(unittest.TestCase):
    def test_source_check_runs_the_export_on_every_pull_request(self):
        text = (ROOT / '.github/workflows/ci.yml').read_text(encoding='utf-8')
        self.assertEqual(trigger_paths('ci.yml', 'pull_request'), [])
        self.assertNotIn('paths-ignore', text)
        job = text.split('\n  android-bundle:\n', 1)[1].split('\n  secret-scan:\n', 1)[0]
        self.assertNotIn('\n    if:', job)
        steps = re.findall(r'^      - run: (.+)$', job, flags=re.M)
        self.assertIn('npm run patch:markdown && npm run prepare:feed-assets', steps)
        self.assertGreater(steps.index('npm run check:audit-boundary'),
                           steps.index('npm run patch:markdown && npm run prepare:feed-assets'))


if __name__ == '__main__':
    unittest.main()
