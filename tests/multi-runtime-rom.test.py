#!/usr/bin/env python3
"""Unit tests for ACP runtime ROM staging (prepare-rom.py) and cache GC (rom-prepare.sh)."""
from __future__ import annotations

import hashlib
import importlib.util
import io
import json
import os
import re
from pathlib import Path
import struct
import subprocess
import tarfile
import tempfile
import threading
import unittest

ROOT = Path(__file__).resolve().parents[1]
SPEC = importlib.util.spec_from_file_location('multi_runtime_prepare', ROOT / 'adapters/multi-runtime/prepare-rom.py')
assert SPEC and SPEC.loader
PR = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(PR)


def make_elf(machine: int = 183) -> bytes:
    header = bytearray(64)
    header[:6] = b'\x7fELF\x02\x01'
    header[18:20] = machine.to_bytes(2, 'little')
    return bytes(header)


def make_pe() -> bytes:
    buf = bytearray(128)
    buf[:2] = b'MZ'
    struct.pack_into('<I', buf, 60, 64)
    buf[64:68] = b'PE\x00\x00'
    return bytes(buf)


def make_macho() -> bytes:
    return b'\xcf\xfa\xed\xfe' + bytes(60)


def write_bytes(path: Path, data: bytes) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data)


def write_text(path: Path, text: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding='utf-8')


class BrokerSourceTests(unittest.TestCase):
    def test_soong_and_host_include_recall_and_updates(self):
        # The broker's two shared filegroups have collided during main merges.
        bp = re.sub(r'//.*', '', (ROOT / 'Android.bp').read_text())
        match = re.search(r'name:\s*"agentos-task-broker"[^{}]*?srcs:\s*\[([^]]*)\]', bp)
        self.assertIsNotNone(match)
        refs = re.findall(r'"([^"]+)"', match[1])
        self.assertIn(':taku-memory-recall-request', refs)
        self.assertIn(':taku-runtime-updates', refs)

        # Resolve the real shell arrays without downloading the unrelated Markdown jars.
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp).resolve()
            for folder in ('adapters', 'system', 'tooling'):
                (root / folder).symlink_to(ROOT / folder, target_is_directory=True)
            write_text(root / 'scripts/task-broker.sh', (ROOT / 'scripts/task-broker.sh').read_text())
            write_text(root / 'scripts/prepare-markdown.py', "print('unused.jar')\n")
            paths = subprocess.check_output([
                'bash', '-euc', 'source scripts/task-broker.sh; printf "%s\\n" "${TASK_BROKER_SOURCES[@]}"',
            ], cwd=root, text=True).splitlines()
            sources = [Path(path).resolve() for path in paths]

        updates = list((ROOT / 'adapters/multi-runtime/updates').glob('*.kt'))
        self.assertTrue(updates)
        for file in [ROOT / 'system/memory/src/org/agentos/memory/RecallRequest.java', *updates]:
            self.assertTrue(file.is_file())
            self.assertEqual(sources.count(file), 1, str(file))


class PrepareRomTests(unittest.TestCase):
    def _base_tree(self, root: Path) -> Path:
        tree = root / 'work'
        for entry in PR.REQUIRED:
            write_text(tree / entry, 'module.exports = {};\n')
        return tree

    def test_opencode_is_hosted_in_both_arm64_layouts(self):
        bp = re.sub(r'//.*', '', (ROOT / 'adapters/multi-runtime/Android.bp').read_text())
        packages = {name: set(re.findall(r'"([^"]+)"', items)) for name, items in
                    re.findall(r'phony\s*\{\s*name:\s*"([^"]+)",\s*required:\s*\[([^]]*)\]', bp)}
        self.assertTrue({'TakuAcpHost', 'taku-acp-opencode-launcher', 'taku-acp-opencode-notices',
                         'taku-acp-run', 'libtaku_acp_compat'}.issubset(packages['taku-acp-common']))
        for name, pin in [('taku-acp-runtimes', 'taku-acp-opencode-pin'),
                          ('taku-acp-on-demand', 'taku-acp-downloads')]:
            self.assertIn('taku-acp-common', packages[name])
            closure = packages[name] | packages['taku-acp-common']
            self.assertEqual(closure & {'taku-acp-downloads', 'taku-acp-opencode-pin'}, {pin})

    def test_preinstalled_pin_is_exactly_the_opencode_download(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for name in ('node', 'modules.tar.gz', 'claude', 'opencode'):
                (root / name).write_text(name)
            PR.write_downloads(root, [{'path': 'claude-bin', 'bytes': 6,
                                       'sha256': PR.sha256(root / 'claude'),
                                       'url': 'https://downloads.claude.ai/fixture'}])
            rows = (root / 'downloads.txt').read_text().splitlines()
            self.assertEqual([row.split()[0] for row in rows], ['node', 'modules.tar.gz', 'claude', 'opencode'])
            self.assertEqual((root / 'opencode.txt').read_text().splitlines(), [rows[-1]])

    def test_zod_dedup_targeted_pruning_and_staging_gates(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            tree = self._base_tree(root)
            out = root / 'out'
            out.mkdir()

            # 3 byte-identical zod@4.6.6 copies -> deduplicated to 1 canonical dir + 3 relative symlinks.
            for pkg in ('pkg-a', 'pkg-b', 'pkg-c'):
                zdir = tree / 'node_modules/@deepseek-ai' / pkg / 'node_modules/zod'
                write_text(zdir / 'package.json', json.dumps({'name': 'zod', 'version': '4.6.6'}))
                write_text(zdir / 'index.js', 'export const v = "4.6.6";\n')
                write_text(zdir / 'index.d.ts', 'export declare const v: string;\n')
                write_text(zdir / 'LICENSE', 'MIT License\n')

            # 1 single copy of zod@4.6.7 -> NOT deduplicated (count < 2).
            ztop = tree / 'node_modules/zod'
            write_text(ztop / 'package.json', json.dumps({'name': 'zod', 'version': '4.6.7'}))
            write_text(ztop / 'index.js', 'export const v = "4.6.7";\n')

            # Non-allowlisted package with identical copies -> NOT deduplicated.
            for pkg in ('pkg-a', 'pkg-b'):
                other = tree / 'node_modules/@deepseek-ai' / pkg / 'node_modules/other-leaf'
                write_text(other / 'package.json', json.dumps({'name': 'other-leaf', 'version': '1.0.0'}))
                write_text(other / 'index.js', 'export const x = 1;\n')

            # Targeted pruned package (sherpa-onnx-linux-arm64), cross-platform prebuilds, PE, Mach-O, .pdb, .d.ts.
            write_bytes(tree / 'node_modules/sherpa-onnx-linux-arm64/libonnxruntime.so', make_elf(183))
            write_bytes(tree / 'node_modules/sherpa-onnx-linux-arm64/sherpa-onnx.node', make_elf(183))
            write_bytes(tree / 'node_modules/@deepseek-ai/dsh-cua-windows/native/bin/win-x64/tool.exe', make_pe())
            write_bytes(tree / 'node_modules/node-pty/prebuilds/win32-x64/conpty.pdb', b'pdb-symbols')
            write_bytes(tree / 'node_modules/node-pty/prebuilds/darwin-arm64/pty.node', make_macho())
            write_bytes(tree / 'node_modules/node-pty/prebuilds/linux-x64/pty.node', make_elf(62))
            write_bytes(tree / 'node_modules/node-pty/third_party/conpty/OpenConsole.exe', make_pe())
            write_bytes(tree / 'node_modules/stray-pkg/stray.dll', make_pe())
            write_bytes(tree / 'node_modules/stray-pkg/stray.dylib', make_macho())
            write_text(tree / 'node_modules/stray-pkg/types.d.mts', 'export type X = string;\n')
            write_text(tree / 'node_modules/stray-pkg/LICENSE', 'Apache-2.0\n')
            # Plain JS starting with "MZ" (not a real PE file) MUST NOT be falsely pruned.
            write_text(tree / 'node_modules/stray-pkg/mz-text.js', 'MZ = "plain js text";\n')

            # Stage all 10 required ARM64 native binaries.
            for req_native in PR.REQUIRED_NATIVE_RELATIVE_PATHS:
                write_bytes(tree / req_native, make_elf(183))

            report = PR.stage_nodes(tree, out)
            self.assertEqual(report['gzipCompressLevel'], 6)
            self.assertEqual(report['nativeCount'], len(PR.REQUIRED_NATIVE_RELATIVE_PATHS))
            self.assertEqual(len(report['dedupGroups']), 1)
            self.assertEqual(report['dedupGroups'][0]['copies'], 3)
            self.assertEqual(report['dedupGroups'][0]['version'], '4.6.6')

            with tarfile.open(out / 'modules.tar.gz', 'r:gz') as archive:
                members = {m.name: m for m in archive.getmembers()}

            # Verify dedup canonical files + relative symlinks + LICENSE preserved + .d.ts pruned.
            canon = report['dedupGroups'][0]['canonicalPath']
            self.assertIn(f'{canon}/index.js', members)
            self.assertIn(f'{canon}/LICENSE', members)
            self.assertNotIn(f'{canon}/index.d.ts', members)
            for pkg in ('pkg-a', 'pkg-b', 'pkg-c'):
                link_name = f'node_modules/@deepseek-ai/{pkg}/node_modules/zod'
                self.assertIn(link_name, members)
                self.assertTrue(members[link_name].issym())
                self.assertEqual(members[link_name].linkname, f'../../../.taku-dedup/{Path(canon).name}')

            # Single zod@4.6.7 and non-allowlisted packages remain regular files.
            self.assertIn('node_modules/zod/index.js', members)
            self.assertIn('node_modules/@deepseek-ai/pkg-a/node_modules/other-leaf/index.js', members)
            self.assertIn('node_modules/stray-pkg/LICENSE', members)
            self.assertIn('node_modules/stray-pkg/mz-text.js', members)

            # Pruned packages, debug symbols, non-ARM64 binaries, and TS declarations are gone.
            for absent in (
                'node_modules/sherpa-onnx-linux-arm64/libonnxruntime.so',
                'node_modules/@deepseek-ai/dsh-cua-windows/native/bin/win-x64/tool.exe',
                'node_modules/node-pty/prebuilds/win32-x64/conpty.pdb',
                'node_modules/node-pty/prebuilds/darwin-arm64/pty.node',
                'node_modules/node-pty/prebuilds/linux-x64/pty.node',
                'node_modules/node-pty/third_party/conpty/OpenConsole.exe',
                'node_modules/stray-pkg/stray.dll',
                'node_modules/stray-pkg/stray.dylib',
                'node_modules/stray-pkg/types.d.mts',
            ):
                self.assertNotIn(absent, members)
            self.assertFalse((out / 'native/node_modules/sherpa-onnx-linux-arm64').exists())

            # Unpack modules.tar.gz and verify relative symlinks resolve cleanly on filesystem.
            unpacked = root / 'unpacked'
            unpacked.mkdir()
            subprocess.run(['tar', '-xzf', str(out / 'modules.tar.gz'), '-C', str(unpacked)], check=True)
            for pkg in ('pkg-a', 'pkg-b', 'pkg-c'):
                resolved_idx = (unpacked / 'node_modules/@deepseek-ai' / pkg / 'node_modules/zod/index.js')
                self.assertTrue(resolved_idx.is_file())
                self.assertEqual(resolved_idx.read_text(encoding='utf-8'), 'export const v = "4.6.6";\n')

    def test_dedup_skips_packages_with_dependencies_or_nested_node_modules(self):
        with tempfile.TemporaryDirectory() as tmp:
            tree = self._base_tree(Path(tmp))
            for pkg in ('pkg-a', 'pkg-b'):
                zdir = tree / 'node_modules/@deepseek-ai' / pkg / 'node_modules/zod'
                write_text(zdir / 'package.json', json.dumps({
                    'name': 'zod', 'version': '4.6.6', 'dependencies': {'foo': '1.0.0'},
                }))
                write_text(zdir / 'index.js', 'export const v = 1;\n')
            canon, links, groups = PR.plan_directory_dedup(tree)
            self.assertEqual(canon, {})
            self.assertEqual(links, {})
            self.assertEqual(groups, [])

    def test_verify_staged_archive_fails_closed_on_missing_required_native_or_leaked_binary(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            tree = self._base_tree(root)
            out = root / 'out'
            out.mkdir()
            # Missing required ARM64 native binaries must fail staging.
            with self.assertRaisesRegex(ValueError, 'Missing required ARM64 native addon'):
                PR.stage_nodes(tree, out)

            # A raw ELF smuggled directly inside modules.tar.gz must be rejected by verify_staged_archive.
            out2 = root / 'out2'
            out2.mkdir()
            tar_path = out2 / 'modules.tar.gz'
            with tarfile.open(tar_path, 'w:gz') as arc:
                for entry in PR.REQUIRED:
                    data = b'module.exports = {};\n'
                    ti = tarfile.TarInfo(entry)
                    ti.size = len(data)
                    arc.addfile(ti, io.BytesIO(data))
                elf = make_elf(183)
                ti = tarfile.TarInfo('node_modules/sneaky/evil.so')
                ti.size = len(elf)
                arc.addfile(ti, io.BytesIO(elf))
            with self.assertRaisesRegex(ValueError, 'Raw ELF binary leaked'):
                PR.verify_staged_archive(out2, {}, required_natives=())

            # A dedup symlink escaping .taku-dedup must be rejected.
            out3 = root / 'out3'
            out3.mkdir()
            with tarfile.open(out3 / 'modules.tar.gz', 'w:gz') as arc:
                for entry in PR.REQUIRED:
                    data = b'module.exports = {};\n'
                    ti = tarfile.TarInfo(entry)
                    ti.size = len(data)
                    arc.addfile(ti, io.BytesIO(data))
                ti = tarfile.TarInfo('node_modules/escape')
                ti.type = tarfile.SYMTYPE
                ti.linkname = '../../etc/passwd'
                arc.addfile(ti)
            with self.assertRaisesRegex(ValueError, 'escapes'):
                PR.verify_staged_archive(out3, {}, required_natives=())


class RomPrepareScriptTests(unittest.TestCase):
    def _make_script_and_payload(self, root: Path, digest: str | None = None):
        root = root.resolve()
        payload = root / 'payload'
        cache = root / 'cache'
        payload.mkdir(parents=True)
        tar_path = payload / 'modules.tar.gz'
        with tarfile.open(tar_path, 'w:gz') as arc:
            data = b'console.log("ok");\n'
            ti = tarfile.TarInfo('node_modules/hello.js')
            ti.size = len(data)
            arc.addfile(ti, io.BytesIO(data))
        actual_digest = digest if digest is not None else hashlib.sha256(tar_path.read_bytes()).hexdigest()
        sha_file = payload / 'modules.sha256'
        sha_file.write_text(actual_digest + '\n', encoding='utf-8')
        # Keep payload files read-only to prove rom-prepare.sh locks with O_RDONLY and never truncates.
        sha_file.chmod(0o444)
        tar_path.chmod(0o444)

        src = (ROOT / 'adapters/multi-runtime/rom-prepare.sh').read_text(encoding='utf-8')
        patched = (
            src.replace('#!/system/bin/sh', '#!/bin/sh', 1)
            .replace('payload=/system_ext/etc/taku-acp', f'payload={payload}')
            .replace('cache=/data/local/agentos/acp-modules', f'cache={cache}')
        )
        script = root / 'rom-prepare.sh'
        script.write_text(patched, encoding='utf-8')
        script.chmod(0o755)
        return script, payload, cache, actual_digest

    def test_extract_fast_hit_concurrent_flock_and_prune_even_on_cache_hit(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            script, _payload, cache, digest = self._make_script_and_payload(root)

            # 1) Concurrent cold start (6 parallel invocations) must all succeed cleanly
            # with zero writable lockfile created inside the cache directory.
            results = []
            errors = []

            def worker():
                res = subprocess.run([str(script)], capture_output=True, text=True)
                if res.returncode != 0:
                    errors.append(res.stderr)
                results.append(res.returncode)

            threads = [threading.Thread(target=worker) for _ in range(6)]
            for t in threads:
                t.start()
            for t in threads:
                t.join()
            self.assertEqual(errors, [])
            self.assertEqual(results, [0] * 6)
            self.assertTrue((cache / digest / 'node_modules/hello.js').is_file())
            self.assertFalse((cache / '.install.lock').exists())

            # 2) Seed an old 64-hex digest dir, a stale .install.* dir, a symlinked 64-hex entry,
            # and an unrelated non-hex dir.
            old_digest = '0' * 64
            symlink_digest = '1' * 64
            outside = root.resolve() / 'outside-secret'
            write_text(outside / 'secret.json', '{"keep":true}\n')
            write_text(cache / old_digest / 'old.js', 'old\n')
            (cache / symlink_digest).symlink_to(outside)
            write_text(cache / '.install.stale123/partial.js', 'partial\n')
            write_text(cache / 'keep-custom-dir/note.txt', 'keep\n')

            # Normal (non-prune) call takes fast cache hit and leaves old_digest untouched.
            res_fast = subprocess.run([str(script)], capture_output=True, text=True)
            self.assertEqual(res_fast.returncode, 0, res_fast.stderr)
            self.assertTrue((cache / old_digest).is_dir())

            # --prune MUST still prune old 64-hex dirs & stale .install.* even when current digest already exists,
            # while never following or deleting through symlinks.
            res_prune = subprocess.run([str(script), '--prune'], capture_output=True, text=True)
            self.assertEqual(res_prune.returncode, 0, res_prune.stderr)
            self.assertTrue((cache / digest / 'node_modules/hello.js').is_file())
            self.assertFalse((cache / old_digest).exists())
            self.assertFalse((cache / '.install.stale123').exists())
            self.assertTrue((cache / 'keep-custom-dir/note.txt').is_file())
            self.assertTrue((outside / 'secret.json').is_file())

    def test_mksh_fd_cloexec_and_readonly_lock_contract(self):
        src = (ROOT / 'adapters/multi-runtime/rom-prepare.sh').read_text(encoding='utf-8')
        # Android mksh marks persistent exec FDs close-on-exec unless explicitly duplicated (9>&9).
        self.assertIn('exec 9<"$payload/modules.sha256"', src)
        self.assertIn('flock -x 9 9>&9', src)
        self.assertIn('flock -u 9 9>&9', src)
        # Never open a writable/truncating lockfile in shared /data cache.
        self.assertNotIn('exec 9>"', src)
        self.assertNotIn('.install.lock', src)

        # If mksh is installed on the test host, execute rom-prepare.sh directly under mksh as well.
        mksh = subprocess.run(['which', 'mksh'], capture_output=True, text=True).stdout.strip()
        if mksh:
            with tempfile.TemporaryDirectory() as tmp:
                script, _payload, cache, digest = self._make_script_and_payload(Path(tmp))
                res = subprocess.run([mksh, str(script), '--prune'], capture_output=True, text=True)
                self.assertEqual(res.returncode, 0, res.stderr)
                self.assertTrue((cache / digest / 'node_modules/hello.js').is_file())

    def test_rejects_invalid_digest_and_symlinks(self):
        for bad_digest in ('', '../escape', 'A' * 64, 'a' * 63, 'g' * 64, 'a' * 65):
            with self.subTest(bad_digest=bad_digest), tempfile.TemporaryDirectory() as tmp:
                script, _payload, _cache, _ = self._make_script_and_payload(Path(tmp), digest=bad_digest)
                res = subprocess.run([str(script)], capture_output=True, text=True)
                self.assertNotEqual(res.returncode, 0)

        # Reject symlink at cache root and at destination digest path.
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            script, _payload, cache, digest = self._make_script_and_payload(root)
            outside = root / 'outside'
            outside.mkdir()
            cache.symlink_to(outside)
            res_root = subprocess.run([str(script)], capture_output=True, text=True)
            self.assertNotEqual(res_root.returncode, 0)

            cache.unlink()
            cache.mkdir()
            (cache / digest).symlink_to(outside)
            res_dest = subprocess.run([str(script)], capture_output=True, text=True)
            self.assertNotEqual(res_dest.returncode, 0)

    def test_runtime_start_invokes_prepare_acp_with_prune(self):
        start_sh = (ROOT / 'image/runtime/start').read_text(encoding='utf-8')
        self.assertIn('/system_ext/bin/taku-prepare-acp --prune', start_sh)
        launcher_sh = (ROOT / 'adapters/multi-runtime/rom-launcher.sh').read_text(encoding='utf-8')
        self.assertIn('/system_ext/bin/taku-prepare-acp\n', launcher_sh)
        self.assertNotIn('--prune', launcher_sh)


if __name__ == '__main__':
    unittest.main()
