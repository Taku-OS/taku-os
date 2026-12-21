#!/usr/bin/env python3
"""Stage the locked ARM64 ACP runtime inputs without running npm lifecycle scripts."""
import fcntl
import gzip
import hashlib
import json
from pathlib import Path
import shutil
import struct
import subprocess
import sys
import tarfile
import tempfile


ADAPTER = Path('adapters/multi-runtime')
DOWNLOADS = ADAPTER / 'downloads'
ROM = DOWNLOADS / 'rom'
PACKAGE_FILES = ('package.json', 'package-lock.json')
PREPARE = ADAPTER / 'prepare-rom.py'
# Thin and universal Mach-O binaries. Check both byte orders.
MACH_O_MAGIC = (0xFEEDFACE, 0xFEEDFACF, 0xCAFEBABE, 0xCAFEBABF)
REQUIRED = (
    'node_modules/@agentclientprotocol/claude-agent-acp/dist/index.js',
    'node_modules/@deepseek-ai/dsh/lib/bin.js',
)


def sha256(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def native_inputs(root):
    lock = json.loads((root / 'image/runtime-assets.lock.json').read_text())
    return [item for item in lock['assets'] if Path(item['path']).parent == DOWNLOADS]


def input_digest(root, assets):
    inputs = {item['path']: (item['sha256'], item['url']) for item in assets}
    inputs.update({str(path): sha256(root / path) for path in (PREPARE, *(ADAPTER / name for name in PACKAGE_FILES))})
    return hashlib.sha256(json.dumps(inputs, sort_keys=True).encode()).hexdigest()


def staged_paths(root, assets):
    stage = root / ROM
    manifest = stage / 'manifest.json'
    record = json.loads(manifest.read_text())
    if record['inputSha256'] != input_digest(root, assets):
        raise ValueError('ACP runtime sources changed since staging')
    for name, expected in record['files'].items():
        if sha256(stage / name) != expected:
            raise ValueError(f'Unverified staged ACP runtime: {name}')
    return [str(ROM / name) for name in record['files']] + [str(ROM / manifest.name)]


def extract_member(package, member, output):
    with tarfile.open(package) as archive, archive.extractfile(member) as source, output.open('wb') as target:
        shutil.copyfileobj(source, target)


def binary_machine(path):
    """Return the ELF machine, 0 for unsupported binaries, or None for ordinary files."""
    with path.open('rb') as stream:
        header = stream.read(20)
        if header.startswith(b'MZ'):
            stream.seek(60)
            offset = int.from_bytes(stream.read(4), 'little')
            stream.seek(offset)
            if stream.read(4) == b'PE\0\0':
                return 0
    if any(int.from_bytes(header[:4], order) in MACH_O_MAGIC for order in ('big', 'little')):
        return 0
    if header[:4] != b'\x7fELF':
        return None
    if header[4:6] == b'\x02\x01':
        return int.from_bytes(header[18:20], 'little')
    return 0


def native_module(path, relative, output):
    name = 'taku-acp-addon-' + hashlib.sha256(relative.as_posix().encode()).hexdigest()
    target = output / 'native' / relative
    target.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(path, target)
    source = json.dumps(target.relative_to(output).as_posix())
    installed = target.parent.relative_to(output).as_posix()
    if path.suffix == '.node' or '.so' in path.name:
        base = '/system_ext/etc/taku-acp/'
        module = f'''prebuilt_etc {{
    name: "{name}",
    src: {source},
    filename_from_src: true,
    sub_dir: {json.dumps('taku-acp/' + installed)},
    system_ext_specific: true,
}}'''
    else:
        base = '/system_ext/bin/taku-acp-'
        module = f'''cc_prebuilt_binary {{
    name: "{name}",
    defaults: ["taku-acp-linux-arm64-prebuilt"],
    srcs: [{source}],
    stem: {json.dumps(path.name)},
    relative_install_path: {json.dumps('taku-acp-' + installed)},
}}'''
    return name, module, base + target.relative_to(output).as_posix()


def stage_nodes(tree, output):
    for entry in REQUIRED:
        if not (tree / entry).is_file():
            raise ValueError(f'Missing ACP entry point: {entry}')
    modules = {}
    by_digest = {}
    entries = {}
    # Android's tar supports GNU long links, including the full system_ext addon paths.
    with (output / 'modules.tar.gz').open('wb') as compressed, \
         gzip.GzipFile(filename='', fileobj=compressed, mode='wb', mtime=0, compresslevel=6) as zip_stream, \
         tarfile.open(fileobj=zip_stream, mode='w|', format=tarfile.GNU_FORMAT) as archive:
        for path in sorted((tree / 'node_modules').rglob('*')):
            if path.is_symlink() or not path.is_file() or path.name == '.package-lock.json':
                continue
            if path.name.endswith(('.map', '.d.ts', '.d.cts', '.d.mts', '.pdb')):
                continue
            relative = path.relative_to(tree)
            machine = binary_machine(path)
            if machine not in (None, 183):
                continue
            if machine == 183:
                entry = tarfile.TarInfo(relative.as_posix())
                name, module, entry.linkname = native_module(path, relative, output)
                modules[name] = module
                entries[relative] = (b"L", hashlib.sha256(entry.linkname.encode()).digest())
                entry.type = tarfile.SYMTYPE
                entry.mode = 0o777
                archive.addfile(entry)
            else:
                digest = sha256(path)
                entries[relative] = (b"F", bytes.fromhex(digest))
                by_digest.setdefault(digest, []).append(relative)

        # Keep duplicate content within gzip's 32 KiB window where possible.
        # The broker cannot create hard links, and symlinks change Node resolution.
        for paths in by_digest.values():
            for relative in paths:
                path = tree / relative
                entry = tarfile.TarInfo(relative.as_posix())
                entry.size = path.stat().st_size
                entry.mode = 0o644
                with path.open('rb') as stream:
                    archive.addfile(entry, stream)
    # Physical, byte-sorted, depth-first traversal, as in verify-tree.c.
    for path in list(entries):
        for parent in path.parents:
            if parent.parts:
                entries[parent] = (b"D", b"")
    tree_hash = hashlib.sha256()
    for path in sorted(entries, key=lambda p: p.parts):
        kind, digest = entries[path]
        tree_hash.update(kind + path.as_posix().encode() + b"\0" + digest)
    (output / "modules.tree").write_text(tree_hash.hexdigest() + "\n")
    required = ''.join(f'        "{name}",\n' for name in modules)
    group = f'phony {{\n    name: "taku-acp-native-addons",\n    required: [\n{required}    ],\n}}'
    (output / 'Android.bp').write_text('\n\n'.join([*modules.values(), group]) + '\n')


def set_node_interpreter(path, loader='/system_ext/bin/ld-musl'):
    # A direct exec keeps process.execPath usable for Node worker subprocesses.
    with path.open('r+b') as elf:
        header = struct.unpack('<16sHHIQQQIHHHHHH', elf.read(64))
        for index in range(header[10]):
            elf.seek(header[5] + index * header[9])
            kind, _, offset, _, _, size, _, _ = struct.unpack('<IIQQQQQQ', elf.read(56))
            if kind != 3:
                continue
            elf.seek(offset)
            original = elf.read(size)
            target = loader.encode() + b'\0'
            if original.rstrip(b'\0') != b'/lib/ld-musl-aarch64.so.1' or len(target) > size:
                raise ValueError('Unexpected Node ARM64 musl interpreter')
            elf.seek(offset)
            elf.write(target.ljust(size, b'\0'))
            return
    raise ValueError('Node ARM64 executable has no PT_INTERP')


def stage(root):
    assets = native_inputs(root)
    with (root / DOWNLOADS / '.rom.lock').open('a') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        try:
            return staged_paths(root, assets)
        except (OSError, ValueError):
            return build_stage(root, assets)


def write_downloads(output, assets):
    # Only derived resources go to R2. The CLI stays at the vendor's locked URL.
    upstream = next(item for item in assets if Path(item['path']).name == 'claude-bin')
    rows = []
    for name in ('node', 'modules.tar.gz', 'claude'):
        path = output / name
        digest = sha256(path)
        size = path.stat().st_size
        if name == 'claude':
            url = upstream['url']
            if (digest, size) != (upstream['sha256'], upstream['bytes']) or not url.startswith('https://downloads.claude.ai/'):
                raise ValueError('Claude CLI does not match the upstream pin')
        else:
            url = f'https://nightly.taku.ai/runtimes/sha256/{digest}/{name}'
        rows.append(f'{name} {digest} {size} {url}\n')
    (output / 'downloads.txt').write_text(''.join(rows))


def build_stage(root, assets):
    source_digest = input_digest(root, assets)
    native = {}
    for item in assets:
        path = root / item['path']
        if path.stat().st_size != item['bytes'] or sha256(path) != item['sha256']:
            raise ValueError(f'Unverified runtime asset: {path}')
        native[path.name.split('-')[0]] = path
    with tempfile.TemporaryDirectory(prefix='.acp-build-', dir=root / DOWNLOADS) as temp:
        work = Path(temp)
        output = work / 'rom'
        output.mkdir()
        for name in PACKAGE_FILES:
            shutil.copyfile(root / ADAPTER / name, work / name)
        subprocess.run(['npm', 'ci', '--ignore-scripts', '--no-audit', '--no-fund',
                        '--omit=dev', '--include=optional', '--os=linux', '--cpu=arm64', '--libc=musl'],
                       cwd=work, check=True)
        # CLAUDE_CODE_EXECUTABLE selects the verified CLI already included in the ROM.
        for duplicate in (work / 'node_modules/@anthropic-ai').glob('claude-agent-sdk-*'):
            shutil.rmtree(duplicate)
        stage_nodes(work, output)
        shutil.copyfile(native['claude'], output / 'claude')
        node = native['node']
        node_prefix = node.name.removesuffix('.tar.xz')
        extract_member(node, node_prefix + '/bin/node', output / 'node')
        extract_member(node, node_prefix + '/LICENSE', output / 'NODE-LICENSE')
        extract_member(native['musl'], 'lib/ld-musl-aarch64.so.1', output / 'ld-musl-aarch64.so.1')
        extract_member(native['libgcc'], 'usr/lib/libgcc_s.so.1', output / 'libgcc_s.so.1')
        extract_member(native['libstdc++'], 'usr/lib/libstdc++.so.6.0.34', output / 'libstdc++.so.6')
        for binary in ('claude', 'node', 'ld-musl-aarch64.so.1', 'libgcc_s.so.1', 'libstdc++.so.6'):
            if binary_machine(output / binary) != 183:
                raise ValueError(f'Expected an ARM64 ELF: {binary}')
        set_node_interpreter(output / 'node')
        for binary in ('claude', 'node', 'ld-musl-aarch64.so.1'):
            (output / binary).chmod(0o755)
        module_digest = sha256(output / 'modules.tar.gz')
        (output / 'modules.sha256').write_text(module_digest + '\n')
        write_downloads(output, assets)
        files = {path.relative_to(output).as_posix(): sha256(path)
                 for path in sorted(output.rglob('*')) if path.is_file() and path.name != 'modules.tar.gz'}
        files['modules.tar.gz'] = module_digest
        (output / 'manifest.json').write_text(json.dumps({'inputSha256': source_digest, 'files': files}) + '\n')
        stage_path = root / ROM
        if stage_path.exists():
            shutil.rmtree(stage_path)
        output.rename(stage_path)
    return [str(ROM / name) for name in files] + [str(ROM / 'manifest.json')]


if __name__ == '__main__':
    print(f'Staged {len(stage(Path(__file__).resolve().parents[2]))} locked ACP runtime files', file=sys.stderr)
