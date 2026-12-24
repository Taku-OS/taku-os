#!/usr/bin/env python3
"""Host tests for the musl compatibility shim (adapters/multi-runtime/android-compat.c)."""
import errno
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
SHIM = ROOT / 'adapters/multi-runtime/android-compat.c'
HARNESS = ROOT / 'tests/fixtures/android-compat-host.c'
CFLAGS = ['-std=c11', '-Wall', '-Wextra', '-Werror']
# The shim includes no headers and its logic is portable, so any 64-bit host can run it.
SHIM_FLAGS = ['-D__aarch64__=1', '-Dlink=shim_link', '-Dexecve=shim_execve', '-Dsyscall=shim_syscall',
              '-Ddlsym=host_dlsym', '-D__errno_location=host_errno_location']
LINUX_ENOSYS = 38

NEW_STAGE = 'session.v4.jsonl.zstd.0123456789ab.tmp'
MIGRATION_STAGE = 'session.migration.0123456789abcdef.jsonl.zstd.tmp'
LOG = 'session.v4.jsonl.zstd'
PUBLICATIONS = (
    (NEW_STAGE, LOG),
    ('session.v4.jsonl.0123456789ab.tmp', 'session.v4.jsonl'),
    (MIGRATION_STAGE, LOG),
    ('session.migration.0123456789abcdef.jsonl.tmp', 'session.v12.jsonl'),
)


class AndroidCompatTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cc = shutil.which('cc') or shutil.which('clang') or shutil.which('gcc')
        if not cc:
            raise unittest.SkipTest('No host C compiler available')
        build = tempfile.TemporaryDirectory()
        cls.addClassCleanup(build.cleanup)
        shim = Path(build.name) / 'shim.o'
        cls.binary = Path(build.name) / 'android-compat-host'
        subprocess.run([cc, *CFLAGS, *SHIM_FLAGS, '-c', str(SHIM), '-o', str(shim)], check=True)
        subprocess.run([cc, *CFLAGS, str(HARNESS), str(shim), '-o', str(cls.binary)], check=True)

    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)

    def run_host(self, *args):
        output = subprocess.run([str(self.binary), *map(str, args)], check=True,
                                capture_output=True, text=True).stdout
        return tuple(map(int, output.split()))

    def test_opencode_child_reenters_verified_loader(self):
        for path, token, port, expected in (
            ('/system_ext/bin/ld-musl', 'yes', '0', 1),
            ('/system/system_ext/bin/ld-musl', 'yes', '0', 1),
            ('/system_ext/bin/ld-musl', 'no', '0', 0),
            ('/system_ext/bin/ld-musl', 'yes', '80', 0),
            ('/other/ld-musl', 'yes', '0', 0),
        ):
            self.assertEqual(self.run_host('exec', path, token, port)[0], expected)

    def link(self, stage, log, denied=0):
        """Return (result, errno, link calls, renameat2 calls). None passes a null pointer."""
        return self.run_host(denied, *('NULL' if path is None else path for path in (stage, log)))

    def test_denied_dsh_publication_is_renamed(self):
        for denied in (errno.EACCES, errno.EPERM):
            for index, (stage_name, log_name) in enumerate(PUBLICATIONS):
                with self.subTest(denied=denied, stage=stage_name):
                    directory = self.root / f'{denied}-{index}'
                    directory.mkdir()
                    stage, log = directory / stage_name, directory / log_name
                    stage.write_text('events')
                    self.assertEqual(self.link(stage, log, denied), (0, 0, 1, 1))
                    self.assertEqual(log.read_text(), 'events')
                    self.assertFalse(stage.exists())

    def test_existing_log_is_never_replaced(self):
        log = self.root / LOG
        log.write_text('committed')
        for stage_name in (NEW_STAGE, MIGRATION_STAGE):
            stage = self.root / stage_name
            stage.write_text('events')
            for denied, renames in ((errno.EACCES, 1), (errno.EPERM, 1), (0, 0)):
                with self.subTest(stage=stage_name, denied=denied):
                    self.assertEqual(self.link(stage, log, denied), (-1, errno.EEXIST, 1, renames))
                    self.assertEqual(log.read_text(), 'committed')
                    self.assertEqual(stage.read_text(), 'events')

    def test_other_denied_links_keep_their_error(self):
        (self.root / 'other').mkdir()
        pairs = (
            # Different directory, including a different spelling of the same one.
            (self.root / NEW_STAGE, self.root / 'other' / LOG),
            (self.root / 'other' / MIGRATION_STAGE, self.root / LOG),
            (f'{self.root}/./{NEW_STAGE}', self.root / LOG),
            # Not a DSH stage.
            *((self.root / name, self.root / LOG) for name in (
                'plain', LOG + '.tmp', NEW_STAGE + '.bak', NEW_STAGE.removesuffix('.tmp'),
                LOG + '.0123456789a.tmp', LOG + '.0123456789abc.tmp', LOG + '.0123456789AB.tmp',
                'session.v3.jsonl.zstd.0123456789ab.tmp',
                'session.migration.0123456789abcdef.jsonl.tmp',
                'session.migration.0123456789abcde.jsonl.zstd.tmp',
                'session.migration.0123456789abcdefa.jsonl.zstd.tmp',
            )),
            # Not a current DSH log.
            *((self.root / f'{name}.0123456789ab.tmp', self.root / name) for name in (
                'settings.json', 'session.jsonl', 'session.v0.jsonl', 'session.v.jsonl',
                'session.v4.jsonl.gz', 'session.v4.json',
            )),
        )
        for stage, log in pairs:
            Path(stage).write_text('data')
            for denied in (errno.EACCES, errno.EPERM):
                with self.subTest(stage=str(stage), log=str(log), denied=denied):
                    self.assertEqual(self.link(stage, log, denied), (-1, denied, 1, 0))
                    self.assertEqual(Path(stage).read_text(), 'data')
                    self.assertFalse(log.exists())

    def test_non_normalized_directory_keeps_the_error(self):
        directory = self.root / 'nested'
        directory.mkdir()
        for spelling in (
            f'{self.root}/./nested', f'{directory}/.', f'/.{directory}',
            f'{directory}/../nested', f'{directory}/..', f'/..{directory}',
            f'{self.root}//nested', f'{directory}/', f'/{directory}',
        ):
            for stage_name in (NEW_STAGE, MIGRATION_STAGE):
                # Both paths share the spelling, so only its components can reject it.
                stage, log = f'{spelling}/{stage_name}', f'{spelling}/{LOG}'
                Path(stage).write_text('events')
                for denied in (errno.EACCES, errno.EPERM):
                    with self.subTest(stage=stage, denied=denied):
                        self.assertEqual(self.link(stage, log, denied), (-1, denied, 1, 0))
                        self.assertEqual(Path(stage).read_text(), 'events')
                        self.assertFalse(Path(log).exists())

    def test_relative_directory_keeps_the_error(self):
        for directory in ('', 'nested/', './', '../'):
            with self.subTest(directory=directory):
                self.assertEqual(self.link(directory + NEW_STAGE, directory + LOG, errno.EACCES),
                                 (-1, errno.EACCES, 1, 0))

    def test_directory_names_may_contain_dots(self):
        for name in ('.hidden', '..hidden', '...', 'dir.', 'dir..', 'dir..v1', '.h', 'a'):
            with self.subTest(name=name):
                directory = self.root / name / 'sessions'
                directory.mkdir(parents=True)
                stage, log = directory / NEW_STAGE, directory / LOG
                stage.write_text('events')
                self.assertEqual(self.link(stage, log, errno.EACCES), (0, 0, 1, 1))
                self.assertEqual(log.read_text(), 'events')
                self.assertFalse(stage.exists())

    def test_denied_null_paths_keep_their_error(self):
        # The kernel may deny access to one path before it looks at the other pointer.
        stage, log = self.root / NEW_STAGE, self.root / LOG
        stage.write_text('events')
        for paths in ((stage, None), (None, log), (None, None)):
            for denied in (errno.EACCES, errno.EPERM):
                with self.subTest(paths=paths, denied=denied):
                    self.assertEqual(self.link(*paths, denied), (-1, denied, 1, 0))
        self.assertEqual(stage.read_text(), 'events')
        self.assertFalse(log.exists())

    def test_other_link_errors_do_not_fall_back(self):
        stage, log = self.root / NEW_STAGE, self.root / LOG
        stage.write_text('events')
        for error in (errno.ENOENT, errno.EXDEV, errno.ENOSPC):
            with self.subTest(error=error):
                self.assertEqual(self.link(stage, log, error), (-1, error, 1, 0))
                self.assertFalse(log.exists())

    def test_permitted_link_stays_a_hard_link(self):
        for stage_name, log_name in ((NEW_STAGE, LOG), ('plain', 'copy')):
            with self.subTest(stage=stage_name):
                stage, log = self.root / stage_name, self.root / log_name
                stage.write_text('events')
                self.assertEqual(self.link(stage, log), (0, 0, 1, 0))
                self.assertTrue(stage.samefile(log))

    def test_io_uring_is_reported_unavailable(self):
        self.assertEqual(self.run_host('io-uring'), (-1, LINUX_ENOSYS, 0, 0))


if __name__ == '__main__':
    unittest.main()
