#!/usr/bin/env python3
"""Device-independent Taku Core artifact gate.

Checks only what every product line (Pixel 9 tokay, MediaTek mt6897, public
GSI, emulator) shares: Core module presence, platform-signature consistency of
Core components, 16 KB page alignment of every ARM64 ELF Core ships (including
JNI inside APKs and executables inside runtime tarballs), the absence of device
/vendor/odm content in Core, and image size statistics. Device identity,
partition layout and OTA metadata belong to image/devices/<dev>/.

Certificate checks read the signer certificate embedded in each APK signing
block; they establish *which* key signed a component, not that the signature
is cryptographically valid (apksigner / verify-signatures.py own that).
"""
import argparse
import base64
import fnmatch
import gzip
import hashlib
import io
import json
import pathlib
import posixpath
import re
import stat
import struct
import sys
import tarfile
import zlib
import zipfile

ROOT = pathlib.Path(__file__).resolve().parents[2]
CONFIG = pathlib.Path(__file__).resolve().with_name('core-artifacts.json')
PAGE = 16384
EM_AARCH64 = 183
APK_SIG_BLOCK_MAGIC = b'APK Sig Block 42'
# v3.1 carries the current (rotated) signer and takes precedence on Android 13+.
APK_SIGNATURE_SCHEMES = (0x1b93ad61, 0xf05368c0, 0x7109871a)  # v3.1, v3, v2


class CoreViolation(Exception):
    pass


def load_config(path=CONFIG):
    return json.loads(pathlib.Path(path).read_text())


# --- 16 KB page alignment -------------------------------------------------

def elf_alignment(raw, *, musl=False):
    """Return None for non-ARM64 content, else a list of alignment problems."""
    if len(raw) < 64 or raw[:4] != b'\x7fELF':
        return None
    if raw[4] != 2 or raw[5] != 1:
        # 32-bit or big-endian ELF: only AArch64 ELF64 LE ships in Core.
        machine = struct.unpack_from('<H' if raw[5] == 1 else '>H', raw, 18)[0]
        return ['not an ELF64 little-endian object'] if machine == EM_AARCH64 else None
    machine = struct.unpack_from('<H', raw, 18)[0]
    if machine != EM_AARCH64:
        return None
    offset = struct.unpack_from('<Q', raw, 32)[0]
    size, count = struct.unpack_from('<HH', raw, 54)
    if size < 56 or count == 0 or offset + size * count > len(raw):
        return ['invalid program header table']
    problems = []
    loads = 0
    for index in range(count):
        kind, _, p_offset, p_vaddr, _, p_filesz, _, p_align = struct.unpack_from('<IIQQQQQQ', raw, offset + index * size)
        if musl and kind == 2:  # PT_DYNAMIC, read by musl instead of Android's linker.
            if p_filesz % 16 or p_offset + p_filesz > len(raw):
                problems.append('invalid dynamic section')
                continue
            for tag, _ in struct.iter_unpack('<QQ', raw[p_offset:p_offset + p_filesz]):
                if tag == 0:
                    break
                # DT_ANDROID_REL, DT_ANDROID_RELA and DT_ANDROID_RELR.
                if tag in (0x6000000f, 0x60000011, 0x6fffe000):
                    problems.append('Android packed relocations are incompatible with musl')
                    break
        if kind != 1:
            continue
        loads += 1
        if p_offset + p_filesz > len(raw):
            problems.append('LOAD[%d] extends past the end of the file' % index)
        elif p_align & (p_align - 1):
            problems.append('LOAD[%d] p_align=0x%x is not a power of two' % (index, p_align))
        elif p_align < PAGE:
            problems.append('LOAD[%d] p_align=0x%x < 0x%x' % (index, p_align, PAGE))
        elif p_offset % p_align != p_vaddr % p_align:
            problems.append('LOAD[%d] offset/vaddr not congruent modulo p_align' % index)
    if not loads:
        problems.append('no PT_LOAD segments')
    return problems


def zip_data_offset(stream, info):
    stream.seek(info.header_offset)
    header = stream.read(30)
    if header[:4] != b'PK\x03\x04':
        raise CoreViolation('Corrupt ZIP local header: ' + info.filename)
    name_length, extra_length = struct.unpack_from('<HH', header, 26)
    return info.header_offset + 30 + name_length + extra_length


def scan_native(name, raw, findings, depth=0):
    """Scan one file (recursing into APK/JAR/ZIP and tar archives)."""
    problems = elf_alignment(raw, musl=name.endswith('/libtaku_acp_compat.so'))
    if problems is not None:
        findings['elf'] += 1
        for problem in problems:
            findings['violations'].append(name + ': ' + problem)
        return
    if depth > 2:
        return
    if raw[:4] == b'PK\x03\x04':
        try:
            stream = io.BytesIO(raw)
            with zipfile.ZipFile(stream) as archive:
                for info in archive.infolist():
                    if info.is_dir():
                        continue
                    inner = name + '!/' + info.filename
                    data = archive.read(info)
                    is_elf = data[:4] == b'\x7fELF'
                    if (is_elf and info.filename.startswith('lib/') and info.compress_type == zipfile.ZIP_STORED
                            and elf_alignment(data) is not None):
                        # Uncompressed JNI is mmapped straight from the APK.
                        if zip_data_offset(stream, info) % PAGE:
                            findings['violations'].append(inner + ': stored JNI ZIP data offset not 16 KB aligned')
                    if is_elf or data[:4] == b'PK\x03\x04' or data[:2] == b'\x1f\x8b':
                        scan_native(inner, data, findings, depth + 1)
        except zipfile.BadZipFile:
            findings['violations'].append(name + ': unreadable ZIP container')
        return
    if raw[:2] == b'\x1f\x8b':
        try:
            raw = gzip.decompress(raw)
        except (gzip.BadGzipFile, EOFError, OSError, zlib.error):
            # A truncated runtime archive would hide its executables from this gate.
            findings['violations'].append(name + ': unreadable gzip stream')
            return
        if raw[:4] == b'\x7fELF' or raw[:4] == b'PK\x03\x04':
            # A gzip-compressed bare executable or archive is still shipped code.
            scan_native(name + '!/', raw, findings, depth + 1)
            return
        if raw[257:262] != b'ustar':
            return
    if raw[257:262] == b'ustar':
        try:
            with tarfile.open(fileobj=io.BytesIO(raw)) as archive:
                for member in archive:
                    if not member.isfile():
                        continue
                    data = archive.extractfile(member).read()
                    if data[:4] == b'\x7fELF' or data[:4] == b'PK\x03\x04':
                        scan_native(name + '!/' + member.name, data, findings, depth + 1)
        except (tarfile.TarError, EOFError, OSError):
            findings['violations'].append(name + ': unreadable tar archive')


def native_report(items):
    """items: iterable of (name, bytes). Returns counts and violations."""
    findings = {'files': 0, 'elf': 0, 'violations': []}
    for name, raw in items:
        findings['files'] += 1
        scan_native(name, raw, findings)
    return findings


# --- APK signer certificates ---------------------------------------------

def _lp(buf, pos):
    length = struct.unpack_from('<I', buf, pos)[0]
    start = pos + 4
    if start + length > len(buf):
        raise CoreViolation('Truncated APK signing block value')
    return buf[start:start + length], start + length


def apk_signer_certificate(raw):
    """First signer certificate (DER) from an APK v3.1/v3/v2 signing block, or None."""
    try:
        return _apk_signer_certificate(raw)
    except struct.error as error:
        raise CoreViolation('Corrupt APK signing block: ' + str(error))


def _apk_signer_certificate(raw):
    eocd = raw.rfind(b'PK\x05\x06', max(0, len(raw) - 65557))
    if eocd < 0 or eocd + 22 > len(raw):
        return None
    central = struct.unpack_from('<I', raw, eocd + 16)[0]
    if central < 32 or central > eocd or raw[central - 16:central] != APK_SIG_BLOCK_MAGIC:
        return None
    block_size = struct.unpack_from('<Q', raw, central - 24)[0]
    block_start = central - block_size - 8
    if block_start < 0 or block_size < 24 or struct.unpack_from('<Q', raw, block_start)[0] != block_size:
        raise CoreViolation('Invalid APK signing block size')
    pairs = raw[block_start + 8:central - 24]
    values = {}
    pos = 0
    while pos + 12 <= len(pairs):
        length = struct.unpack_from('<Q', pairs, pos)[0]
        if length < 4 or pos + 8 + length > len(pairs):
            raise CoreViolation('Invalid APK signing block entry')
        key = struct.unpack_from('<I', pairs, pos + 8)[0]
        values[key] = pairs[pos + 12:pos + 8 + length]
        pos += 8 + length
    for scheme in APK_SIGNATURE_SCHEMES:
        if scheme not in values:
            continue
        signers, _ = _lp(values[scheme], 0)
        signer, _ = _lp(signers, 0)
        signed_data, _ = _lp(signer, 0)
        _digests, pos = _lp(signed_data, 0)
        certificates, _ = _lp(signed_data, pos)
        certificate, _ = _lp(certificates, 0)
        return certificate
    return None


def parse_apkcerts(text):
    result = {}
    for line in text.splitlines():
        fields = dict(re.findall(r'(\w+)="([^"]*)"', line))
        if 'name' in fields:
            result[fields['name']] = fields.get('certificate', '')
    return result


def verify_signatures(archive, names, config, expected_platform_sha256=None):
    apks = {}
    for entry in sorted(names):
        if entry.endswith('.apk') and entry.split('/', 1)[0] in ('SYSTEM', 'SYSTEM_EXT', 'PRODUCT'):
            apks.setdefault(entry.rsplit('/', 1)[1][:-4], []).append(entry)
    declared = parse_apkcerts(archive.read('META/apkcerts.txt').decode()) if 'META/apkcerts.txt' in names else {}
    platform = {}
    presigned = {}
    for module in config['platformSignedModules']:
        if module not in apks:
            continue  # Presence is the module gate's job; optional modules may be absent.
        certificate = declared.get(module + '.apk')
        # When the build declares certificates, every Core platform APK must be
        # declared with the platform key; omission is not an exemption.
        if declared and not (certificate or '').endswith('platform.x509.pem'):
            raise CoreViolation('Core platform module is not declared with the platform key: '
                                + module + ' -> ' + str(certificate))
        for entry in apks[module]:
            der = apk_signer_certificate(archive.read(entry))
            if der is None:
                raise CoreViolation('Core platform module has no v2/v3 APK signature: ' + entry)
            fingerprint = hashlib.sha256(der).hexdigest()
            if platform.setdefault(module, fingerprint) != fingerprint:
                raise CoreViolation('Core platform module copies are signed by different keys: ' + module)
    for module in config.get('platformPresignedModules', ()):
        if module not in apks:
            continue
        certificate = declared.get(module + '.apk')
        # Imported presigned with the dev platform key during build and re-signed
        # with the release platform key by sign-release.py / mixed_build_signing.py.
        if declared and certificate != 'PRESIGNED' and not (certificate or '').endswith('platform.x509.pem'):
            raise CoreViolation('Platform-presigned module must declare PRESIGNED or platform key: '
                                + module + ' -> ' + str(certificate))
        for entry in apks[module]:
            der = apk_signer_certificate(archive.read(entry))
            if der is None:
                raise CoreViolation('Platform-presigned module has no v2/v3 APK signature: ' + entry)
            fingerprint = hashlib.sha256(der).hexdigest()
            if platform.setdefault(module, fingerprint) != fingerprint:
                raise CoreViolation('Platform-presigned module copies are signed by different keys: ' + module)
    # Before release signing, independently re-signed apps are still imported presigned.
    for module in [*config['presignedModules'], *config['independentPresignedModules']]:
        if module not in apks:
            continue
        if declared.get(module + '.apk', 'PRESIGNED') != 'PRESIGNED':
            raise CoreViolation('Presigned module was re-signed by the image key: ' + module)
        for entry in apks[module]:
            der = apk_signer_certificate(archive.read(entry))
            if der is None:
                raise CoreViolation('Presigned module has no v2/v3 APK signature: ' + entry)
            fingerprint = hashlib.sha256(der).hexdigest()
            if presigned.setdefault(module, fingerprint) != fingerprint:
                raise CoreViolation('Presigned module copies are signed by different keys: ' + module)
    fingerprints = set(platform.values())
    if len(fingerprints) > 1:
        raise CoreViolation('Core platform modules are signed by different keys: ' + json.dumps(platform, sort_keys=True))
    for entry in apks.get('TakuAcpHost', ()):
        der = apk_signer_certificate(archive.read(entry))
        if not der or hashlib.sha256(der).hexdigest() in fingerprints:
            raise CoreViolation('ACP host must be signed separately from the platform')
    if expected_platform_sha256 and fingerprints and fingerprints != {expected_platform_sha256}:
        raise CoreViolation('Core platform key differs from the product line platform certificate: '
                            + next(iter(fingerprints)))
    return {'platformCertificateSha256': next(iter(fingerprints), None), 'platformModules': platform,
            'presignedModules': presigned, 'cryptographicallyVerified': False}


# --- Core leak gates ------------------------------------------------------

def strip_comment(line, marker):
    return line.split(marker, 1)[0] if marker in line else line


def source_leaks(config, root=ROOT):
    """Static gate: Core build sources reference no device, vendor or odm content."""
    rules = config['coreLeak']
    patterns = [(re.compile(p, re.IGNORECASE), p) for p in rules['forbiddenPatterns']]
    allowed = [re.compile(p) for p in rules.get('allowedPatterns', [])]
    files = set()
    for pattern in rules['sources']:
        files.update(path for path in root.glob(pattern) if path.is_file())
    leaks = []
    for path in sorted(files):
        relative = path.relative_to(root).as_posix()
        if any(fnmatch.fnmatch(relative, skip) for skip in rules.get('excludeSources', [])):
            continue
        marker = '//' if path.suffix == '.bp' else '#'
        for number, line in enumerate(path.read_text(errors='replace').splitlines(), 1):
            code = strip_comment(line, marker)
            for regex in allowed:
                code = regex.sub('', code)
            for regex, source in patterns:
                if regex.search(code):
                    leaks.append('%s:%d: %s matches %s' % (relative, number, line.strip(), source))
                    break
    return leaks


def is_core_entry(entry, config):
    return (any(fnmatch.fnmatch(entry, pattern) for pattern in config['coreEntryPatterns'])
            and not any(fnmatch.fnmatch(entry, pattern) for pattern in config.get('coreEntryExcludes', [])))


def artifact_leaks(names, config):
    """Core-owned files must live in system, system_ext or product only."""
    leaks = []
    for entry in sorted(names):
        partition = entry.split('/', 1)[0]
        if partition in config['forbiddenPartitions'] and is_core_entry(entry.split('/', 1)[-1], config):
            leaks.append(entry)
    return leaks


# --- Entry points ---------------------------------------------------------

class ProductTree:
    """Read an unpacked product out directory through the target-files names."""
    PARTITIONS = {'SYSTEM': 'system', 'SYSTEM_EXT': 'system_ext', 'PRODUCT': 'product',
                  'VENDOR': 'vendor', 'ODM': 'odm', 'VENDOR_DLKM': 'vendor_dlkm', 'ODM_DLKM': 'odm_dlkm'}

    class _Info:
        def __init__(self, size):
            self.file_size = size

    def __init__(self, product, merged_system=False):
        self.product = pathlib.Path(product)
        self.paths = {}
        for partition, directory in self.PARTITIONS.items():
            if merged_system and partition in ('SYSTEM_EXT', 'PRODUCT'):
                base = self.product / 'system' / directory
            else:
                base = self.product / directory
                if partition in ('SYSTEM_EXT', 'PRODUCT') and not base.is_dir():
                    # Merged layouts (GSI) nest these partitions under system/.
                    base = self.product / 'system' / directory
            if base.is_dir():
                for path in base.rglob('*'):
                    if path.is_file() and not path.is_symlink():
                        rel = path.relative_to(base).as_posix()
                        if merged_system and partition == 'SYSTEM' and rel.split('/', 1)[0] in ('system_ext', 'product'):
                            continue
                        self.paths[partition + '/' + rel] = path
        for path in self.product.glob('*.img'):
            self.paths['IMAGES/' + path.name] = path

    def namelist(self):
        return list(self.paths)

    def read(self, name):
        return self.paths[name].read_bytes()

    def getinfo(self, name):
        return self._Info(self.paths[name].stat().st_size)


def properties(archive, path):
    return dict(line.split('=', 1) for line in archive.read(path).decode().splitlines()
                if '=' in line and not line.startswith('#'))


def image_sizes(archive, names):
    sizes = {entry[len('IMAGES/'):-4]: archive.getinfo(entry).file_size
             for entry in sorted(names) if entry.startswith('IMAGES/') and entry.endswith('.img')}
    return {'images': sizes, 'totalBytes': sum(sizes.values())}


def verify_bootanimation(archive, names, root):
    # Lineage copies this prebuilt verbatim. An incremental build can retain the
    # previous ZIP even when the source path in TARGET_BOOTANIMATION is unchanged.
    source = 'image/bootanimation/bootanimation.zip'
    manifest = root / 'input-manifest.json'
    if manifest.is_file():
        inputs = json.loads(manifest.read_text())['files']
        record = next((item for item in inputs if item['path'] == source), None)
        if record is None:
            return  # A verifier repair may run on a snapshot predating the prebuilt.
        expected = record.get('sha256')
    else:
        if not (root / source).is_file():
            raise CoreViolation('Missing boot animation source: ' + source)
        expected = hashlib.sha256((root / source).read_bytes()).hexdigest()

    # ProductTree normalizes merged system/product to PRODUCT. The dark variant
    # is a symlink, so compare only the regular file after outer ZIP extraction.
    entry = 'PRODUCT/media/bootanimation.zip'
    if entry not in names:
        raise CoreViolation('Missing Taku integration: ' + entry)
    if hashlib.sha256(archive.read(entry)).hexdigest() != expected:
        raise CoreViolation('Boot animation differs from build input: ' + entry)


def verify_runtime_channel(archive, root):
    """Bind both ACP layouts to the public configuration frozen for this build."""
    source = 'adapters/multi-runtime/runtime-channel.json'
    entry = 'SYSTEM_EXT/etc/taku-acp/runtime-channel.json'
    # ZipFile.read(name) would silently choose the last of several entries.
    matches = [name for name in archive.namelist() if name.endswith('runtime-channel.json')
               and posixpath.normpath(name).lstrip('/') == entry]
    if matches != [entry]:
        raise CoreViolation('Ambiguous runtime channel: ' + entry)
    info = archive.getinfo(entry)
    if stat.S_IFMT(getattr(info, 'external_attr', 0) >> 16) not in (0, stat.S_IFREG):
        raise CoreViolation('Expected a regular runtime channel file: ' + entry)

    def unique(pairs):
        result = dict(pairs)
        if len(result) != len(pairs):
            raise CoreViolation('Duplicate field in runtime channel or input manifest')
        return result

    path = root / source
    try:
        if path.is_symlink() or not path.is_file() or not 0 < path.stat().st_size <= 128 * 1024:
            raise CoreViolation('Missing or invalid frozen runtime channel: ' + source)
        raw = path.read_bytes()
        digest = hashlib.sha256(raw).hexdigest()
        for snapshot in ('input-manifest.json', 'emulator-input.json'):
            manifest = root / snapshot
            if manifest.is_file():
                records = json.loads(manifest.read_bytes(), object_pairs_hook=unique)['files']
                if [r['sha256'] for r in records if r['path'] == source] != [digest]:
                    raise CoreViolation('Runtime channel differs from frozen manifest: ' + snapshot)
        if info.file_size != len(raw) or archive.read(entry) != raw:
            raise CoreViolation('Runtime channel differs from frozen build input: ' + entry)
        # The protected builder checks signer identity and the ROM version locks.
        # The receipt identifies the exact bytes shipped, including an unbound image.
        config = json.loads(raw.decode('utf-8'), object_pairs_hook=unique)
        if (not isinstance(config, dict) or set(config) != {'publicKey', 'versions'}
                or not isinstance(config['versions'], dict)
                or set(config['versions']) != {'codex', 'claude', 'dsh', 'opencode', 'agy'}
                or not all(isinstance(v, str) and v for v in config['versions'].values())):
            raise CoreViolation('Invalid runtime channel configuration')
        pin = base64.b64decode(config['publicKey'], validate=True)
    except (OSError, ValueError, TypeError, KeyError, RecursionError) as error:
        raise CoreViolation('Invalid runtime channel or frozen input manifest') from error
    return {'configSha256': digest, 'configured': bool(pin),
            'publicKeySha256': hashlib.sha256(pin).hexdigest() if pin else None}


def verify_agy_pin(archive, root):
    """Both layouts carry a launcher and Google pin, never the licensed payload."""
    pin = 'SYSTEM_EXT/etc/taku-acp/agy.txt'
    names = archive.namelist()
    if any(name.split('/')[-1] in ('agy', 'agy.tar.gz', 'cli_android_arm64.tar.gz', 'antigravity')
           for name in names if name.startswith(('SYSTEM_EXT/', 'SYSTEM/', 'PRODUCT/'))):
        raise CoreViolation('Antigravity must be downloaded directly from Google')
    try:
        lock = json.loads((root / 'adapters/multi-runtime/agy.lock.json').read_bytes())
        version = json.loads((root / 'adapters/multi-runtime/runtime-channel.json').read_bytes())['versions']['agy']
        asset, = lock['assets']
        expected = 'agy.tar.gz {sha256} {bytes} {url} {executableSha256} {executableBytes}\n'.format(**asset).encode()
        if (lock['id'] != 'agy' or lock['version'] != version
                or not re.fullmatch(r'https://storage\.googleapis\.com/antigravity-public/antigravity-cli/'
                                    + re.escape(version) + r'-[0-9]{1,20}/android-arm/cli_android_arm64\.tar\.gz', asset['url'])
                or names.count(pin) != 1 or archive.getinfo(pin).file_size != len(expected)
                or archive.read(pin) != expected):
            raise CoreViolation('Antigravity download pin mismatch')
    except (OSError, ValueError, KeyError, TypeError) as error:
        raise CoreViolation('Invalid Antigravity download pin') from error


def _active_nameservers(raw_bytes):
    servers = []
    for line in raw_bytes.decode('utf-8', errors='strict').splitlines():
        active = line.split('#', 1)[0].split(';', 1)[0].strip()
        if not active:
            continue
        fields = active.split()
        if fields[0] == 'nameserver':
            servers.append(fields[1] if len(fields) == 2 else '')
    return servers


def verify_frozen_acp(archive, staged, preinstall):
    """Bind the selected layout to the staged inputs, not just an internally consistent URL."""
    if type(preinstall) is not bool:
        raise CoreViolation('Invalid run-input acpPreinstall')
    expected = ('opencode.txt',) if preinstall else ('downloads.txt', 'modules.tree')
    for name in expected:
        entry = 'SYSTEM_EXT/etc/taku-acp/' + name
        source = staged / name
        if not source.is_file() or entry not in archive.namelist() or archive.read(entry) != source.read_bytes():
            raise CoreViolation(('Preinstalled' if preinstall else 'On-demand') +
                                ' ACP pins differ from the frozen build input: ' + name)
    if preinstall:
        # Both profiles must select the very same OpenCode build.
        full = staged / 'downloads.txt'
        rows = full.read_bytes().splitlines(keepends=True) if full.is_file() else []
        if [row for row in rows if row.startswith(b'opencode ')] != [(staged / 'opencode.txt').read_bytes()]:
            raise CoreViolation('Preinstalled OpenCode differs from the frozen on-demand pin')


def verify_acp(archive, names, config):
    """Check the Broker/host contract declared by the image, before any downloads."""
    pins = 'SYSTEM_EXT/etc/taku-acp/downloads.txt'
    acp = 'onDemandAcp' if pins in names else 'preinstalledAcp'
    single = 'SYSTEM_EXT/etc/taku-acp/opencode.txt'
    if single in names and pins in names:
        raise CoreViolation('Conflicting ACP manifests')
    for entry in config['requiredEntries'] + config[acp]:
        if entry not in names:
            raise CoreViolation('Missing Taku integration: ' + entry)
    if 'SYSTEM_EXT/bin/opencode' in names or 'SYSTEM_EXT/bin/taku-opencode' in names:
        raise CoreViolation('OpenCode must be downloaded on demand')
    if pins in names and set(config['preinstalledAcp']) & names:
        raise CoreViolation('Duplicate preinstalled ACP payload')
    manifest = single if single in names else pins
    rows = archive.read(manifest).decode().splitlines()
    expected = ['opencode'] if single in names else ['node', 'modules.tar.gz', 'claude', 'opencode']
    if [row.split(' ')[0] for row in rows] != expected:
        raise CoreViolation('Incomplete ACP download pins')
    for row in rows:
        if not re.fullmatch(r'[^ ]+ [a-f0-9]{64} [1-9][0-9]* https://[^ ]+', row):
            raise CoreViolation('Invalid ACP download pin')
        name, digest, size, address = row.split()
        if int(size) > 1024**3 or (not address.startswith('https://downloads.claude.ai/') if name == 'claude'
                                  else address != f'https://nightly.taku.ai/runtimes/sha256/{digest}/{name}'):
            raise CoreViolation('Untrusted ACP download pin')
    if pins in names and rows[1].split()[1] != archive.read('SYSTEM_EXT/etc/taku-acp/modules.sha256').decode().strip():
        raise CoreViolation('ACP archive digest mismatch')

    # RuntimeHostAccess requires a system-UID caller, including on development
    # images. A root broker cannot use the provider even with an intact host APK.
    services, users = [], []
    in_broker = False
    for line in archive.read('SYSTEM_EXT/etc/init/taku-runtime.rc').decode().splitlines():
        fields = line.partition('#')[0].split()
        if not fields:
            continue
        if fields[0] in ('service', 'on', 'import'):
            in_broker = fields[:2] == ['service', 'taku_broker']
            if in_broker:
                services.append(fields[2:])
        elif in_broker and fields[0] == 'user':
            users.append(fields[1:])
    if services != [['/system_ext/bin/taku-runtime-start', 'broker']] or users not in ([['system']], [['1000']]):
        raise CoreViolation('OpenCode requires a single system-UID taku_broker service')
    # Both layouts validate the OpenCode row last. This is packaging evidence,
    # independent of device installation, runtime availability or QA results.
    _, digest, size, _ = rows[-1].split()
    return {'manifest': manifest, 'sha256': digest, 'bytes': int(size), 'brokerUid': 1000}


def verify_archive(archive, config=None, expected_platform_sha256=None, root=ROOT, tryon_preinstall=False):
    """Run every Core gate on an open target-files ZipFile; raise CoreViolation."""
    config = config or load_config()
    names = set(archive.namelist())
    installed_names = {n for n in names if n.split('/', 1)[0] in config['corePartitions']}
    # Match exact APK names. Google's SetupWizard.apk must remain available for FRP.
    for apk in config.get('overriddenApks', ()):
        if any(n.endswith('/' + apk) for n in installed_names):
            raise CoreViolation('Overridden APK still installed: ' + apk)
    for suffix in config['requiredSuffixes']:
        if not any(n.endswith(suffix) for n in installed_names):
            raise CoreViolation('Missing Taku integration: ' + suffix)
    opencode = verify_acp(archive, names, config)
    runtime_channel = verify_runtime_channel(archive, root)
    verify_agy_pin(archive, root)
    verify_bootanimation(archive, names, root)
    if tryon_preinstall:
        tryon_entry = 'SYSTEM_EXT/app/TakuTryOn/TakuTryOn.apk'
        if tryon_entry not in names or not archive.getinfo(tryon_entry).file_size:
            raise CoreViolation('Missing requested TryOn integration: ' + tryon_entry)
    if 'SYSTEM/etc/resolv.conf' in names:
        raise CoreViolation('Core resolver configuration must not be installed in system')
    if 'SYSTEM_EXT/etc/resolv.conf' not in names:
        raise CoreViolation('Missing loopback resolver configuration')
    try:
        nameservers = _active_nameservers(archive.read('SYSTEM_EXT/etc/resolv.conf'))
    except UnicodeDecodeError as error:
        raise CoreViolation('Invalid loopback resolver configuration: ' + str(error))
    if not nameservers or any(server != '127.0.0.1' for server in nameservers):
        raise CoreViolation('Missing loopback resolver configuration')
    product_props = properties(archive, 'PRODUCT/etc/build.prop') if 'PRODUCT/etc/build.prop' in names else {}
    for key, token in config['requiredProductProperties'].items():
        if token not in product_props.get(key, '').split(';'):
            # Gesture navigation (one bottom handle) is the default mode.
            raise CoreViolation('Gesture navigation is not the default navigation mode' if key.endswith('overlay.theme')
                                else 'Missing Core product property: ' + key + '=' + token)
    for suffix in config['navigationSuffixes']:
        if not any(n.endswith(suffix) for n in installed_names):
            raise CoreViolation('Missing navigation integration: ' + suffix)
    leaks = source_leaks(config, root) + artifact_leaks(names, config)
    if leaks:
        raise CoreViolation('Device/vendor content leaked into Core:\n  ' + '\n  '.join(leaks))
    core_entries = sorted(n for n in names if n.split('/', 1)[0] in config['corePartitions']
                          and is_core_entry(n.split('/', 1)[1], config))
    native = native_report((entry, archive.read(entry)) for entry in core_entries
                           if entry != 'SYSTEM_EXT/etc/taku-acp/modules.tar.gz')
    if native['violations']:
        raise CoreViolation('Core ARM64 ELF validation failed:\n  ' + '\n  '.join(native['violations']))
    signatures = verify_signatures(archive, names, config, expected_platform_sha256)
    core_bytes = sum(archive.getinfo(entry).file_size for entry in core_entries)
    return {'schema': 'taku.core-verification/1', 'coreEntries': len(core_entries), 'coreBytes': core_bytes,
            'runtimeChannel': runtime_channel, 'managedOpenCode': opencode,
            'pageAlignment': {'pageSize': PAGE, 'scannedFiles': native['files'], 'arm64Elf': native['elf']},
            'signatures': signatures, 'sizes': image_sizes(archive, names), 'sourceLeakGate': 'passed'}


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.split('\n\n')[0])
    parser.add_argument('--target-files', type=pathlib.Path, help='target-files ZIP to verify')
    parser.add_argument('--prebuilt', type=pathlib.Path, action='append', default=[],
                        help='prebuilt ARM64 asset (APK, ELF, tar.gz) to check for 16 KB alignment')
    parser.add_argument('--source-only', action='store_true', help='only run the static Core leak gate')
    parser.add_argument('--platform-certificate-sha256', help='expected platform signer DER SHA-256')
    parser.add_argument('--output', type=pathlib.Path)
    args = parser.parse_args(argv)
    config = load_config()
    try:
        if args.target_files:
            with zipfile.ZipFile(args.target_files) as archive:
                report = verify_archive(archive, config, args.platform_certificate_sha256)
        else:
            leaks = source_leaks(config)
            if leaks:
                raise CoreViolation('Device/vendor content leaked into Core:\n  ' + '\n  '.join(leaks))
            report = {'schema': 'taku.core-verification/1', 'sourceLeakGate': 'passed'}
        if args.prebuilt:
            native = native_report((str(path), path.read_bytes()) for path in args.prebuilt)
            if native['violations']:
                raise CoreViolation('Prebuilt ARM64 ELF is not 16 KB page aligned:\n  ' + '\n  '.join(native['violations']))
            report['prebuilts'] = {'pageSize': PAGE, 'scannedFiles': native['files'], 'arm64Elf': native['elf']}
    except CoreViolation as error:
        raise SystemExit(str(error))
    text = json.dumps(report, indent=2) + '\n'
    if args.output:
        args.output.write_text(text)
    print(text, end='')


if __name__ == '__main__':
    main()
