"""Shared identity for the current image builder; historical runs stay separate.

Product identity (paths, Docker resources, pinned builder image) lives in
image/build-config.json and is sealed into every input snapshot. Machine resources
(CPU/memory quota, Ninja/Soong parallelism, R8 GC choice) live in
tooling/build-machines/<profile>.json, are chosen per host with TAKU_BUILD_MACHINE,
and are recorded per run in run-input.json. Changing a machine profile therefore
never changes a snapshot digest or the kernel cache key.
"""
import json
import os
import pathlib
import re

ROOT = pathlib.Path(__file__).resolve().parents[1]
MACHINES = ROOT / 'tooling/build-machines'
MACHINE_KEYS = ('cpuQuota', 'memoryGiB', 'memoryAndSwapGiB', 'ninjaJobs',
                'soongGoMemoryLimitGiB', 'soongGoMaxProcs', 'r8SerialGc')
PRODUCT_CONFIG = json.loads((ROOT / 'image/build-config.json').read_text())
SOURCE_LOCK = json.loads((ROOT / 'image/source-lock.json').read_text())


def _positive_int(config, key):
    if type(config.get(key)) is not int or config[key] <= 0:
        raise ValueError('Expected a positive integer for ' + key)


def validate_go_runtime(config):
    for key in ('soongGoMemoryLimitGiB', 'soongGoMaxProcs'):
        _positive_int(config, key)
    if config['soongGoMemoryLimitGiB'] >= config['memoryGiB']:
        raise ValueError('Soong Go memory limit must leave room within container memory')
    if config['soongGoMaxProcs'] > config['cpuQuota']:
        raise ValueError('Soong Go parallelism must not exceed the container CPU quota')


def validate_machine(machine):
    if machine.get('schema') != 'taku.build-machine/1':
        raise ValueError('Unsupported build machine profile schema')
    unknown = set(machine) - set(MACHINE_KEYS) - {'schema', 'description'}
    if unknown:
        raise ValueError('Unknown build machine keys: ' + ', '.join(sorted(unknown)))
    for key in ('cpuQuota', 'memoryGiB', 'memoryAndSwapGiB', 'ninjaJobs'):
        _positive_int(machine, key)
    if machine['memoryAndSwapGiB'] < machine['memoryGiB']:
        raise ValueError('Memory plus swap must not be below the container memory limit')
    if machine['ninjaJobs'] > machine['cpuQuota']:
        raise ValueError('Ninja jobs must not exceed the container CPU quota')
    if type(machine.get('r8SerialGc')) is not bool:
        raise ValueError('Expected a boolean for r8SerialGc')
    validate_go_runtime(machine)
    return machine


def load_machine(name=None):
    name = name or os.environ.get('TAKU_BUILD_MACHINE') or PRODUCT_CONFIG.get('defaultMachineProfile')
    if not isinstance(name, str) or not re.fullmatch(r'[a-z0-9][a-z0-9-]*', name):
        raise ValueError('Invalid build machine profile name')
    path = MACHINES / (name + '.json')
    if not path.is_file():
        raise ValueError('Unknown build machine profile: ' + name)
    return name, validate_machine(json.loads(path.read_text()))


if PRODUCT_CONFIG.get('schema') != 'taku.image-builder/2':
    raise ValueError('Unsupported image builder config schema')
_coupled = sorted(set(PRODUCT_CONFIG) & set(MACHINE_KEYS))
if _coupled:
    raise ValueError('Machine resources belong in tooling/build-machines, not build-config.json: '
                     + ', '.join(_coupled))
MACHINE, MACHINE_CONFIG = load_machine()
# Merged view kept for existing callers (CONFIG['cpuQuota'], CONFIG['reportPort'], ...).
CONFIG = {**PRODUCT_CONFIG, **{key: MACHINE_CONFIG[key] for key in MACHINE_KEYS}, 'machineProfile': MACHINE}


def project_path(key, prefix):
    path = pathlib.PurePosixPath(CONFIG[key])
    if path.is_absolute() or '..' in path.parts or path.parts[0] != prefix:
        raise ValueError('Invalid builder path: ' + key)
    return ROOT / path


OUT = project_path('outputDirectory', 'out')
REPORT = project_path('statusReport', 'docs')
NAME = CONFIG['container']
VOLUME = CONFIG['sourceVolume']
REFERENCE = CONFIG['referenceVolume']
PREVIOUS = CONFIG['previousSourceVolume']
IMAGE = os.environ.get('TAKU_BUILDER_IMAGE', CONFIG['builderImage'])
for value in (NAME, VOLUME, REFERENCE, PREVIOUS):
    if not re.fullmatch(r'[a-zA-Z0-9][a-zA-Z0-9_.-]*', value):
        raise ValueError('Invalid Docker resource name')
if VOLUME in (REFERENCE, PREVIOUS) or REFERENCE == PREVIOUS:
    raise ValueError('Build volume must differ from the read-only reference')
if not re.fullmatch(r'sha256:[a-f0-9]{64}', IMAGE):
    raise ValueError('Builder image must be pinned by digest')
