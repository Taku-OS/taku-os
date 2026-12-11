"""Unpack the installed Codex executables from their locked release archives.

Shared by device images (scripts/prepare-image-assets.py) and sealed emulator
inputs (image/emulator/prepare-input.py), so both install the same bytes.
"""
import hashlib
import tarfile
from pathlib import Path

DIRECTORY = 'adapters/codex-runtime/downloads/'
# (locked archive, member inside it, installed file name used by Android.bp)
EXECUTABLES = (
    ('codex.tar.gz', 'codex-aarch64-unknown-linux-musl', 'codex-aarch64-unknown-linux-musl'),
    ('code-mode-host.tar.gz', 'codex-code-mode-host-aarch64-unknown-linux-musl', 'codex-code-mode-host'),
)


def sha256(path):
    digest = hashlib.sha256()
    with Path(path).open('rb') as source:
        while chunk := source.read(1024 * 1024):
            digest.update(chunk)
    return digest.hexdigest()


def extract(archive_path, member_name, dest_path, expected_sha=None):
    """Write the archive's single regular `member_name` to `dest_path` with mode 0755.

    Links, duplicate members and a digest other than `expected_sha` are refused before
    anything is written. Returns True when `dest_path` changed.
    """
    with tarfile.open(archive_path, 'r:gz') as archive:
        matches = [m for m in archive.getmembers() if m.name == member_name]
        if len(matches) != 1 or not matches[0].isfile():
            raise ValueError('Expected one regular runtime executable: ' + member_name)
        raw = archive.extractfile(matches[0]).read()
    actual = hashlib.sha256(raw).hexdigest()
    if expected_sha and actual != expected_sha:
        raise ValueError(f'Runtime executable differs from lock: {member_name} ({actual} != {expected_sha})')
    dest_path = Path(dest_path)
    if (dest_path.is_file() and not dest_path.is_symlink() and dest_path.stat().st_size == len(raw)
            and sha256(dest_path) == actual):
        dest_path.chmod(0o755)
        return False
    dest_path.parent.mkdir(parents=True, exist_ok=True)
    temporary = dest_path.with_name(dest_path.name + '.tmp')
    temporary.write_bytes(raw)
    temporary.chmod(0o755)
    temporary.replace(dest_path)
    return True


def stage(root, assets):
    """Unpack every installed executable under `root` from archives matching the lock entries."""
    root = Path(root)
    changed = []
    for archive_name, member_name, output_name in EXECUTABLES:
        name = DIRECTORY + archive_name
        item = next((a for a in assets if a['path'] == name), None)
        if item is None:
            raise ValueError('Runtime archive is not locked: ' + name)
        if sha256(root / name) != item['sha256']:
            raise ValueError('Runtime archive differs from lock: ' + name)
        if extract(root / name, member_name, root / DIRECTORY / output_name, item.get('executableSha256')):
            changed.append(DIRECTORY + output_name)
    return changed
