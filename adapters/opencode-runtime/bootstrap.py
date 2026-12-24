#!/usr/bin/env python3
"""Stage the locked OpenCode ARM64 runtime for a development phone, without touching the device."""
import argparse
import fcntl
import json
from pathlib import Path
import runpy
import stat
import tempfile


HERE = Path(__file__).resolve().parent
DOWNLOADS = HERE / 'downloads'
LOCK = json.loads((HERE / 'runtime.lock.json').read_text())
# Keep archive verification and PT_INTERP handling identical to the ROM preparation scripts.
FETCH = runpy.run_path(str(HERE.parents[1] / 'scripts/prepare-image-assets.py'))
ELF = runpy.run_path(str(HERE.parent / 'multi-runtime/prepare-rom.py'))


def package_for(item, offline):
    name = Path(item['url']).name
    if offline:
        package = DOWNLOADS / name
        if not FETCH['verified'](package, item):
            raise ValueError(f'Missing or corrupt offline package: {name}')
        return package
    return FETCH['fetch_asset'](DOWNLOADS, {**item, 'path': name})


def verify(stage):
    if stage.is_symlink() or not stage.is_dir():
        raise ValueError(f'Expected a staged runtime directory at {stage}')
    expected = {'lib', *LOCK['symlinks'], *(item['path'] for item in LOCK['assets'])}
    actual = {p.relative_to(stage).as_posix() for p in stage.rglob('*')}
    if actual != expected or (stage / 'lib').is_symlink():
        raise ValueError(f'Unexpected OpenCode runtime layout in {stage}')
    for item in LOCK['assets']:
        path = stage / item['path']
        if (path.is_symlink() or not path.is_file()
                or stat.S_IMODE(path.stat().st_mode) != int(item['mode'], 8)
                or ELF['sha256'](path) != item['stagedSha256']):
            raise ValueError(f'Invalid staged runtime file: {path}')
    for relative, target in LOCK['symlinks'].items():
        link = stage / relative
        if not link.is_symlink() or str(link.readlink()) != target or not link.is_file():
            raise ValueError(f'Invalid runtime link: {link}')


def build(offline):
    dest = DOWNLOADS / 'stage'
    DOWNLOADS.mkdir(exist_ok=True)
    with (DOWNLOADS / '.stage.lock').open('a') as lock, tempfile.TemporaryDirectory(dir=DOWNLOADS) as tmp:
        fcntl.flock(lock, fcntl.LOCK_EX)
        stage = Path(tmp) / 'stage'
        (stage / 'lib').mkdir(parents=True)
        for item in LOCK['assets']:
            path = stage / item['path']
            ELF['extract_member'](package_for(item, offline), item['member'], path)
            if ELF['elf_machine'](path) != 183:
                raise ValueError(f'Expected an AArch64 ELF: {path}')
            if item['path'] == 'opencode':
                ELF['set_node_interpreter'](path, LOCK['interpreter'])
            path.chmod(int(item['mode'], 8))
        for relative, target in LOCK['symlinks'].items():
            (stage / relative).symlink_to(target)
        verify(stage)

        # Keep the last verified stage in place until all inputs and outputs pass.
        previous = Path(tmp) / 'previous'
        if dest.is_symlink() or dest.exists():
            dest.rename(previous)
        try:
            stage.rename(dest)
        except OSError:
            if previous.is_symlink() or previous.exists():
                previous.rename(dest)
            raise


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument('--offline', action='store_true', help='Use only verified archives in downloads/')
    mode.add_argument('--verify', action='store_true', help='Check downloads/stage without rebuilding')
    args = parser.parse_args()
    try:
        if args.verify:
            verify(DOWNLOADS / 'stage')
        else:
            build(args.offline)
    except (ValueError, OSError) as error:
        raise SystemExit(str(error)) from error
    print(f"Verified OpenCode {LOCK['version']} (ARM64 musl) in {DOWNLOADS / 'stage'}")


if __name__ == '__main__':
    main()
