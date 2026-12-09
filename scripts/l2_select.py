#!/usr/bin/env python3
"""Export only the files one Soong/Make module rebuilt, for L2 差量 sync.

Runs inside the builder container after `m MODULE`. It reads the product's
module-info.json, expands each installed APK/JAR with its dexpreopt siblings
(oat/<arch>/<stem>.{odex,vdex,art}), keeps the files whose mtime is not older than
the pre-build marker, and copies them into EXPORT preserving the product-relative
layout that `adb sync` expects. Nothing outside the module's install set is copied,
so the full ANDROID_PRODUCT_OUT never leaves the builder.

Files listed by the previous export of the same module are carried into the new
export (copied again from the current product output). A rerun after a failed or
interrupted delivery therefore still exports them even when `m` rebuilt nothing;
when every sha256 already matches the device, the host skips remount and sync but
still restarts the module's process.

A leftover l2-manifest.json.tmp means an earlier export stopped while replacing its
manifest. It is dropped only when the manifest in place is an incomplete one of the same
module that already lists every path the leftover lists; otherwise (for example an
incomplete manifest left by an older run) the leftover may be the only record of the
selection, so the export stops and says how to recover.

Usage: l2_select.py MODULE MARKER PRODUCT_OUT EXPORT [--build-seconds N]
"""
import argparse
import hashlib
import json
import shutil
import sys
from pathlib import Path, PurePosixPath

DEXPREOPT_SUFFIXES = ('.odex', '.vdex', '.art')
SYNC_PARTITIONS = ('system', 'system_ext', 'product', 'vendor', 'odm')


def sha256(path):
    digest = hashlib.sha256()
    with open(path, 'rb') as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b''):
            digest.update(block)
    return digest.hexdigest()


def product_relative(installed, product_out):
    """Map module-info's '<product_out>/<partition>/...' path to a product-relative one."""
    try:
        relative = PurePosixPath(installed).relative_to(PurePosixPath(product_out.as_posix()))
    except ValueError:
        raise ValueError('Installed path is outside the product output: ' + installed) from None
    if not relative.parts or '..' in relative.parts:
        raise ValueError('Unsafe installed path: ' + installed)
    if relative.parts[0] not in SYNC_PARTITIONS:
        raise ValueError('L2 sync only covers ' + ', '.join(SYNC_PARTITIONS) + ': ' + installed)
    return relative


def candidates(module, product_out):
    info = json.loads((product_out / 'module-info.json').read_text())
    if module not in info:
        raise ValueError('Module is absent from module-info.json: ' + module)
    installed = info[module].get('installed') or []
    if not installed:
        raise ValueError('Module installs no files: ' + module)
    found = set()
    for entry in installed:
        relative = product_relative(entry, product_out)
        found.add(relative)
        if relative.suffix in ('.apk', '.jar'):
            oat = product_out / relative.parent / 'oat'
            if oat.is_dir():
                for arch in sorted(p for p in oat.iterdir() if p.is_dir()):
                    for suffix in DEXPREOPT_SUFFIXES:
                        sibling = arch / (relative.stem + suffix)
                        if sibling.is_file():
                            found.add(PurePosixPath(sibling.relative_to(product_out).as_posix()))
    return sorted(found)


def changed(paths, product_out, marker):
    since = marker.stat().st_mtime
    result = []
    for relative in paths:
        source = product_out / relative
        if source.is_file() and not source.is_symlink() and source.stat().st_mtime >= since:
            result.append(relative)
    return result


def carried(module, target, paths, product_out):
    """Paths of this module's previous export that the current product output still installs."""
    manifest = target / 'l2-manifest.json'
    if not manifest.exists():
        return []
    try:
        previous = json.loads(manifest.read_text())
        if previous.get('schema') != 'taku.l2-export/1':
            raise ValueError
        previous_paths = {PurePosixPath(item['path']) for item in previous['files']}
    except (ValueError, TypeError, KeyError, AttributeError):
        # Clearing would silently drop a possibly undelivered export.
        raise ValueError('Previous export manifest is unreadable: %s; inspect it before clearing '
                         '--export-dir' % manifest) from None
    if previous.get('module') != module:
        return []
    return [path for path in paths if path in previous_paths
            and (product_out / path).is_file() and not (product_out / path).is_symlink()]


def superseded(module, target):
    """True when l2-manifest.json is this module's incomplete manifest and already lists every
    path of the leftover l2-manifest.json.tmp, so dropping the leftover loses no selection."""
    pending = target / 'l2-manifest.json.tmp'
    if pending.is_symlink():
        return False
    try:
        manifest = json.loads((target / 'l2-manifest.json').read_text())
        leftover = json.loads(pending.read_text())
        listed = {item['path'] for item in manifest['files']}
        unlisted = {item['path'] for item in leftover['files']} - listed
    except (OSError, ValueError, TypeError, KeyError, AttributeError):
        return False
    return (manifest.get('schema') == 'taku.l2-export/1' and manifest.get('module') == module
            and manifest.get('complete') is False and leftover.get('module') == module and not unlisted)


def export(module, marker, product_out, target, build_seconds=None):
    product_out, target, marker = Path(product_out), Path(target), Path(marker)
    paths = candidates(module, product_out)
    fresh = changed(paths, product_out, marker)
    target.mkdir(parents=True, exist_ok=True)
    pending = target / 'l2-manifest.json.tmp'
    if (pending.exists() or pending.is_symlink()) and not superseded(module, target):
        # It may hold the only record of an undelivered selection; never delete or ignore it.
        raise ValueError(
            f'Interrupted export: {pending} was not moved into place. If it is valid JSON, '
            f'run `mv {pending} {target / "l2-manifest.json"}` on the builder and rerun to deliver '
            f'its files; otherwise remove {target} and rebuild the module so `m` rewrites it.')
    managed = set(SYNC_PARTITIONS) | {'l2-manifest.json', 'l2-manifest.json.tmp'}
    unmanaged = sorted(child.name for child in target.iterdir() if child.name not in managed)
    if unmanaged:
        # Never delete unknown files in a host directory; fetch() mirrors this tree exactly.
        raise ValueError('Export directory holds files L2 does not manage: ' + ', '.join(unmanaged)
                         + '; use an empty dedicated --export-dir')
    kept = [path for path in carried(module, target, paths, product_out) if path not in fresh]
    selected = sorted(set(fresh) | set(kept))
    # Record the full selection before clearing or copying: if the export is interrupted, the
    # next run carries every path from this incomplete manifest, and fetch refuses to sync it.
    write_manifest(target, {'schema': 'taku.l2-export/1', 'module': module, 'complete': False,
                            'files': [{'path': path.as_posix()} for path in selected]})
    for child in target.iterdir():
        if child.name == 'l2-manifest.json':
            continue
        shutil.rmtree(child) if child.is_dir() and not child.is_symlink() else child.unlink()
    files = []
    for relative in selected:
        source, destination = product_out / relative, target / relative
        destination.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(source, destination)
        files.append({'path': relative.as_posix(), 'bytes': destination.stat().st_size,
                      'sha256': sha256(destination)})
    manifest = {'schema': 'taku.l2-export/1', 'module': module, 'complete': True, 'files': files,
                'carried': [path.as_posix() for path in kept], 'buildSeconds': build_seconds}
    write_manifest(target, manifest)
    return manifest


def write_manifest(target, manifest):
    """Replace l2-manifest.json atomically, so a crash never leaves a torn manifest."""
    temporary = target / 'l2-manifest.json.tmp'
    temporary.write_text(json.dumps(manifest, indent=2) + '\n')
    temporary.replace(target / 'l2-manifest.json')


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('module')
    parser.add_argument('marker', type=Path)
    parser.add_argument('product_out', type=Path)
    parser.add_argument('export', type=Path)
    parser.add_argument('--build-seconds', type=float)
    args = parser.parse_args(argv)
    manifest = export(args.module, args.marker, args.product_out, args.export, args.build_seconds)
    total = sum(item['bytes'] for item in manifest['files'])
    print(f"L2 export {args.module}: {len(manifest['files'])} file(s) "
          f"({len(manifest['carried'])} carried from the previous export), {total} bytes")
    for item in manifest['files']:
        print('  ' + item['path'])


if __name__ == '__main__':
    try:
        main()
    except (OSError, ValueError) as error:
        sys.exit(str(error))
