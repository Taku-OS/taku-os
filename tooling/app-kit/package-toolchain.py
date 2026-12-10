#!/usr/bin/env python3
"""Reproduce the locked device archive from a clean directory of prepared inputs."""
import argparse
import gzip
import hashlib
import json
import os
from pathlib import Path
import re
import tarfile
import tempfile
import zipfile

KIT = Path(__file__).resolve().parent
JAVA = {'ecj.jar', 'd8.dex', 'android.jar', 'android.classes.jar', 'apksigner.dex'}
NATIVE = {'native/aapt', 'native/aapt2', 'native/zipalign'}
SIGNING = ('.pk8', '.pem', '.jks', '.keystore', '.p12', '.pfx', '.key', '.crt', '.cer',
           '.bks', '.der', '.rsa', '.dsa', '.ec')
SHA = re.compile(r'[0-9a-f]{64}')


def digest(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def validate_lock(lock):
    if lock['schema'] != 'taku.app-kit-toolchain/1' or lock['abi'] != 'arm64-v8a':
        raise ValueError('Unsupported toolchain schema or ABI')
    files = lock['files']
    paths = [item['path'] for item in files]
    if paths != sorted(set(paths)) or not (JAVA | NATIVE) <= set(paths):
        raise ValueError('Expected a sorted inventory with all required tools')
    for item in files:
        name = item['path']
        if name not in JAVA | NATIVE and not re.fullmatch(
                r'native/lib/lib[A-Za-z0-9_+.-]+\.so(?:\.[0-9]+)*|notices/[A-Za-z0-9_+.-]+\.txt', name):
            raise ValueError(f'Unexpected toolchain path: {name}')
        if not item['sources'] or any(s not in lock['sources'] for s in item['sources']):
            raise ValueError(f'Missing provenance: {name}')
    for item in [*files, lock['archive']]:
        if not SHA.fullmatch(item['sha256']) or type(item['bytes']) is not int or item['bytes'] <= 0:
            raise ValueError('Invalid size or SHA-256')
    release = lock['archive']['githubRelease']
    if (release['repo'] != 'Taku-OS/taku-os' or not re.fullmatch(r'app-kit-toolchain-v[0-9.]+', release['tag'])
            or release['asset'] != f"taku-{release['tag']}-arm64-v8a.tar.gz"):
        raise ValueError('Expected a versioned GitHub release asset')
    if release['assetId'] is not None and (type(release['assetId']) is not int or release['assetId'] <= 0):
        raise ValueError('Invalid GitHub release asset ID')


def device_lock(lock):
    """Only checksums and the immutable download endpoint are needed on the phone."""
    archive = lock['archive']
    release = archive['githubRelease']
    url = (f"https://api.github.com/repos/{release['repo']}/releases/assets/{release['assetId']}"
           if release['assetId'] else '-')
    header = f"{archive['sha256']} {archive['bytes']} {lock['abi']} {url}\n"
    return header + ''.join(f"{f['sha256']}  {f['path']}\n" for f in lock['files'])


def check_inputs(root, files):
    if root.is_symlink() or not root.is_dir():
        raise ValueError('Expected a clean source directory')
    expected = {item['path'] for item in files}
    for path in root.rglob('*'):
        name = path.relative_to(root).as_posix()
        if path.name.lower().endswith(SIGNING):
            raise ValueError(f'Signing material is forbidden: {name}')
        if path.is_symlink() or not (path.is_dir() or (path.is_file() and name in expected)):
            raise ValueError(f'Unexpected input: {name}')
    for item in files:
        path = root / item['path']
        if not path.is_file() or path.stat().st_size != item['bytes'] or digest(path) != item['sha256']:
            raise ValueError(f"Size or SHA-256 mismatch: {item['path']}")
        if item['path'] in JAVA:
            with zipfile.ZipFile(path) as jar:
                if any(name.lower().endswith(SIGNING) for name in jar.namelist()):
                    raise ValueError(f'Signing material inside {path.name}')


def write_archive(root, destination, files):
    with destination.open('wb') as raw, gzip.GzipFile(filename='', fileobj=raw, mode='wb',
                                                      mtime=0, compresslevel=9) as gz:
        with tarfile.open(fileobj=gz, mode='w|', format=tarfile.USTAR_FORMAT) as tar:
            for item in files:
                info = tarfile.TarInfo(item['path'])
                info.size = item['bytes']
                info.mode = 0o755 if info.name in NATIVE else 0o644
                with (root / info.name).open('rb') as content:
                    tar.addfile(info, content)


def package(root, output, lock):
    check_inputs(root, lock['files'])
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(dir=output.parent, delete=False) as tmp:
        temporary = Path(tmp.name)
    try:
        write_archive(root, temporary, lock['files'])
        if temporary.stat().st_size != lock['archive']['bytes'] or digest(temporary) != lock['archive']['sha256']:
            raise ValueError('Archive differs from the lock; keeping the existing output')
        os.replace(temporary, output)
    finally:
        temporary.unlink(missing_ok=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--source', type=Path, help='clean tree with the layout in toolchain.lock.json')
    parser.add_argument('--output', type=Path)
    parser.add_argument('--print-device-lock', action='store_true')
    args = parser.parse_args()
    lock = json.loads((KIT / 'toolchain.lock.json').read_text())
    validate_lock(lock)
    if args.print_device_lock and not (args.source or args.output):
        print(device_lock(lock), end='')
    elif args.source and args.output and not args.print_device_lock:
        package(args.source, args.output, lock)
        print(f"{lock['archive']['sha256']}  {args.output}")
    else:
        parser.error('use --source DIR --output FILE or --print-device-lock')


if __name__ == '__main__':
    try:
        main()
    except (ValueError, OSError, zipfile.BadZipFile) as error:
        raise SystemExit(str(error))
