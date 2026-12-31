#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Type check, lint and run taku-ui and every TSX project in the tree with the pinned NSH toolchain.

  NSH_CLI=/path/to/nsh python3 system/nsh-genui/tests/check-tsx.py           # check
  NSH_CLI=/path/to/nsh python3 system/nsh-genui/tests/check-tsx.py --write   # also rewrite taku-ui/index.d.ts

NSH_CLI is `nsh/bin/nsh` of the release archive for this machine (longbridge/nsh, the version in
GenUiToolchain.kt). It writes the declarations a project is checked against and downloads its
TypeScript once. A class the theme does not know is a failure here; NSH only warns about it.
"""
import argparse
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import textwrap
from pathlib import Path

from examples import EXAMPLES, project_files

ROOT = Path(__file__).resolve().parents[3]
MODULE = ROOT / 'system/nsh-genui'
LIBRARY = MODULE / 'assets/taku-ui'
# What both builds of the app copy beside the library's own media.
SKY = ROOT / 'system/agent-app/modules/taku-home/android/src/main/assets/feed/presets/flight-sky.jpg'
BROKER = ROOT / 'system/assistant'
TOOLCHAIN = ROOT / 'system/agent-app/contract/genui/org/agentos/genui/GenUiToolchain.kt'
DECLARATIONS = '// Generated from index.tsx by system/nsh-genui/tests/check-tsx.py --write. Do not edit.\n'


def java_text_block(path, opening):
    """The TSX a Java source keeps in the text block that follows [opening]."""
    source = path.read_text(encoding='utf-8')
    body = source[source.index(opening) + len(opening):]
    return textwrap.dedent(body[:body.index('"""')].lstrip('\n'))


def guide_examples():
    """The list and the chart the authoring rules show, in a project that gives them data."""
    rules = java_text_block(BROKER / 'broker/org/agentos/lab/GenUiGuide.java', 'SYNTAX = """')
    listed, plot = (re.search('<%s .*</%s>' % (tag, tag), rules).group(0) for tag in ('List', 'Plot'))
    return textwrap.dedent("""\
        import { host, mount, signal, token, Text, View, Scroll, Canvas, List } from "nsh";
        import { Plot, Bar, Grid, PlotAxis } from "nsh/base/plot";
        const rows = [{ label: "Mon", temp: 12 }, { label: "Tue", temp: 15 }];
        const [lo, hi] = [0, 20];
        const App = () => <View>%s%s</View>;
        mount(App);
        """) % (listed, plot)


def projects():
    for app in sorted(EXAMPLES.glob('*/App.tsx')):
        yield app.parent.name, app.parent, None
    yield 'feed-agent-example', None, java_text_block(BROKER / 'broker/org/agentos/lab/FeedAgent.java', 'EXAMPLE_SOURCE = """')
    yield 'connector-feed-test', None, java_text_block(BROKER / 'tests/org/agentos/lab/ConnectorFeedTest.java', 'String source = """')
    yield 'guide-examples', None, guide_examples()
    yield 'readme', None, re.search(r'```tsx\n(import .*?mount\(App\);\n)```', (LIBRARY / 'README.md').read_text(encoding='utf-8'), re.S).group(1)


class Toolchain:
    def __init__(self, cli, work):
        self.cli, self.work = cli, work

    def run(self, directory, *args):
        done = subprocess.run([self.cli, *args], cwd=directory, text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        return done.returncode, done.stdout

    def project(self, name, source=None, files=None):
        """A project as the phone compiles it: taku-ui by its alias, Taku's theme, only Taku's host channel."""
        directory = self.work / name
        directory.mkdir()
        for path, file in (project_files(source) if source else {}).items():
            (directory / path).parent.mkdir(parents=True, exist_ok=True)
            shutil.copy(file, directory / path)
        for path, text in (files or {}).items():
            (directory / path).write_text(text, encoding='utf-8')
        shutil.copytree(LIBRARY, directory / '.taku-deps/taku-ui')
        shutil.copy(SKY, directory / '.taku-deps/taku-ui/media')
        (directory / 'nsh.json').write_text(json.dumps({
            'id': 'taku.check', 'name': name, 'version': '1.0.0', 'entry': 'App.tsx', 'theme': './.taku-deps/taku-ui/tokens.json',
            'resolve': {'alias': {'taku-ui': './.taku-deps/taku-ui/index.tsx'}}, 'capabilities': {'host': ['taku.*']}}))
        (directory / 'tsconfig.json').write_text(json.dumps({
            'extends': './.nsh/tsconfig.json', 'include': ['**/*.ts', '**/*.tsx'],
            'compilerOptions': {'paths': {'taku-ui': ['./.taku-deps/taku-ui/index.d.ts'], 'nsh': ['./.nsh/types/nsh/index.d.ts'],
                                          'nsh/*': ['./.nsh/types/nsh/*.d.ts'], '*': ['./.nsh/types/*.d.ts']}}}))
        return directory

    def failures(self, directory):
        """What the bundler and the type checker say about a project; empty when both accept it."""
        built, log = self.run(directory, 'build', '.')
        checked, types = self.run(directory, 'check', '.')
        warnings = [line for line in log.splitlines() if line.startswith(('warn', 'error'))]
        return '\n'.join(warnings) + ('\n' + log if built else '') + ('\n' + types if checked else '')


def declarations(tools):
    """index.d.ts as TypeScript emits it from index.tsx, which is type checked on the way."""
    directory = tools.project('declarations', files={
        'App.tsx': 'import { mount } from "nsh";\nimport { TakuDivider } from "./.taku-deps/taku-ui/index";\nmount(TakuDivider);\n'})
    code, log = tools.run(directory, 'check', '.', '--', '--noEmit', 'false', '--declaration', '--emitDeclarationOnly', '--outDir', 'emitted')
    emitted = list((directory / 'emitted').rglob('index.d.ts'))
    if code or len(emitted) != 1:
        raise SystemExit('taku-ui/index.tsx does not type check (exit %d)\n%s' % (code, log))
    return DECLARATIONS + emitted[0].read_text(encoding='utf-8')


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--write', action='store_true', help='rewrite taku-ui/index.d.ts from index.tsx')
    args = parser.parse_args()
    cli = os.environ.get('NSH_CLI')
    if not cli:
        parser.error('set NSH_CLI to the pinned nsh command line tool')
    pinned = re.search(r'NSH_VERSION = "([^"]+)"', TOOLCHAIN.read_text(encoding='utf-8')).group(1)
    version = subprocess.run([cli, '--version'], text=True, capture_output=True, check=True).stdout.split()[1]
    if version != pinned:
        parser.error('NSH_CLI is %s; cards are compiled with %s' % (version, pinned))

    failed = []
    with tempfile.TemporaryDirectory(prefix='taku-tsx-') as work:
        tools = Toolchain(cli, Path(work).resolve())
        emitted = declarations(tools)
        if args.write:
            (LIBRARY / 'index.d.ts').write_text(emitted, encoding='utf-8')
        elif emitted != (LIBRARY / 'index.d.ts').read_text(encoding='utf-8'):
            failed.append('taku-ui/index.d.ts')
            print('✗ taku-ui/index.d.ts does not match index.tsx; run with --write')
        for name, source, app in projects():
            problems = tools.failures(tools.project(name, source, {'App.tsx': app} if app else None)).strip()
            print('%s %s' % ('✗' if problems else '✓', name))
            if problems:
                failed.append(name)
                print(textwrap.indent(problems, '    '))
        suite = tools.project('suite', files={path.name: path.read_text(encoding='utf-8') for path in (MODULE / 'tests/taku-ui').iterdir()})
        problems = tools.failures(suite).strip()
        code, log = tools.run(suite, 'test')
        print(problems + '\n' + log if problems else log)
        if problems or code:
            failed.append('taku-ui tests')
    if failed:
        print('Failed: ' + ', '.join(failed), file=sys.stderr)
        return 1
    print('taku-ui, its declarations and every project pass with nsh ' + version)
    return 0


if __name__ == '__main__':
    sys.exit(main())
