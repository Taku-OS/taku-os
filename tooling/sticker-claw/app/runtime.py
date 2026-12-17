"""Package only the pinned REA arm64 Node executable and dependent shared libraries."""
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import zipfile

ROOT = Path(__file__).resolve().parents[3]
CONF = dict(line.split('=', 1) for line in
            (ROOT/'system/plugins/rea-pack.conf').read_text().splitlines()
            if line.startswith('REA_PACK_'))
APK, OUT = map(Path, sys.argv[1:])
PROVIDED = os.getenv('CLAW_NODEKIT')
SOURCES = json.loads((Path(__file__).parent/'node-arm64.json').read_text())


def fetch():
    archive = OUT/'rea-android-arm64-v5.zip'
    if not archive.exists():
        subprocess.run(['curl', '--proto', '=https', '--proto-redir', '=https',
                        '--retry', '3', '-fLSs', CONF['REA_PACK_URL'],
                        '-o', str(archive)+'.part'], check=True)
        Path(str(archive)+'.part').rename(archive)
    return zipfile.ZipFile(archive)


def main():
    source = None if PROVIDED else fetch()
    try:
        with zipfile.ZipFile(APK, 'a', zipfile.ZIP_DEFLATED, compresslevel=1) as apk:
            for entry in SOURCES.values():
                target = 'lib/arm64-v8a/'+entry['binary']
                data = ((Path(PROVIDED)/target).read_bytes() if PROVIDED
                        else source.read(entry['source']))
                if hashlib.sha256(data).hexdigest() != entry['sha256']:
                    raise ValueError('Unverified native binary: '+entry['binary'])
                apk.writestr(target, data)
    finally:
        if source:
            source.close()


if __name__ == '__main__':
    main()
