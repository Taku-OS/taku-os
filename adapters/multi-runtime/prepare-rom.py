#!/usr/bin/env python3
"""Stage the locked ARM64 ACP runtime inputs without running npm lifecycle scripts."""
from collections import defaultdict
import fcntl
import gzip
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import posixpath
import re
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
AGY_LOCK = ADAPTER / 'agy.lock.json'
AGY_ARCHIVE = DOWNLOADS / 'agy.tar.gz'
AGY_ORIGIN = 'https://storage.googleapis.com/antigravity-public/antigravity-cli/'
OPENCODE = Path('adapters/opencode-runtime')
OPENCODE_FILES = ('opencode', 'THIRD_PARTY_NOTICES.md')
GZIP_COMPRESSLEVEL = 6
DEDUP_ROOT_REL = 'node_modules/.taku-dedup'
# Explicit allowlist of zero-dependency pure-JS leaf packages eligible for
# relative directory-symlink deduplication (103 identical copies of zod@4.6.6).
DEDUP_PACKAGE_ALLOWLIST = frozenset({'zod'})
# Targeted removal of glibc-only packages incompatible with the ROM musl runtime:
# sherpa-onnx-linux-arm64 (38.44 MiB) lacks required glibc symbols under musl;
# experimental SenseVoice is out of ROM scope because TakuAudioEngine owns speech.
PRUNED_PACKAGES = frozenset({'node_modules/sherpa-onnx-linux-arm64'})
PRUNED_DIR_PREFIXES = (
    'node_modules/@deepseek-ai/dsh-cua-windows/native/bin',
    'node_modules/node-pty/third_party/conpty',
)
PRUNED_PREBUILD_PREFIXES = ('darwin-', 'win32-', 'freebsd-', 'openbsd-', 'sunos-', 'android-')
PRUNED_PREBUILD_EXACT = frozenset({'linux-x64', 'linux-ia32', 'linux-arm', 'linux-armhf', 'linuxmusl-x64'})
SAFE_VERSION_RE = re.compile(r'^[A-Za-z0-9._+-]{1,64}$')
REQUIRED = (
    'node_modules/@agentclientprotocol/claude-agent-acp/dist/index.js',
    'node_modules/@deepseek-ai/dsh/lib/bin.js',
)
# Required ARM64 Linux native addons/binaries that must survive staging intact.
REQUIRED_NATIVE_RELATIVE_PATHS = (
    'node_modules/@deepseek-ai/node-addon-system-linux-arm64/bin/glibc/system.node',
    'node_modules/@deepseek-ai/node-addon-system-linux-arm64/bin/landlock-run',
    'node_modules/@deepseek-ai/node-addon-system-linux-arm64/bin/musl/system.node',
    'node_modules/@img/sharp-libvips-linuxmusl-arm64/lib/libvips-cpp.so.8.18.7',
    'node_modules/@img/sharp-linuxmusl-arm64/lib/sharp-linuxmusl-arm64-0.35.5.node',
    'node_modules/@koromix/koffi-linux-arm64/linux_arm64/koffi.node',
    'node_modules/@koromix/koffi-linux-arm64/musl_arm64/koffi.node',
    'node_modules/@vscode/ripgrep-linux-arm64/bin/rg',
    'node_modules/node-addon-require-builtin-linux-arm64-musl/prebuilt/linux-arm64-musl-napi-v9.node',
    'node_modules/node-pty/prebuilds/linux-arm64/pty.node',
)


def sha256(path):
    if hasattr(hashlib, 'file_digest'):
        with path.open('rb') as stream:
            return hashlib.file_digest(stream, 'sha256').hexdigest()
    digest = hashlib.sha256()
    with path.open('rb') as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b''):
            digest.update(chunk)
    return digest.hexdigest()


def native_inputs(root):
    lock = json.loads((root / 'image/runtime-assets.lock.json').read_text())
    return [item for item in lock['assets'] if Path(item['path']).parent == DOWNLOADS]


def input_digest(root, assets):
    inputs = {item['path']: (item['sha256'], item['url']) for item in assets}
    sources = [PREPARE, AGY_LOCK, *(ADAPTER / name for name in PACKAGE_FILES), *(OPENCODE / name for name in OPENCODE_FILES)]
    inputs.update({str(path): sha256(root / path) for path in sources})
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


def _is_macho_header(header, total_size):
    if len(header) < 8:
        return False
    magic = header[:4]
    if magic in (b'\xfe\xed\xfa\xce', b'\xce\xfa\xed\xfe', b'\xfe\xed\xfa\xcf', b'\xcf\xfa\xed\xfe'):
        return True
    if magic == b'\xca\xfe\xba\xbe':
        nfat = struct.unpack_from('>I', header, 4)[0]
        return 1 <= nfat <= 16 and total_size >= 8 + nfat * 20
    return False


def binary_kind_bytes(data):
    """Return ('elf', machine), ('pe', 0), ('macho', 0), or (None, 0) for in-memory bytes."""
    if len(data) >= 4 and data[:4] == b'\x7fELF':
        if len(data) >= 20 and data[4:6] == b'\x02\x01':
            return ('elf', int.from_bytes(data[18:20], 'little'))
        return ('elf', 0)
    if len(data) >= 64 and data[:2] == b'MZ':
        pe_off = struct.unpack_from('<I', data, 60)[0]
        if pe_off + 4 <= len(data) and data[pe_off:pe_off + 4] == b'PE\x00\x00':
            return ('pe', 0)
    if _is_macho_header(data, len(data)):
        return ('macho', 0)
    return (None, 0)


def binary_kind(path):
    """Classify executable/library binary formats by file header magic."""
    size = path.stat().st_size
    with path.open('rb') as stream:
        header = stream.read(4096)
        if len(header) >= 4 and header[:4] == b'\x7fELF':
            if len(header) >= 20 and header[4:6] == b'\x02\x01':
                return ('elf', int.from_bytes(header[18:20], 'little'))
            return ('elf', 0)
        if len(header) >= 64 and header[:2] == b'MZ':
            pe_off = struct.unpack_from('<I', header, 60)[0]
            if pe_off + 4 <= len(header):
                if header[pe_off:pe_off + 4] == b'PE\x00\x00':
                    return ('pe', 0)
            elif pe_off + 4 <= size and pe_off < 1024 * 1024:
                stream.seek(pe_off)
                if stream.read(4) == b'PE\x00\x00':
                    return ('pe', 0)
    if _is_macho_header(header, size):
        return ('macho', 0)
    return (None, 0)


def elf_machine(path):
    kind, machine = binary_kind(path)
    return machine if kind == 'elf' else None


def should_prune(relative):
    """Return True for explicitly pruned packages, non-ARM64 prebuilds, debug symbols, or TS declarations."""
    posix = relative.as_posix()
    parts = relative.parts
    for pkg in PRUNED_PACKAGES:
        if posix == pkg or posix.startswith(pkg + '/'):
            return True
    for prefix in PRUNED_DIR_PREFIXES:
        if posix == prefix or posix.startswith(prefix + '/'):
            return True
    if 'prebuilds' in parts:
        idx = parts.index('prebuilds')
        if idx + 1 < len(parts):
            platform_dir = parts[idx + 1]
            if platform_dir.startswith(PRUNED_PREBUILD_PREFIXES) or platform_dir in PRUNED_PREBUILD_EXACT:
                return True
    name = relative.name
    if name == '.package-lock.json' or relative.suffix in ('.map', '.pdb'):
        return True
    if name.endswith(('.d.ts', '.d.mts', '.d.cts')):
        return True
    return False


def _top_package_name(relative):
    parts = relative.parts
    if len(parts) < 2 or parts[0] != 'node_modules':
        return '(root)'
    if parts[1].startswith('@') and len(parts) >= 3:
        return f'{parts[1]}/{parts[2]}'
    return parts[1]


def plan_directory_dedup(tree):
    """Plan allowlisted, byte-identical, zero-dependency package directory deduplication.

    Returns (canonical_sources, dedup_links, stats) where:
      - canonical_sources maps canonical relative POSIX dir -> source Path
      - dedup_links maps package dir Path -> (canonical_posix, rel_symlink_target)
    """
    node_modules = tree / 'node_modules'
    groups = defaultdict(list)
    for pkg_json in sorted(node_modules.rglob('package.json')):
        pkg_dir = pkg_json.parent
        if pkg_dir.is_symlink() or pkg_json.is_symlink():
            continue
        if pkg_dir.name not in DEDUP_PACKAGE_ALLOWLIST or pkg_dir.parent.name != 'node_modules':
            continue
        rel_dir = pkg_dir.relative_to(tree).as_posix()
        if rel_dir == DEDUP_ROOT_REL or rel_dir.startswith(DEDUP_ROOT_REL + '/'):
            continue
        try:
            meta = json.loads(pkg_json.read_text(encoding='utf-8'))
        except (OSError, UnicodeDecodeError, json.JSONDecodeError):
            continue
        if not isinstance(meta, dict) or meta.get('name') != pkg_dir.name:
            continue
        version = meta.get('version')
        if not isinstance(version, str) or not SAFE_VERSION_RE.fullmatch(version):
            continue
        # Only dedup pure zero-dependency leaf packages so Node realpath resolution
        # never alters downstream dependency lookup without --preserve-symlinks.
        if meta.get('dependencies') or meta.get('peerDependencies') or meta.get('optionalDependencies'):
            continue
        if (pkg_dir / 'node_modules').exists():
            continue

        eligible = True
        digest = hashlib.sha256()
        surviving_bytes = 0
        surviving_files = 0
        for entry in sorted(pkg_dir.rglob('*')):
            if entry.is_symlink():
                eligible = False
                break
            if not entry.is_file():
                continue
            rel_entry = entry.relative_to(tree)
            if should_prune(rel_entry):
                continue
            kind, _ = binary_kind(entry)
            if kind is not None:
                eligible = False
                break
            rel_in_pkg = entry.relative_to(pkg_dir).as_posix()
            digest.update(rel_in_pkg.encode('utf-8') + b'\0' + sha256(entry).encode('ascii') + b'\n')
            surviving_bytes += entry.stat().st_size
            surviving_files += 1
        if not eligible or surviving_files == 0:
            continue
        groups[(pkg_dir.name, version, digest.hexdigest()[:12])].append((pkg_dir, surviving_bytes, surviving_files))

    canonical_sources = {}
    dedup_links = {}
    dedup_groups = []
    for (pkg_name, version, short_hash), items in sorted(groups.items()):
        if len(items) < 2:
            continue
        canonical_posix = f'{DEDUP_ROOT_REL}/{pkg_name}-{version}-{short_hash}'
        canonical_sources[canonical_posix] = items[0][0]
        copy_bytes = items[0][1]
        for pkg_dir, _, _ in items:
            parent_posix = pkg_dir.parent.relative_to(tree).as_posix()
            rel_target = PurePosixPath(os.path.relpath(canonical_posix, start=parent_posix)).as_posix()
            dedup_links[pkg_dir] = (canonical_posix, rel_target)
        dedup_groups.append({
            'package': pkg_name,
            'version': version,
            'canonicalPath': canonical_posix,
            'copies': len(items),
            'savedUnpackedBytes': copy_bytes * (len(items) - 1),
        })
    return canonical_sources, dedup_links, dedup_groups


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


def verify_staged_archive(output, native_links, *, required_natives=REQUIRED_NATIVE_RELATIVE_PATHS):
    """Fail-closed validation of modules.tar.gz and staged native ARM64 binaries."""
    tar_path = output / 'modules.tar.gz'
    seen_names = set()
    regular_files = set()
    native_symlinks = {}
    dedup_symlinks = {}
    entries = {}

    with tarfile.open(tar_path, mode='r:gz') as archive:
        for member in archive:
            name = member.name
            rel = PurePosixPath(name)
            if not name or rel.is_absolute() or '..' in rel.parts:
                raise ValueError(f'Unsafe tar member path in modules.tar.gz: {name!r}')
            if name in seen_names:
                raise ValueError(f'Duplicate tar member in modules.tar.gz: {name!r}')
            seen_names.add(name)
            for pruned in PRUNED_PACKAGES:
                if name == pruned or name.startswith(pruned + '/'):
                    raise ValueError(f'Pruned package leaked into modules.tar.gz: {name}')

            if member.isfile():
                if name.endswith('.pdb'):
                    raise ValueError(f'Debug symbol (.pdb) leaked into modules.tar.gz: {name}')
                extracted = archive.extractfile(member)
                assert extracted is not None
                data = extracted.read()
                kind, _ = binary_kind_bytes(data)
                if kind is not None:
                    raise ValueError(f'Raw {kind.upper()} binary leaked into modules.tar.gz: {name}')
                regular_files.add(name)
                entries[rel] = (b"F", hashlib.sha256(data).digest())
            elif member.issym():
                target = member.linkname
                entries[rel] = (b"L", hashlib.sha256(target.encode()).digest())
                if target.startswith(('/system_ext/etc/taku-acp/native/', '/system_ext/bin/taku-acp-native/')):
                    expected = native_links.get(name)
                    if expected != target:
                        raise ValueError(f'Native symlink mismatch for {name}: {target!r} != {expected!r}')
                    staged_native = output / 'native' / name
                    if not staged_native.is_file() or binary_kind(staged_native) != ('elf', 183):
                        raise ValueError(f'Native symlink target missing or not ARM64 ELF: {name}')
                    native_symlinks[name] = target
                else:
                    if not target or target.startswith('/'):
                        raise ValueError(f'Unexpected absolute symlink in modules.tar.gz: {name} -> {target!r}')
                    resolved = posixpath.normpath(posixpath.join(posixpath.dirname(name), target))
                    if not resolved.startswith(DEDUP_ROOT_REL + '/') or '..' in PurePosixPath(resolved).parts:
                        raise ValueError(f'Dedup symlink escapes {DEDUP_ROOT_REL}: {name} -> {target!r} ({resolved})')
                    dedup_symlinks[name] = resolved
            else:
                raise ValueError(f'Unsupported tar member type {member.type!r} in modules.tar.gz: {name}')

    for entry in REQUIRED:
        if entry not in regular_files:
            raise ValueError(f'Missing required entrypoint in modules.tar.gz: {entry}')
    for link_name, resolved_dir in dedup_symlinks.items():
        if f'{resolved_dir}/package.json' not in regular_files:
            raise ValueError(f'Dangling dedup symlink in modules.tar.gz: {link_name} -> {resolved_dir}')
    if set(native_symlinks) != set(native_links):
        raise ValueError('Staged native binary set disagrees with modules.tar.gz symlinks')

    native_root = output / 'native'
    if native_root.is_dir():
        for path in sorted(native_root.rglob('*')):
            if not path.is_file():
                continue
            rel_posix = path.relative_to(native_root).as_posix()
            for pruned in PRUNED_PACKAGES:
                if rel_posix == pruned or rel_posix.startswith(pruned + '/'):
                    raise ValueError(f'Pruned package leaked into staged native/: {rel_posix}')
            if binary_kind(path) != ('elf', 183):
                raise ValueError(f'Non-ARM64 ELF staged under native/: {rel_posix}')

    for req_native in required_natives:
        if req_native not in native_symlinks:
            raise ValueError(f'Missing required ARM64 native addon symlink: {req_native}')
        staged_native = output / 'native' / req_native
        if not staged_native.is_file() or binary_kind(staged_native) != ('elf', 183):
            raise ValueError(f'Missing or invalid required ARM64 native addon binary: {req_native}')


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


def stage_nodes(tree, output, *, required_natives=REQUIRED_NATIVE_RELATIVE_PATHS):
    for entry in REQUIRED:
        if not (tree / entry).is_file():
            raise ValueError(f'Missing ACP entry point: {entry}')

    canonical_sources, dedup_links, dedup_groups = plan_directory_dedup(tree)
    dedup_dir_set = set(dedup_links)

    def _inside_dedup_copy(path):
        return any(anc in dedup_dir_set for anc in path.parents)

    modules = {}
    native_links = {}
    pkg_unpacked_bytes = defaultdict(int)
    pruned_files = 0
    pruned_bytes = 0
    native_bytes = 0
    tar_unpacked_bytes = 0

    def _add_regular_file(archive, src_path, archive_name):
        nonlocal tar_unpacked_bytes
        size = src_path.stat().st_size
        entry = tarfile.TarInfo(archive_name)
        entry.size = size
        entry.mode = 0o644
        with src_path.open('rb') as stream:
            archive.addfile(entry, stream)
        tar_unpacked_bytes += size
        pkg_unpacked_bytes[_top_package_name(PurePosixPath(archive_name))] += size

    # Android's tar supports GNU long links, including full system_ext addon paths
    # and relative directory symlinks for allowlisted deduplicated packages.
    with (output / 'modules.tar.gz').open('wb') as compressed, \
         gzip.GzipFile(filename='', fileobj=compressed, mode='wb', mtime=0,
                       compresslevel=GZIP_COMPRESSLEVEL) as zip_stream, \
         tarfile.open(fileobj=zip_stream, mode='w|', format=tarfile.GNU_FORMAT) as archive:
        # 1) Emit canonical deduplicated package directories first.
        for canonical_posix, src_dir in sorted(canonical_sources.items()):
            for path in sorted(src_dir.rglob('*')):
                if path.is_symlink() or not path.is_file():
                    continue
                if should_prune(path.relative_to(tree)):
                    continue
                rel_in_pkg = path.relative_to(src_dir).as_posix()
                _add_regular_file(archive, path, f'{canonical_posix}/{rel_in_pkg}')

        # 2) Emit relative directory symlinks for every deduplicated package copy.
        for pkg_dir, (_canonical_posix, rel_target) in sorted(dedup_links.items()):
            entry = tarfile.TarInfo(pkg_dir.relative_to(tree).as_posix())
            entry.type = tarfile.SYMTYPE
            entry.linkname = rel_target
            entry.mode = 0o777
            archive.addfile(entry)

        # Keep equal regular files adjacent for gzip without changing Node resolution.
        by_digest = defaultdict(list)
        for path in sorted((tree / 'node_modules').rglob('*')):
            if path.is_symlink() or not path.is_file() or _inside_dedup_copy(path):
                continue
            relative = path.relative_to(tree)
            if should_prune(relative):
                pruned_files += 1
                pruned_bytes += path.stat().st_size
                continue
            kind, machine = binary_kind(path)
            if kind in ('pe', 'macho') or (kind == 'elf' and machine != 183):
                pruned_files += 1
                pruned_bytes += path.stat().st_size
                continue
            if kind == 'elf' and machine == 183:
                name, module, link_target = native_module(path, relative, output)
                modules[name] = module
                native_links[relative.as_posix()] = link_target
                native_bytes += path.stat().st_size
                entry = tarfile.TarInfo(relative.as_posix())
                entry.type = tarfile.SYMTYPE
                entry.linkname = link_target
                entry.mode = 0o777
                archive.addfile(entry)
            else:
                by_digest[sha256(path)].append(relative)
        for paths in by_digest.values():
            for relative in paths:
                _add_regular_file(archive, tree / relative, relative.as_posix())

    required = ''.join(f'        "{name}",\n' for name in modules)
    group = f'phony {{\n    name: "taku-acp-native-addons",\n    required: [\n{required}    ],\n}}'
    (output / 'Android.bp').write_text('\n\n'.join([*modules.values(), group]) + '\n')

    verify_staged_archive(output, native_links, required_natives=required_natives)

    tar_gz_bytes = (output / 'modules.tar.gz').stat().st_size
    top_packages = [
        {'package': pkg, 'unpackedBytes': sz}
        for pkg, sz in sorted(pkg_unpacked_bytes.items(), key=lambda kv: (-kv[1], kv[0]))[:10]
    ]
    return {
        'gzipCompressLevel': GZIP_COMPRESSLEVEL,
        'modulesTarGzBytes': tar_gz_bytes,
        'nativeBytes': native_bytes,
        'totalRomBytes': tar_gz_bytes + native_bytes,
        'unpackedModulesBytes': tar_unpacked_bytes,
        'nativeCount': len(native_links),
        'prunedFiles': pruned_files,
        'prunedBytes': pruned_bytes,
        'dedupGroups': dedup_groups,
        'topPackagesByUnpackedBytes': top_packages,
    }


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


def agy_url(url, version):
    return (isinstance(version, str) and re.fullmatch(r'(?:0|[1-9][0-9]{0,6})(?:\.(?:0|[1-9][0-9]{0,6})){2}', version)
            and isinstance(url, str) and re.fullmatch(re.escape(AGY_ORIGIN + version)
                                                      + r'-[0-9]{1,20}/android-arm/cli_android_arm64\.tar\.gz', url))


def agy_asset(lock):
    # No CLI bytes enter the image or its shared asset cache. The user downloads
    # the unmodified Android package from Google on both ARM64 layouts.
    if lock['id'] != 'agy' or len(lock['assets']) != 1:
        raise ValueError('Expected one Google Antigravity archive')
    asset = lock['assets'][0]
    if (asset['path'] != str(AGY_ARCHIVE) or not agy_url(asset['url'], lock['version'])
            or not re.fullmatch('[a-f0-9]{128}', asset['sha512'])
            or any(not re.fullmatch('[a-f0-9]{64}', asset[k]) for k in ('sha256', 'executableSha256'))
            or any(type(asset[k]) is not int or not 0 < asset[k] <= 1 << 30 for k in ('bytes', 'executableBytes'))):
        raise ValueError('Expected a pinned Android ARM64 Antigravity package')
    return asset


def agy_pin(lock):
    asset = agy_asset(lock)
    return 'agy.tar.gz {sha256} {bytes} {url} {executableSha256} {executableBytes}\n'.format(**asset)


def write_downloads(output, assets):
    # Only derived resources go to R2. The CLI stays at the vendor's locked URL.
    upstream = next(item for item in assets if Path(item['path']).name == 'claude-bin')
    rows = []
    for name in ('node', 'modules.tar.gz', 'claude', 'opencode'):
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
    # Preinstalled layouts keep the separate OpenCode download list.
    (output / 'opencode.txt').write_text(next(row for row in rows if row.startswith('opencode ')))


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
        size_report = stage_nodes(work, output)
        shutil.copyfile(native['claude'], output / 'claude')
        # verified-run passes the original ELF to the ROM's musl loader by fd.
        extract_member(native['opencode'], 'opencode', output / 'opencode')
        shutil.copyfile(root / OPENCODE / 'opencode', output / 'opencode-acp')
        shutil.copyfile(root / OPENCODE / 'THIRD_PARTY_NOTICES.md', output / 'OPENCODE-NOTICES')
        node = native['node']
        node_prefix = node.name.removesuffix('.tar.xz')
        extract_member(node, node_prefix + '/bin/node', output / 'node')
        extract_member(node, node_prefix + '/LICENSE', output / 'NODE-LICENSE')
        extract_member(native['musl'], 'lib/ld-musl-aarch64.so.1', output / 'ld-musl-aarch64.so.1')
        extract_member(native['libgcc'], 'usr/lib/libgcc_s.so.1', output / 'libgcc_s.so.1')
        extract_member(native['libstdc++'], 'usr/lib/libstdc++.so.6.0.34', output / 'libstdc++.so.6')
        for binary in ('claude', 'opencode', 'node', 'ld-musl-aarch64.so.1', 'libgcc_s.so.1', 'libstdc++.so.6'):
            if elf_machine(output / binary) != 183:
                raise ValueError(f'Expected an ARM64 ELF: {binary}')
        set_node_interpreter(output / 'node')
        for binary in ('claude', 'opencode', 'node', 'ld-musl-aarch64.so.1'):
            (output / binary).chmod(0o755)
        module_digest = sha256(output / 'modules.tar.gz')
        (output / 'modules.sha256').write_text(module_digest + '\n')
        write_downloads(output, assets)
        (output / 'agy.txt').write_text(agy_pin(json.loads((root / AGY_LOCK).read_bytes())))
        files = {path.relative_to(output).as_posix(): sha256(path)
                 for path in sorted(output.rglob('*')) if path.is_file() and path.name != 'modules.tar.gz'}
        files['modules.tar.gz'] = module_digest
        (output / 'manifest.json').write_text(
            json.dumps({'inputSha256': source_digest, 'files': files, 'sizeReport': size_report}, indent=2) + '\n'
        )
        print(
            f"ACP ROM stage: modules.tar.gz={size_report['modulesTarGzBytes'] / 1048576:.2f} MiB, "
            f"native={size_report['nativeBytes'] / 1048576:.2f} MiB "
            f"({size_report['nativeCount']} ARM64 ELFs), "
            f"total={size_report['totalRomBytes'] / 1048576:.2f} MiB, "
            f"unpacked={size_report['unpackedModulesBytes'] / 1048576:.2f} MiB, "
            f"dedup_groups={len(size_report['dedupGroups'])}",
            file=sys.stderr,
        )
        stage_path = root / ROM
        if stage_path.exists():
            shutil.rmtree(stage_path)
        output.rename(stage_path)
    return [str(ROM / name) for name in files] + [str(ROM / 'manifest.json')]


if __name__ == '__main__':
    print(f'Staged {len(stage(Path(__file__).resolve().parents[2]))} locked ACP runtime files', file=sys.stderr)
