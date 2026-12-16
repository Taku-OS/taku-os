#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Point out new color literals that repeat a design-system token. Advisory: always exits 0.

Apps may define their own style variables. When a color added on this branch is exactly a
token's value, this prints the token to use instead, so the design system stays the one
place that value is defined.

  python3 system/design-system/scripts/check-colors.py              # lines added since the merge base with origin/main
  python3 system/design-system/scripts/check-colors.py --base REF   # lines added since REF
  python3 system/design-system/scripts/check-colors.py FILE...      # every line of these files
"""
import argparse
import re
import subprocess
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import generate  # noqa: E402

REPO = generate.ROOT.parents[1]
SUFFIXES = {'.ts', '.tsx', '.js', '.jsx', '.kt', '.java', '.xml', '.css', '.html'}
ARGB_SUFFIXES = {'.kt', '.java', '.xml'}
SKIP = ('system/design-system/generated/', 'system/design-system/tokens/', 'system/design-system/spec/',
        'system/design-system/icons/')
HEX = re.compile(r'(?<![\w&])(?:#|0x)([0-9A-Fa-f]{8}|[0-9A-Fa-f]{6})\b')
RGBA = re.compile(r'rgba?\(\s*(\d{1,3})\s*,\s*(\d{1,3})\s*,\s*(\d{1,3})\s*(?:,\s*([0-9.]+%?)\s*)?\)')


def token_index():
    tokens = generate.Tokens(generate.load())
    index = {}
    for name in tokens.group('color') + tokens.group('palette'):
        for mode in generate.MODES if name.startswith('color.') else ('light',):
            (r, g, b), alpha = generate.rgba(tokens.get(name, mode))
            key = (r, g, b, generate.alpha_byte(alpha))
            label = name + ('' if mode == 'light' else ' (dark)')
            if label not in index.setdefault(key, []):
                index[key].append(label)
    return index


def colors(line, suffix):
    for match in HEX.finditer(line):
        digits = match.group(1)
        if len(digits) == 6:
            yield match.group(0), (int(digits[0:2], 16), int(digits[2:4], 16), int(digits[4:6], 16), 255)
        elif suffix in ARGB_SUFFIXES or match.group(0).startswith('0x'):
            yield match.group(0), (int(digits[2:4], 16), int(digits[4:6], 16), int(digits[6:8], 16), int(digits[0:2], 16))
        else:
            yield match.group(0), (int(digits[0:2], 16), int(digits[2:4], 16), int(digits[4:6], 16), int(digits[6:8], 16))
    for match in RGBA.finditer(line):
        alpha = match.group(4)
        value = 1.0 if alpha is None else float(alpha[:-1]) / 100 if alpha.endswith('%') else float(alpha)
        if all(int(match.group(i)) <= 255 for i in (1, 2, 3)) and 0 <= value <= 1:
            yield match.group(0), (int(match.group(1)), int(match.group(2)), int(match.group(3)), generate.alpha_byte(value))


def added_lines(base):
    diff = subprocess.run(['git', 'diff', '--unified=0', '--no-color', base, '--', '.'], cwd=REPO,
                          capture_output=True, text=True, check=True).stdout
    path, number = None, 0
    for line in diff.splitlines():
        if line.startswith('+++ '):
            path = line[6:] if line.startswith('+++ b/') else None
        elif line.startswith('@@'):
            number = int(re.search(r'\+(\d+)', line).group(1))
        elif path and line.startswith('+'):
            yield path, number, line[1:]
            number += 1


def file_lines(paths):
    for name in paths:
        path = Path(name).resolve()
        for number, line in enumerate(path.read_text(encoding='utf-8', errors='replace').splitlines(), 1):
            yield str(path.relative_to(REPO)) if path.is_relative_to(REPO) else name, number, line


def default_base():
    for ref in ('origin/main', 'main'):
        found = subprocess.run(['git', 'merge-base', 'HEAD', ref], cwd=REPO, capture_output=True, text=True)
        if found.returncode == 0:
            return found.stdout.strip()
    return None


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('files', nargs='*')
    parser.add_argument('--base')
    args = parser.parse_args(argv)
    if args.files:
        lines = file_lines(args.files)
    else:
        base = args.base or default_base()
        if base is None:
            print('Design-system color hints: no merge base with main; nothing to compare.')
            return 0
        lines = added_lines(base)
    index = token_index()
    hints = 0
    for path, number, line in lines:
        if Path(path).suffix not in SUFFIXES or path.startswith(SKIP):
            continue
        for literal, key in colors(line, Path(path).suffix):
            if key in index:
                hints += 1
                print('%s:%d: %s is design-system %s; prefer the token.' % (path, number, literal, ', '.join(index[key][:3])))
    print('Design-system color hints: %d (advisory; apps may keep their own style variables).' % hints)
    return 0


if __name__ == '__main__':
    try:
        sys.exit(main())
    except (subprocess.CalledProcessError, OSError, generate.TokenError) as error:
        print('Design-system color hints skipped: %s' % error)
        sys.exit(0)
