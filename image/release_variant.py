#!/usr/bin/env python3
"""TAKU_RELEASE_HARDENED: the dev / release-preview switch and its leak gates.

Both variants are Lineage ``userdebug`` builds with ``WITH_AVB=true``; they differ in
whether the device is debuggable:

* ``dev`` (``TAKU_RELEASE_HARDENED=false``, the default): ``ro.debuggable=1``, so
  ``adb root`` / ``adb remount`` / ``adb sync`` work on an unlocked device.
* ``release-preview`` (``TAKU_RELEASE_HARDENED=true``): ``ro.debuggable=0``.

Where ``ro.debuggable`` really comes from at the pinned sources (see docs/release-variants.md):

* ``build/soong/scripts/gen_build_prop.py`` writes ``ro.debuggable=0`` into
  ``system/build.prop`` for userdebug only when ``ProductNotDebuggableInUserdebug`` is true;
* ``build/make/core/soong_extra_config.mk`` exports that flag with ``add_json_bool``,
  which is true for ANY non-empty value of ``PRODUCT_NOT_DEBUGGABLE_IN_USERDEBUG``
  (``false`` therefore still means "not debuggable");
* ``vendor/lineage/config/common.mk`` sets ``PRODUCT_NOT_DEBUGGABLE_IN_USERDEBUG := true``
  (and ``ro.adb.secure=1``) for every non-eng product that does not define
  ``WITH_ADB_INSECURE``. ``ro.adb.secure`` is ADB authentication, not ``ro.debuggable``.

``PRODUCT_NOT_DEBUGGABLE_IN_USERDEBUG`` is a single-value product variable, so an
inherited node cannot clear Lineage's value; only an assignment in the top product
node after its last ``inherit-product`` replaces it (``:=`` also drops the inherit
markers). ``apply-product`` writes that block; ``check-build-vars`` proves the
resolved product configuration after ``lunch``; ``verify_target_files`` proves the
generated properties in the target-files package; ``scan`` keeps
``WITH_ADB_INSECURE`` out of every non-emulator configuration in this repository.
"""
import argparse
import json
import os
import pathlib
import re
import sys

ENV = 'TAKU_RELEASE_HARDENED'
RUN_INPUT_KEY = 'releaseHardened'
VARIANTS = {False: 'dev', True: 'release-preview'}

# The only product allowed to disable ADB authentication: a local Goldfish emulator.
ADB_INSECURE_ALLOWED = {'image/emulator/lineage_taku_emu_arm64.mk': 'WITH_ADB_INSECURE := true'}
EMULATOR_PRODUCT = 'image/emulator/lineage_taku_emu_arm64.mk'
EMULATOR_PRODUCT_REFERENCES = {'image/emulator/AndroidProducts.mk'}

BLOCK_BEGIN = '# BEGIN Taku release variant (image/release_variant.py apply-product; do not edit)'
BLOCK_END = '# END Taku release variant'

# Build-configuration text that can enable a debug/insecure image. Docs and tests may
# describe these; configuration may not, except the allow-listed emulator line.
SCANNED_SUFFIXES = {'.mk', '.sh', '.bash', '.py', '.bp', '.json', '.yml', '.yaml',
                    '.toml', '.rc', '.prop', '.cfg', '.patch', '.xml'}
SCANNED_NAMES = {'Makefile', 'Dockerfile'}
SKIPPED_TOP_LEVEL = {'.git', 'node_modules', 'docs', 'evidence', 'tests', 'out'}
SELF = 'image/release_variant.py'
MAX_SCANNED_BYTES = 4 * 1024 * 1024
def _assignment(name):
    # Make/shell assignment, export, Python/JSON/YAML key; reading the value is allowed.
    return re.compile(r'(\bexport\s+' + name + r'\b|\b' + name + r'\b[\'"]?\]?\s*(?:[:?+]?=|:(?!=)))')


LEAK_PATTERNS = (
    ('WITH_ADB_INSECURE', _assignment('WITH_ADB_INSECURE')),
    ('ro.adb.secure=0', re.compile(r'\bro\.adb\.secure\s*=\s*0\b')),
    ('ro.debuggable=1', re.compile(r'\bro\.debuggable\s*=\s*1\b')),
    ('ro.force.debuggable=1', re.compile(r'\bro\.force\.debuggable\s*=\s*1\b')),
    ('PRODUCT_NOT_DEBUGGABLE_IN_USERDEBUG', _assignment('PRODUCT_NOT_DEBUGGABLE_IN_USERDEBUG')),
)


def parse(value):
    """Return the switch for ``value``; unset or empty means the dev default."""
    if value is None or value == '':
        return False
    if value in ('true', 'false'):
        return value == 'true'
    raise ValueError(f'Invalid {ENV}={value!r} (expected true or false)')


def resolve(env_value, run_input):
    """Combine the environment with a candidate's recorded ``releaseHardened``.

    A recorded value is the candidate's identity: an explicit environment value must
    agree with it, and an unset environment inherits it (module previews, resume).
    """
    recorded = None if run_input is None else run_input.get(RUN_INPUT_KEY)
    if recorded is not None and not isinstance(recorded, bool):
        raise ValueError(f'Invalid run-input {RUN_INPUT_KEY}: {recorded!r}')
    if env_value is None or env_value == '':
        return bool(recorded)
    requested = parse(env_value)
    if recorded is not None and recorded != requested:
        raise ValueError(f'{ENV}={env_value} differs from the recorded candidate '
                         f'({RUN_INPUT_KEY}={json.dumps(recorded)})')
    return requested


def controller_value(env_value, previous_run_input, inherit):
    """The value a build controller records in a new run-input.json.

    ``inherit`` (resume / verify / retry) keeps the previous candidate's recorded
    variant; a legacy candidate without one stays unrecorded (``None``).
    """
    if not inherit:
        return parse(env_value)
    recorded = (previous_run_input or {}).get(RUN_INPUT_KEY)
    if recorded is None:
        if env_value:
            raise ValueError(f'{ENV} cannot be applied to a legacy candidate without {RUN_INPUT_KEY}')
        return None
    return resolve(env_value, previous_run_input)


def product_block(hardened):
    value = 'true' if hardened else ''
    return '\n'.join((
        BLOCK_BEGIN,
        f'# {VARIANTS[hardened]}: ro.debuggable={0 if hardened else 1}. Must stay after every inherit-product.',
        f'TAKU_RELEASE_VARIANT := {VARIANTS[hardened]}',
        f'PRODUCT_NOT_DEBUGGABLE_IN_USERDEBUG := {value}'.rstrip(),
        BLOCK_END,
    )) + '\n'


def apply_product(text, hardened):
    """Return ``text`` with exactly one release block, as its final statement."""
    if text.count(BLOCK_BEGIN) != text.count(BLOCK_END) or text.count(BLOCK_BEGIN) > 1:
        raise ValueError('Malformed Taku release variant block in the top product makefile')
    if BLOCK_BEGIN in text:
        start = text.index(BLOCK_BEGIN)
        end = text.index(BLOCK_END, start) + len(BLOCK_END)
        text = text[:start] + text[end:].lstrip('\n')
    for pattern in LEAK_PATTERNS:
        if pattern[1].search(text):
            raise ValueError('Top product makefile already sets ' + pattern[0])
    text = text.rstrip('\n') + '\n\n' if text.strip() else ''
    return text + product_block(hardened)


def check_build_vars(hardened, values):
    """Gate the resolved product configuration (``get_build_var`` after ``lunch``)."""
    errors = []
    if values.get('TARGET_BUILD_VARIANT') != 'userdebug':
        errors.append('TARGET_BUILD_VARIANT must be userdebug')
    if values.get('WITH_ADB_INSECURE'):
        errors.append('WITH_ADB_INSECURE leaked into a physical-device product: '
                      + values['WITH_ADB_INSECURE'])
    if values.get('WITH_AVB') != 'true':
        errors.append('WITH_AVB must be true')
    if values.get('TAKU_RELEASE_VARIANT') != VARIANTS[hardened]:
        errors.append('Top product release block (TAKU_RELEASE_VARIANT) differs from ' + VARIANTS[hardened])
    # add_json_bool: any non-empty value is exported as true.
    not_debuggable = bool((values.get('PRODUCT_NOT_DEBUGGABLE_IN_USERDEBUG') or '').strip())
    if not_debuggable != hardened:
        errors.append('PRODUCT_NOT_DEBUGGABLE_IN_USERDEBUG resolves to '
                      + repr(values.get('PRODUCT_NOT_DEBUGGABLE_IN_USERDEBUG'))
                      + f' for {VARIANTS[hardened]}')
    if errors:
        raise ValueError('; '.join(errors))
    return {'schema': 'taku.release-variant/1', 'variant': VARIANTS[hardened],
            'releaseHardened': hardened, 'buildVars': dict(sorted(values.items())),
            'expectedRoDebuggable': '0' if hardened else '1'}


PROPERTY_FILES = re.compile(r'(^|/)(build\.prop|default\.prop|prop\.default)$')


def verify_target_files(read, names, hardened, misc_info, vbmeta_flags):
    """Check generated properties and AVB state inside a target-files package."""
    expected_debuggable = '0' if hardened else '1'
    observed = {}
    for name in sorted(n for n in names if PROPERTY_FILES.search(n)):
        for line in read(name).decode(errors='replace').splitlines():
            if '=' not in line or line.lstrip().startswith('#'):
                continue
            key, value = (part.strip() for part in line.split('=', 1))
            if key in ('ro.debuggable', 'ro.adb.secure', 'ro.force.debuggable', 'ro.secure'):
                observed.setdefault(key, {})[name] = value
    errors = []

    def require(key, expected, where_required):
        found = observed.get(key, {})
        for name, value in found.items():
            if value != expected:
                errors.append(f'{key}={value} in {name} (expected {expected})')
        if where_required and where_required not in found:
            errors.append(f'Missing {key} in {where_required}')

    require('ro.debuggable', expected_debuggable, 'SYSTEM/build.prop')
    require('ro.adb.secure', '1', 'SYSTEM_EXT/etc/build.prop')
    require('ro.secure', '1', 'SYSTEM/build.prop')
    require('ro.force.debuggable', '0', None)
    if misc_info.get('avb_enable') != 'true':
        errors.append('AVB is not enabled (misc_info avb_enable)')
    if hardened and vbmeta_flags != 0:
        errors.append(f'release-preview root vbmeta flags must be 0, got {vbmeta_flags}')
    if errors:
        raise ValueError(f'{VARIANTS[hardened]} property gate failed: ' + '; '.join(errors))
    return {'variant': VARIANTS[hardened], 'releaseHardened': hardened,
            'properties': {key: dict(sorted(value.items())) for key, value in sorted(observed.items())},
            'avbEnabled': True, 'vbmetaFlags': vbmeta_flags}


def _candidates(root):
    git = root / '.git'
    if git.exists():
        import subprocess
        listed = subprocess.run(['git', 'ls-files', '-z'], cwd=root, capture_output=True, check=True).stdout
        paths = [p for p in listed.decode().split('\0') if p]
    else:
        paths = [p.relative_to(root).as_posix() for p in root.rglob('*') if p.is_file()]
    for relative in sorted(paths):
        parts = relative.split('/')
        if parts[0] in SKIPPED_TOP_LEVEL or 'node_modules' in parts or relative == SELF:
            continue
        name = parts[-1]
        if name not in SCANNED_NAMES and pathlib.PurePosixPath(name).suffix not in SCANNED_SUFFIXES:
            continue
        path = root / relative
        if path.is_symlink() or not path.is_file() or path.stat().st_size > MAX_SCANNED_BYTES:
            continue
        yield relative, path


def scan(root):
    """Return configuration lines that could leak an insecure or debuggable build."""
    root = pathlib.Path(root)
    violations = []
    allowed_seen = set()
    for relative, path in _candidates(root):
        try:
            text = path.read_text(encoding='utf-8')
        except UnicodeDecodeError:
            continue
        for number, line in enumerate(text.splitlines(), 1):
            stripped = line.strip()
            if ADB_INSECURE_ALLOWED.get(relative) == stripped:
                allowed_seen.add(relative)
                continue
            for label, pattern in LEAK_PATTERNS:
                if pattern.search(line):
                    violations.append(f'{relative}:{number}: {label}: {stripped}')
            if EMULATOR_PRODUCT in line and relative not in EMULATOR_PRODUCT_REFERENCES:
                violations.append(f'{relative}:{number}: references the emulator-only product {EMULATOR_PRODUCT}')
            if (re.search(r'\b(include|inherit-product)\b', line) and 'image/emulator/' in line
                    and not relative.startswith('image/emulator/')):
                violations.append(f'{relative}:{number}: pulls emulator configuration into another product')
    for relative in sorted(set(ADB_INSECURE_ALLOWED) - allowed_seen):
        if (root / relative).is_file():
            violations.append(f'{relative}: expected exactly {ADB_INSECURE_ALLOWED[relative]!r}')
    return violations


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    sub = parser.add_subparsers(dest='command', required=True)
    p = sub.add_parser('resolve', help=f'print true|false from {ENV} and run-input.json')
    p.add_argument('--run-input', type=pathlib.Path)
    p = sub.add_parser('apply-product', help='write the release block into the top product makefile')
    p.add_argument('makefile', type=pathlib.Path)
    p.add_argument('--hardened', required=True, choices=('true', 'false'))
    p = sub.add_parser('check-build-vars', help='gate get_build_var values after lunch')
    p.add_argument('--hardened', required=True, choices=('true', 'false'))
    p.add_argument('--var', action='append', default=[], metavar='NAME=VALUE')
    p.add_argument('--output', type=pathlib.Path)
    p = sub.add_parser('scan', help='reject WITH_ADB_INSECURE / debuggable leaks outside the emulator')
    p.add_argument('root', type=pathlib.Path, nargs='?', default=pathlib.Path(__file__).resolve().parents[1])
    args = parser.parse_args(argv)
    try:
        if args.command == 'resolve':
            run_input = None
            if args.run_input and args.run_input.is_file():
                run_input = json.loads(args.run_input.read_text())
            print('true' if resolve(os.environ.get(ENV), run_input) else 'false')
        elif args.command == 'apply-product':
            text = args.makefile.read_text()
            updated = apply_product(text, args.hardened == 'true')
            if updated != text:
                args.makefile.write_text(updated)
        elif args.command == 'check-build-vars':
            values = dict(item.split('=', 1) for item in args.var)
            report = check_build_vars(args.hardened == 'true', values)
            text = json.dumps(report, indent=2) + '\n'
            if args.output:
                args.output.write_text(text)
            print(text, end='')
        else:
            violations = scan(args.root)
            if violations:
                raise ValueError('Insecure/debuggable configuration outside the emulator product:\n  '
                                 + '\n  '.join(violations))
            print('No WITH_ADB_INSECURE or debuggable override outside ' + EMULATOR_PRODUCT)
    except ValueError as error:
        print(error, file=sys.stderr)
        return 1
    return 0


if __name__ == '__main__':
    sys.exit(main())
