"""Exercise the boot migrator against real Linux file descriptors and inodes."""
import os
from pathlib import Path
import stat
import subprocess
import tempfile

SOURCE = Path(__file__).resolve().parents[1] / 'display-lock.c'
with tempfile.TemporaryDirectory(prefix='taku-display-migration-') as directory:
    root = Path(directory)
    display = root / 'display'
    screens = display / 'screens'
    named = screens / 'maps'
    named.mkdir(parents=True)
    sentinel_dir = root / 'outside'
    sentinel_dir.mkdir(mode=0o700)
    sentinel = sentinel_dir / 'lock'
    sentinel.write_text('unchanged')
    sentinel.chmod(0o600)
    linked_slot = screens / 'linked'
    linked_slot.symlink_to(sentinel_dir, target_is_directory=True)
    linked_lock = display / 'host.lock'
    linked_lock.symlink_to(sentinel)
    locks = [display / 'lifecycle.lock', named / 'lifecycle.lock', named / 'host.lock']
    inodes = {}
    for lock in locks:
        lock.write_text('existing lock')
        lock.chmod(0o600)
        inodes[lock] = lock.stat().st_ino
    for folder in (display, screens, named):
        folder.chmod(0o700)

    executable = root / 'migrate'
    # Root CI/container runs also verify that ownership changes in place.
    uid = 1000 if os.getuid() == 0 else os.getuid()
    gid = 2000 if os.getuid() == 0 else os.getgid()
    subprocess.run(['cc', '-Wall', '-Wextra', '-Werror', '-DDISPLAY_MIGRATION',
                    f'-DDISPLAY_ROOT="{display}"', f'-DDISPLAY_UID={uid}', f'-DDISPLAY_GID={gid}',
                    str(SOURCE), '-o', str(executable)], check=True)

    def migrate():
        # Match init's primary group when running with root privileges.
        return subprocess.run([str(executable)], group=gid, capture_output=True, text=True)

    result = migrate()
    assert result.returncode == 1 and 'host.lock' in result.stderr and 'linked' in result.stderr, result
    assert sentinel.read_text() == 'unchanged'
    assert stat.S_IMODE(sentinel.stat().st_mode) == 0o600
    assert stat.S_IMODE(sentinel_dir.stat().st_mode) == 0o700
    assert linked_slot.is_symlink() and linked_lock.is_symlink()
    linked_slot.unlink()
    linked_lock.unlink()
    result = migrate()
    assert result.returncode == 0, result
    for folder in (display, screens, named):
        st = folder.stat()
        assert stat.S_IMODE(st.st_mode) == 0o3770 and (st.st_uid, st.st_gid) == (uid, gid), folder
    for lock, inode in inodes.items():
        st = lock.stat()
        assert st.st_ino == inode and lock.read_text() == 'existing lock', lock
        assert stat.S_IMODE(st.st_mode) == 0o660 and (st.st_uid, st.st_gid) == (uid, gid), lock
    assert not linked_lock.exists()

print('Display migration: default and named modes, ownership, inode retention and symlink rejection passed')
