#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Rewrites the component library's token file with this repo's values, and compares its text styles with ours.

  python3 library_tokens.py path/to/library/src/tokens > library-tokens.css

system/design-system is the only source of a shared value. A token both sides name must agree, except for the
differences listed in library-tokens.conflicts.json, which wait for a design decision and use the repo's value here.
Exits 1 on any other difference, and on a listed one that no longer matches, so neither side can drift unnoticed.
What has nothing to be compared with is listed on stderr with the reason.
"""
import json
import re
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parent / 'design-system/generated/tokens.css'
KNOWN = HERE / 'library-tokens.conflicts.json'
GROUPS = {'spacing': 'space', 'corner-radius': 'radius', 'button-height': 'size-button'}
NAMES = {'radius-square': 'radius-none', 'radius-full-buttons-and-pills': 'radius-full'}


def blocks(text):
    text = re.sub(r'/\*.*?\*/', '', text, flags=re.S)
    return [(' '.join(s.split()), dict(re.findall(r'(--[\w-]+)\s*:\s*([^;]+?)\s*;', b))) for s, b in re.findall(r'([^{}]+)\{([^{}]*)\}', text)]


def value(raw, scope):
    for _ in range(9):
        alias = re.fullmatch(r'var\((--[\w-]+)\)', raw)
        if not alias or alias[1] not in scope:
            break
        raw = scope[alias[1]]
    raw = ' '.join(raw.lower().split())
    if re.fullmatch(r'#[0-9a-f]{3}', raw):
        raw = '#' + ''.join(c * 2 for c in raw[1:])
    if re.fullmatch(r'#[0-9a-f]{6}([0-9a-f]{2})?', raw):
        return raw if len(raw) == 9 else raw + 'ff'
    rgb = re.fullmatch(r'rgba?\((.*)\)', raw)
    if rgb:
        parts = [p for p in re.split(r'[ ,/]+', rgb[1]) if p]
        alpha = parts[3] if len(parts) > 3 else '1'
        alpha = float(alpha[:-1]) / 100 if alpha.endswith('%') else float(alpha)
        return '#' + ''.join('%02x' % round(float(p)) for p in parts[:3]) + '%02x' % round(alpha * 255)
    return raw


def repo_name(name):
    shared = re.fullmatch(r'--(spacing|corner-radius|button-height)-\w+?-(.+)', name)
    if name == '--corner-radius-full-buttons-and-pills':
        return '--taku-radius-full'
    if not shared:
        return '--taku-' + name[2:]
    key = GROUPS[shared[1]] + '-' + shared[2]
    return '--taku-' + NAMES.get(key, key)


def typography(text, scope):
    """{class: (weight, size, line height, family)} of the library's text styles, line heights in px. The web font packages call a face "NAME Variable"."""
    out = {}
    for selector, body in re.findall(r'^\.([\w-]+)\s*\{([^}]*)\}', re.sub(r'/\*.*?\*/', '', text, flags=re.S), flags=re.M):
        p = dict(re.findall(r'([\w-]+)\s*:\s*([^;]+?)\s*;', body))
        size, line = float(p['font-size'][:-2]), p['line-height']
        px = float(line[:-2]) if line.endswith('px') else float(line) * size
        out[selector] = '%s %gpx/%gpx %s' % (p['font-weight'], size, round(px, 2), value(p['font-family'], scope).split(',')[0].strip('"\'').lower().removesuffix(' variable'))
    return out


def main(path):
    path = Path(path)
    repo = {}
    for selector, body in blocks(REPO.read_text()):
        for mode in ('light', 'dark'):
            if selector in (':root', ':root[data-taku-theme="%s"]' % mode):
                repo.setdefault(mode, {}).update(body)
    library, found, out = {'light': {}, 'dark': {}}, {}, []
    parsed = blocks((path / 'tokens.css').read_text())
    for selector, body in parsed:
        for mode in ('light', 'dark'):
            if 'surface-source' not in selector and 'icon-context' not in selector and (selector == ':root' or "'%s'" % mode in selector):
                library[mode].update(body)
    ours_only, contexts = set(), set()
    for selector, body in parsed:
        mode = 'dark' if 'dark' in selector else 'light'
        lines = []
        for name, raw in body.items():
            shared = repo_name(name)
            if 'surface-source' in selector:
                contexts.add(name)
            elif shared not in repo[mode]:
                ours_only.add(name)
            else:
                ours, theirs = value(repo[mode][shared], repo[mode]), value(raw, library[mode])
                if ours != theirs:
                    found[mode + ' ' + name] = {'library': theirs, 'repo': ours}
                raw = ours
            lines.append('  %s: %s;' % (name, raw))
        out.append(selector + ' {\n' + '\n'.join(lines) + '\n}')
    unmatched = []
    for name, theirs in typography((path / 'typography.css').read_text(), library['light']).items():
        style = re.sub(r'^(hanken|space)-grotesk-', '', name)
        ours = repo['light'].get('--taku-font-' + style)
        if ours is None:
            unmatched.append(name)
        elif ours.replace('"', '').lower() != theirs.lower():
            found['type ' + name] = {'library': theirs, 'repo': ours}
    for reason, names in (('this repo has no token of that name, the library\'s value is used', ours_only),
                          ('re-points tokens for a surface drawn inside a component, not a value of its own', contexts),
                          ('text style with no token here', unmatched),
                          ('letter-spacing: our font tokens do not carry it', ['all text styles'])):
        print('not compared, %s (%d): %s' % (reason, len(names), ' '.join(sorted(names))), file=sys.stderr)
    known = json.loads(KNOWN.read_text())
    wrong = sorted(k for k in set(found) | set(known) if found.get(k) != known.get(k))
    for key in wrong:
        print('token conflict %s: found %s, recorded %s' % (key, found.get(key), known.get(key)), file=sys.stderr)
    if wrong:
        sys.exit(1)
    print('\n'.join(out))


if __name__ == '__main__':
    main(sys.argv[1])
