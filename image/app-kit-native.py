"""Stage only locked native compilers, libraries and notices for the read-only image."""
import hashlib
import json
import os
from pathlib import Path
import runpy
import tarfile
import tempfile


def stage(root, destination, archive=None, *, arch='arm64', cache_roots=()):
    if arch == 'x86_64':
        return []
    if arch != 'arm64':
        raise ValueError(f'Unsupported App Kit architecture: {arch}')
    root = Path(root)
    lock = json.loads((root / 'tooling/app-kit/toolchain.lock.json').read_text())
    override = archive or os.environ.get('TAKU_APP_KIT_ARCHIVE')
    if override:
        archive = Path(override)
    else:
        fetch = runpy.run_path(str(root / 'scripts/prepare-image-assets.py'))['fetch_app_kit_archive']
        archive = fetch(root, lock['archive'], cache_roots)
    result = []
    with archive.open('rb') as source:
        if (os.fstat(source.fileno()).st_size != lock['archive']['bytes']
                or hashlib.file_digest(source, 'sha256').hexdigest() != lock['archive']['sha256']):
            raise ValueError('App-kit archive digest mismatch')
        source.seek(0)
        with tarfile.open(fileobj=source, mode='r:gz') as tar:
            for item in lock['files']:
                name = item['path']
                if not name.startswith(('native/', 'notices/')):
                    continue
                member = tar.getmember(name)
                if not member.isfile() or member.size != item['bytes']:
                    raise ValueError(f'Invalid app-kit member: {name}')
                data = tar.extractfile(member).read()
                if hashlib.sha256(data).hexdigest() != item['sha256']:
                    raise ValueError(f'Invalid app-kit bytes: {name}')
                rel = 'system/localapp-installer/prebuilt/' + name
                output = Path(destination) / rel
                output.parent.mkdir(parents=True, exist_ok=True)
                with tempfile.NamedTemporaryFile(dir=output.parent, delete=False) as temp:
                    temporary = Path(temp.name)
                    try:
                        temp.write(data)
                        temp.flush()
                        temporary.chmod(0o644)
                        temporary.replace(output)
                    finally:
                        temporary.unlink(missing_ok=True)
                result.append(rel)
    return result
