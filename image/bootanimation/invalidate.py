# SPDX-License-Identifier: Apache-2.0
"""Invalidate stale boot-animation intermediates before an incremental image build."""
import argparse
from pathlib import Path


def invalidate(source_root):
    root = Path(source_root)
    expected = (root / 'vendor/taku/image/bootanimation/bootanimation.zip').read_bytes()
    intermediates = (root / 'out').resolve() / 'soong/.intermediates/vendor/lineage/bootanimation'
    stale = []
    # The pinned Lineage genrule copies the configured ZIP by path without a
    # declared input dependency. This also leaves its prebuilt_media copy stale.
    for name in ('gen-bootanimation.zip', 'bootanimation.zip'):
        module = intermediates / name
        if module.resolve() != module:
            raise ValueError(f'Unexpected boot animation intermediate symlink: {module}')
        for path in sorted(module.rglob('bootanimation.zip')):
            if path.resolve() != path or not path.is_file():
                raise ValueError(f'Unexpected boot animation intermediate: {path}')
            if path.read_bytes() != expected:
                stale.append(path)
    for path in stale:
        path.unlink()
    return stale


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--source-root', type=Path, required=True)
    args = parser.parse_args()
    for path in invalidate(args.source_root):
        print(f'Invalidated stale boot animation: {path}')
