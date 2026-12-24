#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Generate the color constants of the setup-only Settings and TeleService layers.

These layers are patched into platform apps that cannot link the Kotlin design system.
Like their fonts, their colors are copied from the design system: each token constant is
read from system/design-system/tokens/taku.tokens.json (light mode, as the setup surfaces
are always light). Values the design system does not define are kept here, in one place,
with the reason they exist.

  python3 -B image/layer_colors.py           # rewrite the generated Java classes
  python3 -B image/layer_colors.py --check   # fail when a generated class is stale
"""
import argparse
from pathlib import Path
import re
import sys

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'system/design-system/scripts'))
import generate  # noqa: E402

# Generated classes, one per platform app.
TARGETS = {
    'system/fingerprint-enrollment/settings/src/com/android/settings/biometrics/fingerprint/'
    'TakuLayerColors.java': 'com.android.settings.biometrics.fingerprint',
    'system/emergency-dialer/telephony/src/com/android/phone/TakuLayerColors.java': 'com.android.phone',
    'system/emergency-incall/dialer/java/com/android/incallui/TakuLayerColors.java': 'com.android.incallui',
}
# Source files of the layers. None of them may repeat a token value as a literal.
SOURCES = (
    'system/fingerprint-enrollment/settings/src',
    'system/credential-setup/settings/src',
    'system/face-enrollment/settings/src',
    'system/emergency-dialer/telephony/src',
    'system/emergency-incall/dialer/java',
)

# (constant, design-system token)
TOKENS = (
    ('LABEL_PRIMARY', 'color.labels.primary'),
    ('LABEL_SECONDARY', 'color.labels.secondary'),
    ('SOLID', 'color.labels.solid'),
    ('ACTION_PRIMARY', 'color.actions.primary.background'),
    ('ON_ACTION_PRIMARY', 'color.actions.primary.foreground'),
    ('CONTROL', 'color.fills.control-background'),
    ('SEPARATOR', 'color.separators.default'),
    ('SURFACE', 'color.backgrounds.translucent.primary'),
    ('SCRIM', 'color.overlays.scrim'),
    ('BRAND', 'color.accents.brand'),
    ('BLACK_A16', 'palette.black.a16'),
)
# Tokens only one class needs. Kept apart so the other generated classes stay byte-identical.
PACKAGE_TOKENS = {
    'com.android.incallui': (
        ('DESTRUCTIVE', 'color.actions.destructive.background'),
        ('ON_DESTRUCTIVE', 'color.actions.destructive.foreground'),
    ),
}
# (constant, token, alpha byte): a token color at another opacity.
DERIVED = (
    ('BRAND_A16', 'color.accents.brand', 0x29, 'Sensor halo in the find-sensor art.'),
)
# (constant, ARGB, why the design system has no token for it)
LITERALS = (
    ('MIST', 0x6effffff, 'White wash over the setup sky; matches the wizard page mist.'),
    ('STEP_DONE', 0x91000000, 'Completed setup step dots (57% black) in the handoff header.'),
    ('RING_TRACK', 0x1c000000, 'Idle fingerprint progress ring (11% black) from the handoff.'),
    ('FACE_TRACK', 0xffa8b3c0, 'Face portrait track ring, face.json track.color.'),
    ('PHONE_BODY', 0xff303338, 'Find-sensor phone illustration frame.'),
    ('PHONE_SCREEN', 0xffedf1f7, 'Find-sensor phone illustration screen.'),
    ('PHONE_MODULE', 0xff25272d, 'Find-sensor rear camera module.'),
    ('PHONE_LENS_RIM', 0xff555a62, 'Find-sensor rear camera lens rim.'),
    ('PHONE_LENS', 0xff13161d, 'Find-sensor rear camera lens.'),
    ('PATTERN_INK', 0xff141414, 'Pattern grid dots (09.x Figma).'),
    ('PATTERN_DENSE_INK', 0xff25282f, 'Dots of 5 x 5 and larger grids and size tiles (09.x Figma).'),
    ('PATTERN_SELECTED', 0xfff75e26, 'Selected pattern path (09.x Figma, lighter than the brand).'),
    ('PATTERN_ERROR', 0xffb73815, 'Wrong pattern path (09.x Figma).'),
    ('PATTERN_GRID', 0xc2ffffff, 'Pattern grid card (76% white, 09.x Figma).'),
    ('PASSWORD_ERROR', 0xffa13215, 'Password rule mismatch text (09.15 Figma).'),
    ('TILE', 0xfffafafb, 'Pattern size tile (09.4 Figma).'),
    ('TILE_RIPPLE', 0x18000000, 'Pattern size tile press ripple.'),
    ('EMERGENCY_INK', 0xff1c1c1c, 'Emergency dial pad digits (setup emergency dialer Figma).'),
    ('EMERGENCY_SECONDARY', 0xff56585c, 'Emergency dial pad letters.'),
    ('EMERGENCY_RIPPLE', 0x38000000, 'Emergency dial pad key press ripple.'),
    ('EMERGENCY_CONFIRM', 0xffffe5d7, 'Emergency number confirmation chip.'),
    ('EMERGENCY_DISABLED', 0x66000000, 'Disabled delete key in the emergency dial pad.'),
    ('EMERGENCY_CALL', 0xff10754d, 'Emergency call button. The design system has no call green.'),
)
HEX = re.compile(r'(?<![\w&])0x([0-9A-Fa-f]{8})\b')
NAMED = re.compile(r'\bColor\.(WHITE|BLACK)\b')


def token_argb(name):
    tokens = generate.Tokens(generate.load())
    (r, g, b), alpha = generate.rgba(tokens.get(name, 'light'))
    return generate.alpha_byte(alpha) << 24 | r << 16 | g << 8 | b


def java(package):
    rows = []
    for name, token in TOKENS + PACKAGE_TOKENS.get(package, ()):
        rows.append(f'    /** {token} */\n    public static final int {name} = 0x{token_argb(token):08x};')
    for name, token, alpha, why in DERIVED:
        value = alpha << 24 | token_argb(token) & 0xffffff
        rows.append(f'    /** {token} at alpha 0x{alpha:02x}. {why} */\n'
                    f'    public static final int {name} = 0x{value:08x};')
    rows.append('\n    // No design-system token. Keep layer-only values here, never in the renderers.')
    for name, value, why in LITERALS:
        rows.append(f'    /** {why} */\n    public static final int {name} = 0x{value:08x};')
    return ('// SPDX-License-Identifier: Apache-2.0\n'
            '// Generated by image/layer_colors.py from system/design-system/tokens. Do not edit.\n'
            f'package {package};\n\n'
            '/** Design-system colors for a setup-only layer that cannot link the design system. */\n'
            'public final class TakuLayerColors {\n'
            '    private TakuLayerColors() {}\n\n'
            + '\n'.join(rows) + '\n}\n').encode()


def stale():
    return [path for path, package in TARGETS.items()
            if not (ROOT / path).is_file() or (ROOT / path).read_bytes() != java(package)]


def duplicates():
    """Color literals in the layer sources that repeat a design-system token value."""
    tokens = {}
    names = generate.Tokens(generate.load())
    for name in names.group('color') + names.group('palette'):
        tokens.setdefault(token_argb(name), name)
    found = []
    for folder in SOURCES:
        for path in sorted((ROOT / folder).rglob('*.java')):
            if path.name == 'TakuLayerColors.java':
                continue
            for number, line in enumerate(path.read_text().splitlines(), 1):
                code = line.split('//', 1)[0]
                values = [int(m.group(1), 16) for m in HEX.finditer(code)]
                values += [0xffffffff if m.group(1) == 'WHITE' else 0xff000000 for m in NAMED.finditer(code)]
                found += [f'{path.relative_to(ROOT)}:{number}: 0x{v:08x} repeats {tokens[v]}'
                          for v in values if v in tokens]
    return found


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--check', action='store_true')
    args = parser.parse_args()
    if args.check:
        problems = [f'{path}: stale; run python3 -B image/layer_colors.py' for path in stale()] + duplicates()
        if problems:
            sys.exit('\n'.join(problems))
        print('layer colors verified')
    else:
        for path, package in TARGETS.items():
            (ROOT / path).write_bytes(java(package))
        print('\n'.join(duplicates()) or 'no token duplicates')
