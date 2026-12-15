#!/usr/bin/env python3
"""Leave Pixel vendor packages that cannot run on Taku out of the tokay product.

MoseyApp (com.google.android.mosey, "Quick Share extension") comes from the tokay vendor blobs.
It needs Google's certified-Pixel allowlist in Play services' Nearby module; on this build that
module refuses it (registerSharingProvider, unsuspend) and the app crash-loops in the foreground
on Android 17. Its system daemon, init file and permission files stay: mosey_server is disabled
and only started on request, and permission entries for an absent package are ignored.
"""
import argparse
import json
from pathlib import Path

TARGET = Path('vendor/google/tokay/tokay-vendor.mk')
EXCLUDED = ('MoseyApp',)
REPORT_NAME = 'vendor-exclusions.json'


def exclude(text):
    """Remove each excluded package from the middle of a PRODUCT_PACKAGES list; return (text, removed)."""
    lines = text.splitlines(keepends=True)
    kept, removed = [], []
    for line in lines:
        name = line.strip()
        if name.endswith('\\') and name[:-1].strip() in EXCLUDED:
            removed.append(name[:-1].strip())
            continue
        if name in EXCLUDED:
            # The last entry of a list has no continuation; removing it would join the next line.
            raise ValueError('Unexpected position of %s in %s' % (name, TARGET))
        kept.append(line)
    return ''.join(kept), removed


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--source-root', required=True, type=Path)
    parser.add_argument('--results-dir', required=True, type=Path)
    parser.add_argument('--verify-only', action='store_true', help='Fail if exclusions are not already applied; do not modify files.')
    args = parser.parse_args()
    path = args.source_root / TARGET
    if not path.is_file():
        raise SystemExit('Missing vendor makefile: %s' % TARGET)
    text = path.read_text(encoding='utf-8')
    patched, removed = exclude(text)
    if args.verify_only:
        if patched != text:
            raise SystemExit('Vendor exclusions not applied: %s' % ', '.join(removed))
    for name in EXCLUDED:
        if ('    %s \\' % name) in patched or ('    %s\n' % name) in patched:
            raise SystemExit('%s is still in %s' % (name, TARGET))
    if args.verify_only:
        return
    if patched != text:
        path.write_text(patched, encoding='utf-8')
    args.results_dir.mkdir(parents=True, exist_ok=True)
    (args.results_dir / REPORT_NAME).write_text(json.dumps(
        {'target': str(TARGET), 'excluded': list(EXCLUDED), 'removedNow': removed}, indent=2) + '\n', encoding='utf-8')


if __name__ == '__main__':
    main()
